#!/usr/bin/env python3
"""Disjoint utterances from the pinned public speaker corpus. No enrollment recordings."""
from pathlib import Path
import hashlib
import tarfile
import wave
from io import BytesIO
from speaker_eval import DATA, SOURCES, RELEASE, download
import subprocess
import argparse

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--live', action='store_true', help='replay 100 ms microphone chunks through LITE')
    live = parser.parse_args().live
    DATA.mkdir(parents=True, exist_ok=True)
    audio = DATA / 'enrollment'
    audio.mkdir(exist_ok=True)
    groups = {}
    with tarfile.open(download(SOURCES, 'sources.tar.gz')) as tar:
        for member in tar:
            name = Path(member.name).name
            if not name.startswith('d_') or not name.endswith('.wav'):
                continue
            data = tar.extractfile(member).read()
            with wave.open(BytesIO(data)) as wav:
                if wav.getframerate() == 16000 and wav.getnchannels() == 1 and wav.getsampwidth() == 2 and wav.getnframes() >= 48000:
                    groups.setdefault(name.split('_')[1], []).append((hashlib.sha256(name.encode()).digest(), data))
    for speaker, rows in groups.items():
        for index, (_, data) in enumerate(sorted(rows)[:38]):
            (audio / f'{speaker}-{index:02}.wav').write_bytes(data)
    download(RELEASE + 'sherpa-onnx-jvm-2.0.3.jar', 'sherpa-jvm.jar')
    download(RELEASE + 'sherpa-onnx-native-lib-linux-x64-2.0.3.jar', 'sherpa-native.jar')
    subprocess.run(['scripts/docker-gradle.sh', ':eval:speakerEval', '-PspeakerArgs=campplus,' + ('live' if live else 'enroll'), '--max-workers=2'], check=True, cwd=DATA.parents[1])
