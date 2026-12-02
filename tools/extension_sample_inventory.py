#!/usr/bin/env python3
"""Inventory public CRX files as inert data; does not verify CRX or execute JS."""
import argparse
import hashlib
import json
import re
import struct
import zipfile
from pathlib import Path

MAX_CRX_BYTES = 64 * 1024 * 1024
MAX_MANIFEST_BYTES = 256 * 1024


def inventory(extension_id, path):
    if not re.fullmatch('[a-p]{32}', extension_id):
        raise ValueError('expected a Chrome Web Store extension ID')
    with path.open('rb') as stream:
        size = stream.seek(0, 2)
        if not 13 <= size <= MAX_CRX_BYTES:
            raise ValueError('sample CRX is outside the inventory size limit')
        stream.seek(0)
        magic, version, header_size = struct.unpack('<4sII', stream.read(12))
        if magic != b'Cr24' or version != 3 or not 0 < header_size <= min(1024 * 1024, size - 12):
            raise ValueError('invalid CRX3 header')
        stream.seek(0)
        package_hash = hashlib.file_digest(stream, 'sha256').hexdigest()
        with zipfile.ZipFile(stream) as archive:
            members = archive.infolist()
            manifests = [member for member in members if member.filename == 'manifest.json' and not member.is_dir()]
            if len(manifests) != 1 or manifests[0].file_size > MAX_MANIFEST_BYTES:
                raise ValueError('expected one bounded manifest.json')
            with archive.open(manifests[0]) as manifest_file:
                raw = manifest_file.read(MAX_MANIFEST_BYTES + 1)
            if len(raw) > MAX_MANIFEST_BYTES:
                raise ValueError('manifest exceeds the inventory limit')
            manifest = json.loads(raw)
    by_path = {entry.filename: entry.file_size for entry in members if not entry.is_dir()}
    rule_resources = manifest.get('declarative_net_request', {}).get('rule_resources', [])
    action = manifest.get('action', {})
    return {
        'extension_id': extension_id,
        'version': manifest['version'],
        'manifest_version': manifest['manifest_version'],
        'source': 'google-chrome-web-store-update2',
        'sha256': package_hash,
        'crx_bytes': size,
        'file_count': len(by_path),
        'zip_entries': len(members),
        'expanded_bytes': sum(entry.file_size for entry in members),
        'largest_entry_bytes': max(entry.file_size for entry in members),
        'declared_manifest_fields': sorted(manifest),
        'declared_permissions': sorted(manifest.get('permissions', [])),
        'declared_optional_permissions': sorted(manifest.get('optional_permissions', [])),
        'declared_host_permissions': sorted(manifest.get('host_permissions', [])),
        'declared_optional_host_permissions': sorted(manifest.get('optional_host_permissions', [])),
        'content_script_count': len(manifest.get('content_scripts', [])),
        'web_accessible_resource_groups': len(manifest.get('web_accessible_resources', [])),
        'declared_worker': manifest.get('background', {}).get('service_worker'),
        'declared_popup': action.get('default_popup'),
        'declared_options': manifest.get('options_ui', {}).get('page') or manifest.get('options_page'),
        'ruleset_count': len(rule_resources),
        'enabled_ruleset_count': sum(resource.get('enabled') is True for resource in rule_resources),
        'ruleset_bytes': sum(by_path.get(resource.get('path'), 0) for resource in rule_resources),
        'signature_verification': 'NOT_PERFORMED_BY_INVENTORY',
        'runtime_validation': 'NOT_PERFORMED',
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sample', nargs=3, action='append', metavar=('LABEL', 'ID', 'CRX'), required=True)
    args = parser.parse_args()
    samples = {}
    for label, extension_id, filename in args.sample:
        if not re.fullmatch('[a-z][a-z0-9-]{0,63}', label) or label in samples:
            parser.error('expected a unique sample label')
        try:
            samples[label] = inventory(extension_id, Path(filename))
        except (OSError, ValueError, TypeError, AttributeError, KeyError, struct.error, zipfile.BadZipFile) as error:
            parser.error(f'{label}: {error}')
    print(json.dumps({'schema': 'cem.extension-sample-inventory/1', 'samples': samples}, sort_keys=True, indent=2))


if __name__ == '__main__':
    main()
