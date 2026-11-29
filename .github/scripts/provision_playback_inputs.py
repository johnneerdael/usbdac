#!/usr/bin/env python3
"""Create a verified, build-only specialist input stage for hosted CI."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
INPUTS = {
    "fluidsynth-cd8b576.tar.gz": ("https://codeload.github.com/FluidSynth/fluidsynth/tar.gz/cd8b576ae6d33b805378356e5b33ec9f9c5b2e1b", 2161902, "2a0ddb3563ae72830f0020923186e505260544031a285cc37699833eb9908813"),
    "gcem-012ae73.zip": ("https://codeload.github.com/kthohr/gcem/zip/012ae73c6d0a2cb09ffe86475f5c6fba3926e200", 163254, "28159274c54e9640354852e172d10d88eb159f4e7f2fea42edbcd20105ed3526"),
    "libgme-0.6.5-src.tar.gz": ("https://github.com/libgme/game-music-emu/releases/download/0.6.5/libgme-0.6.5-src.tar.gz", 347787, "a133f19278222136ba0d8c27b64a07987ba05fec9d2e6d293ccd8cabdd97ddbb"),
    "vgmstream-5bc6ae5.tar.gz": ("https://codeload.github.com/vgmstream/vgmstream/tar.gz/5bc6ae578876b1e75bec581c8eb264b2cc8a9c66", 8940455, "104b73e6c3bf1b815461e9a9047caccd6a71af5650178eab1e3281b0ee456bc2"),
    "MuseScore_General.sf2": ("https://ftp.osuosl.org/pub/musescore/soundfont/MuseScore_General/MuseScore_General.sf2", 215614036, "ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3"),
}


def verified(path, size, expected):
    if path.is_symlink() or not path.is_file() or path.stat().st_size != size:
        return False
    h = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest() == expected


def fetch(cache, name, spec):
    url, size, digest = spec
    target = cache / name
    if verified(target, size, digest):
        return target
    if target.is_symlink() or (target.exists() and not target.is_file()):
        raise RuntimeError(f"unsafe cache entry: {name}")
    for attempt in range(3):
        fd, temp_name = tempfile.mkstemp(prefix=".download-", dir=cache)
        temp = Path(temp_name)
        try:
            os.close(fd)
            subprocess.run(["curl", "--fail", "--location", "--silent", "--show-error", "--proto", "=https",
                            "--proto-redir", "=https", "--connect-timeout", "15", "--max-time", "300",
                            "--max-filesize", str(size), "--output", str(temp), url], check=True)
            if not verified(temp, size, digest):
                raise ValueError(f"input identity mismatch: {name}")
            os.replace(temp, target)
            return target
        except Exception:
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)
        finally:
            temp.unlink(missing_ok=True)
    raise RuntimeError(f"input unavailable: {name}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", required=True, type=Path)
    parser.add_argument("--stage", required=True, type=Path)
    args = parser.parse_args()
    cache = args.cache.absolute(); stage = args.stage.absolute()
    if any(ch in str(path) for path in (cache, stage) for ch in ('\n', '\r')):
        raise ValueError("input paths cannot contain newlines")
    cache.mkdir(parents=True, exist_ok=True)
    if cache.is_symlink() or stage.exists() or stage.is_symlink():
        raise RuntimeError("cache must be a directory and stage must be new")
    stage.parent.mkdir(parents=True, exist_ok=True)
    files = {name: fetch(cache, name, spec) for name, spec in INPUTS.items()}
    temp = Path(tempfile.mkdtemp(prefix=".usbdac-stage-", dir=stage.parent))
    try:
        specialist = temp / "specialist"
        for directory in (specialist / "inputs", specialist / "patches", specialist / "notices"):
            directory.mkdir(parents=True)
        for name in ("fluidsynth-cd8b576.tar.gz", "gcem-012ae73.zip", "MuseScore_General.sf2"):
            shutil.copyfile(files[name], specialist / "inputs" / name)
        shutil.copyfile(ROOT / "native/specialist-host/patches/0001-private-scoped-loader.patch", specialist / "patches/0001-private-scoped-loader.patch")
        for name in ("MuseScore_General_License.md", "MuseScore_General_Readme.md", "MuseScore_General_Changelog.md", "MuseScore_General_Sample_Sources.csv", "VERSION"):
            shutil.copyfile(ROOT / "native/specialist-host/notices" / name, specialist / "notices" / name)
        shutil.copyfile(ROOT / "native/specialist-host/data/inventory.json", specialist / "inventory.json")
        vgm = temp / "vgmstream-source"
        clean_env = dict(os.environ, PYTHONNOUSERSITE="1")
        clean_env.pop("PYTHONPATH", None)
        subprocess.run(["python3", str(ROOT / "native/vgmstream/prepare_source.py"), str(files["vgmstream-5bc6ae5.tar.gz"]), str(vgm)], check=True, env=clean_env)
        subprocess.run(["python3", str(ROOT / "native/vgmstream/verify_source.py"), str(files["vgmstream-5bc6ae5.tar.gz"]), str(vgm)], check=True, env=clean_env)
        os.rename(temp, stage)
    finally:
        if temp.exists():
            shutil.rmtree(temp)
    values = {"USBDAC_SPECIALIST_INPUTS": stage / "specialist", "USBDAC_GME_ARCHIVE": files["libgme-0.6.5-src.tar.gz"],
              "USBDAC_VGMSTREAM_ARCHIVE": files["vgmstream-5bc6ae5.tar.gz"], "USBDAC_VGMSTREAM_SOURCE": stage / "vgmstream-source"}
    output = os.environ.get("GITHUB_ENV")
    if output:
        with open(output, "a", encoding="utf-8") as env:
            for key, value in values.items():
                env.write(f"{key}={value}\n")
    for key, value in values.items():
        print(f"{key}={value}")


if __name__ == "__main__":
    main()
