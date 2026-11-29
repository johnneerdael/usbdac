#!/usr/bin/env python3
"""Re-download the DSP reference sources at the commits in pins.json.

Usage: python3 references/dsp/refresh.py
Change a commit in pins.json first to move a reference forward, then
regenerate the test vectors with
crates/usbdac-profiles/scripts/reference/generate_reference_vectors.py.
"""

import json
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
RAW = {
    "github.com": "https://raw.githubusercontent.com/{path}/{commit}/{file}",
    "gitlab.freedesktop.org": "https://gitlab.freedesktop.org/{path}/-/raw/{commit}/{file}",
}


def main() -> None:
    pins = json.loads((HERE / "pins.json").read_text())
    for name, pin in pins.items():
        host, path = pin["repository"].removeprefix("https://").split("/", 1)
        for file in pin["files"]:
            url = RAW[host].format(path=path, commit=pin["commit"], file=file)
            target = HERE / name / file
            target.parent.mkdir(parents=True, exist_ok=True)
            with urllib.request.urlopen(url, timeout=60) as response:
                target.write_bytes(response.read())
            print(f"{name}/{file}")


if __name__ == "__main__":
    main()
