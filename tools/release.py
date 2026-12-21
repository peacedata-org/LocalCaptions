"""Validate the offline Android changelog and print or publish its current section."""
import argparse
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
REPO = 'peacedata-org/LocalCaptions'


def entries(text):
    previous = None
    sections = text.split('\n## ')[1:]
    if not sections:
        raise ValueError('Нет версий в CHANGELOG.md')
    for section in sections:
        header, _, notes = section.partition('\n')
        match = re.fullmatch(r'((?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}) \(([1-9]\d*)\)', header)
        if not match or not notes.strip() or not all(line.startswith('- ') and line[2:].strip()
                                                      for line in notes.strip().splitlines()):
            raise ValueError('Неверный формат раздела: ' + header)
        name, code = match.groups()
        version = tuple(map(int, name.split('.'))), int(code)
        if int(code) > 2100000000 or previous and not (version[0] < previous[0] and version[1] < previous[1]):
            raise ValueError('Нарушен порядок версий: ' + header)
        previous = version
        yield name, int(code), notes.strip()


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--publish', metavar='vX.Y.Z', help='Publish the checked stable main commit')
    args = parser.parse_args()
    name, code, notes = list(entries((ROOT / 'CHANGELOG.md').read_text(encoding='utf-8')))[0]
    tag = 'v' + name
    print(f'{tag} · versionCode {code}\n\n{notes}', flush=True)
    if not args.publish:
        return
    if args.publish != tag or git('status', '--porcelain'):
        parser.error('Нужны чистая рабочая копия и точный тег текущей версии')
    head = git('rev-parse', 'HEAD')
    remote = git('ls-remote', 'https://github.com/' + REPO + '.git', 'refs/heads/main')
    if remote != head + '\trefs/heads/main':
        parser.error('Выпуск разрешён только с текущего origin/main')
    # GitHub creates a missing tag at this exact commit. Never reuse or move an existing tag.
    if git('ls-remote', 'https://github.com/' + REPO + '.git', 'refs/tags/' + tag):
        parser.error('Тег уже опубликован')
    subprocess.run(['gh', 'release', 'create', tag, '--repo', REPO, '--target', head,
                    '--title', 'Пара слов ' + name, '--notes-file', '-'],
                   input=notes, text=True, check=True, cwd=ROOT)


if __name__ == '__main__':
    main()
