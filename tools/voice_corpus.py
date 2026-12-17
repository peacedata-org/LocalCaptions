"""VoxForge Russian replay v2; all audio stays under eval-data."""
import array
import concurrent.futures
import urllib.request
import hashlib
import io
import json
import random
import sys
import tarfile
import wave
from pathlib import Path

from asr_eval import pcm16
from speaker_eval import DATA, RELEASE, download

BENCH = DATA / 'bench'
CONDITIONS = ('clean', 'far', 'noise', 'overlap', 'owner-near')
SEED = 23841


def pinned(path, url, digest):
    path.parent.mkdir(parents=True, exist_ok=True)
    source = path if path.exists() else path.with_suffix('.part')
    if source != path:
        urllib.request.urlretrieve(url, source)
    with source.open('rb') as f:
        if hashlib.file_digest(f, 'sha256').hexdigest() != digest:
            raise ValueError(f'Bad checksum: {source}')
    if source != path:
        source.replace(path)
    return path


def archive(row):
    speaker, filename, digest = row
    url = 'https://repository.voxforge1.org/downloads/ru/Trunk/Audio/Main/16kHz_16bit/'
    path = pinned(DATA.parent / 'vf' / filename, url + filename, digest)
    items = []
    with tarfile.open(path) as tar:
        members = tar.getmembers()
        prompts = next(m for m in members if m.name.endswith('/etc/PROMPTS'))
        refs = {Path(r.split()[0]).name: r.split(maxsplit=1)[1] for r in
                tar.extractfile(prompts).read().decode().splitlines() if len(r.split()) > 1}
        for m in members:
            stem = Path(m.name).stem
            if not m.name.endswith('.wav') or stem not in refs:
                continue
            data = tar.extractfile(m).read()
            with wave.open(io.BytesIO(data)) as w:
                if w.getparams()[:3] != (1, 2, 16000) or not 48000 <= w.getnframes() <= 128000:
                    continue
                pcm = array.array('h', w.readframes(w.getnframes()))
            items.append((f'd_{speaker}_{filename}_{stem}.wav', pcm, data, refs[stem]))
    return speaker, items


def prepare_cohort(directory):
    path = DATA.parent / 'fleurs.tar.gz'
    url = ('https://huggingface.co/datasets/google/fleurs/resolve/'
           '70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/ru_ru/audio/dev.tar.gz')
    pinned(path, url, '4dc533cd0f312f749bd6d0fe968f3183288d938e07ed97dc141d9f10570457f9')
    directory.mkdir(parents=True, exist_ok=True)
    with tarfile.open(path) as tar:
        count = 0
        for m in tar:
            if not m.name.endswith('.wav'):
                continue
            data = tar.extractfile(m).read()
            start = data.index(b'data') + 8
            # Four seconds of mono IEEE float32 at 16 kHz, centered on a sample boundary.
            half = 2 * 16000 * 4
            if len(data) - start < 2 * half:
                continue
            middle = start + (len(data) - start) // 8 * 4
            clip = pcm16(data[:start] + data[middle-half:middle+half])
            (directory / f'{count:03}.wav').write_bytes(clip)
            count += 1
            if count == 288:
                return
    raise ValueError('Not enough FLEURS clips')


def roster(split, i):
    rng = random.Random(SEED + split * 100 + i)
    contacts = sorted(f'v{n}' for n in range(split, 16, 2))
    guests = sorted(f'v{n}' for n in range(16 + split, 40, 2))
    owner = contacts[i % len(contacts)]
    known = [owner] if i % 3 == 0 else [owner, rng.choice([s for s in contacts if s != owner])]
    guest = guests[i % len(guests)]
    speakers = known + [guest]
    if i % 3 == 2:
        speakers.append(rng.choice([s for s in guests if s != guest]))
    return rng, known, speakers


def prepare(quick, selected=None, bench=BENCH, sweep=False):
    assert sys.byteorder == 'little', 'PCM16 fixtures require little-endian host'
    enroll = bench / 'enroll'
    enroll.mkdir(parents=True, exist_ok=True)
    for suffix, jar in [('jvm', 'jvm'), ('native-lib-linux-x64', 'native')]:
        download(RELEASE + f'sherpa-onnx-{suffix}-2.0.3.jar', f'sherpa-{jar}.jar')
    for old in enroll.glob('d_*.wav'):
        old.unlink()
    clips, refs = {}, {}
    pools = [{}, {}]
    splits = ('tuning', 'held-out')
    indices = ((0,), (3, 8)) if quick else (range(35), range(35))
    needed = {s for split in range(2) if not selected or selected == splits[split]
              for i in indices[split] for s in roster(split, i)[2]}
    rows = [r.split('\t') for r in Path(__file__).with_name('voxforge.tsv').read_text().splitlines()]
    if sweep:
        assert selected == 'tuning'
        prepare_cohort(bench / 'cohort')
    rows = [r for r in rows if r[0] in needed]
    with concurrent.futures.ThreadPoolExecutor(6) as workers:
        for speaker, items in workers.map(archive, rows):
            pool = pools[int(speaker[1:]) % 2].setdefault(speaker, [])
            for name, pcm, data, ref in items:
                pool.append(name)
                clips[name] = (pcm, data)
                refs[name] = ref
    for pool in pools:
        for speaker, names in pool.items():
            names.sort(key=lambda n: hashlib.sha256(n.encode()).digest())
            if int(speaker[1:]) < 16:
                for name in names[:12]:
                    (enroll / name).write_bytes(clips[name][1])
                del names[:12]
            assert names, speaker

    sessions = []
    for split, pool in enumerate(pools):
        if selected and selected != ('tuning', 'held-out')[split]:
            continue
        for i in indices[split]:
            key = splits[split] + f'-{i:02}'
            rng, known, speakers = roster(split, i)
            condition = CONDITIONS[i % len(CONDITIONS)]
            # Whole annotated utterances only for WER. Other sessions can crop for interjections.
            wer = i // len(CONDITIONS) % 3 == 0
            turns, audio = [], array.array('h')
            target = rng.randint(60, 84) * 16000
            opening = [speakers[0], speakers[1], speakers[0], *speakers[2:]]
            while len(audio) < target:
                t = len(turns)
                who = opening[t] if t < len(opening) else rng.choice([s for s in speakers if s != turns[-1][2]])
                name = rng.choice(pool[who]); pcm = clips[name][0]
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
            with wave.open(str(bench / f'{key}.wav'), 'wb') as w:
                w.setparams((1, 2, 16000, 0, 'NONE', 'not compressed')); w.writeframes(audio)
            (bench / f'{key}.tsv').write_text(''.join(f'{a}\t{b}\t{s}\t{n}\n' for a,b,s,n in turns))
            sessions.append(dict(key=key, split=('tuning', 'held-out')[split], condition=condition, known=known,
                                 reference=' '.join(refs[n] for _,_,_,n in turns) if wer else None))
    (bench / 'manifest.json').write_text(json.dumps(sessions, ensure_ascii=False))
    (bench / 'sessions.tsv').write_text(''.join(f"{s['key']}\t{','.join(s['known'])}\n" for s in sessions))
    return sessions
