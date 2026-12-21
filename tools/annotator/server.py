"""Private loopback editor for numbered M4A files (Linux, Python 3.11+)."""
import argparse
import contextlib
import json
import math
import os
from pathlib import Path
import re
import stat
import struct
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

STATIC = {'/index.html': 'text/html', '/editor.js': 'text/javascript', '/style.css': 'text/css'}
LIMIT = 16 << 20
SAVE = threading.Lock()


def regular(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    info = os.fstat(fd)
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        os.close(fd)
        raise ValueError
    return os.fdopen(fd, 'rb')


@contextlib.contextmanager
def atomic(path):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        try:
            yield out
            out.flush()
            os.fsync(out.fileno())
            os.replace(out.name, path)
        finally:
            Path(out.name).unlink(missing_ok=True)


def prepare(path, audio):
    fd = audio.fileno()
    source = ['-v', 'error', '-protocol_whitelist', 'file', '-f', 'mov',
              '-enable_drefs', '0', '-i', f'/proc/self/fd/{fd}']
    options = dict(pass_fds=(fd,), stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL)
    duration = float(subprocess.check_output(
        ['ffprobe', '-show_entries', 'format=duration', '-of', 'csv=p=0', *source], **options))
    if not 0 < duration < math.inf:
        raise ValueError
    cmd = ['ffmpeg', *source, '-map', '0:a:0', '-ac', '2', '-ar', '48000', '-f',
           's16le' if sys.byteorder == 'little' else 's16be', '-']
    with atomic(path.with_suffix('.peaks')) as out, subprocess.Popen(
            cmd, stdout=subprocess.PIPE, **options) as proc:
        frames = math.ceil(duration * 48000)
        while block := proc.stdout.read(480 * 4):
            if frames > 0:  # Drop AAC encoder padding beyond the container duration.
                samples = memoryview(block)[:frames * 4].cast('h')
                out.write(struct.pack('<hh', min(samples), max(samples)))
                frames -= len(samples) // 2
        if proc.wait() or not out.tell():
            raise ValueError
    with atomic(path.with_suffix('.duration')) as out:
        out.write(str(duration).encode())


def catalog(root, build=False):
    if not root.is_dir():
        raise ValueError
    records = {}
    for path in sorted(root.glob('[0-9][0-9].m4a')):
        with regular(path) as audio:
            if build:
                prepare(path, audio)
            with regular(path.with_suffix('.duration')) as meta, regular(path.with_suffix('.peaks')) as peaks:
                duration = float(meta.read(64))
                size = os.fstat(peaks.fileno()).st_size
                if not 0 < duration < math.inf or not size or size % 4:
                    raise ValueError
        records[path.stem] = dict(id=path.stem, duration=duration,
                                  name=f'Запись {int(path.stem)}', peakHz=100)
    return records


def valid(data, duration):
    def identifier(value):
        return (type(value) is int and 0 <= value < 2**53 or
                isinstance(value, str) and re.fullmatch(r'[\w.-]{1,128}', value))

    if not (isinstance(data, dict) and data.keys() == {'version', 'speakers', 'segments'}
            and type(data['version']) is int and data['version'] == 1
            and isinstance(data['speakers'], list) and isinstance(data['segments'], list)):
        return False
    speakers, segments = set(), set()
    for s in data['speakers']:
        if not (isinstance(s, dict) and s.keys() == {'id', 'name', 'color'}
                and identifier(s['id']) and s['id'] not in speakers
                and isinstance(s['name'], str) and s['name'].strip() and len(s['name']) <= 256
                and isinstance(s['color'], str) and re.fullmatch('#[0-9a-fA-F]{6}', s['color'])):
            return False
        speakers.add(s['id'])
    for s in data['segments']:
        if not (isinstance(s, dict) and s.keys() == {'id', 'speaker', 'start', 'end', 'text'}
                and identifier(s['id']) and s['id'] not in segments
                and identifier(s['speaker']) and s['speaker'] in speakers
                and type(s['start']) in (float, int) and type(s['end']) in (float, int)
                and 0 <= s['start'] < s['end'] <= duration and isinstance(s['text'], str)):
            return False
        segments.add(s['id'])
    return True


def read_labels(path, duration):
    try:
        with regular(path) as f:
            raw = f.read(LIMIT + 1)
    except FileNotFoundError:
        return {}, None
    if len(raw) > LIMIT:
        raise ValueError
    data = json.loads(raw.decode())
    if not valid(data, duration):
        raise ValueError
    return data, raw


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def end_headers(self):
        self.send_header('Cache-Control', 'no-store')
        self.send_header('X-Content-Type-Options', 'nosniff')
        self.send_header('Cross-Origin-Resource-Policy', 'same-origin')
        self.send_header('Content-Security-Policy', "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        super().end_headers()

    def reply(self, data):
        body = json.dumps(data, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def stream(self, path, mime):
        with regular(path) as f:
            size = os.fstat(f.fileno()).st_size
            start, end = 0, size - 1
            partial = mime == 'audio/mp4' and 'Range' in self.headers
            if partial:
                match = re.fullmatch(r'bytes=([0-9]{0,20})-([0-9]{0,20})', self.headers['Range'])
                if match and any(match.groups()):
                    left, right = match.groups()
                    start = int(left) if left else max(0, size - int(right))
                    if left and right:
                        end = min(end, int(right))
                else:
                    start = size
                if start > end:
                    self.send_response(416)
                    self.send_header('Content-Range', f'bytes */{size}')
                    self.end_headers()
                    return
            self.send_response(206 if partial else 200)
            if mime == 'audio/mp4':
                self.send_header('Accept-Ranges', 'bytes')
            if partial:
                self.send_header('Content-Range', f'bytes {start}-{end}/{size}')
            remaining = end - start + 1
            self.send_header('Content-Type', mime)
            self.send_header('Content-Length', str(remaining))
            self.end_headers()
            f.seek(start)
            while remaining and (chunk := f.read(min(remaining, 65536))):
                self.wfile.write(chunk)
                remaining -= len(chunk)

    def dispatch(self):
        host = f'127.0.0.1:{self.server.server_port}'
        post = self.command == 'POST'
        if (self.headers.get_all('Host') != [host]
                or self.headers.get_all('Origin', []) not in ([], ['http://' + host])
                or self.headers.get('Sec-Fetch-Site', 'none') not in ('same-origin', 'none')
                or post and self.headers.get_all('X-Local-Editor') != ['1']):
            return self.send_error(403)
        route = '/index.html' if self.path == '/' else self.path
        if not post and route == '/favicon.ico':
            self.send_response(204)
            return self.end_headers()
        if not post and route in STATIC:
            return self.stream(Path(__file__).with_name(route[1:]), STATIC[route])
        # A draft reuses the same recording and peaks, never the original label file.
        records = self.server.records.copy()
        for key, row in self.server.records.items():
            draft = key + '-draft'
            if (self.server.root / (draft + '.labels.json')).is_file():
                records[draft] = dict(row, id=draft, name=row['name'] + ' · Черновик')
        if not post and route == '/api/recordings':
            return self.reply(list(records.values()))
        match = re.fullmatch('/api/(audio|peaks|labels)/([0-9]{2}(?:-draft)?)', route)
        if not match or match[2] not in records or post and match[1] != 'labels':
            return self.send_error(404)
        kind, key = match.groups()
        base = self.server.root / (key if kind == 'labels' else key[:2])
        if kind == 'audio':
            return self.stream(base.with_suffix('.m4a'), 'audio/mp4')
        if kind == 'peaks':
            return self.stream(base.with_suffix('.peaks'), 'application/octet-stream')
        path = base.with_suffix('.labels.json')
        duration = records[key]['duration']
        if not post:
            return self.reply(read_labels(path, duration)[0])
        if 'Transfer-Encoding' in self.headers or len(self.headers.get_all('Content-Length', [])) != 1:
            return self.send_error(400)
        length = int(self.headers['Content-Length'])
        if not 0 < length <= LIMIT:
            return self.send_error(413)
        raw = self.rfile.read(length)
        data = json.loads(raw.decode())
        if len(raw) != length or not valid(data, duration):
            return self.send_error(400)
        encoded = json.dumps(data, ensure_ascii=False, separators=(',', ':')).encode()
        if len(encoded) > LIMIT:
            return self.send_error(413)
        with SAVE:
            _, previous = read_labels(path, duration)
            if previous is not None:
                with atomic(path.with_suffix(f'.{time.time_ns()}.bak')) as backup:
                    backup.write(previous)
            with atomic(path) as out:
                out.write(encoded)
            for old in sorted(self.server.root.glob(key + '.labels.[0-9]*.bak'), reverse=True)[40:]:
                if old.name.split('.')[-2].isdigit():
                    old.unlink(missing_ok=True)
        self.reply({'ok': True})

    def do_GET(self):
        try:
            self.dispatch()
        except (ConnectionError, TimeoutError):
            pass
        except (ValueError, RecursionError):
            self.send_error(400)
        except FileNotFoundError:
            self.send_error(404)
        except OSError:
            self.send_error(500)

    do_POST = do_GET


class Server(ThreadingHTTPServer):
    def __init__(self, root, port):
        self.root = root.resolve(strict=True)
        self.records = catalog(self.root)
        super().__init__(('127.0.0.1', port), Handler)

    def handle_error(self, *args):
        pass  # Never log client data or local paths.


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--dir', required=True, type=Path)
    parser.add_argument('--port', type=int, default=18764)
    parser.add_argument('--prepare', action='store_true')
    args = parser.parse_args()
    try:
        if args.prepare:
            catalog(args.dir.resolve(strict=True), build=True)
        else:
            with Server(args.dir, args.port) as server:
                print(f'http://127.0.0.1:{server.server_port}/', flush=True)
                server.serve_forever()
    except KeyboardInterrupt:
        pass
    except (OSError, ValueError, OverflowError, subprocess.SubprocessError):
        parser.exit(1, 'Ошибка: проверьте каталог, --prepare, ffmpeg/ffprobe и порт.\n')
