"""Offline prototype: learn each confirmed voice during the conversation. Causal, one decision per reading.

Public tuning sessions use vectors from reading_lab.py. Private recordings, if present, come from
eval-data/lab/cross.pkl and are reported as aggregates only.
"""
import pickle
import sys
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from itertools import product

import numpy as np
from reading_lab import LAB, enroll, sessions
from track_lab import count, line


def unit(v):
    return v / max(1e-9, np.linalg.norm(v))


def follow(q, views, beta, floor, stay, sure, lag, gap, need, strangers):
    """q: one vector per 500 ms (NaN = silence). Returns the contact index or -1 per reading."""
    k, n = len(views), len(q)
    learned, votes = [np.zeros(q.shape[1]) for _ in views], [0] * k
    others = []  # Session voices that fit no contact: [sum, count].
    A = np.full((k + 1, k + 1), (1 - stay) / k)
    np.fill_diagonal(A, stay)
    f, F, E, name, lean = np.full(k + 1, 1 / (k + 1)), [], [], np.full(n, -1), np.full(n, -2)
    for t in range(n + lag):
        e = np.ones(k + 1)
        if t < n and not np.isnan(q[t, 0]):
            s = np.array([(v @ q[t]).max() for v in views])
            for i in range(k):
                if votes[i] >= need:
                    s[i] = max(s[i], unit(learned[i]) @ q[t] - gap)
            base = floor
            if strangers:
                base = max([floor] + [unit(v) @ q[t] - gap for v, c in others if c >= need])
            e = np.exp(beta * np.append(s - floor, base - floor))
        if t < n:
            f = unit_sum((f @ A) * e)
            F.append(f)
            E.append(e)
        d = t - lag
        if d < 0:
            continue
        b = np.ones(k + 1)
        for u in range(min(t, n - 1), d, -1):
            b = unit_sum(A @ (E[u] * b))
        p = unit_sum(F[d] * b)
        best = int(p.argmax())
        lean[d] = best if p[best] >= sure else -2
        if best < k and p[best] >= sure:
            name[d] = best
        # Learn only from the middle of a settled stretch: its neighbours agree.
        m = d - 1
        if m >= 1 and lean[m] != -2 and lean[m - 1] == lean[m] == lean[d] and not np.isnan(q[m, 0]):
            if lean[m] < k:
                learned[lean[m]] += q[m]
                votes[lean[m]] += 1
            elif strangers:
                near = max(others, key=lambda o: unit(o[0]) @ q[m], default=None)
                if near is not None and unit(near[0]) @ q[m] >= .45:
                    near[0] += q[m]
                    near[1] += 1
                elif len(others) < 8:
                    others.append([q[m].copy(), 1])
    return name


def unit_sum(p):
    return p / p.sum()


def reference(turns, known, n, edge):
    """edge: ignore this many ms inside each hand-marked boundary."""
    who = known + sorted({w for *_, w in turns} - set(known))
    ref = np.zeros((n, len(who)))
    for a, b, w in turns:
        for t in range((a + edge) // 100, min(n, (b - edge) // 100 + 1)):
            ref[t, who.index(w)] += max(0, min(b - edge, t * 100 + 100) - max(a + edge, t * 100))
    return ref


def load():
    data, vox = [], enroll()
    for i, (key, known, turns) in enumerate(sessions()):
        c = np.load(LAB / f'{key}.npz')['1000'][10::5]  # Reading r is centred on 500 ms * (r + 1).
        q = np.where(np.abs(c).sum(1, keepdims=True) > 0, c, np.nan)
        n = (len(q) + 1) * 5
        data.append((f'public{i % 2}', q, [vox[k] for k in known], known, turns, reference(turns, known, n, 200)))
    if (LAB / 'cross.pkl').exists():
        sys.path.insert(0, str(LAB))
        from cross import T
        E, V = pickle.loads((LAB / 'cross.pkl').read_bytes())
        for a, b in (('1', '3'), ('3', '1')):
            everyone = [w for w, v in V[a].items() if len(v) >= 3]
            for known in [everyone] + [[w for w in everyone if w != x] for x in everyone]:
                q = E[b][5::5]
                n = (len(q) + 1) * 5
                turns = [t for t in T[b] if t[1] <= n * 100]
                data.append(('real', q, [V[a][w] for w in known], known, turns, reference(turns, known, n, 300)))
    return data


DATA = None


def evaluate(p):
    global DATA
    DATA = DATA or load()
    out = {}
    for group, q, views, known, turns, ref in DATA:
        r = follow(q, views, *p)
        name = np.full(len(ref), -1)
        for i, x in enumerate(r):
            name[(i + 1) * 5 - 2:(i + 1) * 5 + 3] = x
        # Half-second blocks cannot place an edge: judge only the inside of turns.
        name[ref.sum(1) == 0] = -1
        out[group] = out.get(group, Counter()) + count(dict(known=known, turns=turns, ref=ref), name, 500 + 500 * p[4])
    return p, out


if __name__ == '__main__':
    lag, stay = 2, .975
    grid = [(20, fl, stay, s, lag, g, need, st) for fl, s, (g, need), st in product(
        (.33, .36, .39, .42, .45), (.99, .999), ((9, 10 ** 9), (.0, 6), (.05, 6), (.1, 6), (.15, 6), (.05, 12), (.1, 12)), (False, True))
        if not (need == 10 ** 9 and st)]
    with ProcessPoolExecutor(10) as pool:
        rows = list(pool.map(evaluate, grid, chunksize=2))
    for kind, test in (('fixed', lambda p: p[6] == 10 ** 9), ('learns contacts', lambda p: p[6] < 10 ** 9 and not p[7]),
                       ('learns contacts and strangers', lambda p: p[7])):
        print('==', kind)
        ranked = []
        for p, o in rows:
            c = o['public0'] + o['public1']
            if test(p) and 1000 * c['right'] >= 998 * c['named'] > 0:
                ranked.append((o['real']['covered'] / o['real']['speech'] + c['covered'] / c['speech'], p, c, o['real']))
        for _, p, c, r in sorted(ranked, key=lambda x: -x[0])[:4]:
            print(dict(floor=p[1], sure=p[3], gap=p[5], need=p[6]), '\n  public', line(c), '\n  real  ', line(r))
