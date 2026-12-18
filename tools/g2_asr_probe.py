"""Local-only G2 sensitivity tests. Run with eval-data/g2/real/ as cwd.

stream MODE MODEL_DIRECTORY: replay base, gain, agc, hp or long (320 ms
packets, not new model context). Requires cached Gradle deps and SciPy.
golos MODE: prepare public data in golos-MODE for asr_eval.py --host; for
long also change AsrEval.feed packet size from 1600 to 5120 in a scratch copy.
offline: requires sherpa_onnx and local NeMo GigaAM-v4 int8 weights.
report: consumes stream-*/hyp-*.jsonl and optionally offline.jsonl. Requires
NumPy and both sets of local chunk references. Only aggregate values printed.
"""
import argparse
import json
import os
import shutil
import subprocess
from pathlib import Path
import time
import wave

import numpy as np


def recordings():
    first, = (p for p in Path('.').glob('*.app') if p.stem != 'rec2')
    return [first.with_suffix('.wav'), Path('rec2.wav')]


def pcm(path):
    with wave.open(str(path)) as f:
        assert f.getparams()[:3] == (1, 2, 16000)
        return np.frombuffer(f.readframes(f.getnframes()), '<i2').astype(float) / 32768


def prepare(mode, dest, golos=False):
    from scipy.signal import butter, sosfilt
    dest.mkdir(exist_ok=True, parents=True)
    source = Path('../../golos-quick')
    files = recordings()
    if golos:
        files = [source / name for name in (source / 'list.txt').read_text().splitlines()]
        shutil.copy(source / 'refs.jsonl', dest)
    with (dest / 'list.txt').open('w') as listing:
        for path in files:
            x = pcm(path)
            if mode == 'gain':
                x *= min(8, .0631 / max(1e-6, np.mean(x*x)**.5))
            elif mode == 'hp':
                x = sosfilt(butter(2, 100, 'highpass', fs=16000, output='sos'), x)
            elif mode == 'agc':
                gain = 1.
                for i in range(0, len(x), 800):
                    frame = x[i:i+800]
                    target = np.clip(.0631 / max(.001, np.mean(frame*frame)**.5), .25, 8)
                    new = gain + (.5 if target < gain else .05) * (target - gain)
                    frame *= np.linspace(gain, new, len(frame))
                    gain = new
            else:
                assert mode in ('base', 'long')
            with wave.open(str(dest / path.name), 'w') as f:
                f.setparams((1, 2, 16000, 0, 'NONE', ''))
                f.writeframes(np.clip(x*32768, -32768, 32767).astype('<i2').tobytes())
            print(path.name, file=listing)


def stream(mode, model):
    root = Path(__file__).resolve().parents[1]
    dest = Path('stream-' + mode).resolve()
    prepare(mode, dest)
    # Use eval's runtime classpath without modifying the app or Gradle project.
    (dest / 'probe.gradle').write_text('''
gradle.projectsEvaluated {
    def p = gradle.rootProject.project(':eval')
    p.tasks.register('probe', JavaExec) {
        dependsOn p.tasks.classes
        classpath = p.sourceSets.main.runtimeClasspath
        mainClass = '/src/tools/G2AsrProbe.java'
        args '/eval-data', '/eval-models', p.property('probeMode'), p.property('packet')
    }
}
''')
    subprocess.run(['scripts/docker-gradle.sh', '--offline', '-I', '/eval-data/probe.gradle',
                    ':eval:probe', '-PprobeMode=' + mode, '-Ppacket=' + ('5120' if mode == 'long' else '800')],
                   cwd=root, check=True, env=dict(os.environ, ASR_EVAL_DATA=str(dest),
                                                  ASR_EVAL_MODELS=str(model.resolve())))


