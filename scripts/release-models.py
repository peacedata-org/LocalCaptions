"""Package only catalog weights and tracked notices; verify ZIP or final APK against this checkout."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
PREFIX = Path('app/src/main/assets/models')
MODELS = ROOT / PREFIX


def weights():
    catalog = json.loads((MODELS / 'catalog.json').read_text())
    for model in catalog['models']:
        for item in model['artifacts']:
            path = Path(item['path'])
            if path.is_absolute() or '..' in path.parts:
                raise ValueError(path)
            yield PREFIX / path, (item['size'], item['sha256'])


def licenses():
    notices = subprocess.check_output(['git', 'ls-files', PREFIX / 'licenses', PREFIX / 'tone/LICENSE'],
                                      cwd=ROOT, text=True).splitlines()
    for name in notices:
        data = (ROOT / name).read_bytes()
        yield Path(name), (len(data), hashlib.sha256(data).hexdigest())


def check(stream, size, expected, path):
    if size != expected[0] or hashlib.file_digest(stream, 'sha256').hexdigest() != expected[1]:
        raise ValueError(f'Size or SHA-256 mismatch: {path}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['pack', 'restore', 'restore-apk', 'apk'])
    parser.add_argument('archive', type=Path)
    parser.add_argument('--models', type=Path, default=MODELS, help='weights directory for pack')
    args = parser.parse_args()
    artifacts = dict(weights())
    files = artifacts.copy()
    if args.mode != 'restore-apk':
        files.update(licenses())
    if args.mode == 'pack':
        sources = {}
        for path, expected in files.items():
            relative = path.relative_to(PREFIX)
            source = args.models / relative
            with source.open('rb') as stream:
                check(stream, source.stat().st_size, expected, path)
            sources[path] = source
        with ZipFile(args.archive, 'x') as archive:
            for path, source in sources.items():
                archive.write(source, str(path))
        return

    with ZipFile(args.archive) as archive, tempfile.TemporaryDirectory(dir=ROOT) as temp:
        apk = args.mode in ('apk', 'restore-apk')
        entries = {str(path.relative_to('app/src/main') if apk else path): path for path in files}
        names = set()
        for info in archive.infolist():
            name = info.filename
            if (name in names or info.orig_filename != name or '\\' in name or
                    name.startswith('/') or '..' in Path(name).parts or str(Path(name)) != name):
                raise ValueError(f'Invalid archive entry: {name!r}')
            names.add(name)
        if not entries.keys() <= names or (not apk and names != entries.keys()):
            raise ValueError('Missing or unexpected archive entries')
        if args.mode == 'restore-apk':
            tracked = subprocess.check_output(['git', 'ls-files', PREFIX], cwd=ROOT, text=True)
            allowed = entries.keys() | {str(Path(p).relative_to('app/src/main')) for p in tracked.splitlines()}
            if any(n.startswith('assets/models/') and n not in allowed for n in names):
                raise ValueError('Unexpected model entry')
        for name, path in entries.items():
            info = archive.getinfo(name)
            with archive.open(info) as stream:
                if args.mode == 'apk':
                    check(stream, info.file_size, files[path], path)
                    continue
                if info.file_size != files[path][0]:
                    raise ValueError(f'Unexpected size: {name}')
                part = Path(temp) / path
                part.parent.mkdir(parents=True, exist_ok=True)
                with part.open('xb') as out:
                    shutil.copyfileobj(stream, out)
                with part.open('rb') as saved:
                    check(saved, part.stat().st_size, files[path], path)
        if args.mode != 'apk':
            for path in artifacts:
                target = ROOT / path
                target.parent.mkdir(parents=True, exist_ok=True)
                (Path(temp) / path).replace(target)
        else:
            for name in ['LICENSE.pdf', 'NOTICE.txt']:
                if archive.read('assets/qairt/' + name) != (ROOT / 'third_party/hexagon/qairt' / name).read_bytes():
                    raise ValueError(name)
            for lib in ['QnnHtp', 'QnnSystem', 'QnnHtpPrepare', 'LiteRtCompilerPlugin_Qualcomm',
                        'LiteRtDispatch_Qualcomm', *(f'QnnHtpV{v}{kind}' for v in (73, 75, 79, 81) for kind in ('Stub', 'Skel'))]:
                if not archive.getinfo(f'lib/arm64-v8a/lib{lib}.so').file_size:
                    raise ValueError(lib)


if __name__ == '__main__':
    main()
