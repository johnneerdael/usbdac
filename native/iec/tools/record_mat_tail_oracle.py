#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Bind a local FFmpeg 9.1 host build and capability receipt to the verified project source."""
import hashlib
import json
import os
import pathlib
import re
import subprocess
import sys
import tarfile
import tempfile

if len(sys.argv) != 2:
    raise SystemExit('usage: record_oracle.py /absolute/path/to/ffmpeg-build-root')
out = pathlib.Path(sys.argv[1]).resolve(strict=True)
root = pathlib.Path(__file__).resolve().parent.parent
vendor = root.parent / 'ffmpeg/vendor'
archive = vendor / 'ffmpeg-9.1.tar.xz'
expected = '1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433'
def sha(data): return hashlib.sha256(data).hexdigest()
if sha(archive.read_bytes()) != expected:
    raise SystemExit('FFmpeg source archive hash mismatch')
with tempfile.TemporaryDirectory(prefix='usbdac-iec-signature-') as keydir:
    os.chmod(keydir, 0o700)
    env = dict(os.environ, GNUPGHOME=keydir)
    subprocess.run(['gpg', '--batch', '--import', str(vendor / 'ffmpeg-devel.asc')], env=env, check=True, stdout=subprocess.DEVNULL)
    result = subprocess.run(['gpg', '--batch', '--status-fd', '1', '--verify', str(archive) + '.asc', str(archive)], env=env, check=True, capture_output=True, text=True)
    if '[GNUPG:] VALIDSIG FCF986EA15E6E293A5644F10B4322F04D67658D8 ' not in result.stdout:
        raise SystemExit('FFmpeg signature fingerprint mismatch')
# Verify the relevant source files actually used by this build against the signed archive.
files = ['configure', 'libavformat/spdifenc.c', 'libavcodec/ac3enc.c',  'libavcodec/eac3enc.c', 'libavcodec/mlpenc.c', 'libavcodec/mlp_parser.c', 'libavcodec/mlp_parse.c', 'libavcodec/mlp.h']
source_files = {}
with tarfile.open(archive, 'r:xz') as tar:
    for name in files:
        member = tar.extractfile('ffmpeg-9.1/' + name)
        if member is None:
            raise SystemExit('missing source: ' + name)
        expected_hash = sha(member.read())
        actual_hash = sha((out / 'source' / name).read_bytes())
        if name == 'libavformat/spdifenc.c':
            if expected_hash != 'ef40f67ffc004a7e4174159afa22f8686165db4c1601c32cb44ab87514f0509b' or actual_hash != '3c34d120902054e34287a4b842caaac048a28e4c6571f5644c9dbbcdf0328d1d':
                raise SystemExit('MAT-only patched spdifenc identity mismatch')
        elif actual_hash != expected_hash:
            raise SystemExit('build source differs from verified archive: ' + name)
        source_files[name] = {'signed_archive_sha256':expected_hash,'built_source_sha256':actual_hash}
exe = out / 'build/ffmpeg_g'
config = out / 'build/ffbuild/config.mak'
version = subprocess.check_output([str(exe), '-version'], text=True)
if not version.startswith('ffmpeg version 9.1'):
    raise SystemExit('build executable is not FFmpeg 9.1')
checks = {}
for option, required in [('-encoders', ['ac3', 'eac3', 'truehd', 'mlp', 'pcm_s16le']), ('-decoders', ['pcm_s16le', 'truehd', 'mlp']),
                         ('-demuxers', ['s16le', 'ac3', 'eac3', 'truehd', 'mlp']), ('-muxers', ['spdif', 'truehd', 'mlp', 's16le'])]:
    text = subprocess.check_output([str(exe), '-hide_banner', option], text=True)
    for name in required:
        if not re.search(r'^\s*[A-Z.]{1,6}\s+' + re.escape(name) + r'(?:\s|,|$)', text, re.MULTILINE):
            raise SystemExit(f'missing {option} capability: {name}')
    checks[option] = required
probe = out / 'build/ffprobe_g'
probe_version = subprocess.check_output([str(probe), '-version'], text=True)
if not probe_version.startswith('ffprobe version 9.1'):
    raise SystemExit('build ffprobe is not FFmpeg 9.1')
receipt = {'proposal': 'FFmpeg PR24424 patch4; spdifenc-only, prior DTS patches excluded', 'proposal_patch_sha256': '07c32362a2859bd730c9172d0bdb2a47dbe48109b7fdea4ff3c4e24a87f24dad', 'filtered_diff_sha256': '10babc8d4622b0be258306e5c5fcb05c2c49a2f24b8d0c73d31974dce5d54b76', 'ffprobe_executable': str(probe), 'ffprobe_sha256': sha(probe.read_bytes()), 'schema': 1, 'source_archive_sha256': expected, 'source_release': '9.1',
           'verified_signing_fingerprint': 'FCF986EA15E6E293A5644F10B4322F04D67658D8',
           'verified_source_files': source_files, 'ffmpeg_executable': str(exe), 'ffmpeg_sha256': sha(exe.read_bytes()),
           'version': version, 'build_configuration': subprocess.check_output([str(exe), '-buildconf'], text=True),
           'config_mak_sha256': sha(config.read_bytes()), 'capabilities': checks,
           'limitation': 'Receipt binds observed signed source, selected build files and executable; it is not a hermetic build attestation.'}
(out / 'mat-tail-oracle-build-receipt.json').write_text(json.dumps(receipt, indent=2, sort_keys=True) + '\n')
print('Verified FFmpeg source, executable and required capabilities')
