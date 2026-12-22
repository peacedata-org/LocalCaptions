"""Index uncompressed model bytes in the final, signed universal APK."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import zipfile


LOCAL = struct.Struct('<4s2xHH4xIIIHH')


def manifest(apk: Path, version: str, code: int) -> dict:
    if not re.fullmatch(r'[0-9]+[.][0-9]+[.][0-9]+', version) or not 0 < code <= 2100000000:
        raise ValueError('Invalid release version')
    models = []
    with apk.open('rb') as raw, zipfile.ZipFile(raw) as archive:
        entries = sorted(archive.infolist(), key=lambda entry: entry.header_offset)
        seen = set()
        end = 0
        for entry in entries:
            name = entry.filename
            if name in seen or name != entry.orig_filename or entry.header_offset < end:
                raise ValueError(f'Duplicate, truncated or overlapping entry: {name}')
            seen.add(name)
            if not name.startswith('assets/models/') or not name.endswith(('.onnx', '.tflite', '.litert')):
                continue
            if not re.fullmatch(r'assets/models/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*', name):
                raise ValueError(f'Unsafe model path: {name}')
            raw.seek(entry.header_offset)
            magic, flags, method, crc, packed, size, n, extra = LOCAL.unpack(raw.read(LOCAL.size))
            if (magic != b'PK\x03\x04' or flags != entry.flag_bits or flags & ~0x800 or
                    method != zipfile.ZIP_STORED or method != entry.compress_type or
                    not size or not (packed == size == entry.compress_size == entry.file_size) or
                    crc != entry.CRC or raw.read(n) != name.encode('ascii')):
                raise ValueError(f'Expected matching STORED headers: {name}')
            # Alignment padding belongs to the local header, not the central directory.
            offset = raw.tell() + extra
            end = offset + size
            with archive.open(entry) as data:  # checks bounds, overlap and CRC on full read
                digest = hashlib.file_digest(data, 'sha256').hexdigest()
            models.append(dict(path=name, offset=offset, size=size, sha256=digest))
    if not models:
        raise ValueError('No model weights in APK')
    with apk.open('rb') as raw:
        digest = hashlib.file_digest(raw, 'sha256').hexdigest()
    return dict(schema=1, packageName='org.localcaptions', version=version, versionCode=code,
                size=apk.stat().st_size, sha256=digest, models=models)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('version')
    parser.add_argument('code', type=int)
    args = parser.parse_args()
    print(json.dumps(manifest(args.apk, args.version, args.code), separators=(',', ':')))
