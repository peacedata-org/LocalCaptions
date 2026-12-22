import hashlib
from pathlib import Path
import tempfile
import unittest
import zipfile

from update_manifest import manifest


MODEL = 'assets/models/sub/model.onnx'


class ManifestTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.apk = Path(tmp.name) / 'signed.apk'

    def test_exact_ranges_and_hashes(self):
        weights = {MODEL: b'first', 'assets/models/b.tflite': b'second', 'assets/models/a.litert': b'third'}
        with zipfile.ZipFile(self.apk, 'w') as archive:
            archive.writestr('other.onnx', b'ignored')
            for name, data in weights.items():
                info = zipfile.ZipInfo(name)
                info.extra = b'AA\x02\x00xx'
                archive.writestr(info, data)
                info.extra = b''  # alignment only in the local header
            archive.writestr('assets/models/LICENSE', b'ignored')
            archive.filelist.reverse()
        raw = self.apk.read_bytes()
        expected = [dict(path=name, offset=raw.index(data), size=len(data),
                         sha256=hashlib.sha256(data).hexdigest()) for name, data in weights.items()]
        self.assertEqual(manifest(self.apk, '0.1.7', 8), dict(
            schema=1, packageName='org.localcaptions', version='0.1.7', versionCode=8,
            size=len(raw), sha256=hashlib.sha256(raw).hexdigest(), models=expected))

    def test_invalid_entries(self):
        for path, data, method in [('assets/models/list.json', b'{}', 0), (MODEL, b'', 0),
                                   ('assets/models/../bad.onnx', b'x', 0), (MODEL, b'x', zipfile.ZIP_DEFLATED)]:
            with self.subTest(path=path, method=method):
                with zipfile.ZipFile(self.apk, 'w') as archive:
                    archive.writestr(path, data, method)
                with self.assertRaises(ValueError):
                    manifest(self.apk, '0.1.7', 8)

    def test_duplicate(self):
        with zipfile.ZipFile(self.apk, 'w') as archive:
            archive.writestr(MODEL, b'one')
            with self.assertWarns(UserWarning):
                archive.writestr(MODEL, b'two')
        with self.assertRaises(ValueError):
            manifest(self.apk, '0.1.7', 8)

    def test_corruption(self):
        with zipfile.ZipFile(self.apk, 'w') as archive:
            archive.writestr(MODEL, b'weights')
            archive.writestr('next', b'other')
        raw = self.apk.read_bytes()
        for pos in (0, 6, 8, 18, 22, 28, 30, raw.index(b'weights')):
            with self.subTest(pos=pos):
                broken = bytearray(raw)
                broken[pos] ^= 1
                self.apk.write_bytes(broken)
                with self.assertRaises((ValueError, zipfile.BadZipFile)):
                    manifest(self.apk, '0.1.7', 8)
