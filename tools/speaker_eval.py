#!/usr/bin/env python3
"""Prepare deterministic Russian synthetic conversations; run shared JVM LITE or FULL logic in Docker.

FULL runs the Nemotron graphs here: start with a host venv that has numpy and ai-edge-litert.
"""
import argparse
import array
import hashlib
from itertools import combinations
import json
import random
from datetime import datetime, timezone
from statistics import median
import subprocess
import socket
import tarfile
import threading
import time
import urllib.request
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / 'eval-data/speaker'
SOURCES = 'https://huggingface.co/datasets/acidcoma/ru_librispeech_for_speaker_separation/resolve/1f6df76a79efc4192be4f4f56f0d37b9aaae66b8/test/test_single_sources.tar.gz'
SHA256 = {
    'redimnet2-plus.onnx': '06e28a36296921f6bef9eb9bbfa7c56db4322f07cb2b8bc6fc94d136f4a4ee7f',
    'sources.tar.gz': '2d3663e1f712cba3c75af93a6f50e955f3e753a5bffec0dee6da3de732490cd7',
    'sherpa-jvm.jar': 'ad69b6a54462ba3671782617b11d35975c8d6b7c84ae11765e3a06dd0c56c0e5',
    'sherpa-native.jar': '42330fbcfe4f771386545397ebf8a8dd2176ff913a254331226c01ad87982e17',
}
RELEASE = 'https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/'


def download(url, name):
    path = DATA / name
    if not path.exists():
        partial = path.with_suffix(path.suffix + '.part')
        with urllib.request.urlopen(url, timeout=60) as response, partial.open('wb') as target:
            while block := response.read(1024 * 1024):
                target.write(block)
        partial.replace(path)
    with path.open('rb') as source:
        if hashlib.file_digest(source, 'sha256').hexdigest() != SHA256[name]:
            raise ValueError(f'Wrong SHA-256: {path}; remove and download again')
    return path