def offline():
    import sherpa_onnx
    model = next(Path('../../models').glob('sherpa-*/encoder.int8.onnx')).parent
    engine = sherpa_onnx.OfflineRecognizer.from_transducer(
        encoder=str(model/'encoder.int8.onnx'), decoder=str(model/'decoder.onnx'),
        joiner=str(model/'joiner.onnx'), tokens=str(model/'tokens.txt'), model_type='nemo_transducer')
    with open('offline.jsonl', 'w') as out:
        for path in recordings() + sorted(Path('../../golos-quick').glob('*.wav')):
            x = pcm(path).astype('float32')
            intervals = [(0, len(x))]
            if path.with_suffix('.app').exists():
                intervals = [tuple(int(v)*16 for v in line.split()[:2]) for line in path.with_suffix('.app').read_text().splitlines()]
            for a, b in intervals:
                start, cpu = time.perf_counter(), time.process_time()
                stream = engine.create_stream()
                stream.accept_waveform(16000, x[a:b])
                engine.decode_stream(stream)
                text = stream.result.text
                print(json.dumps(dict(id=path.name, text=text, wall=time.perf_counter()-start, cpu=time.process_time()-cpu)), file=out, flush=True)


def alignment(ref, hyp):
    # Unit-cost Levenshtein; solve horizontal insertion runs by prefix minima.
    ids = {w: i for i, w in enumerate(set(ref + hyp))}
    target = np.array([ids[w] for w in hyp])
    j = np.arange(len(hyp) + 1, dtype=np.int32)
    d = np.empty((len(ref) + 1, len(j)), dtype=np.int32)
    d[0] = j
    for i, word in enumerate(ref, 1):
        row = d[i-1] + 1
        row[1:] = np.minimum(row[1:], d[i-1, :-1] + (target != ids[word]))
        d[i] = np.minimum.accumulate(row - j) + j
    i, k = len(ref), len(hyp)
    while i or k:
        if i and k and d[i, k] == d[i-1, k-1] + (ref[i-1] != hyp[k-1]):
            i -= 1
            k -= 1
            yield i, k, 'M' if ref[i] == hyp[k] else 'S'
        elif i and d[i, k] == d[i-1, k] + 1:
            i -= 1
            yield i, None, 'D'
        else:
            k -= 1
            yield min(i, len(ref)-1), k, 'I'


def number(word):
    # Only plain cardinal digits. Do not equate different cases or ordinals.
    if not word.isdecimal() or len(word) > 3 or (len(word) > 1 and word.startswith('0')):
        return [word]
    small = 'ноль один два три четыре пять шесть семь восемь девять десять одиннадцать двенадцать тринадцать четырнадцать пятнадцать шестнадцать семнадцать восемнадцать девятнадцать'.split()
    tens = 'x x двадцать тридцать сорок пятьдесят шестьдесят семьдесят восемьдесят девяносто'.split()
    hundreds = 'x сто двести триста четыреста пятьсот шестьсот семьсот восемьсот девятьсот'.split()
    n = int(word)
    if n < 20:
        return [small[n]]
    q, r = divmod(n, 100 if n >= 100 else 10)
    return [(hundreds if n >= 100 else tens)[q]] + (number(str(r)) if r else [])


