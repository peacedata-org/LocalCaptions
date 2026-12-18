"""50 ms, one active speaker, no collar. No text or source IDs on stdout."""

from collections import Counter
from itertools import groupby, permutations
from math import sqrt
from statistics import median


def runs(labels):
    start = 0
    for label, group in groupby(labels):
        end = start + sum(1 for _ in group)
        if label is not None:
            yield start, end, label
        start = end


def smooth(labels, radius):
    return [
        Counter(labels[max(i - radius, 0) : i + radius + 1]).most_common(1)[0][0] for i in range(len(labels))
    ]


def unit(v):
    scale = sqrt(sum(x * x for x in v)) or 1
    return [x / scale for x in v]


def dot(x, y):
    return sum(a * b for a, b in zip(x, y))


def silver(wav):
    hints = [x.split() for x in wav.with_suffix(".frames").read_text().splitlines()]
    own = [role == "SELF" for _, role in hints]
    angles = [int(a) if a != "None" else 0 for a, _ in hints]
    vad = list(map(float, wav.with_suffix(".vad").read_text().splitlines()))
    speech = smooth([vad[min(len(vad) - 1, (i * 50 + 25) // 32)] >= 0.5 for i in range(len(own))], 2)
    for a, b, value in runs(speech):
        if not value and a and b < len(own) and b - a <= 6:
            speech[a:b] = [True] * (b - a)
    vectors = [list(map(float, x.split())) for x in wav.with_suffix(".vec").read_text().splitlines()]
    # Constrained spherical k-means: seed owner and both sides, then update on voiced windows.
    indices = [j for j in range(len(vectors)) if speech[j * 5]]

    def mean(js):
        return unit([sum(col) for col in zip(*(vectors[j] for j in js))])

    prior = smooth(own, 4)
    direction = smooth([int(a > 0) + 1 for a in angles], 4)
    ids = {j: 0 if prior[j * 5] else direction[j * 5] for j in indices}
    for _ in range(20):
        centers = [mean([j for j in ids if ids[j] == k]) for k in range(3)]
        if not all(centers):
            raise ValueError("Insufficient voiced examples for three clusters")
        new = {}
        for j in ids:
            i = j * 5
            window = own[max(i - 12, 0) : i + 13]
            bias = 0.35 * (2 * sum(window) / len(window) - 1)
            side = max(-1, min(1, angles[i] / 35)) * 0.04
            scores = [dot(vectors[j], c) + p for c, p in zip(centers, [bias, -side, side])]
            new[j] = max(range(3), key=scores.__getitem__)
        if new == ids:
            break
        ids = new
    guests = [mean([j for j in ids if ids[j] == k]) for k in (1, 2)]
    print("Offline CAM++ B/C centroid cosine distance", round(1 - dot(*guests), 4))
    labels = smooth([ids.get(i // 5, 0 if prior[i] else direction[i]) for i in range(len(own))], 6)
    ref = [k if s else None for s, k in zip(speech, labels)]
    for k in range(3):
        ix = [i for i, x in enumerate(ref) if x == k]
        if ix:
            print(
                "cluster",
                k,
                "seconds/self%/left%/median°",
                len(ix) / 20,
                round(100 * sum(own[i] for i in ix) / len(ix)),
                round(100 * sum(angles[i] > 0 for i in ix) / len(ix)),
                median(angles[i] for i in ix),
            )
    with wav.with_suffix(".rttm").open("w") as f:
        for a, b, k in runs(ref):
            print(f"SPEAKER audio 1 {a / 20:.2f} {(b - a) / 20:.2f} <NA> <NA> spk{k} <NA> <NA>", file=f)
    return ref, own, prior, direction


def prototype(wav, app, own, direction, voiced, hold, acoustic):
    """Fixed-lag relabelling only. No silver identities or future centroids."""
    vectors = [list(map(float, s.split())) for s in wav.with_suffix(".vec").read_text().splitlines()]
    anchors = [None] * 3
    state = last = None
    pending = 0
    labels = []
    for i, vector in enumerate(vectors):
        center = 5 * i
        window = [j for j in range(max(0, center - 10), min(len(app), center + 11)) if voiced[j]]
        if window:
            role = sum(own[j] for j in window) / len(window)
            side = sum(direction[j] == 2 for j in window) / len(window)
            scores = [0.4 * (2 * role - 1), 0.06 * (1 - 2 * side), 0.06 * (2 * side - 1)]
            if acoustic and all(anchors):
                scores = [p + dot(vector, a) for p, a in zip(scores, anchors)]
            candidate = max(range(3), key=scores.__getitem__)
            if role > 0.85 or (role < 0.15 and abs(side - 0.5) > 0.25):
                k = 0 if role > 0.85 else 1 + (side > 0.5)
                old = anchors[k]
                anchors[k] = unit([a * 0.95 + b * 0.05 for a, b in zip(old, vector)]) if old else vector
            if candidate != state:
                pending = pending + 1 if pending and last == candidate else 1
                if state is None or pending >= hold:
                    back = min(len(labels), 5 * (pending - 1) + 2)
                    if back:
                        labels[-back:] = [candidate] * back
                    state = candidate
                    pending = 0
            else:
                pending = 0
            last = candidate
        labels.extend([state] * 5)
    return [s if h is not None else None for s, h in zip(labels, app)]


def bridge(labels, limit):
    """Merge two same-ID cards over a short hole; never infer a word in the gap."""
    out = labels.copy()
    end = 0
    for a, b, k in runs(labels):
        if end and a - end <= limit and labels[end - 1] == k:
            out[end:a] = [k] * (a - end)
        end = b
    return out


def mapping(ref, hyp, fixed=False):
    # At most the top three candidates per reference speaker can win a 1:1 assignment.
    pairs = Counter((r, h) for r, h in zip(ref, hyp) if r is not None and h not in (None, "-"))
    keys = set()
    for k in range(3):
        keys.update(h for h, _ in Counter({h: n for (r, h), n in pairs.items() if r == k}).most_common(3))
    if fixed:
        keys.discard(0)
    choices = permutations(sorted(keys, key=str) + [None] * 3, 2 if fixed else 3)
    best = max(choices, key=lambda p: sum(pairs[k, h] for k, h in enumerate(p, int(fixed))))
    return {h: k for k, h in enumerate((0,) + best if fixed else best) if h is not None}


def role_scores(ref, voiced, cards):
    """Score emitted cards, not role hints. Keep anonymous tracks one-to-one."""
    labels = [None] * len(ref)
    mixed = 0
    for a, b, speaker in cards:
        labels[a:b] = [speaker] * (b - a)
        counts = Counter(ref[a:b])
        mixed += counts[0] >= 5 and counts[1] + counts[2] >= 5
    hyp = [h if v else None for h, v in zip(bridge(labels, 10), voiced)]
    match = mapping(ref, hyp, True)
    speech = sum(r is not None for r in ref)
    strict = sum(r is not None and match.get(h) == r for r, h in zip(ref, hyp))
    generic = sum(r in (1, 2) and h == "-" for r, h in zip(ref, hyp))
    tp = sum(r == h == 0 for r, h in zip(ref, hyp))
    return dict(recall=100 * tp / max(1, ref.count(0)), precision=100 * tp / max(1, hyp.count(0)),
                mixed=mixed, cards=len(cards), strict=100 * strict / speech, overall=100 * (strict + generic) / speech)


def report(name, ref, hyp, own, fixed=False):
    match = mapping(ref, hyp, fixed)
    n = sum(x is not None for x in ref)
    correct = sum(r is not None and match.get(h) == r for r, h in zip(ref, hyp))
    miss = sum(r is not None and h in (None, "-") for r, h in zip(ref, hyp))
    fa = sum(r is None and h not in (None, "-") for r, h in zip(ref, hyp))
    turns = list(runs(hyp))
    merged = sum(sum(c >= 5 for k, c in Counter(ref[a:b]).items() if k is not None) > 1 for a, b, _ in turns)
    split = [
        sum(v >= 5 for h, v in Counter(h for r, h in zip(ref, hyp) if r == k).items() if h not in (None, "-"))
        for k in range(3)
    ]

    def changes(seq):
        ts = list(runs(seq))
        return [a for (_, _, k), (a, _, j) in zip(ts, ts[1:]) if k != j and "-" not in (k, j)]

    predicted = set(changes(hyp))
    delta = []
    for t in changes(ref):
        p = min(predicted, key=lambda x: abs(x - t), default=-100)
        if abs(p - t) <= 40:
            predicted.remove(p)
            delta.append((p - t) * 50)

    def owner(truth):
        tp = sum(y and h == 0 for y, h in zip(truth, hyp))
        return (
            round(100 * tp / max(1, sum(truth)), 1),
            round(100 * tp / hyp.count(0), 1) if hyp.count(0) else None,
        )

    print(
        f"{name}: attribution {100 * correct / n:.2f}% / 90%, gap {90 - 100 * correct / n:+.2f} pp;",
        "speech/miss/conf/FA s",
        n / 20,
        miss / 20,
        (n - correct - miss) / 20,
        fa / 20,
        "turns/median s",
        len(turns),
        median([(b - a) / 20 for a, b, _ in turns] or [0]),
        "guest swaps s",
        sum(r in (1, 2) and match.get(h) in (1, 2) and match[h] != r for r, h in zip(ref, hyp)) / 20,
        "merged/IDs",
        merged,
        split,
        "recall %",
        [
            round(100 * sum(r == k and match.get(h) == k for r, h in zip(ref, hyp)) / ref.count(k), 1)
            if k in ref
            else None
            for k in range(3)
        ],
        "owner R/P ref,role",
        owner([x == 0 for x in ref]),
        owner(own),
        "changes matched/ref, median ms",
        len(delta),
        len(changes(ref)),
        median(delta) if delta else None,
    )
