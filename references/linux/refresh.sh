#!/usr/bin/env bash
# Replace this snapshot with the Linux USB audio sources at another commit.
#   references/linux/refresh.sh            # mainline master
#   references/linux/refresh.sh <commit>   # a specific commit
# Then update the commit and date in references/linux/README.md.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
rev="${1:-master}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

git clone --quiet --filter=blob:none --no-checkout https://github.com/torvalds/linux.git "$work/linux"
cd "$work/linux"
git sparse-checkout set --no-cone /sound/usb/ /include/linux/usb/audio.h /include/linux/usb/audio-v2.h \
  /include/linux/usb/audio-v3.h /include/uapi/linux/usb/audio.h /include/uapi/linux/usb/ch9.h \
  /COPYING /LICENSES/preferred/GPL-2.0 /LICENSES/exceptions/Linux-syscall-note
git checkout --quiet "$rev"

rm -rf "$here/sound" "$here/include" "$here/LICENSES" "$here/COPYING"
mkdir -p "$here/include/linux/usb" "$here/include/uapi/linux/usb" \
  "$here/LICENSES/preferred" "$here/LICENSES/exceptions"
cp -R sound "$here/"
cp include/linux/usb/audio.h include/linux/usb/audio-v2.h include/linux/usb/audio-v3.h "$here/include/linux/usb/"
cp include/uapi/linux/usb/audio.h include/uapi/linux/usb/ch9.h "$here/include/uapi/linux/usb/"
cp COPYING "$here/"
cp LICENSES/preferred/GPL-2.0 "$here/LICENSES/preferred/"
cp LICENSES/exceptions/Linux-syscall-note "$here/LICENSES/exceptions/"

git log -1 --format='snapshot: %H (%cd)'
