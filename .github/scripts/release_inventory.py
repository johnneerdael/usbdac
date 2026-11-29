"""Authoritative, ordered standard release coordinates and payload paths."""

import json
from pathlib import Path

_inventory = json.loads(Path(__file__).with_suffix('.json').read_text())
if _inventory.get('schema') != 1:
    raise RuntimeError('Unknown release inventory schema')
MAVEN = tuple(_inventory['maven'])
CRATES = tuple(_inventory['crates'])
if len(MAVEN) != len(set(MAVEN)) or len(CRATES) != len(set(CRATES)):
    raise RuntimeError('Duplicate release inventory coordinate')
MAVEN_SUFFIXES = ('.aar', '.pom', '.module', '-sources.jar')


def coordinates(profile):
    if profile == 'driver':
        return ('usbdac', 'usbdac-media3'), ('usbdac-core',)
    if profile == 'standard':
        return MAVEN, CRATES
    raise ValueError(f'Unknown release profile: {profile}')


def required(version, profile='standard'):
    maven, crates = coordinates(profile)
    return {f'maven/dev/usbdac/{name}/{version}/{name}-{version}{suffix}'
            for name in maven for suffix in MAVEN_SUFFIXES} | {
        f'crates/{name}-{version}{suffix}' for name in crates
        for suffix in ('.crate', '.publish.json')
    } | {
        f'assets/usbdac-{version}-jniLibs.zip',
        'assets/device-compatibility-candidates.md', 'SHA256SUMS.txt',
    } | ({f'assets/usbdac-{version}-playback-{name}' for name in ('source.zip', 'inputs.zip', 'manifest.json')} | {f'assets/usbdac-{version}-resolution.json'}
         if profile == 'standard' else set())
