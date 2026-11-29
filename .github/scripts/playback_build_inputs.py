"""Check source-bound inputs required by the selected-source sample and validator."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import shutil
import importlib.util
import os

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

SPECIALIST_FILES = {
    'patches/0001-private-scoped-loader.patch': 'd287c8faf25c0280efd8c11b795c82ee76d10a3edcc79702f6a2ec5d04c0ef2d',
    'notices/MuseScore_General_License.md': '5ad8d737e13c7f01f5b9674872a82a92b4ba253603e8ed14b9db12293550b4b9',
    'notices/MuseScore_General_Readme.md': 'e4ee85d097cda49a7926ea73e59ea8b7bb90d6ad715f82d20c6bfddf5dcfeb4c',
    'notices/MuseScore_General_Changelog.md': '19fbda185cbe1492d2525b13ba882ad20fcdbbfa739622bc9edcaa899c46cdb4',
    'notices/MuseScore_General_Sample_Sources.csv': 'cbec757614fa47d2ba71a2f1276bf010918261d94987cfb678352e9755e9bdd4',
    'notices/VERSION': '1f930dd1f133c1f97a94fe3acb8db34372cf4c01ffdb2b3ff4ca72f9494121e9',
    'inventory.json': '2e55149fbfe9ab4cd3493a380669efda90f28cd7b88d56badade76936451ae07',
}


def check_standard_inputs():
    spec = importlib.util.spec_from_file_location('usbdac_provision', Path(__file__).with_name('provision_playback_inputs.py'))
    if spec is None or spec.loader is None:
        raise SystemExit('Missing Standard input verifier')
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    def required(name):
        value = os.environ.get(name, '')
        path = Path(value)
        if not value or not path.is_absolute() or path.is_symlink():
            raise SystemExit(f'Missing or unsafe Standard input: {name}')
        return path
    root = required('USBDAC_SPECIALIST_INPUTS')
    for name in ('fluidsynth-cd8b576.tar.gz', 'gcem-012ae73.zip', 'MuseScore_General.sf2'):
        _, size, digest = module.INPUTS[name]
        if not module.verified(root / 'inputs' / name, size, digest):
            raise SystemExit(f'Standard specialist input identity mismatch: {name}')
    for name, digest in SPECIALIST_FILES.items():
        path = root / name
        if path.is_symlink() or not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit(f'Standard specialist metadata identity mismatch: {name}')
    for env, name in (('USBDAC_GME_ARCHIVE', 'libgme-0.6.5-src.tar.gz'), ('USBDAC_VGMSTREAM_ARCHIVE', 'vgmstream-5bc6ae5.tar.gz')):
        _, size, digest = module.INPUTS[name]
        if not module.verified(required(env), size, digest):
            raise SystemExit(f'Standard archive identity mismatch: {env}')
    subprocess.run(['python3', 'native/vgmstream/verify_source.py', str(required('USBDAC_VGMSTREAM_ARCHIVE')),
                    str(required('USBDAC_VGMSTREAM_SOURCE'))], check=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--validator', action='store_true')
    args = parser.parse_args()
    sample = Path('android/media3-example/build.gradle.kts')
    standard = Path('android/usbdac-player/build.gradle.kts').is_file() and sample.is_file() and 'project(":usbdac-player")' in sample.read_text()
    if standard and not args.validator:
        check_standard_inputs()
    patch_tool = shutil.which('gpatch') or shutil.which('patch')
    if not patch_tool:
        raise SystemExit('GNU patch 2.7.6 or 2.8 is required for the pinned libxaac source')
    version = subprocess.run([patch_tool, '--version'], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if version.returncode or version.stdout.splitlines()[:1] not in (['GNU patch 2.7.6'], ['GNU patch 2.8']):
        raise SystemExit('GNU patch 2.7.6 or 2.8 is required for the pinned libxaac source')
    sample_archives = ('native/ffmpeg/vendor/ffmpeg-9.1.tar.xz', 'native/usac/vendor/libxaac-2fbadd57.tar.gz')
    paths = COMMON + (tuple(ARCHIVES) + VALIDATOR if args.validator else tuple(ARCHIVES) if standard else sample_archives)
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
