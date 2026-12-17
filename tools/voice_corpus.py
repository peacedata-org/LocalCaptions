"""Deterministic RuLS replay fixtures (all generated files stay under eval-data)."""
import array
import csv
import hashlib
import io
import json
import random
import sys
import tarfile
import wave
from pathlib import Path

from speaker_eval import DATA, RELEASE, SOURCES, download

BENCH = DATA / 'bench'
CONDITIONS = ('clean', 'far', 'noise', 'overlap', 'owner-near')
SEED = 23841


def prepare(quick, selected=None):
    assert sys.byteorder == 'little', 'PCM16 fixtures require little-endian host'
    enroll = BENCH / 'enroll'
    enroll.mkdir(parents=True, exist_ok=True)
    for suffix, jar in [('jvm', 'jvm'), ('native-lib-linux-x64', 'native')]:
        download(RELEASE + f'sherpa-onnx-{suffix}-2.0.3.jar', f'sherpa-{jar}.jar')
    clips, groups = {}, {}
    with tarfile.open(download(SOURCES, 'sources.tar.gz')) as tar:
        refs = {r['file_name']: r['text'] for r in csv.DictReader(io.TextIOWrapper(
            tar.extractfile('test_single_sources/metadata.csv'), encoding='utf8'))}
        for member in tar:
            name = Path(member.name).name
            if not (name.startswith('d_') and name.endswith('.wav')):
                continue
            data = tar.extractfile(member).read()
            with wave.open(io.BytesIO(data)) as w:
                assert w.getparams()[:3] == (1, 2, 16000)
                pcm = array.array('h', w.readframes(w.getnframes()))
            clips[name] = (pcm, data)
            groups.setdefault(name.split('_')[1], []).append(name)
    assert len(clips) == 400
    # Same 12 independent enrollment takes as the existing live eval. Remaining utterances,
    # including the two untranscribed voices, belong to exactly one evaluation split.
    pools = [{}, {}]
    for speaker, names in sorted(groups.items()):
        order = sorted(names, key=lambda n: hashlib.sha256(n.encode()).digest())
        takes = [n for n in order if len(clips[n][0]) >= 48000][:12]
        for n in takes:
            (enroll / n).write_bytes(clips[n][1])
        remaining = [n for n in order if n not in takes]
        for split in range(2):
            pools[split][speaker] = remaining[split::2]

    assert len(list(enroll.glob('*.wav'))) == len(groups) * 12, 'Unexpected enrollment files; remove bench/enroll and rerun'
    sessions = []
    for split, pool in enumerate(pools):
        if selected and selected != ('tuning', 'held-out')[split]:
            continue
        for i in range(35):
            if quick and i not in ((0,) if split == 0 else (3, 8)):
                continue
            key = ('tuning', 'held-out')[split] + f'-{i:02}'
            rng = random.Random(SEED + split * 100 + i)
            condition = CONDITIONS[i % len(CONDITIONS)]
            # Whole annotated utterances only for WER. Other sessions can crop for interjections.
            wer = i // len(CONDITIONS) % 3 == 0
            eligible = {s: [n for n in ns if not wer or n in refs and 11200 <= len(clips[n][0]) <= 128000]
                        for s, ns in pool.items()}
            speakers = rng.sample(sorted(s for s in eligible if eligible[s]), 2 + i % 3)
            known = speakers[:1 if len(speakers) == 2 else 2]
            turns, audio = [], array.array('h')
            target = rng.randint(60, 84) * 16000
            opening = [speakers[0], speakers[1], speakers[0], *speakers[2:]]
            while len(audio) < target:
                t = len(turns)
                who = opening[t] if t < len(opening) else rng.choice([s for s in speakers if s != turns[-1][2]])
                name = rng.choice(eligible[who]); pcm = clips[name][0]
                length = len(pcm) if wer else min(len(pcm), rng.randint(11200, 25600) if t % 5 in (1, 2) else rng.randint(40000, 128000))
                offset = rng.randint(0, len(pcm) - length); part = pcm[offset:offset+length]
                gain = .32 if condition == 'far' or condition == 'owner-near' and who != known[0] else .78
                if condition == 'far':
                    part = array.array('h', (int(gain*v + (.16*part[j-640] if j >= 640 else 0) +
                                             (.08*part[j-1456] if j >= 1456 else 0)) for j, v in enumerate(part)))
                else:
                    part = array.array('h', (int(gain*v) for v in part))
                overlap = rng.randint(800, 4000) if condition == 'overlap' and t % 3 == 1 else 0
                if not overlap and t:
                    audio.extend(array.array('h', [0]) * rng.randint(160, 5600))
                start = len(audio) - overlap
                for j in range(overlap):
                    audio[start+j] = max(-32768, min(32767, audio[start+j] + part[j]))
                audio.extend(part[overlap:])
                turns.append([start//16, len(audio)//16, who, name])
            if condition == 'noise':
                noise = array.array('h', rng.randbytes(2 * len(audio)))
                audio = array.array('h', (v + n//96 for v, n in zip(audio, noise)))
            with wave.open(str(BENCH / f'{key}.wav'), 'wb') as w:
                w.setparams((1, 2, 16000, 0, 'NONE', 'not compressed')); w.writeframes(audio)
            (BENCH / f'{key}.tsv').write_text(''.join(f'{a}\t{b}\t{s}\t{n}\n' for a,b,s,n in turns))
            sessions.append(dict(key=key, split=('tuning', 'held-out')[split], condition=condition, known=known,
                                 reference=' '.join(refs[n] for _,_,_,n in turns) if wer else None))
    (BENCH / 'manifest.json').write_text(json.dumps(sessions, ensure_ascii=False))
    (BENCH / 'sessions.tsv').write_text(''.join(f"{s['key']}\t{','.join(s['known'])}\n" for s in sessions))
    return sessions
