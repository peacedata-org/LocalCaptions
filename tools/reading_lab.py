"""Offline prototype: name a voice only after K matching CAM++ readings. Tuning split only.

embed:  cache sliding-window vectors (one reading per 100 ms) for every tuning session.
edges:  the same, extending names to the nearest pause.
sweep:  compare confirmation rules; labels are 100 ms steps, not app captions, and the clock is
        audio time without computation. This ranks rules; it does not score the targets.
"""
import sys
import wave
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from itertools import product
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
BENCH = ROOT / 'eval-data/speaker/bench'
LAB = ROOT / 'eval-data/lab'
MODELS = ROOT / 'app/src/main/assets/models'
RATE, STEP = 16000, 100
WINDOWS = (1000, 1500, 2000)


def pcm(path):
    with wave.open(str(path)) as w:
        return np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32) / 32768


def embedder():
    import sherpa_onnx
    model = sherpa_onnx.SpeakerEmbeddingExtractor(sherpa_onnx.SpeakerEmbeddingExtractorConfig(
        model=str(MODELS / 'campplus.onnx'), num_threads=1))

    def run(x):
        s = model.create_stream()
        s.accept_waveform(RATE, x)
        s.input_finished()
        v = np.array(model.compute(s), np.float32)
        return v / np.linalg.norm(v)
    return run


