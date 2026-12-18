"""Run from repo with restored models and voice_bench jars."""

import argparse
from bisect import bisect_right
from collections import Counter
from g2_metrics import mapping
from difflib import SequenceMatcher
from asr_eval import edits, normalize
from g2_metrics import bridge, dot, prototype, report, role_scores, runs, silver, unit
import json
import os
from pathlib import Path
import shutil
from statistics import median
import subprocess
import tempfile
import wave

ROOT = Path(os.environ.get("G2_ROOT", Path(__file__).resolve().parents[1])).resolve()
DATA = ROOT / "eval-data/g2/real"



def replay(files):
    for wav in files:
        rows = list(map(json.loads, wav.with_suffix(".jsonl").read_text().splitlines()))
        with wave.open(str(wav)) as w:
            if w.getparams()[:4] != (1, 2, 16000, len(rows) * 800) or len(rows) < 30:
                raise ValueError("Expected aligned mono S16LE 16kHz, >=1.5s")
        with wav.with_suffix(".frames").open("w") as f:
            for i, r in enumerate(rows):
                if r["at"] != i * 800 or r["role"] not in ("self", "other"):
                    raise ValueError("Missing or invalid frame")
                print(r["dir"], r["role"].upper(), file=f)
    (DATA / "inputs").write_text("".join(f.stem + "\n" for f in files))
    with tempfile.TemporaryDirectory(dir=DATA) as tmp:
        src = Path(tmp)
        with subprocess.Popen(["git", "archive", "HEAD"], cwd=ROOT, stdout=subprocess.PIPE) as archive:
            subprocess.run(["tar", "xf", "-"], cwd=src, stdin=archive.stdout, check=True)
            if archive.wait():
                raise RuntimeError("Cannot export HEAD")
        pkg = src / "eval/src/speaker/kotlin/org/localcaptions/eval"
        shutil.copy(Path(__file__).with_name("G2Replay.kt"), pkg)

        def patch(path, old, new):
            text = path.read_text()
            if text.count(old) != 1:
                raise ValueError(old)
            path.write_text(text.replace(old, new))

        patch(pkg / "VoiceBench.kt", "private class Replay", "internal class Replay")
        patch(
            pkg / "SpeakerEval.kt",
            'if (dataset in setOf("live",',
            'if (dataset == "bench") return real(File("/eval-data/g2/real"), models, vad, ::fraction, ::embedding)\n        if (dataset in setOf("live",',
        )
        for jar in (ROOT / "eval-data/speaker").glob("sherpa-*.jar"):
            dest = src / "eval-data/speaker" / jar.name
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(jar, dest)
        patch(pkg / "SpeakerEval.kt", 'File("app/src/main/assets/models")', 'File("/eval-models")')
        subprocess.run(
            ["timeout", "1200", "scripts/docker-gradle.sh", "--quiet", ":eval:speakerEval", "-PspeakerArgs=campplus,bench"],
            cwd=src,
            check=True,
            env=dict(
                os.environ,
                ASR_EVAL_DATA=str(DATA.resolve().parents[1]),
                ASR_EVAL_MODELS=str(ROOT / "app/src/main/assets/models"),
            ),
        )


def align(rows, utterances, start, end):
    # Chunk timecodes can overshoot by tens of seconds. Warp by matching words in
    # the independent transcript, interpolated uniformly within each utterance.
    source = []
    boundaries = [0]
    for row in rows:
        source.extend(normalize(row["text"]))
        boundaries.append(len(source))
    target, times = [], []
    for u in utterances:
        words = normalize(u["text"])
        for i, word in enumerate(words):
            t = u["start"] + (u["end"] - u["start"]) * (i + 0.5) / len(words)
            if start <= t < end:
                target.append(word)
                times.append(t)
    anchors = [(0, start)]
    for a, b, n in SequenceMatcher(None, source, target, autojunk=False).get_matching_blocks():
        if n >= 3:
            anchors.extend((a + i + 0.5, times[b + i]) for i in range(n))
    anchors.append((len(source), end))
    if len(anchors) < 3:
        raise ValueError("No matching word anchors")
    print(
        "Gemini end/actual s, matched words %",
        rows[-1]["end"],
        round(end - start, 2),
        round(100 * (len(anchors) - 2) / len(source)),
    )

    def interpolate(i):
        j = min(len(anchors) - 1, bisect_right(anchors, i, key=lambda a: a[0]))
        (a, t), (b, u) = anchors[j - 1 : j + 1]
        return round(20 * (t + (u - t) * (i - a) / (b - a)))

    return list(map(interpolate, boundaries))


