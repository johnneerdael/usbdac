#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
import hashlib
import json
import pathlib

root=pathlib.Path(__file__).resolve().parent.parent
repo=root.parent.parent
receipt=json.loads((root/'mat-source-receipts.json').read_text())
assert receipt['nexio_commit']=='098655475befda11a1811fc6c0f4502f4b18d5ac'
assert len(receipt['files'])==8
for item in receipt['files']:
    data=(repo/item['local']).read_bytes()
    assert hashlib.sha256(data).hexdigest()==item['sha256'], item['path']
    if item['license']=='GPL-2.0-or-later': assert b'SPDX-License-Identifier: GPL-2.0-or-later' in data and b'Team Kodi' in data
    elif item['license']=='GPL-3.0-or-later': assert b'2026 Nuvio' in data and b'either version 3 of the License' in data
    else: assert b'Lesser General Public' in data and b'Anssi Hannula' in data
proposal=receipt['finite_tail_proposal']
patch=(repo/proposal['patch4_local']).read_bytes()
assert len(patch)==proposal['patch4_bytes'] and hashlib.sha256(patch).hexdigest()==proposal['patch4_sha256']
assert b'Signed-off-by: piotrasd' in patch and b'[PATCH 4/4]' in patch
filtered=(repo/proposal['filtered_diff']).read_bytes()
assert hashlib.sha256(filtered).hexdigest()==proposal['filtered_diff_sha256']
assert filtered.count(b'+++ b/libavformat/spdifenc.c')==1 and b'diff --git' not in filtered
print('Pinned MAT sources, original notices and exact patch4 receipt verified')
