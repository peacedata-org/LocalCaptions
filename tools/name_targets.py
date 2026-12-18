"""Score T1-T3 of DIARIZATION_COMMITMENT.md from one session's display history.

turns:  (start, end, speaker) reference speech, ms.
events: (now, caption, start, end, label, manual) whenever a visible caption changes; label is a
        contact, another voice or None. label=None with end=start means the caption disappeared.

Interpretation: a caption "showed a wrong name" if the named contact was not its main speaker
(longest reference overlap). Spill into a neighbour at a correct caption's edge costs only that
time. `strict` instead fails the whole caption for any spill, so both readings are reported.
"""
from collections import Counter, defaultdict
from math import exp


def overlap(a, b, x, y):
    return max(0, min(b, y) - max(a, x))


def union(spans):
    total, last = 0, float('-inf')
    for a, b in sorted(spans):
        total += max(0, b - max(a, last))
        last = max(last, b)
    return total


def score(turns, known, events, limit=5000, shortest=1500):
    known = set(known)
    history = defaultdict(list)
    for now, key, a, b, label, manual in sorted(events, key=lambda e: e[0]):
        history[key].append((now, a, b, label if label in known and not manual else None))
    c = Counter()
    final = []
    for versions in history.values():
        named = [v for v in versions if v[3]]
        if not named:
            continue

        def speech(v):
            by = Counter()
            for x, y, who in turns:
                by[who] += overlap(v[1], v[2], x, y)
            return +by
        bad = [v for v in named if not (s := speech(v)) or s[v[3]] < max(s.values())]
        last = versions[-1]
        if last[3]:
            final.append(last)
        elif not bad:
            continue  # A correct name was withdrawn: lost coverage, not a wrong name.
        shown = last if last[3] else bad[-1]
        by = speech(shown)
        time = sum(by.values()) or shown[2] - shown[1]
        right = 0 if bad else by[shown[3]]
        c['captions'] += 1
        c['wrong_captions'] += bool(bad)
        c['named_ms'] += time
        c['right_ms'] += right
        c['strict_ms'] += right if right == time else 0
    for x, y, who in turns:
        if who not in known:
            continue
        c['contact_ms'] += y - x
        c['covered_ms'] += union([(max(a, x), min(b, y)) for _, a, b, label in final
                                  if label == who and overlap(a, b, x, y)])
        if y - x >= shortest:
            c['turns'] += 1
            c['prompt_turns'] += any(now <= x + limit and label == who and overlap(a, b, x, y)
                                     for versions in history.values() for now, a, b, label in versions)
    return c


def lower_bound(n, wrong, confidence=.95):
    """One-sided Poisson bound on the share of correct decisions, if all were independent."""
    if not n:
        return 0.
    low, high = 0., n + 10.
    for _ in range(100):
        mean = (low + high) / 2
        term = total = exp(-mean)
        for k in range(1, wrong + 1):
            term *= mean / k
            total += term
        low, high = (mean, high) if total > 1 - confidence else (low, mean)
    return max(0., 1 - high / n)


def summary(rows):
    c = sum(rows, Counter())

    def target(hit, total, goal):
        # Integer comparison: rounding can never turn a miss into a pass.
        return dict(value=100 * c[hit] / c[total] if c[total] else None,
                    met=bool(c[total]) and 1000 * c[hit] >= goal * c[total])
    return dict(T1=target('right_ms', 'named_ms', 999), T2=target('covered_ms', 'contact_ms', 850),
                T3=target('prompt_turns', 'turns', 750), T1_strict=target('strict_ms', 'named_ms', 999),
                captions=c['captions'], wrong_captions=c['wrong_captions'],
                bound=100 * lower_bound(c['captions'], c['wrong_captions']))