def report():
    from collections import Counter, defaultdict
    from asr_eval import normalize, edits
    from g2_real_eval import read_chunks

    def wer(a, b):
        return round(100 * sum(op != 'M' for _, _, op in alignment(a, b)) / len(a), 2)

    def expanded(words):
        return [v for w in words for v in number(w)]

    def filtered(words):
        return [w for w in words if w not in {'ну', 'э', 'эм', 'мм', 'м', 'ага', 'угу', 'вот'}]

    ref_file = Path('../../golos-quick/refs.jsonl')
    refs = {r['id']: normalize(r['text']) for r in map(json.loads, ref_file.read_text().splitlines())} if ref_file.exists() else {}
    outputs = {}
    for path in [Path('offline.jsonl'), *sorted(Path('.').glob('stream-*/hyp-*.jsonl'))]:
        if not path.exists():
            continue
        grouped = defaultdict(list)
        for line in path.read_text().splitlines(keepends=True):
            if line.endswith('\n'):
                row = json.loads(line)
                grouped[row['id']].append(row)
        outputs[path.stem] = grouped
        if refs and refs.keys() <= grouped.keys():
            errors = sum(edits(r, normalize(grouped[k][0]['text'])) for k, r in refs.items())
            print(path.stem, 'Golos WER', round(100*errors/sum(map(len, refs.values())), 2))

    for index, wav in enumerate(recordings(), 1):
        print('rec', index)
        rows, overlap = [], []
        for _, chunk in sorted(read_chunks(Path(f'gemini-diar/rec{index}'))):
            rows.extend(chunk)
            # Nominal overlap only. Do not compare Gemini wall times to PCM.
            for row in chunk:
                words = normalize(row['text'])
                for j in range(len(words)):
                    t = row['start'] + (j+.5)*(row['end']-row['start'])/len(words)
                    overlap.append(any(other['speaker'] != row['speaker'] and
                                       other['start'] <= t < other['end'] for other in chunk))
        gem = [w for r in rows for w in normalize(r['text'])]
        owner = [r['speaker'] == 'A' for r in rows for _ in normalize(r['text'])]
        ref = gem
        if index == 1:
            transcript, = Path('kwispr').glob('*/transcript.json')
            utterances = json.loads(transcript.read_text())['utterances']
            ref = [w for r in utterances for w in normalize(r['text'])]
            mapping = sorted((i, j) for i, j, op in alignment(ref, gem) if op == 'M')
            nearest = np.interp(np.arange(len(ref)), *zip(*mapping)).round().astype(int)
            owner = np.array(owner)[nearest]
            overlap = np.array(overlap)[nearest]
            print('reference disagreement', wer(ref, gem))
        hyp, times = [], []
        for line in wav.with_suffix('.app').read_text().splitlines():
            a, b, _, *text = line.split()
            words = normalize(' '.join(text))
            hyp.extend(words)
            times.extend(int(a)+(int(b)-int(a))*(j+.5)/len(words) for j in range(len(words)))
        ops = list(alignment(ref, hyp))
        anchors = sorted((i, times[j]) for i, j, op in ops if op == 'M')
        centers = np.interp(np.arange(len(ref)), *zip(*anchors))
        turns = (centers[1:] + centers[:-1])[np.diff(owner)] / 2
        if index == 1:
            # Which ASR words penalised by the primary reference are supported
            # by the second one? A sensitivity check, not a human correction.
            supported = {j for _, j, op in alignment(gem, hyp) if op == 'M'}
            print('S/I also in alternate', sum(op in ('S', 'I') and j in supported for _, j, op in ops))
        audio = pcm(wav)
        counts = defaultdict(Counter)
        for i, _, op in ops:
            t = int(centers[i]*16)
            x = audio[max(0, t-2400):t+2400]
            db = 10*np.log10(1e-12+np.mean(x*x))
            for group in ('all', 'owner' if owner[i] else 'guest',
                          'quiet' if db < -35 else 'mid' if db < -25 else 'loud',
                          'overlap' if overlap[i] else 'solo',
                          'near turn' if np.any(abs(turns-centers[i]) < 500) else 'away'):
                counts[group][op] += 1
        print('group N S D I WER%')
        for key, c in counts.items():
            n = sum(c.values())-c['I']
            print(key, n, c['S'], c['D'], c['I'], round(100*(n-c['M']+c['I'])/n, 2))
        print('numbers', wer(expanded(ref), expanded(hyp)), 'no fillers', wer(filtered(ref), filtered(hyp)), 'Gemini', wer(gem, hyp))
        for tag, grouped in outputs.items():
            data = grouped[wav.name]
            if not data or (tag == 'offline' and len(data) != len(wav.with_suffix('.app').read_text().splitlines())):
                continue
            words = normalize(' '.join(d['text'] for d in data))
            ms = [d['wall']*1000 for d in data]
            latency = np.percentile(ms, [50, 95]).round(1) if tag == 'offline' else data[0]['packetP95']
            print(tag, len(data), wer(ref, words), 'time s, RTF, latency ms, cpu s',
                  round(sum(ms)/1000, 2), round(sum(ms)*16/len(audio), 4), latency,
                  round(sum(d['cpu'] for d in data), 2))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    for name in ('stream', 'golos'):
        sub = commands.add_parser(name)
        sub.add_argument('mode', choices=['base', 'gain', 'hp', 'agc', 'long'])
        if name == 'stream':
            sub.add_argument('model', type=Path)
    commands.add_parser('offline')
    commands.add_parser('report')
    args = parser.parse_args()
    if Path.cwd().parts[-3:] != ('eval-data', 'g2', 'real'):
        parser.error('Run in eval-data/g2/real/')
    if args.command == 'report':
        report()
    elif args.command == 'offline':
        offline()
    elif args.command == 'stream':
        stream(args.mode, args.model)
    else:
        prepare(args.mode, Path('golos-' + args.mode), golos=True)
