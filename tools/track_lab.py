"""Offline prototype: smooth cached CAM++ readings with a small HMM (contacts + stranger).

Settings are picked on even tuning sessions and scored on odd ones, then the reverse.
Uses vectors cached by reading_lab.py; no held-out data.
"""
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from itertools import product

import numpy as np
from reading_lab import BENCH, LAB, STEP, enroll, pcm, sessions


def load(windows=(1000, 1500)):
    views, data = enroll(), []
    for key, known, turns in sessions():
        cached = np.load(LAB / f'{key}.npz')
        n = len(cached['1000'])
        score = {}
        for w in windows:
            # Shift each reading to the middle of its window.
            s = np.stack([(cached[str(w)] @ views[k].T).max(1) for k in known], 1)
            valid = np.abs(cached[str(w)]).sum(1) > 0
            half = w // 2 // STEP
            out = np.full((n, len(known)), np.nan)
            out[:n - half] = np.where(valid[half:, None], s[half:], np.nan)
            score[w] = out
        who = known + sorted({s for *_, s in turns} - set(known))
        ref = np.zeros((n, len(who)))
        for a, b, s in turns:
            for t in range(a // STEP, min(n, b // STEP + 1)):
                ref[t, who.index(s)] += max(0, min(b, (t + 1) * STEP) - max(a, t * STEP))
        x = pcm(BENCH / f'{key}.wav')
        rms = np.array([np.sqrt(np.mean(x[t * 1600:(t + 1) * 1600] ** 2)) if t * 1600 < len(x) else 0 for t in range(n)])
        data.append(dict(key=key, known=known, turns=turns, score=score, ref=ref, rms=rms))
    return data


def decode(s, hop, beta, floor, stay, lag):
    """Posterior of each contact per step, using at most `lag` later readings."""
    n, k = s.shape
    e = np.full((n, k + 1), 0.)
    seen = ~np.isnan(s[:, 0])
    use = seen & (np.arange(n) % hop == 0)
    e[use, :k] = beta * (s[use] - floor)
    e = np.exp(np.clip(e, -50, 50))
    move = (1 - stay) / k
    A = np.full((k + 1, k + 1), move)
    np.fill_diagonal(A, stay)
    f = np.full(k + 1, 1 / (k + 1))
    F = np.empty((n, k + 1))
    for t in range(n):
        f = (f @ A) * e[t]
        f /= f.sum()
        F[t] = f
    B = np.ones((n, k + 1))
    for d in range(lag, 0, -1):
        # B holds the backward message of t+d; fold in that reading for every t at once.
        ahead = np.ones((n, k + 1))
        ahead[:n - d] = e[d:] * B[:n - d]
        B = ahead @ A.T
        B /= B.sum(1, keepdims=True)
    P = F * B
    return (P / P.sum(1, keepdims=True))[:, :k]


def count(d, name, delay):
    c, ref, n = Counter(), d['ref'], len(name)
    i = 0
    while i < n:
        j = i
        while j < n and name[j] == name[i]:
            j += 1
        if name[i] >= 0:
            by = ref[i:j].sum(0)
            time = by.sum() or (j - i) * STEP
            good = by[name[i]] and by[name[i]] == by.max()
            c['named'] += time
            c['right'] += by[name[i]] if good else 0
            c['runs'] += 1
            c['bad'] += not good
        i = j
    for k in range(len(d['known'])):
        c['speech'] += ref[:, k].sum()
        c['covered'] += ref[name == k, k].sum()
    for a, b, who in d['turns']:
        if who in d['known'] and b - a >= 1500:
            t = np.flatnonzero(name[a // STEP:b // STEP + 1] == d['known'].index(who))
            c['turns'] += 1
            if len(t):
                wait = t[0] * STEP + delay
                c['prompt'] += wait <= 5000
                c['fast'] += wait <= 2000
                c['wait'] += wait
                c['hit'] += 1
    return c


def grid():
    for hop, lag, width in product((1, 5), (5, 10, 20), (1000, 1500)):
        for beta, floor, stay, sure in product((10, 20, 40), (.36, .42, .48, .54), (.98, .995), (.9, .99, .999, .9999)):
            yield hop, lag, width, beta, floor, stay, sure


DATA = None


def evaluate(p):
    global DATA
    DATA = DATA or load()
    hop, lag, width, beta, floor, stay, sure = p
    halves = [Counter(), Counter()]
    for i, d in enumerate(DATA):
        P = decode(d['score'][width], hop, beta, floor, stay, lag)
        name = np.where(P.max(1) >= sure, P.argmax(1), -1)
        name[d['rms'] < .003] = -1
        halves[i % 2] += count(d, name, lag * STEP + width // 2)
    return p, halves


def line(c):
    return (f"T1 {100 * c['right'] / max(1, c['named']):6.2f}  T2 {100 * c['covered'] / c['speech']:5.1f}  T3 {100 * c['prompt'] / c['turns']:5.1f}  "
            f"<=2s {100 * c['fast'] / c['turns']:5.1f}  mean {c['wait'] / max(1, c['hit']) / 1000:4.1f}s  bad {c['bad']}/{c['runs']}")


if __name__ == '__main__':
    with ProcessPoolExecutor(12) as pool:
        rows = list(pool.map(evaluate, grid(), chunksize=12))
    for hop, lag, width in product((1, 5), (5, 10, 20), (1000, 1500)):
        total, picks = Counter(), []
        for half in (0, 1):
            ok = [(h[half]['covered'], p, h) for p, h in rows if p[:3] == (hop, lag, width)
                  and 1000 * h[half]['right'] >= 999 * h[half]['named'] > 0]
            if ok:
                _, p, h = max(ok, key=lambda r: r[0])
                total += h[1 - half]
                picks.append(p[3:])
        if len(picks) == 2:
            print(f'hop {hop * STEP} lag {lag * STEP} win {width}: {line(total)}  {picks}')
        else:
            print(f'hop {hop * STEP} lag {lag * STEP} win {width}: 99.9 not reached on a half')
