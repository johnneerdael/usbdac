#!/usr/bin/env bash
# Download the USB-IF Audio Device Class specifications, verify them against
# the pinned SHA-256 hashes in MANIFEST.tsv, and convert each PDF to text with
# `pdftotext -layout` under references/usb-if/text/.
#
# The PDFs are licensed by USB-IF for internal use only, so neither the PDFs
# nor the extracted text are committed: this script recreates them locally.
# Grounding reports cite the text files by name and line number; those line
# numbers hold for the pinned documents and the pdftotext version recorded in
# text/PDFTOTEXT_VERSION.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cache="$here/.cache"
text="$here/text"
manifest="$here/MANIFEST.tsv"

command -v curl >/dev/null || { echo "curl is required" >&2; exit 1; }
command -v unzip >/dev/null || { echo "unzip is required" >&2; exit 1; }
command -v pdftotext >/dev/null || { echo "pdftotext (poppler) is required" >&2; exit 1; }
if command -v sha256sum >/dev/null; then sha() { sha256sum "$1" | cut -d' ' -f1; }
else sha() { shasum -a 256 "$1" | cut -d' ' -f1; }; fi

mkdir -p "$cache/download" "$cache/extract" "$text"

# Download and verify every archive or PDF named in the manifest.
grep -v '^#' "$manifest" | awk -F'\t' 'NF >= 3 && $1 == "download" { print $2 "\t" $3 "\t" $4 }' |
while IFS=$'\t' read -r name hash url; do
  dest="$cache/download/$name"
  if [[ ! -f "$dest" || "$(sha "$dest")" != "$hash" ]]; then
    echo "fetching $name"
    curl -fsSL -A 'Mozilla/5.0' -o "$dest.part" "$url"
    mv "$dest.part" "$dest"
  fi
  actual="$(sha "$dest")"
  if [[ "$actual" != "$hash" ]]; then
    echo "hash mismatch for $name: expected $hash, got $actual" >&2
    exit 1
  fi
  case "$name" in
    *.zip) unzip -oq "$dest" -d "$cache/extract/${name%.zip}" ;;
    *.pdf) cp "$dest" "$cache/extract/$name" ;;
  esac
done

# Convert each pinned PDF to its stable text name.
grep -v '^#' "$manifest" | awk -F'\t' '$1 == "text" { print $2 "\t" $3 }' |
while IFS=$'\t' read -r out pdf; do
  src="$cache/extract/$pdf"
  [[ -f "$src" ]] || { echo "missing extracted PDF: $pdf" >&2; exit 1; }
  pdftotext -layout "$src" "$text/$out"
done

pdftotext -v 2>&1 | head -1 > "$text/PDFTOTEXT_VERSION"

# Line-number citations hold only when the text matches the pinned hashes.
# Another pdftotext version can lay pages out differently; warn, don't fail.
mismatch=0
while read -r hash out; do
  if [[ "$(sha "$text/$out")" != "$hash" ]]; then
    echo "warning: $out differs from text.sha256; cited line numbers may be off" >&2
    mismatch=1
  fi
done < "$here/text.sha256"
[[ $mismatch -eq 0 ]] && echo "extracted text matches text.sha256 (pinned with $(cat "$here/text.sha256.tool"))"

echo "USB-IF spec text written to $text"
ls -1 "$text"
