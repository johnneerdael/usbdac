# USB-IF Audio Device Class specifications

The PDFs say "A LICENSE IS HEREBY GRANTED TO REPRODUCE THIS SPECIFICATION FOR
INTERNAL USE ONLY". This repository is public, so the PDFs and their text are
not committed. `fetch.sh` downloads them from usb.org, checks them against the
pinned hashes and writes text copies to `text/` (gitignored).

```sh
references/usb-if/fetch.sh   # needs curl, unzip and pdftotext (poppler)
```

| Text file | Document |
|---|---|
| `uac1_audio10.txt` | Device Class Definition for Audio Devices 1.0 |
| `uac1_frmts10.txt` | Audio Data Formats 1.0 |
| `uac1_termt10.txt` | Audio Terminal Types 1.0 |
| `uac2_audio20.txt` | Device Class Definition for Audio Devices 2.0 |
| `uac2_frmts20.txt` | Audio Data Formats 2.0 |
| `uac2_termt20.txt` | Audio Terminal Types 2.0 |
| `uac3_audio30.txt` | Device Class Definition for Audio Devices 3.0 |
| `uac3_badd30.txt` | Basic Audio Device Definition 3.0 |
| `uac3_frmts30.txt` | Audio Data Formats 3.0 |
| `uac3_termt30.txt` | Audio Terminal Types 3.0 |

## Pinning

- `MANIFEST.tsv`: each download's URL and SHA-256, and which PDF becomes
  which text file. `fetch.sh` stops if a download's hash differs.
- `text.sha256`: the hashes of the extracted text. Reports cite line numbers
  in these files, and the numbers hold when the hashes match. `fetch.sh`
  warns when they don't (usually a different `pdftotext` version, see
  `text.sha256.tool`). Section numbers in citations stay valid either way.

The downloads were fetched from usb.org on 2026-11-28.
