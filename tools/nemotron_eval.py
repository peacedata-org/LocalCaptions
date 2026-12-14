#!/usr/bin/env python3
"""Compare streaming decisions with the Android frontend/cache in Docker and host LiteRT/XNNPACK.

Install ai-edge-litert and numpy in a host venv; prepare speaker_eval sessions first.
"""
import argparse
import itertools
import socket
import subprocess
import time
from pathlib import Path

import numpy as np
from ai_edge_litert.interpreter import Interpreter

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / 'eval-data/speaker/nemotron-output'


def evaluate(directory, int8, threads):
    names = ('feature_stacker.tflite', 'encoder_head.tflite') if int8 else (
        'nemotron3_diar_frontend.tflite', 'nemotron3_diar_encoder_low_latency_fp16.tflite')
    sessions = [DATA.parent / f'conversation-{i}.wav' for i in range(8)]
    if not all(p.is_file() for p in sessions):
        raise RuntimeError('Prepare the eight speaker_eval conversations first')
    DATA.mkdir(parents=True, exist_ok=True)
    for output in DATA.glob('conversation-*.bin'):
        output.unlink()
    models = [Interpreter(model_path=str(directory / name), num_threads=threads) for name in names]
    for model in models:
        model.allocate_tensors()
    runners = [model.get_signature_runner() for model in models]
    timing = []
    with socket.socket() as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(('127.0.0.1', 18743))
        server.listen(1)
        process = subprocess.Popen(['scripts/docker-gradle.sh', ':eval:nemotronEval'], cwd=ROOT)
        try:
            server.settimeout(1)
            while True:
                try:
                    connection, _ = server.accept()
                    break
                except TimeoutError:
                    if process.poll() is not None:
                        raise RuntimeError('JVM evaluator failed before connecting')
            with connection, connection.makefile('rb') as source:
                def read(shape):
                    size = int(np.prod(shape)) * 4
                    return np.frombuffer(source.read(size), dtype='>f4').astype(np.float32).reshape(shape)
                while (operation := source.read(1)) not in (b'', b'\0'):
                    if operation == b'\1':
                        mel = read((1, 104, 128))
                        start = time.perf_counter()
                        result = runners[0](**({'args_0': mel} if int8 else {'mel': mel}))
                        frontend = time.perf_counter() - start
                    else:
                        packed = read((1, 541, 512))
                        bias = read((1, 1, 1, 541))
                        cos, sin = (read((1, 541, 64)) for _ in range(2))
                        start = time.perf_counter()
                        if int8:
                            result = runners[1](args_0=packed, args_1=bias, args_2=cos, args_3=sin,
                                                args_4=bias.reshape(1, 541) == 0)
                        else:
                            result = runners[1](packed_embeds=packed, attn_bias=bias, rope_cos=cos[:, None], rope_sin=sin[:, None])
                        timing.append((frontend + time.perf_counter() - start) * 1000)
                    connection.sendall(next(iter(result.values())).astype('>f4').tobytes())
            if process.wait() != 0:
                raise RuntimeError('JVM evaluator failed')
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait()
    result = {p.stem: np.fromfile(DATA / (p.stem + '.bin'), dtype='>f4').reshape(-1, 8) > 0 for p in sessions}
    print(f'{"INT8" if int8 else "FP32"} {threads} threads: graph step ms p50/p95 = {np.percentile(timing, [50, 95])}')
    return result


def matched_changes(a, b, tolerance):
    """Maximum one-to-one matching of sorted change indices within tolerance."""
    i = j = matches = 0
    while i < len(a) and j < len(b):
        if a[i] < b[j] - tolerance:
            i += 1
        elif b[j] < a[i] - tolerance:
            j += 1
        else:
            matches += 1
            i += 1
            j += 1
    return matches


def compare(ref, candidate):
    frames = agree = errors = speakers = changes_a = changes_b = 0
    tolerances = (0, 5, 10)  # logits are on the 10 ms mel-frame grid
    matches = dict.fromkeys(tolerances, 0)
    turns = turn_agree = 0
    for session, a in ref.items():
        b = candidate[session]
        assert a.shape == b.shape
        # Match speaker slots globally for each session, not independently per frame.
        overlap = a.astype(int).T @ b.astype(int)
        permutation = max(itertools.permutations(range(8)), key=lambda p: sum(overlap[i, j] for i, j in enumerate(p)))
        b = b[:, permutation]
        frames += len(a)
        agree += np.all(a == b, axis=1).sum()
        n_a, n_b = a.sum(1), b.sum(1)
        errors += (np.maximum(n_a, n_b) - (a & b).sum(1)).sum()
        speakers += n_a.sum()
        ca, cb = np.any(a[1:] != a[:-1], axis=1), np.any(b[1:] != b[:-1], axis=1)
        changes_a += ca.sum(); changes_b += cb.sum()
        for tolerance in tolerances:
            matches[tolerance] += matched_changes(np.flatnonzero(ca), np.flatnonzero(cb), tolerance)
        # Reference utterance intervals are a caption-span proxy, not ASR captions.
        for row in (DATA.parent / f'{session}.tsv').read_text().splitlines():
            start, end = map(int, row.split('\t')[:2])
            def dominant(activity):
                counts = activity[start // 160:(end + 159) // 160].sum(axis=0)
                return tuple(np.flatnonzero(counts == counts.max())) if counts.max() else ()
            turns += 1
            turn_agree += dominant(a) == dominant(b)
    print(f'Frames: {frames}; exact active-set agreement: {agree / frames:.2%}; relative DER: {errors / speakers:.2%}')
    for tolerance, count in matches.items():
        print(f'Activity-change F1 ±{tolerance * 10} ms: {2 * count / (changes_a + changes_b):.2%}')
    print(f'Reference utterance dominant-slot agreement (caption proxy): {turn_agree}/{turns} ({turn_agree / turns:.2%})')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('candidate', type=Path)
    parser.add_argument('--threads', type=int, default=4)
    args = parser.parse_args()
    ref = evaluate(ROOT / 'app/src/main/assets/models/nemotron', False, args.threads)
    candidate = evaluate(args.candidate, True, args.threads)
    compare(ref, candidate)
