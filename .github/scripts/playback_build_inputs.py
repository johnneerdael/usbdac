"""Check source-bound inputs required by the selected-source sample and validator."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import shutil

ARCHIVES = {
    'native/ffmpeg/vendor/ffmpeg-9.1.tar.xz': '1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433',
    'native/usac/vendor/libxaac-2fbadd57.tar.gz': '9154b93812a11ea9352c609077fc0c276914dd1fbaf0173f0d859529763f8844',
    'native/wavpack/vendor/wavpack-5.9.0.tar.xz': 'b5291bc4e6d69ebbd3da3800c5bf4a70f19bb92679b23e09b3b612c1e648d1ff',
    'native/openmpt-host/vendor/libopenmpt-0.8.10+release.makefile.tar.gz': '95073a10d33d0ed4352f41b68edccb9636002d2626f9fd2e00b191fcaabdd876',
}
COMMON = (
    'native/ffmpeg/vendor/ffmpeg-9.1.tar.xz.asc',
    'native/ffmpeg/vendor/ffmpeg-devel.asc',
    'native/musepack/vendor/decoder/libmpcdec/mpc_decoder.c',
    'native/musepack/vendor/decoder/include/mpc/reader.h',
)
VALIDATOR = (
    'native/wavpack/corpus/manifest.json',
    'native/openmpt-host/corpus/manifest.json',
    'native/openmpt-host/tools/author_ordinary_mod.py',
    'android/media3-example/src/debug/assets/probe.mp3',
    'android/usbdac-formats-essential/src/test/resources/expanded/provenance.json',
    'android/usbdac-formats-essential/src/test/resources/expanded/native-cases.json',
)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--validator', action='store_true')
    args = parser.parse_args()
    patch_tool = shutil.which('gpatch') or shutil.which('patch')
    if not patch_tool:
        raise SystemExit('GNU patch 2.7.6 or 2.8 is required for the pinned libxaac source')
    version = subprocess.run([patch_tool, '--version'], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if version.returncode or version.stdout.splitlines()[:1] not in (['GNU patch 2.7.6'], ['GNU patch 2.8']):
        raise SystemExit('GNU patch 2.7.6 or 2.8 is required for the pinned libxaac source')
    sample_archives = ('native/ffmpeg/vendor/ffmpeg-9.1.tar.xz', 'native/usac/vendor/libxaac-2fbadd57.tar.gz')
    paths = COMMON + (tuple(ARCHIVES) + VALIDATOR if args.validator else sample_archives)
    for name in paths:
        path = Path(name)
        if path.is_symlink() or not path.is_file():
            raise SystemExit(f'Selected source lacks required playback build input: {name}')
        status = subprocess.run(['git', 'cat-file', '-e', f'HEAD:{name}'], stderr=subprocess.PIPE)
        if status.returncode:
            raise SystemExit(f'Playback build input is not committed in selected source: {name}')
        if name in ARCHIVES:
            h = hashlib.sha256()
            with path.open('rb') as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b''):
                    h.update(chunk)
            if h.hexdigest() != ARCHIVES[name]:
                raise SystemExit(f'Playback archive checksum mismatch: {name}')


if __name__ == '__main__':
    main()
