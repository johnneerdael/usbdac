#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
import hashlib
import json
import pathlib

root = pathlib.Path(__file__).resolve().parent.parent
repo = root.parent.parent
receipt = json.loads((root / 'source-receipts.json').read_text())
assert receipt['commit'] == '098655475befda11a1811fc6c0f4502f4b18d5ac'
assert len(receipt['files']) == 8
for item in receipt['files']:
    path = repo / item['local']
    data = path.read_bytes()
    assert hashlib.sha256(data).hexdigest() == item['sha256'], item['path']
    if item['license'] == 'GPL-2.0-or-later':
        assert b'SPDX-License-Identifier: GPL-2.0-or-later' in data and b'Team Kodi' in data
    else:
        assert b'2026 Nuvio' in data and b'either version 3 of the License' in data
print('Pinned upstream source hashes and original notices verified')