def embed(key):
    run, x = embedder(), pcm(BENCH / f'{key}.wav')
    n = len(x) * 1000 // RATE // STEP
    out = {}
    for w in WINDOWS:
        rows = np.zeros((n + 1, 192), np.float32)
        for i in range(w // STEP, n + 1):
            part = x[(i * STEP - w) * 16:i * STEP * 16]
            if np.sqrt(np.mean(part * part)) >= .003:
                rows[i] = run(part)
        out[str(w)] = rows
    np.savez(LAB / f'{key}.npz', **out)
    return key


def enroll():
    run = embedder()
    views = {}
    for f in sorted((BENCH / 'enroll').glob('d_*.wav')):
        views.setdefault(f.name.split('_')[1], []).append(run(pcm(f)))
    return {k: np.stack(v) for k, v in views.items()}


def sessions():
    for row in (BENCH / 'sessions.tsv').read_text().splitlines():
        key, known = row.split('\t')
        if key.startswith('tuning-'):
            turns = [r.split('\t')[:3] for r in (BENCH / f'{key}.tsv').read_text().splitlines()]
            yield key, known.split(','), [(int(a), int(b), s) for a, b, s in turns]


def runs(ids, count, gap):
    """Maximal stretches of one name in which some `count` readings, `gap` steps apart, all agree."""
    i = 0
    while i < len(ids):
        j = i
        while j < len(ids) and ids[j] == ids[i]:
            j += 1
        need = (count - 1) * gap
        if ids[i] >= 0 and j - i > need:
            yield i, j, i + need
        i = j


def pauses(x, floor):
    """Centres (ms) of 40 ms dips below `floor` of the loud level within 1.5 s either side."""
    n = len(x) // 320
    level = np.sqrt((x[:n * 320].reshape(n, 320) ** 2).mean(1))
    pair = np.maximum(level[:-1], level[1:])
    loud = np.array([np.percentile(level[max(0, i - 75):i + 75], 80) for i in range(n - 1)])
    return (np.flatnonzero(pair < floor * loud) + 1) * 20


def measure(data, width, count, gap, cut, margin, trim, reach=0, floor=None):
    """With `reach`, an edge moves out to the first pause within that many ms instead of being trimmed."""
    c = Counter()
    half = width // 2 // STEP
    for known, turns, scores in data:
        quiet = scores['pauses'][floor] if reach else None
        best = scores[width]
        ids = np.where((best[1] >= cut) & (best[2] >= margin), best[0], -1).astype(int)
        shown = []
        for i, j, sure in runs(ids, count, gap):
            # A reading describes the middle of its window. Trim steps next to a change.
            a, b = (i - half + trim) * STEP, (j - half - trim) * STEP
            if reach:
                left, right = (i - half) * STEP, (j - half) * STEP
                k = np.searchsorted(quiet, left, 'right') - 1
                if k >= 0 and left - quiet[k] <= reach:
                    a = int(quiet[k])
                k = np.searchsorted(quiet, right)
                if k < len(quiet) and quiet[k] - right <= reach:
                    b = int(quiet[k])
            if b > a:
                shown.append((a, b, known[ids[i]], sure * STEP))
        for a, b, name, _ in shown:
            by = Counter()
            for x, y, who in turns:
                by[who] += max(0, min(b, y) - max(a, x))
            time = sum(by.values()) or b - a
            good = by[name] and by[name] == max(by.values())
            c['named'] += time
            c['right'] += by[name] if good else 0
            c['runs'] += 1
            c['bad_runs'] += not good
        for x, y, who in turns:
            if who not in known:
                continue
            hits = [(max(a, x), min(b, y), now) for a, b, name, now in shown if name == who and a < y and b > x]
            c['speech'] += y - x
            c['covered'] += sum(b - a for a, b, _ in hits)
            if y - x >= 1500:
                c['turns'] += 1
                c['prompt'] += any(now <= x + 5000 for _, _, now in hits)
    return c


def sweep(edges=False):
    views, data = enroll(), []
    for key, known, turns in sessions():
        cached, scores = np.load(LAB / f'{key}.npz'), {}
        for w in WINDOWS:
            by = np.stack([(cached[str(w)] @ views[k].T).max(1) for k in known])
            top = by.max(0)
            second = np.sort(by, 0)[-2] if len(known) > 1 else np.full(len(top), -1.)
            scores[w] = by.argmax(0), top, top - second
        x = pcm(BENCH / f'{key}.wav')
        scores['pauses'] = {f: pauses(x, f) for f in (.05, .1, .2)}
        data.append((known, turns, scores))
    if edges:
        return sweep_edges(data)
    print('window confirm  added  T1     T2     T3    bad/runs  (cut margin trim)')
    rules = [(1, 1), (3, 1), (5, 1), (3, 5), (5, 5)]
    for goal in (99.9, 99.5):
        print(f'-- most named speech with T1 >= {goal}')
        for w, (count, gap) in product(WINDOWS, rules):
            best = None
            for cut, margin, trim in product(np.arange(.40, .86, .03), (.0, .08, .16), (0, 2, 4, 6)):
                c = measure(data, w, count, gap, cut, margin, trim)
                if c['named'] and 100 * c['right'] >= goal * c['named'] and (not best or c['covered'] > best[0]['covered']):
                    best = c, (round(float(cut), 2), margin, trim)
            if best:
                c, point = best
                print(f"{w:5} {count}x{gap * STEP:<4}ms {(count - 1) * gap * STEP:5} {100 * c['right'] / c['named']:6.2f} "
                      f"{100 * c['covered'] / c['speech']:6.2f} {100 * c['prompt'] / c['turns']:6.2f} "
                      f"{c['bad_runs']:3}/{c['runs']:<5} {point}")
            else:
                print(f'{w:5} {count}x{gap * STEP}ms  never reached')


def sweep_edges(data):
    print('window confirm  T1     T2     T3    bad/runs  (cut margin trim reach floor), best T2 with T1 >= 99.9')
    for w, (count, gap) in product((1000, 1500), ((5, 1), (3, 5), (5, 5))):
        best = None
        for p in product(np.arange(.43, .68, .03), (.0, .08), (2, 4, 6, 8), (300, 600, 900), (.05, .1, .2)):
            c = measure(data, w, count, gap, *p)
            if 1000 * c['right'] >= 999 * c['named'] > 0 and (not best or c['covered'] > best[0]['covered']):
                best = c, (round(float(p[0]), 2), *p[1:])
        if best:
            c, p = best
            print(f"{w:5} {count}x{gap * STEP:<4} {100 * c['right'] / c['named']:6.2f} {100 * c['covered'] / c['speech']:6.2f} "
                  f"{100 * c['prompt'] / c['turns']:6.2f} {c['bad_runs']:3}/{c['runs']:<5} {p}", flush=True)
        else:
            print(w, count, gap, 'never reached', flush=True)


if __name__ == '__main__':
    LAB.mkdir(parents=True, exist_ok=True)
    if sys.argv[1] == 'embed':
        with ProcessPoolExecutor(8) as pool:
            for key in pool.map(embed, [k for k, _, _ in sessions()]):
                print(key, flush=True)
    else:
        sweep(sys.argv[1] == 'edges')