def prepare():
    DATA.mkdir(parents=True, exist_ok=True)
    archive = download(SOURCES, 'sources.tar.gz')
    print('Source SHA256:', SHA256[archive.name], flush=True)
    groups = {}
    with tarfile.open(archive) as tar:
        for member in tar:
            name = Path(member.name).name
            if not member.isfile() or not name.startswith('d_') or not name.endswith('.wav'):
                continue
            with wave.open(tar.extractfile(member)) as wav:
                assert (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (16000, 1, 2)
                if 48000 <= wav.getnframes() <= 128000:
                    samples = array.array('h', wav.readframes(wav.getnframes()))
                    groups.setdefault(name.split('_')[1], []).append((name, samples))
    rng = random.Random(884)
    speakers = sorted(groups)
    for group in groups.values():
        group.sort(key=lambda item: item[0])
        rng.shuffle(group)
    for index in range(32):
        if index == 8:
            # All eight source speakers appear in tuning; hold out utterances instead.
            rng = random.Random(20261210)
            for group in groups.values():
                rng.shuffle(group)
        if index < 8:
            ids = [speakers[(index + offset) % len(speakers)] for offset in (0, 3, 0, 5)]
        else:
            a, b, c = rng.sample(speakers, 3)
            ids = [a, b, a, b if index % 4 == 0 else c]
        out = array.array('h')
        rows = []
        for speaker in ids:
            name, samples = groups[speaker].pop()
            if index >= 8 and (index + len(rows)) % 5 == 0:
                samples = samples[:rng.randint(32000, 64000)]
            start = len(out)
            # Odd sessions model distant capture with reduced direct level and delayed reflection.
            if index % 2:
                samples = array.array('h', (int(.4 * v + (.16 * samples[i - 640] if i >= 640 else 0))
                                           for i, v in enumerate(samples)))
            out.extend(samples)
            rows.append(f'{start}\t{len(out)}\t{speaker}\t{name}\n')
            out.extend([0] * 16000)
        with wave.open(str(DATA / f'conversation-{index}.wav'), 'wb') as wav:
            wav.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
            wav.writeframes(out.tobytes())
        (DATA / f'conversation-{index}.tsv').write_text(''.join(rows))
    download(RELEASE + 'sherpa-onnx-jvm-2.0.3.jar', 'sherpa-jvm.jar')
    download(RELEASE + 'sherpa-onnx-native-lib-linux-x64-2.0.3.jar', 'sherpa-native.jar')


def serve_nemotron(server, timing, int8):
    """Execute graph calls from the JVM HostEngine with the production FP32 low_latency graphs."""
    import numpy as np
    from ai_edge_litert.interpreter import Interpreter
    directory = ROOT / 'app/src/main/assets/models' / ('nemotron-int8' if int8 else 'nemotron')
    names = ('feature_stacker.tflite', 'encoder_head.tflite') if int8 else (
        'nemotron3_diar_frontend.tflite', 'nemotron3_diar_encoder_low_latency_fp16.tflite')
    models = [Interpreter(model_path=str(directory / name), num_threads=4) for name in names]
    for model in models:
        model.allocate_tensors()
    frontend, encoder = (model.get_signature_runner() for model in models)
    connection, _ = server.accept()
    with connection, connection.makefile('rb') as source:
        def read(shape):
            return np.frombuffer(source.read(int(np.prod(shape)) * 4), dtype='>f4').astype(np.float32).reshape(shape)
        while (operation := source.read(1)) not in (b'', b'\0'):
            if operation == b'\1':
                inputs = (frontend, {'args_0' if int8 else 'mel': read((1, 104, 128))})
            else:
                packed, bias = read((1, 541, 512)), read((1, 1, 1, 541))
                cos, sin = (read((1, 541, 64)) for _ in range(2))
                inputs = (encoder, dict(args_0=packed, args_1=bias, args_2=cos, args_3=sin, args_4=bias.reshape(1, 541) == 0)
                          if int8 else dict(packed_embeds=packed, attn_bias=bias, rope_cos=cos[:, None], rope_sin=sin[:, None]))
            start = time.perf_counter()
            result = inputs[0](**inputs[1])
            timing.append(time.perf_counter() - start)
            connection.sendall(next(iter(result.values())).astype('>f4').tobytes())


def summarize(rows):
    total, correct, wrong, plain = (sum(row[key] for row in rows) for key in ('total', 'correct', 'wrong', 'plain'))
    labels = [n for row in rows for n in row['labels_per_speaker']]
    latencies = [n for row in rows for n in row['first_evidence_ms']]
    observed = [n for n in latencies if n >= 0]
    return {'caption_speech_ms': total, 'correct_pct': 100 * correct / total, 'wrong_pct': 100 * wrong / total,
            'plain_pct': 100 * plain / total, 'labels_per_speaker': sum(labels) / len(labels),
            'speakers_labelled': sum(n > 0 for n in labels), 'fragmented_speakers': sum(n > 1 for n in labels),
            'turns_with_evidence': len(observed), 'total_turns': len(latencies),
            'median_first_evidence_ms': median(observed) if observed else None,
            'both_a_turns_labelled': sum(row['both_a_labelled'] for row in rows),
            'a_label_reused': sum(row['a_reused'] for row in rows),
            # Wall time of the speaker path only (FULL includes socket transfer to the host graphs).
            'speaker_s_per_audio_s': sum(row['speaker_ns'] for row in rows) / 1e6 / sum(row['audio_ms'] for row in rows)}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--label', default='LITE')
    parser.add_argument('--set', choices=('tuning', 'held-out'), default='tuning')
    parser.add_argument('--model', choices=('campplus', 'redimnet', 'full'), default='campplus')
    parser.add_argument('--int8', action='store_true', help='Use candidate Nemotron graphs in FULL')
    parser.add_argument('--thresholds', nargs=8, type=float)
    args = parser.parse_args()
    if args.int8 and args.model != 'full':
        parser.error('--int8 requires --model full')
    prepare()
    if args.model == 'redimnet':
        download('https://huggingface.co/chrissmartin/redimnet2-plus-onnx/resolve/e533039c919eac686e5634b65902895215fc4803/redimnet2-plus.onnx', 'redimnet2-plus.onnx')
    config = ','.join([args.model, args.set] + [str(t) for t in args.thresholds or []])
    timing = []
    if args.model == 'full':
        server = socket.create_server(('127.0.0.1', 18743))
        threading.Thread(target=serve_nemotron, args=(server, timing, args.int8), daemon=True).start()
    run = subprocess.run(['scripts/docker-gradle.sh', ':eval:speakerEval', '-Pkotlin.compiler.execution.strategy=in-process', '-PspeakerArgs=' + config], cwd=ROOT, check=True,
                         text=True, stdout=subprocess.PIPE)
    rows = []
    costs = {}
    turns = {}
    baseline_rows = []
    baseline_turns = {}
    windows = []
    size = None
    for line in run.stdout.splitlines():
        if line.startswith('MODEL\t'):
            size = int(line.split('\t')[2])
        elif line.startswith('PAIR\t'):
            _, session, speaker, cpu_ms, vector = line.split('\t')
            windows.append((int(session.rsplit('-', 1)[1]), speaker, float(cpu_ms), list(map(float, vector.split(',')))))
        elif line.startswith('COST\t'):
            _, session, audio_ms, speaker_ns = line.split('\t')
            costs[session] = dict(audio_ms=int(audio_ms), speaker_ns=int(speaker_ns))
        elif line.startswith(('TURN\t', 'BASE_TURN\t')):
            kind, session, turn, causes = line.split('\t')
            target = baseline_turns if kind.startswith('BASE_') else turns
            target.setdefault(session, {})[turn] = {k: int(v) for k, v in (c.split(':') for c in causes.split(',') if c)}
        elif line.startswith(('SPEAKER\t', 'BASE_SPEAKER\t')):
            kind, session, total, correct, wrong, plain, labels, latencies, both_a, reused_a = line.split('\t')
            target = baseline_rows if kind.startswith('BASE_') else rows
            target.append(dict(session=session, total=int(total), correct=int(correct), wrong=int(wrong), plain=int(plain),
                             labels_per_speaker=list(map(int, labels.split(','))), first_evidence_ms=list(map(int, latencies.split(','))),
                             both_a_labelled=both_a == 'true', a_reused=reused_a == 'true', **costs[session]))
    expected = 8 if args.set == 'tuning' else 24
    if len(rows) != expected or len(baseline_rows) != expected:
        raise RuntimeError(f'Expected {expected} conversation results')
    rows.sort(key=lambda row: int(row['session'].rsplit('-', 1)[1]))
    baseline_rows.sort(key=lambda row: int(row['session'].rsplit('-', 1)[1]))
    baseline = {'all': summarize(baseline_rows), 'near': summarize(baseline_rows[::2]),
                'simulated_far': summarize(baseline_rows[1::2])}
    summary = {'all': summarize(rows), 'near': summarize(rows[::2]), 'simulated_far': summarize(rows[1::2])}
    for condition, parity in [('near', 0), ('simulated_far', 1)] if windows else []:
        subset = [w for w in windows if w[0] % 2 == parity]
        pairs = [(a[1] == b[1], sum(x*y for x, y in zip(a[3], b[3]))) for a, b in combinations(subset, 2)]
        same = sum(s for s, _ in pairs)
        different = len(pairs) - same
        # Discrete operating point nearest equal false-accept and false-reject rates.
        fr, fa = min(((sum(s and v < t for s, v in pairs)/same,
                       sum(not s and v >= t for s, v in pairs)/different) for _, t in pairs),
                     key=lambda rates: abs(rates[0]-rates[1]))
        summary[condition].update(eer_pct=50*(fr+fa), same_pairs=same, different_pairs=different,
                                  mean_cpu_ms=sum(w[2] for w in subset)/len(subset))
    if args.model == 'full':
        directory = ROOT / 'app/src/main/assets/models' / ('nemotron-int8' if args.int8 else 'nemotron')
        size = sum(p.stat().st_size for p in directory.glob('*.tflite'))
    summary['all'].update(model_bytes=size, mean_cpu_ms=sum(w[2] for w in windows)/len(windows) if windows else None,
                          graph_s_per_audio_s=sum(timing) * 1000 / sum(row['audio_ms'] for row in rows) if timing else None)
    result = dict(label=args.label, int8=args.int8, dataset=args.set, model=args.model, thresholds=args.thresholds, revision=subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip(),
                  summary=summary, rows=rows, turns=turns, baseline=baseline,
                  baseline_rows=baseline_rows, baseline_turns=baseline_turns)
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    path = DATA / f'result-{stamp}.json'
    path.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(summary, indent=2), '\nResults:', path)
