#!/usr/bin/env python3
"""Create an offline, immutable input stage from the accepted host receipt."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile

RECEIPT = '6768f40fbed7d16fc671d32ea40275741ac6e9eb3dc69ef3127a940658210c11'
FILES = {
    'inputs/fluidsynth-cd8b576.tar.gz': '2a0ddb3563ae72830f0020923186e505260544031a285cc37699833eb9908813',
    'inputs/gcem-012ae73.zip': '28159274c54e9640354852e172d10d88eb159f4e7f2fea42edbcd20105ed3526',
    'inputs/MuseScore_General.sf2': 'ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3',
    'midi/timeline.mid': '82d799d22b19b18ffcbcde14b22cae8eb0a6bac5b2ce67d357c281c9f7ca68f8',
    'midi/fractional.mid': 'ee6e30117979f4dceefeda132372374a565a1b3136778bf57c3d1333397ea52d',
    'midi/manifest.json': '2b1e98668c7d30f250decc018f6dcc656f4b8a4bbce08d900fa239ad4eb3a11a',
    'inventory.json': '2e55149fbfe9ab4cd3493a380669efda90f28cd7b88d56badade76936451ae07',
    'final-receipt.json': RECEIPT,
}

def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--retained', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    retained, output = args.retained.resolve(strict=True), args.output.absolute()
    if output.exists():
        raise SystemExit('output already exists; choose a fresh immutable stage')
    if digest(retained / 'final-receipt.json') != RECEIPT:
        raise SystemExit('receipt hash mismatch')
    receipt = json.loads((retained / 'final-receipt.json').read_text())
    host = Path(__file__).resolve().parent.parent / 'specialist-host'
    output.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(tempfile.mkdtemp(prefix=f'.{output.name}.', dir=output.parent))
    try:
        for name, expected in FILES.items():
            source, target = retained / name, tmp / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            if digest(target) != expected:
                raise ValueError(f'hash mismatch: {name}')
        if (tmp / 'inputs/MuseScore_General.sf2').stat().st_size != 215614036:
            raise ValueError('font size mismatch')
        for name, expected in receipt['host_source_hashes'].items():
            if not (name.startswith('notices/') or name == 'patches/0001-private-scoped-loader.patch'):
                continue
            source, target = host / name, tmp / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            if digest(target) != expected:
                raise ValueError(f'host input hash mismatch: {name}')
        (tmp / 'manifest.json').write_text(json.dumps({'format': 1, 'receipt_sha256': RECEIPT, 'files': FILES, 'host_source_hashes': receipt['host_source_hashes']}, indent=2) + '\n')
        os.rename(tmp, output)
    finally:
        if tmp.exists():
            shutil.rmtree(tmp)

if __name__ == '__main__':
    main()
