import asyncio
import io
import json
import struct
import unittest
import wave
import zipfile
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

import g2_desktop as g2


def decode(frame):
    op, size = frame[:2]
    assert size & 128
    offset = 4 if size == 254 else 2
    mask = frame[offset:offset + 4]
    payload = frame[offset + 4:]
    assert len(payload) == (int.from_bytes(frame[2:4], 'big') if offset == 4 else size & 127)
    return op, bytes(b ^ mask[i % 4] for i, b in enumerate(payload))


class DesktopTest(unittest.IsolatedAsyncioTestCase):
    async def test_session(self):
        audio = io.BytesIO()
        with wave.open(audio, 'wb') as out:
            out.setparams((1, 2, 16000, 0, 'NONE', ''))
            out.writeframes(b'a' * 1600 + b'b' * 1600 + b'c' * 200)
        audio.seek(0)
        args = SimpleNamespace(wav=audio, mode='conversation', drop=(.05, .05), stop_after=.15)
        reader = asyncio.StreamReader()
        reader.feed_data(b'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n'
                         b'Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n\x89\x01!\x81\x02{}')
        writer = Mock(drain=AsyncMock(), wait_closed=AsyncMock())
        with patch.object(asyncio, 'open_connection', return_value=(reader, writer)) as connect, \
                patch.object(g2.os, 'urandom', side_effect=lambda n: b'the sample nonce'[:n]), \
                patch.object(g2.sys.stdout, 'isatty', return_value=False):
            await g2.run(args, 4321)
        connect.assert_awaited_once_with('127.0.0.1', 4321)
        frames = [decode(call.args[0]) for call in writer.write.call_args_list[1:]]
        self.assertIn((0x8a, b'!'), frames)
        self.assertEqual([json.loads(data) for op, data in frames if op == 129],
                         [{'type': 'start', 'mode': 'conversation'}, {'type': 'stop'}])
        first, resumed = [data for op, data in frames if op == 130]
        self.assertEqual(first[20:], b'a' * 1600)
        self.assertEqual(struct.unpack('<4BIqhh', resumed[:20]), (1, 1, 0, 0, 2, 1600, -32768, 800))
        self.assertEqual(resumed[20:], (b'c' * 200).ljust(1600, b'\0'))
        self.assertEqual(frames[-1], (136, b'\x03\xe8'))

    def test_report(self):
        def archive(active=True, audio=False):
            data = io.BytesIO()
            with zipfile.ZipFile(data, 'w') as out:
                out.writestr('LOG/1.log', '1 G2 control=Start\n2 fallback phone requested ageMs=1300\n')
                out.writestr('LOG/3.log', ('3 listening=true backup=true playback=false\n' if active else '') +
                             '4 fallback phone stopped\n5 G2 control=Stop\n6 G2 transport lost\n')
                if audio:
                    out.writestr('TALK/test.wav', b'')
            return data

        g2.check_report(archive())
        for invalid in [archive(active=False), archive(audio=True), archive(False, True)]:
            with self.assertRaises(ValueError):
                g2.check_report(invalid)

    def test_view(self):
        rows = [{'text': str(i)} for i in range(10)]
        self.assertEqual(len(g2.display({'captions': rows}, 0, 'PCM').splitlines()), 8)
        snapshot = {'phoneBattery': 0, 'sound': 'Шум', 'captions': [{'speakerName': 'А', 'text': 'Да\x1b'}]}
        screen = g2.display(snapshot, 2.5, 'PCM')
        self.assertIn('0%  Шум', screen)
        self.assertIn('А: Да', screen)
        self.assertNotIn('\x1b', screen)
        self.assertNotIn('%', g2.display({'phoneBattery': 101}, 0, 'PCM'))

    @patch.object(g2.subprocess, 'run')
    @patch.object(g2.subprocess, 'check_output', return_value=b'4321\n')
    def test_cleanup(self, create, remove):
        with self.assertRaises(RuntimeError), g2.forward('test'):
            raise RuntimeError
        prefix = ['adb', '-s', 'test', 'forward']
        self.assertEqual(create.call_args.args[0], prefix + ['tcp:0', 'tcp:17834'])
        self.assertEqual(remove.call_args.args[0], prefix + ['--remove', 'tcp:4321'])
