#!/usr/bin/env python3
"""Extract a deterministic API signature inventory from pinned Chromium schema.

This is reference data for later binding generation. Inclusion does not confer
API availability, a permission, or a working implementation in CEM.
"""
import json
from pathlib import Path

SCHEMAS = Path(__file__).resolve().parents[1] / 'native/third_party/chromium/extensions/common/api'


def signature(value):
    return {name: (list(map(signature, part)) if name == 'choices' else signature(part) if name == 'items' else part)
            for name, part in value.items() if name in {'name', 'type', '$ref', 'optional', 'items', 'choices'}}


def functions(container):
    for method in container.get('functions', []):
        result = {'name': method['name'], 'parameters': list(map(signature, method.get('parameters', [])))}
        if 'returns' in method:
            result['returns'] = signature(method['returns'])
        if 'returns_async' in method:
            spec = method['returns_async']
            result['returnsAsync'] = {**signature(spec), 'parameters': list(map(signature, spec.get('parameters', [])))}
        yield result


def render():
    inventory = {}
    for namespace in ('runtime', 'storage'):
        text = (SCHEMAS / f'{namespace}.json').read_text(encoding='utf-8')
        # These two pinned files use only stand-alone `//` comments.
        schema, = json.loads('\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('//')))
        assert schema['namespace'] == namespace
        inventory[namespace] = {
            'functions': list(functions(schema)),
            'events': [event['name'] for event in schema.get('events', [])],
            'types': {kind['id']: list(functions(kind)) for kind in schema.get('types', []) if 'functions' in kind},
        }
    return json.dumps(inventory, sort_keys=True, indent=2)


if __name__ == '__main__':
    print(render())
