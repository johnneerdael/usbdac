# WavPack host proof

The standalone host batch was built and exercised against generated integer and float pairs, including correction failure paths. Evidence is retained under `/Users/jneerdael/.codex/artifacts/android-usbdac/wavpack-4a-host-20261128/`. It is not Android integration or a supported player format. The retained official 5.9.0 archive is the only durable upstream source; CMake verifies its pinned SHA-256 and extracts it into the build directory. `source-receipt.json` records the file-by-file comparison to the pinned upstream revision. The digest establishes content integrity, not signature authenticity; no signature was verified. The upstream BSD license is reproduced in `NOTICE` and in the archive. Project-owned code is GPL-3.0-only.

The first host API deliberately accepts only stable regular-file leases and explicitly preidentified test pairs. Its caller supplies a trusted expected SHA-256 for each lease and a verifier that consumes those same open handles. The optional `wavpack_host_sha` target uses the locally available OpenSSL Crypto for this host proof only; CMake reports the detected version and library path. The shared decoder bridge does not depend on OpenSSL. A future Android source owner must provide its approved association and stability mechanism; whole-file hashing is not prescribed as Android playback admission.

The constrained inventory refuses metadata-only blocks, trailing tags, unknown totals, DSD and multistream groups as an unqualified profile. It does not claim that matching coding geometry proves intended pair association. Complete-group staging and seeking to group starts were checked for this constrained host corpus. The observer records each group verdict before publication; I/O counters and bridge-owned allocation figures exclude libwavpack internal allocations, allocator overhead and process peak memory. The caller retains its atomic generation token and permits only one owner worker to touch a context; cancellation changes the token and does not close live handles. A returned output pointer is borrowed until the next bridge operation or close.

The following commands are intended for the approved checkpoint, with disposable paths outside the repository. Capture the complete configure/build output, including the OpenSSL version and encoder configuration. Do not install dependencies automatically if configuration fails.

```sh
cmake -S native/wavpack -B /tmp/usbdac-wavpack-host -DBUILD_TESTING=ON
cmake --build /tmp/usbdac-wavpack-host
ctest --test-dir /tmp/usbdac-wavpack-host --output-on-failure
sh native/wavpack/tools/build_encoder.sh native/wavpack/vendor/wavpack-5.9.0.tar.xz /tmp/usbdac-wavpack-encoder
python3 native/wavpack/tools/generate_corpus.py --encoder /tmp/usbdac-wavpack-encoder/build/wavpack --output /tmp/usbdac-wavpack-corpus
python3 native/wavpack/tools/run_cases.py --case-exe /tmp/usbdac-wavpack-host/wavpack_bridge_case --corpus /tmp/usbdac-wavpack-corpus --receipt /tmp/usbdac-wavpack-cases.json
```

The generated originals are synthetic and carry a CC0-1.0 redistribution declaration in the corpus receipt. The generator records encoder hash, full commands, return codes, asset hashes, and corruption location. The case receipt records each case's exact command, exit and publication ledger, including failures. A passing host proof would not establish Android, DSD, SACD, HDMI or physical DAC behavior.
