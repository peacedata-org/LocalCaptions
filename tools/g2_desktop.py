#!/usr/bin/env python3
"""Терминальный клиент G2 для настоящего Android-моста через adb."""
import argparse
import asyncio
import base64
import hashlib
import json
import os
import shutil
import struct
import subprocess
import sys
import time
import wave
import zipfile
from contextlib import contextmanager


@contextmanager
def forward(serial):
    adb = ['adb', '-s', serial, 'forward']
    port = int(subprocess.check_output(adb + ['tcp:0', 'tcp:17834'], timeout=10))
    try:
        yield port
    finally:
        subprocess.run(adb + ['--remove', f'tcp:{port}'], timeout=10, check=True)


async def upgrade(reader, writer, port):
    key = base64.b64encode(os.urandom(16)).decode()
    writer.write((f'GET / HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nUpgrade: websocket\r\n'
                  f'Connection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n\r\n').encode())
    response = await reader.readuntil(b'\r\n\r\n')
    status, *lines = response.split(b'\r\n')
    headers = {k.lower(): v.strip() for k, _, v in (line.partition(b':') for line in lines)}
    digest = hashlib.sha1((key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').encode()).digest()
    if (status.split()[1:2] != [b'101'] or headers.get(b'upgrade', b'').lower() != b'websocket'
            or headers.get(b'sec-websocket-accept') != base64.b64encode(digest)):
        raise ConnectionError('Нет ответа G2')


def send(writer, opcode, data):
    mask = os.urandom(4)
    size = len(data)
    length = bytes([128 + size]) if size < 126 else struct.pack('!BH', 254, size)
    writer.write(bytes([128 + opcode]) + length + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))


def display(snapshot, elapsed, state):
    header = f'{time.strftime("%H:%M:%S")}  +{elapsed:.1f} с  {state}'
    battery = snapshot.get('phoneBattery')
    if type(battery) is int and 0 <= battery <= 100:
        header += f'  Телефон {battery}%'
    if isinstance(snapshot.get('sound'), str):
        header += '  ' + snapshot['sound']
    lines = [header]
    for row in snapshot.get('captions', [])[-7:]:
        label = row.get('speakerName') or row.get('speaker', {}).get('kind', '—')
        flags = ''.join(mark for key, mark in [('uncertain', '?'), ('overlap', ' ∥'), ('muted', ' ×')] if row.get(key))
        lines.append(f"{label}{flags}: {row['text']}" + ('' if row.get('isFinal') else '…'))
    return '\n'.join(''.join(c if c.isprintable() else ' ' for c in line) for line in lines)


async def receive(reader, writer, view):
    # Java-WebSocket sends each snapshot as one unmasked text frame.
    while True:
        op, size = await reader.readexactly(2)
        if size == 126:
            size = int.from_bytes(await reader.readexactly(2), 'big')
        elif size >= 127:
            raise ConnectionError('Неверная длина WS')
        data = await reader.readexactly(size)
        if op == 0x89:
            send(writer, 10, data)
            await writer.drain()
        elif op == 0x81:
            view.clear()
            view.update(json.loads(data))
        elif op != 0x8a:
            raise ConnectionError('Мост закрыл соединение или прислал неожиданный кадр')


MIC = {
    'pw-record': '--raw --rate=16000 --channels=1 --format=s16 -',
    'parec': '--raw --rate=16000 --channels=1 --format=s16le',
    'arecord': '-q -t raw -r 16000 -c 1 -f S16_LE',
}


async def stream(args, writer, view):
    wav = mic = None
    try:
        if args.wav:
            wav = wave.open(args.wav, 'rb')
            if wav.getparams()[:3] != (1, 2, 16000):
                raise ValueError('Нужен WAV PCM16 mono 16 кГц')
        else:
            cmd = args.mic if args.mic != 'auto' else next((c for c in MIC if shutil.which(c)), None)
            if not cmd:
                raise ValueError('Нет pw-record, parec или arecord')
            mic = await asyncio.create_subprocess_exec(cmd, *MIC[cmd].split(), stdout=asyncio.subprocess.PIPE)
        send(writer, 1, json.dumps({'type': 'start', 'mode': args.mode}).encode())
        start = time.monotonic()
        index = 0
        tail = 40
        while args.stop_after is None or index / 20 < args.stop_after:
            if wav:
                pcm = wav.readframes(800)
                if not pcm:
                    if not tail:
                        break
                    tail -= 1
                pcm = pcm.ljust(1600, b'\0')
                await asyncio.sleep(max(0, start + index / 20 - time.monotonic()))
            else:
                pcm = await mic.stdout.readexactly(1600)
            lost = args.drop and args.drop[0] <= index / 20 < sum(args.drop)
            if not lost:
                header = struct.pack('<4BIqhh', 1, 1, 0, 0, index & 0xffffffff, index * 800, -32768, 800)
                send(writer, 2, header + pcm)
                await writer.drain()
            if sys.stdout.isatty() and index % 4 == 0:
                print('\033[H\033[2J' + display(view, time.monotonic() - start, 'Нет PCM' if lost else 'PCM'), flush=True)
            index += 1
    finally:
        if wav:
            wav.close()
        if mic and mic.returncode is None:
            mic.kill()
            await mic.communicate()


async def run(args, port):
    reader, writer = await asyncio.open_connection('127.0.0.1', port)
    try:
        await asyncio.wait_for(upgrade(reader, writer, port), 5)
        view = {}
        tasks = [asyncio.create_task(receive(reader, writer, view)), asyncio.create_task(stream(args, writer, view))]
        try:
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                task.result()
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            if not reader.at_eof():
                send(writer, 1, b'{"type":"stop"}')
                send(writer, 8, struct.pack('!H', 1000))
                await writer.drain()
    finally:
        writer.close()
        await writer.wait_closed()


def check_report(path):
    """One isolated conversation, one fallback, LOG-only export. Never print log data."""
    events = []
    with zipfile.ZipFile(path) as archive:
        for item in archive.infolist():
            if item.filename == 'report.txt':
                continue
            if not (item.filename.startswith('LOG/') and item.filename.endswith('.log')):
                raise ValueError('Нужен только журнал')
            for line in archive.read(item).splitlines():
                stamp, _, message = line.partition(b' ')
                if message.startswith((b'G2 control=Start', b'G2 control=Stop', b'fallback phone requested',
                                       b'fallback phone stopped', b'G2 transport lost')):
                    events.append((int(stamp), b' '.join(message.split()[:3])))
                elif message.startswith(b'listening=true ') and b' backup=true ' in message:
                    events.append((int(stamp), b'active'))
    sequence = [event for _, event in sorted(events, key=lambda pair: pair[0])]
    if sequence and sequence[-1] == b'G2 transport lost':
        sequence.pop()
    if (sequence[:2] != [b'G2 control=Start', b'fallback phone requested']
            or sequence[-2:] != [b'fallback phone stopped', b'G2 control=Stop']
            or set(sequence[2:-2]) != {b'active'}):
        raise ValueError('Не подтверждено переключение')


def main():
    parser = argparse.ArgumentParser(description=__doc__, epilog='Без adb: %(prog)s --check-report LOG.zip')
    if sys.argv[1:2] == ['--check-report']:
        parser.add_argument('--check-report', required=True)
        try:
            check_report(parser.parse_args().check_report)
        except (OSError, ValueError, RuntimeError, zipfile.BadZipFile):
            parser.exit(1, 'Не удалось подтвердить переключение по журналу.\n')
        print('Start → резервный микрофон → отключение резерва → Stop')
        return
    parser.add_argument('--serial', required=True)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--wav')
    source.add_argument('--mic', choices=['auto', *MIC])
    parser.add_argument('--mode', choices=['conversation', 'dictation'], default='conversation')
    parser.add_argument('--drop', type=float, nargs=2, metavar=('START', 'SECONDS'))
    parser.add_argument('--stop-after', type=float, metavar='SECONDS')
    args = parser.parse_args()
    if args.drop and not (args.drop[0] >= 0 and args.drop[1] > 0):
        parser.error('Укажите начало ≥ 0 и длительность > 0')
    if args.stop_after is not None and not args.stop_after > 0:
        parser.error('Время Stop должно быть положительным')
    tty = sys.stdout.isatty()
    if tty:
        print('\033[?1049h', end='', flush=True)
    try:
        with forward(args.serial) as port:
            asyncio.run(run(args, port))
    except KeyboardInterrupt:
        pass
    except (OSError, EOFError, ValueError, wave.Error, subprocess.SubprocessError, asyncio.LimitOverrunError) as exc:
        parser.exit(1, f'Ошибка {type(exc).__name__}: проверьте источник, adb и мост G2.\n')
    finally:
        if tty:
            print('\033[?1049l', end='', flush=True)


if __name__ == '__main__':
    main()
