#!/usr/bin/env python3
"""Wrap the existing storage fixture in a locally signed CRX3 (never a store proof).

Requires OpenSSL in PATH. Supplying a scratch RSA test key keeps the developer
ID stable across invocations; without one, a throwaway key is used.
"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import struct
import subprocess
import tempfile
import zipfile


def varint(value):
    encoded = bytearray()
    while value >= 0x80:
        encoded.append((value & 0x7f) | 0x80)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def field(number, data):
    return varint((number << 3) | 2) + varint(len(data)) + data


def openssl(*args, data=None):
    return subprocess.run(['openssl', *args], input=data, check=True, stdout=subprocess.PIPE).stdout


def make_fixture(key, version):
    fixture = Path(__file__).resolve().parent / 'fixtures' / 'extension-storage'
    manifest = json.loads((fixture / 'manifest.json').read_text(encoding='utf-8'))
    manifest['name'] = 'CEM Signed Storage Fixture'
    manifest['version'] = version
    archive = io.BytesIO()
    with zipfile.ZipFile(archive, 'w', compression=zipfile.ZIP_DEFLATED) as out:
        out.writestr('manifest.json', json.dumps(manifest))
        out.writestr('content.js', (fixture / 'content.js').read_bytes())
    payload = archive.getvalue()
    public_key = openssl('pkey', '-in', str(key), '-pubout', '-outform', 'DER')
    identity = hashlib.sha256(public_key).digest()[:16]
    signed_header = field(1, identity)
    signed_bytes = b'CRX3 SignedData\x00' + struct.pack('<I', len(signed_header)) + signed_header + payload
    signature = openssl('dgst', '-sha256', '-sign', str(key), data=signed_bytes)
    header = field(2, field(1, public_key) + field(2, signature)) + field(10000, signed_header)
    extension_id = identity.hex().translate(str.maketrans('0123456789abcdef', 'abcdefghijklmnop'))
    return extension_id, b'Cr24' + struct.pack('<II', 3, len(header)) + header + payload


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('--key', type=Path, help='existing scratch RSA key; do not use a real signing key')
    parser.add_argument('--version', default='1.0')
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        key = args.key
        if key is None:
            key = Path(tmp) / 'fixture-key.pem'
            openssl('genpkey', '-algorithm', 'RSA', '-pkeyopt', 'rsa_keygen_bits:2048', '-quiet', '-out', str(key))
        extension_id, contents = make_fixture(key, args.version)
    with args.output.open('xb') as out:
        out.write(contents)
    print(extension_id)


if __name__ == '__main__':
    main()
