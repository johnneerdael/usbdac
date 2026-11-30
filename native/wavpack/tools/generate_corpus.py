#!/usr/bin/env python3
"""Generate original legal test media with a locally built pinned WavPack CLI.

Run only at the approved host checkpoint. The caller supplies the encoder built
from the verified release archive; this script records every invocation and hash.
"""
import argparse
import atexit
import hashlib
import json
import math
import pathlib
import struct
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument('--encoder', type=pathlib.Path, required=True)
parser.add_argument('--output', type=pathlib.Path, required=True)
args = parser.parse_args()
out = args.output.resolve()
if out.exists() and any(out.iterdir()):
    raise SystemExit(f"refusing nonempty corpus staging: {out}")
out.mkdir(parents=True, exist_ok=True)
encoder = args.encoder.resolve()
commands = []
completed = False
def record():
    manifest={'license':'Original synthetic samples created for this project; redistribution permitted under CC0-1.0.',
              'archive_sha256':'b5291bc4e6d69ebbd3da3800c5bf4a70f19bb92679b23e09b3b612c1e648d1ff',
              'upstream_revision':'5803634a030e2a11dba602ba057b89cc34486c67',
              'encoder_sha256':hashlib.sha256(encoder.read_bytes()).hexdigest(), 'completed':completed,
              'commands':commands, 'files':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(out.iterdir()) if p.is_file() and p.name!='manifest.json'}}
    (out / 'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
atexit.register(record)

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def run(argv):
    p = subprocess.run([str(x) for x in argv], capture_output=True, text=True)
    commands.append({'argv': [str(x) for x in argv], 'exit': p.returncode,
                     'stdout': p.stdout, 'stderr': p.stderr})
    if p.returncode:
        raise RuntimeError(f'encoder failed ({p.returncode}): {argv}')

def wav(name, bits, alternate=False, floating=False):
    raw = bytearray()
    normalized = bytearray()
    for frame in range(4096):
        for channel in range(2):
            if floating:
                x = math.sin(frame * (3 + channel) * 0.017) * 0.79
                if frame % 512 == 0:
                    x = 0.875 if channel == 0 else -0.875
                elif frame in (1023, 2048, 4095):
                    x = [-0.0, 0.875, -0.75, 0.5][(frame // 1023) % 4]
                b = struct.pack('<f', x)
                if alternate and frame % 512 != 0 and frame not in (1023, 2048, 4095):
                    b = struct.pack('<I', struct.unpack('<I', b)[0] ^ 1)
                raw.extend(b); normalized.extend(b)
            else:
                mask = (1 << bits) - 1
                value = ((frame * (7919 + 200 * channel) + channel * 4567) ^ (frame * 131) ^ int(alternate)) & mask
                if frame % 512 == 0:
                    value = 1 << (bits - 2)
                elif frame in (1023, 2048, 4095):
                    value = (mask if (channel + frame // 1023) % 2 else 1)
                raw.extend(value.to_bytes(bits // 8, 'little'))
                normalized.extend(((value << (32 - bits)) & 0xffffffff).to_bytes(4, 'little'))
    fmt = struct.pack('<HHIIHH', 3 if floating else 1, 2, 48000,
                      48000 * 2 * (bits // 8), 2 * (bits // 8), bits)
    body = b'WAVEfmt ' + struct.pack('<I', len(fmt)) + fmt + b'data' + struct.pack('<I', len(raw)) + raw
    path = out / f'{name}.wav'
    path.write_bytes(b'RIFF' + struct.pack('<I', len(body)) + body)
    (out / f'{name}.s32').write_bytes(normalized)
    return path

def blocks(path):
    data = path.read_bytes(); pos = 0; result = []
    while pos + 32 <= len(data) and data[pos:pos+4] == b'wvpk':
        size = struct.unpack_from('<I', data, pos + 4)[0] + 8
        if size < 32 or pos + size > len(data):
            raise RuntimeError('invalid encoded block extent')
        result.append((pos, size, struct.unpack_from('<III', data, pos+16)))
        pos += size
    if pos != len(data):
        raise RuntimeError('encoder produced non-block trailing data')
    return result

for bits in (16, 24, 32):
    for alternate in (False, True):
        name = f'i{bits}' + ('-alternate' if alternate else '')
        source = wav(name, bits, alternate)
        run([encoder, '--no-threads', '--blocksize=512', '-b4', '-c', source, '-o', out / f'{name}.wv'])
        if not alternate:
            run([encoder, '--no-threads', '--blocksize=512', source, '-o', out / f'{name}-pure.wv'])
for alternate in (False, True):
    name = 'f32' + ('-alternate' if alternate else '')
    source = wav(name, 32, alternate, True)
    run([encoder, '--no-threads', '--blocksize=512', '-b4', '-c', source, '-o', out / f'{name}.wv'])
    if not alternate:
        run([encoder, '--no-threads', '--blocksize=512', source, '-o', out / f'{name}-pure.wv'])
for name in ('i16', 'i24', 'i32', 'f32'):
    main, alt = blocks(out / f'{name}.wv'), blocks(out / f'{name}-alternate.wv')
    corr, other = blocks(out / f'{name}.wvc'), blocks(out / f'{name}-alternate.wvc')
    if len(corr)<3 or [b[2] for b in main] != [b[2] for b in alt] or [b[2] for b in corr] != [b[2] for b in other]:
        raise RuntimeError(f'{name}: alternate pair geometry differs or insufficient late groups')
    data = bytearray((out / f'{name}.wvc').read_bytes())
    pos, size, _ = corr[-2]; cursor=pos+32; limit=pos+size; damaged=None
    while cursor+2<=limit:
        ident=data[cursor]; words=data[cursor+1]; header=2
        if ident & 0x80:
            words+=data[cursor+2]*256+data[cursor+3]*65536; header=4
        length=words*2
        if ident & 0x3f == 0x0b and length>=8:
            damaged=cursor+header+length//2; break
        cursor+=header+length
    if damaged is None: raise RuntimeError(f'{name}: no late correction payload')
    data[damaged] ^= 0x40
    (out / f'{name}-late-corrupt.wvc').write_bytes(data)
    original=(out / f'{name}.wvc').read_bytes()
    (out / f'{name}-truncated-first.wvc').write_bytes(original[:max(32,corr[0][1]-1)])
    (out / f'{name}-truncated-last.wvc').write_bytes(original[:-1])
    commands.append({'case':name, 'late_corruption_offset':damaged,
                     'affected_group':len(corr)-2, 'affected_start':corr[-2][2][0], 'affected_correction_offset':pos})
completed = True