def read_chunks(folder):
    for path in sorted(folder.glob("chunk*.json")):
        data = json.loads(path.read_text())
        # Gemini sometimes prefixes its fenced array with a prose explanation.
        raw = data["raw"]
        if "```json" in raw:
            raw = raw.rsplit("```json", 1)[1]
        rows, _ = json.JSONDecoder().raw_decode(raw[raw.index("["):])
        yield data["offset"], rows


def gemini(folder, offline, own, utterances, owner_labels=None):
    """Fix the designated wearer; align the two remaining IDs by voiced overlap per chunk."""
    ref = [None] * len(offline)
    offsets = set()
    for offset, rows in read_chunks(folder):
        if offset in offsets:
            raise ValueError("Duplicate Gemini chunk")
        offsets.add(offset)
        owner = owner_labels[offset // 300] if owner_labels else "A"
        order = owner + "ABC".replace(owner, "")
        local = [None] * len(ref)
        bounds = align(rows, utterances, offset, min(offset + 300, len(ref) / 20))
        for row, a, b in zip(rows, bounds, bounds[1:]):
            if not (0 <= a <= b <= len(ref)) or row["speaker"] not in ("A", "B", "C"):
                raise ValueError("Invalid Gemini interval or speaker")
            local[a:b] = [order.index(row["speaker"])] * (b - a)
        same = sum(x == y for x, y in zip(local, offline) if x in (1, 2))
        swap = sum(x != y for x, y in zip(local, offline) if x in (1, 2) and y in (1, 2))
        for i, k in enumerate(local):
            if k is not None:
                ref[i] = 3 - k if k and swap > same else k
        print(
            "chunk",
            offset,
            "guest support direct/swapped s",
            same / 20,
            swap / 20,
            f"{owner} role=self %",
            round(100 * sum(x and k == 0 for x, k in zip(own, local)) / max(1, local.count(0))),
        )
    if offsets != {i // 20 for i in range(0, len(ref), 6000)}:
        raise ValueError("Expected consecutive 300s Gemini chunks")
    # Remove non-speech after interpolation so silence is not scored as a label.
    return [k if x is not None else None for k, x in zip(ref, offline)]


def turn_score(rows, emitted, n):
    labels = [None] * n
    for a, b, speaker in emitted:
        labels[a:b] = [speaker] * (b - a)
    ref, hyp = [], []
    for r in rows:
        if r['speaker'] == 3:
            continue
        votes = Counter(labels[r['a']:r['b']])
        votes.pop(None, None)
        ref.append(r['speaker'])
        hyp.append(max(votes, key=votes.get, default=None))
    match = mapping(ref, hyp, fixed=True)
    ok = [match.get(h) == k for k, h in zip(ref, hyp)]
    owner = [hit for k, hit in zip(ref, ok) if not k]
    guests = [hit for k, hit in zip(ref, ok) if k]
    ids = {h for k, h in zip(ref, hyp) if k and h not in (0, None, '-')}
    accuracy = f'{sum(ok)/len(ok):.1%}' if ok else 'n/a'
    return (f'{accuracy} ({sum(ok)}/{len(ok)}) owner {sum(owner)}/{len(owner)} '
            f'guests {sum(guests)}/{len(guests)} guest IDs shown/ref {len(ids)}/{len(set(ref) - {0})}')


def guest_boundaries(rows, timed):
    # Compare the same words with and without a hard cut at the speaker change.
    pairs = separate = joined = 0
    for left, right in zip(rows, rows[1:]):
        speakers = {left['speaker'], right['speaker']}
        if left['b'] != right['a'] or len(speakers) != 2 or 3 in speakers:
            continue
        a, b = (normalize(r['text']) for r in (left, right))
        x, y = ([w for t, w in timed if r['a'] <= t < r['b']] for r in (left, right))
        pairs += 1
        separate += edits(a, x) + edits(b, y)
        joined += edits(a + b, x + y)
    return pairs, separate, joined


def reviewed(wav, cards, n_frames, outputs):
    path = DATA / 'review/corrections.json'
    if not path.exists():
        return
    rows = [r for r in json.loads(path.read_text()) if r['wav'] == wav.name and r['checked']]
    if not rows:
        print('No checked turns for', wav.name)
        return
    # App timestamps are per card. Approximate word centers uniformly; combine
    # contiguous checked intervals so small timing errors don't double-count.
    timed = []
    for c in cards:
        tokens = normalize(c['text'])
        for i, word in enumerate(tokens):
            timed.append((20 * (c['start'] + (i + .5) * (c['end'] - c['start']) / len(tokens)), word))
    spans = []
    for r in rows:
        a, b, k = r['a'], r['b'], r['speaker']
        if not (0 <= a < b <= n_frames and k in range(4)) or (spans and spans[-1][1] > a):
            raise ValueError('Invalid review intervals or speaker')
        if not spans or spans[-1][1] != a:
            spans.append([a, b, []])
        spans[-1][1] = b
        spans[-1][2].extend(normalize(r['text']))
    n = sum(len(words) for _, _, words in spans)
    errors = sum(edits(words, [w for t, w in timed if a <= t < b]) for a, b, words in spans)
    print('Human review (targets: attribution >=90% of turns, WER <=15%)')
    for name, emitted in outputs.items():
        print(name, turn_score(rows, emitted, n_frames))
    wer = f'{errors/n:.1%}' if n else 'n/a'
    print(f'Reviewed WER {wer} ({errors}/{n})')
    pairs, separate, joined = guest_boundaries(rows, timed)
    print(f'Speaker changes: {pairs} adjacent pairs, edits separate/joined {separate}/{joined}')


def evaluate(wav, transcript, chunks, owner_labels=None):
    offline, own, prior, direction = silver(wav)
    n = len(own)
    app = [None] * n
    words = []
    cards = []
    for line in wav.with_suffix(".app").read_text().splitlines():
        start, end, speaker, *text = line.split()
        a, b = round(int(start) / 50), round(int(end) / 50)
        if not 0 <= a <= b <= n:
            raise ValueError("Caption outside recording")
        app[a:b] = [speaker] * (b - a)
        words.extend(normalize(" ".join(text)))
        cards.append(dict(start=a / 20, end=b / 20, text=" ".join(text)))
    outputs = {}
    for name, suffix in [('final', '.roles'), ('first-shown', '.first')]:
        emitted = outputs[name] = []
        tokens = []
        for line in wav.with_suffix(suffix).read_text().splitlines():
            start, end, speaker, *text = line.split()
            tokens.extend(normalize(" ".join(text)))
            emitted.append((round(int(start) / 50), round(int(end) / 50), 0 if speaker == 'g2:self' else speaker))
        if tokens != words:
            raise ValueError(f'{name}: role splitting changed caption tokens or order')
    reviewed(wav, cards, n, outputs)
    print('Silver diagnostics:')
    ref = offline
    if transcript:
        utterances = json.loads(transcript.read_text())["utterances"]
        reference = utterances
        print("Kwispr speaker count", len({k for u in utterances for k in u["speakers"]}), "(text only)")
    elif chunks:
        print("No Kwispr: Gemini boundaries anchored to app words, not independent timing")
        utterances = cards
        reference = [u for _, rows in sorted(read_chunks(chunks), key=lambda x: x[0]) for u in rows]
    if transcript or chunks:
        expected = normalize(" ".join(u["text"] for u in reference))
        source = "Kwispr" if transcript else "Gemini"
        wer = 100 * edits(expected, words) / len(expected)
        print(
            f"{source} silver: word accuracy {100 - wer:.1f}% / 85%, WER {wer:.1f}% / 15%, gap {wer - 15:+.1f} pp; N={len(expected)}"
        )
    else:
        print("WER unavailable (target <=15%): supply --transcript")
    if chunks:
        ref = gemini(chunks, offline, own, utterances, owner_labels)
        vectors = [list(map(float, s.split())) for s in wav.with_suffix(".vec").read_text().splitlines()]
        guests = [[v for i, v in enumerate(vectors) if ref[i * 5] == k] for k in (1, 2)]
        if all(guests):
            centers = [unit([sum(col) for col in zip(*group)]) for group in guests]
            print("Gemini CAM++ B/C centroid cosine distance", round(1 - dot(*centers), 4))
        report("Offline vs Gemini", ref, offline, own, True)
        report("LITE vs offline", offline, app, own)
    lengths = [(b - a) / 20 for a, b, _ in runs(ref)]
    print("Reference turns/median s", len(lengths), median(lengths), "app cards", len(cards))
    report("LITE", ref, app, own)
    voiced = [x is not None for x in offline]
    for name, emitted in outputs.items():
        print("G2 app merge500+VAD", name, role_scores(ref, voiced, emitted))
    total, changed, events, stable, *first = map(int, wav.with_suffix(".stats").read_text().split())
    if total and len(first) >= 3:
        print(f"Changes/card mean {events / total:.3f} max {first[1]} changed twice or more {first[2] / total:.2%}")
    print("Changed cards", changed, "/", total, "events", events, "first stable guest ms", stable,
          "first guest ms", first[0] if first else "unavailable")
    print(
        "Reference speech share %, owner then other IDs:",
        [round(100 * ref.count(k) / sum(voiced), 1) for k in range(3)],
    )

    def merged_speech(labels):
        return [k if v else None for k, v in zip(bridge(labels, 10), voiced)]

    report("LITE merge500+VAD", ref, merged_speech(app), own)
    # Host ablations. Never route these hints to contacts.
    role = [None if h is None else 0 if p else h for h, p in zip(app, prior)]
    side = [None if h is None else 0 if p else d for h, p, d in zip(app, prior, direction)]
    report("Role", ref, role, own, True)
    report("Role+side", ref, side, own, True)
    for acoustic in (False, True):
        for hold in (1, 2, 3, 4):
            hyp = prototype(wav, app, own, direction, voiced, hold, acoustic)
            tag = f"CAM={acoustic} hold={hold * 250}ms"
            report(tag, ref, hyp, own, True)
            merged = merged_speech(hyp)
            report(tag + " merge500+VAD", ref, merged, own, True)
            if acoustic and hold == 2:
                if chunks:
                    report("Frozen vs offline", offline, merged, own, True)
                with wav.with_suffix(".prototype.rttm").open("w") as f:
                    for a, b, k in runs(merged):
                        print(
                            f"SPEAKER audio 1 {a / 20:.2f} {(b - a) / 20:.2f} <NA> <NA> spk{k} <NA> <NA>",
                            file=f,
                        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(
        description="Silver targets: speaker attribution >=90%, word accuracy >=85% (WER <=15%)"
    )
    parser.add_argument("wav", help="WAV basename inside eval-data/g2/real")
    parser.add_argument("--transcript", type=Path, help="Kwispr transcript.json")
    parser.add_argument("--gemini", type=Path, help="Directory with 300 s chunk*.json files")
    parser.add_argument("--score-only", action="store_true", help="Reuse local outputs for unchanged input")
    parser.add_argument("--owner-labels", help="Reference wearer per 300 s Gemini chunk; default all A")
    args = parser.parse_args()
    wav = DATA / args.wav
    if wav.name != args.wav or wav.suffix != ".wav" or wav.is_symlink():
        parser.error("Expected a local WAV basename")
    if args.owner_labels is not None and (not args.gemini or set(args.owner_labels) - set("ABC") or
            len(args.owner_labels) != len(list(args.gemini.glob("chunk*.json")))):
        parser.error("Expected one A/B/C reference wearer per Gemini chunk")
    if not args.score_only:
        replay([wav])
    evaluate(wav, args.transcript, args.gemini, args.owner_labels)
