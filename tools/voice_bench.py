#!/usr/bin/env python3
"""Score live speaker identities on public Russian conversations and append one aggregate run."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime, timezone
import fcntl
import itertools
import json
from statistics import median
import subprocess
import time

from asr_eval import edits, normalize
from provision_models import ASSETS, valid
from speaker_eval import ROOT
from voice_corpus import BENCH, prepare

ERRORS = ('C>C', 'S>C', 'C>S', 'S>S')  # C: enrolled contact; S: stranger/pseudonym


def union_ms(intervals):
    total = end = 0
    for a, b in sorted(intervals):
        total += max(0, b - max(end, a)); end = max(end, b)
    return total


def score(session, turns, captions, first, activities):
    known = session['known']
    spans = [(i, s, label, min(b, end) - max(a, start), start, end, tinted) for i, (a, b, s) in enumerate(turns)
             for start, end, label, tinted, _ in captions if min(b, end) > max(a, start)]
    strangers = sorted({s for _, _, s in turns} - set(known))
    weights = {s: Counter() for s in strangers}
    for _, s, label, ms, _, _, _ in spans:
        if s in weights and label != '-' and label not in known:
            weights[s][label] += ms
    # At most two strangers. Max-weight injective match; never permute a real contact's identity.
    candidates = itertools.product(*[[None, *sorted(weights[s])] for s in strangers])
    best = max((ids for ids in candidates if len(set(i for i in ids if i)) == sum(map(bool, ids))),
               key=lambda ids: sum(weights[s][i] for s, i in zip(strangers, ids)))
    expected = dict(zip(strangers, best)) | {s: s for s in known}
    counts = Counter(turns=len(turns), strangers=len(strangers), ids=sum(map(len, weights.values())),
                     reference_ms=sum(b-a for a,b,_ in turns), segments=len(captions),
                     identified_segments=sum(label != '-' for _,_,label,_,_ in captions),
                     tinted_segments=sum(tinted for _,_,_,tinted,_ in captions),
                     covered_ms=sum(union_ms((max(a,x),min(b,y)) for x,y,*_ in captions if a<y and b>x)
                                    for a,b,_ in turns))
    for _, s, label, ms, start, end, tinted in spans:
        if tinted:
            counts['background'] += ms
        bucket = ('unassigned' if label == '-' else 'correct' if label == expected[s] else
                  ('C' if s in known else 'S') + '>' + ('C' if label in known else 'S'))
        counts[bucket] += ms; counts['caption_ms'] += ms
        if bucket == 'C>S':
            mixed = len({who for a, b, who in turns if a < end and b > start}) > 1
            length = next((f'<{n}' for n in (1500, 2500, 5000) if end-start < n), '5000+')
            for group in ('all', session['condition'], length, 'owner' if s == known[0] else 'other'):
                counts[f"pseudo:{group}:{'mixed' if mixed else 'single'}"] += ms
        if bucket == 'S>S':
            # Split: an extra anonymous ID. Collision: the other stranger won this ID.
            counts['collision_ms' if label in best else 'fragment_ms'] += ms
        if bucket == 'unassigned':
            hits = [(max(a,start), min(b,end), track) for a,b,track in activities if a < end and b > start]
            tracks = {track for _,_,track in hits}
            covered = union_ms((a,b) for a,b,_ in hits)
            reason = ('no_evidence' if not tracks else 'competing' if len(tracks) > 1 else
                      'single_below_half' if covered * 2 < end-start else
                      'single_partial' if covered < end-start else 'single_full')
            counts[reason] += ms
        if s == known[0]:
            counts['owner_ms'] += ms
            if bucket == 'correct':
                counts['owner_hit'] += ms
    latency = [first[i, expected[s]] for i, (_, _, s) in enumerate(turns) if (i, expected[s]) in first]
    if session['reference'] is not None:
        ref = normalize(session['reference'])
        counts['words'] = len(ref)
        counts['edits'] = edits(ref, normalize(' '.join(text for _, _, _, _, text in captions)))
    return dict(counts=counts, latency=latency, **{k: session[k] for k in ('key', 'condition', 'split')})


def read_result(s, suffix="", directory=None):
    directory = directory or BENCH
    turns, captions, first, activities, funnel = [], [], {}, [], {}
    slots, corrections = defaultdict(Counter), []
    for line in (directory / (s['key']+'.tsv')).read_text().splitlines():
        a, b, speaker, _ = line.split('\t'); turns.append((int(a), int(b), speaker))
    for line in (directory / (s['key']+suffix+'.out')).read_text().splitlines():
        fields = line.split('\t')
        if fields[0] == 'funnel':
            funnel[fields[1]] = int(fields[2]); continue
        kind, a, b, c, *text = fields
        if kind == 'slot':
            for x, y, speaker in turns:
                ms = min(y, int(b)) - max(x, int(a))
                if ms > 0:
                    slots[c][speaker] += ms
        elif kind == 'correction':
            if any(x < int(b) and y > int(a) and speaker != c for x, y, speaker in turns):
                corrections.append(tuple(map(int, text)))
        elif kind == 'first':
            first[int(a), b] = int(c)
        elif kind == 'activity':
            activities.append((int(a), int(b), c))
        else:
            assert kind == 'caption'; captions.append((int(a), int(b), c, int(text[0]), ' '.join(text[1:])))
    result = score(s, turns, captions, first, activities)
    counts = result['counts']
    for weights in slots.values():
        counts['slot_ms'] += sum(weights.values())
        counts['pure_ms'] += max(weights.values())
    counts['corrected_ms'] = union_ms(sorted(corrections))
    return dict(result, funnel=funnel)


def summarize(rows):
    c = sum((r['counts'] for r in rows), Counter())
    lat = [ms for r in rows for ms in r['latency']]
    def ratio(a, b, factor=100):
        return round(factor*c[a]/c[b], 2) if c[b] else None
    return {**{k: ratio(k, 'caption_ms') for k in ('correct', *ERRORS, 'unassigned', 'background')},
            'purity': ratio('pure_ms', 'slot_ms'), 'tempSec': c['corrected_ms']/1000,
            'owner': ratio('owner_hit', 'owner_ms'), 'IDs/S': ratio('ids', 'strangers', 1),
            'p50s': round(median(lat)/1000, 2) if lat else None, 'hit%': round(100*len(lat)/c['turns'], 2),
            'WER': ratio('edits', 'words'), 'coverage': ratio('covered_ms', 'reference_ms'),
            # Both false-name rates must be <= 0.10% before display rounding.
            'nameGate': ('pass' if 1000 * max(c['S>C'], c['C>C']) <= c['caption_ms'] else 'fail')
                        if c['caption_ms'] else None}


def report(sessions, label, mode, sha, start):
    rows = [read_result(s) for s in sessions]
    stats = {k: summarize(v) for k,v in grouped(rows).items()}
    now = datetime.now(timezone.utc); elapsed = round(time.monotonic()-start, 1)
    raw = BENCH / (now.strftime('%Y%m%dT%H%M%S%fZ') + '.json')
    raw.write_text(json.dumps(dict(sha=sha, label=label, mode=mode, seconds=elapsed, sessions=rows, summary=stats)))
    print(f"{'set/condition':20}" + ''.join(f'{k:>10}' for k in stats['all']))
    for k, values in stats.items():
        print(f'{k:20}' + ''.join(f'{v if v is not None else "—":>10}' for v in values.values()))
    def pair(k):
        return ' / '.join(str(stats[s][k]) if s in stats and stats[s][k] is not None else '—' for s in ('tuning', 'held-out'))
    label = ' '.join(label.split()).replace('|', '&#124;')
    wrong = ' / '.join(f'{sum(stats[s][k] or 0 for k in ERRORS):.2f}' if s in stats else '—' for s in ('tuning', 'held-out'))
    with (ROOT / 'docs/bench-progress.md').open('a') as log:
        log.write(f"| {now.date()} | `{sha}` | {mode} | {label} | {pair('correct')} | {wrong} | "
                  f"{pair('unassigned')} | {pair('background')} | {pair('owner')} | {pair('WER')} | {elapsed} |\n")
    print(f'{elapsed}s; raw: {raw.relative_to(ROOT)}; appended docs/bench-progress.md')


def grouped(rows):
    groups = defaultdict(list)
    for r in rows:
        for k in (r['split'], r['split']+'/'+r['condition'], 'all/'+r['condition'], 'all'):
            groups[k].append(r)
    return dict(sorted(groups.items()))


def revision():
    sha = subprocess.check_output(['git', 'rev-parse', '--short', 'HEAD'], cwd=ROOT, text=True).strip()
    dirty = subprocess.check_output(['git', 'status', '--porcelain', '--', '.', ':(exclude)docs/bench-progress.md'], cwd=ROOT)
    return sha + ('-dirty' if dirty else '')


def provisional(sessions, cutoff):
    proposed = revoked = wrong = 0
    gains = []
    for session in sessions:
        key = session['key']
        def records(suffix):
            return [line.split('\t') for line in (BENCH / (key + suffix)).read_text().splitlines()]
        turns = [(int(a), int(b), who) for a, b, who, _ in records('.tsv')]
        final = records('-2.out')
        cards = [(int(r[1]), int(r[2]), r[3]) for r in final if r[0] == 'caption']
        first = {(int(r[1]), r[2]): int(r[3]) for r in final if r[0] == 'first'}
        for start, end, name, score, now in records('.early'):
            if float(score) < cutoff:
                continue
            a, b = int(start), int(end)
            proposed += b-a
            revoked += b-a-sum(max(0, min(b,y)-max(a,x)) for x,y,c in cards if c == name)
            for i, (x, y, who) in enumerate(turns):
                ms = min(b,y)-max(a,x)
                if ms > 0 and who != name:
                    wrong += ms
                elif ms > 0 and (i,name) in first:
                    gains.append(max(0, first[i,name]+x-int(now)))
    print('cutoff, proposed/revoked/wrong ms, median gain ms:', cutoff, proposed, revoked, wrong,
          median(gains) if gains else None)


def embedding_grid(sessions, model):
    print('cut edge correct owner S>C C>C gate')
    for cut in range(36, 85, 4):
        for gap in (8, 12, 16):
            rows = [read_result(dict(s, reference=None), f'-{model}-{cut}-{cut-gap}') for s in sessions]
            c = sum((r['counts'] for r in rows), Counter())
            stats = summarize(rows)
            print(cut, cut-gap, stats['correct'], stats['owner'],
                  *(round(100*c[k]/c['caption_ms'], 4) for k in ('S>C', 'C>C')), stats['nameGate'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--label', required=True); parser.add_argument('--quick', action='store_true')
    parser.add_argument('--split', choices=('tuning', 'held-out'), help='replay just one partition')
    parser.add_argument('--sweep', action='store_true', help='tuning only: cosine, AS-norm and S-norm grid')
    parser.add_argument('--continuity', action='store_true', help='tuning only: switch penalties and provisional names')
    parser.add_argument('--embedding', help='tuning grid: campplus or basename of ONNX in eval-data/models')
    args = parser.parse_args()
    if args.embedding is not None:
        if args.quick or args.continuity or args.sweep or args.split == 'held-out':
            parser.error('embedding grid requires full tuning')
        if args.embedding != 'campplus' and (not args.embedding.endswith('.onnx') or
                any(c in args.embedding for c in '/,\\')):
            parser.error('expected an ONNX basename')
        args.split = 'tuning'
    if args.continuity and (args.quick or args.split == 'held-out' or args.sweep):
        parser.error('continuity requires full tuning')
    if args.sweep and (args.quick or args.split == 'held-out'):
        parser.error('sweep requires full tuning')
    BENCH.mkdir(parents=True, exist_ok=True)
    with (BENCH / '.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        start = time.monotonic(); sha = revision()
        for model in json.loads((ASSETS / 'catalog.json').read_text())['models']:
            if model['id'] in ('campplus', 'silero', 'gigaam-v4'):
                for a in model['artifacts']:
                    if not valid(ASSETS / a['path'], a):
                        raise SystemExit(f"Missing/corrupt {a['path']}; restore the pinned assets (docs/models.md)")
        directory = BENCH.with_name('sweep') if args.sweep else BENCH
        selected = 'tuning' if args.sweep or args.continuity else args.split
        sessions = prepare(args.quick, selected, directory, args.sweep)
        marker = directory / 'switch-costs'
        try:
            if args.continuity:
                marker.touch()
            params = f'{args.embedding},bench,grid' if args.embedding else f'campplus,{directory.name}'
            subprocess.run(['scripts/docker-gradle.sh', '--quiet', ':eval:speakerEval',
                            f'-PspeakerArgs={params}', '--max-workers=2'], cwd=ROOT, check=True)
        finally:
            if args.continuity:
                marker.unlink(missing_ok=True)
        if args.embedding:
            embedding_grid(sessions, args.embedding)
            return
        if args.continuity:
            for cost in (2, 4, 6):
                print(cost, summarize([read_result(s, f'-{cost}') for s in sessions]))
            for cutoff in (.72, .80, .85, .90):
                provisional(sessions, cutoff)
            return
        if args.sweep:
            print('top-cutoff-penalty correct owner S>C C>C nameGate')
            for option in (directory / 'grid.txt').read_text().splitlines():
                stats = summarize([read_result(dict(s, reference=None), '-' + option, directory) for s in sessions])
                print(option, *(stats[k] for k in ('correct', 'owner', 'S>C', 'C>C', 'nameGate')))
            return
        report(sessions, args.label, 'v2-quick' if args.quick else 'v2-full', sha, start)


if __name__ == '__main__':
    main()
