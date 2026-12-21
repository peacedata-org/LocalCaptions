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


def manifest():
    catalog = json.loads((MODELS / 'catalog.json').read_text())
    for model in catalog['models']:
        for item in model['artifacts']:
            path = Path(item['path'])
            if path.is_absolute() or '..' in path.parts:
                raise ValueError(path)
            yield PREFIX / path, (item['size'], item['sha256'])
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
    parser.add_argument('mode', choices=['pack', 'restore', 'apk'])
    parser.add_argument('archive', type=Path)
    parser.add_argument('--models', type=Path, default=MODELS, help='weights directory for pack')
    args = parser.parse_args()
    files = dict(manifest())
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
        names = archive.namelist()
        if len(set(names)) != len(names) or (args.mode == 'restore' and set(names) != set(map(str, files))):
            raise ValueError('Unexpected archive entries')
        for path, expected in files.items():
            name = str(path.relative_to('app/src/main') if args.mode == 'apk' else path)
            info = archive.getinfo(name)
            with archive.open(info) as stream:
                check(stream, info.file_size, expected, path)
        if args.mode == 'restore':
            for path in files:
                target = ROOT / path
                target.parent.mkdir(parents=True, exist_ok=True)
                part = Path(temp) / 'weight'
                with archive.open(str(path)) as stream, part.open('wb') as out:
                    shutil.copyfileobj(stream, out)
                part.replace(target)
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
