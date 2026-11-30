#!/usr/bin/env python3
"""Verify the retained pre-encode binding, then run one bounded host probe."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

binary, feature, binding, result_path = map(Path, sys.argv[1:])


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


checks = {
    feature / "dst-features-2ch-6ch.iso": "2ce2ae1410533724474e5781c6f0648761b32fc73bc1cbe5ac015291006cf48f",
    feature / "stereo-frame-0.dst": "433dab709792fff1d231b1c1b094e819b9c585c9e1e659ea2d662d1f5ae9d7b3",
    binding / "reencoded.dst": "433dab709792fff1d231b1c1b094e819b9c585c9e1e659ea2d662d1f5ae9d7b3",
    binding / "original-pre-encode.bin": "84f3ba12332463d8e0100d68fc6da9a6024c6f381a40ec14cf478408319aea9a",
    binding / "tests/dstenc.py": "0bebf609f4d8b8f915f2c1640c675402b867223f020a94214c20f93c00ecf025",
    binding / "tests/native/dstenc.c": "0dc21ce2ac41efa6ff9a5b9c884d06a43d3177cb2111562038019bf8ad572333",
    binding / "tests/test_dst_full.py": "bac3d65e1c1b455322f42737ca310ac0641958bbd2efbe7098713ce91dc04894",
    binding / "binding_diagnostic.py": "ab845603f38cbca605935724b76e29325a9412bee5bcbe324e8c7c28742bc957",
    binding / "build/dstenc.so": "f2f225ca062e3ce5476c8a9cf0e80855e099e6dffeb4581e5d03515fe428f7b2",
    binding / "pre-encode.json": "479cb1e3e106a50c9e1bafe540963a2b8f4e2bddab5c847d70311c99fee277ba",
    binding / "binding-result.json": "47c7913753db8df4adde9b60d9e9944cc1f9f3d810eb7a2b484e46b50d628390",
    binding / "environment-receipt.json": "00b081a4670e30ddc4dc2e3f7c3f4ca67acd5b09239ab5ebe77780390f2fb7de",
}
result = {"status": "inconclusive", "scope": "one stereo coded DST frame; no seek, Android, physical or broad DST qualification",
          "checks": {}, "diagnostic_timeout_seconds": 60}
try:
    for path, expected in checks.items():
        actual = digest(path)
        result["checks"][str(path)] = actual
        if actual != expected:
            raise ValueError(f"hash mismatch: {path}")
    evidence = json.loads((binding / "binding-result.json").read_text())
    environment = json.loads((binding / "environment-receipt.json").read_text())
    if not (evidence["exact_binding"] and evidence["packet_coded"] and not evidence["fallback"] and
            evidence["pre_encode"]["original_written_before_encoding"] and
            evidence["pre_encode"]["decoder_imported"] is False and environment["generator_returncode"] == 0):
        raise ValueError("pre-encode binding evidence incomplete")
    if (feature / "stereo-frame-0.dst").read_bytes() != (binding / "reencoded.dst").read_bytes():
        raise ValueError("stored packet differs from re-encoding")
    result["binding_result_sha256"] = digest(binding / "binding-result.json")
    result["environment_receipt_sha256"] = digest(binding / "environment-receipt.json")
    result["generator_warnings"] = environment.get("generator_stderr", "")
    cmd = [str(binary), str(feature / "dst-features-2ch-6ch.iso"),
           str(feature / "stereo-frame-0.dst"), str(binding / "original-pre-encode.bin")]
    run = subprocess.run(cmd, text=True, capture_output=True, timeout=60, check=False)
    result.update(command=cmd, returncode=run.returncode, stdout=run.stdout, stderr=run.stderr,
                  status="passed" if run.returncode == 0 else "failed")
except subprocess.TimeoutExpired:
    result["status"] = "bounded_timeout"
except (OSError, ValueError, KeyError, json.JSONDecodeError) as error:
    result["error"] = str(error)
result_path.write_text(json.dumps(result, indent=2) + "\n")
print(json.dumps(result, indent=2))
sys.exit(0 if result["status"] == "passed" else 1)
