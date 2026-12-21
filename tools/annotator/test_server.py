from contextlib import closing
import http.client
import json
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import unittest

from server import Server


class EditorTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / '01.m4a').write_bytes(b'0123456789')
        (self.root / '1.m4a').touch()
        (self.root / '01.duration').write_text('2.5')
        (self.root / '01.peaks').write_bytes(struct.pack('<hh', -42, 42))
        server = Server(self.root, 0)
        self.address = server.server_address
        thread = threading.Thread(target=server.serve_forever, args=(0.01,))
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)

    def request(self, path, status=200, data=None, **headers):
        conn = http.client.HTTPConnection(*self.address, timeout=3)
        with closing(conn):
            if data is None:
                conn.request('GET', path, headers=headers)
            else:
                conn.request('POST', path, json.dumps(data), headers)
            response = conn.getresponse()
            self.assertEqual(response.status, status)
            return response.read(), response.headers

    def test_reads(self):
        self.assertEqual(json.loads(self.request('/api/recordings')[0]), [
            dict(id='01', name='Запись 1', duration=2.5, peakHz=100)])
        self.assertEqual(self.request('/api/peaks/01')[0], struct.pack('<hh', -42, 42))
        path = '/api/audio/01'
        self.assertEqual(self.request(path)[0], b'0123456789')
        for spec, expected in [('3-5', b'345'), ('-3', b'789'), ('8-', b'89'), ('8-99', b'89')]:
            body, headers = self.request(path, 206, Range='bytes=' + spec)
            self.assertEqual(body, expected)
            self.assertEqual(headers['Content-Type'], 'audio/mp4')
            self.assertTrue(headers['Content-Range'].endswith('/10'))
        for spec in ['10-', '2-1', '-0', '1-2,4-5']:
            self.request(path, 416, Range='bytes=' + spec)

    def test_draft_reuses_only_audio_and_peaks(self):
        data = dict(version=1, speakers=[], segments=[])
        self.request('/api/labels/01-draft', 404)
        (self.root / '01-draft.labels.json').write_text(json.dumps(data))
        self.assertEqual(len(json.loads(self.request('/api/recordings')[0])), 2)
        self.assertEqual(self.request('/api/audio/01-draft')[0], self.request('/api/audio/01')[0])
        self.assertEqual(self.request('/api/peaks/01-draft')[0], self.request('/api/peaks/01')[0])
        self.request('/api/labels/01-draft', 200, data, **{'X-Local-Editor': '1'})
        self.assertEqual(json.loads(self.request('/api/labels/01')[0]), {})
        self.assertEqual(json.loads(self.request('/api/labels/01-draft')[0]), data)

    def test_access(self):
        self.request('/api/recordings', 403, Host='example.org')
        self.request('/api/recordings', 403, Origin='https://example.org')
        self.request('/api/labels/01', 403, {})
        for route in ['/server.py', '/../server.py', '/api/audio/1', '/api/audio/02', '/01.duration']:
            self.request(route, 404)
        path = self.root / '01.m4a'
        path.unlink()
        path.symlink_to('01.duration')
        self.request('/api/audio/01', 500)

    def test_labels(self):
        path = '/api/labels/01'
        headers = {'X-Local-Editor': '1', 'Origin': 'http://%s:%s' % self.address}
        self.assertEqual(json.loads(self.request(path)[0]), {})
        segment = dict(id='a', speaker='s', start=0, end=2.5, text='Тест')
        data = dict(version=1, speakers=[dict(id='s', name='А', color='#123abc')], segments=[segment])
        self.request(path, 200, data, **headers)
        for bad in [dict(end=3), dict(start=-1), dict(speaker='x'), dict(end=float('nan')), dict(text=0)]:
            self.request(path, 400, dict(data, segments=[segment | bad]), **headers)
        self.assertEqual(json.loads(self.request(path)[0]), data)
        self.request(path, 200, dict(data, segments=[]), **headers)
        backup, = self.root.glob('*.bak')
        self.assertEqual(json.loads(backup.read_bytes()), data)
        self.assertEqual(json.loads(self.request(path)[0])['segments'], [])

    @unittest.skipUnless(shutil.which('ffmpeg') and shutil.which('ffprobe'), 'needs ffmpeg')
    def test_prepare(self):
        subprocess.run(['ffmpeg', '-v', 'error', '-y', '-f', 'lavfi', '-i',
                        'sine=frequency=440:sample_rate=48000:duration=1', '-ac', '2',
                        '-c:a', 'aac', self.root / '01.m4a'], check=True)
        subprocess.run([sys.executable, Path(__file__).with_name('server.py'),
                        '--prepare', '--dir', self.root], timeout=10, check=True)
        self.assertAlmostEqual(float((self.root / '01.duration').read_text()), 1, places=2)
        peaks = (self.root / '01.peaks').read_bytes()
        self.assertIn(len(peaks) // 4, (100, 101))
        low, high = struct.unpack_from('<hh', peaks, 40)
        self.assertLess(low, 0)
        self.assertGreater(high, 0)
