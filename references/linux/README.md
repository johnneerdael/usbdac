# Linux USB audio reference snapshot

The ALSA USB audio driver that usbdac is compared against.

- **Tree:** https://github.com/torvalds/linux (mainline `master`)
- **Commit:** `7cd8495c0f16275c4f9abe1cef09a7b5fcd6d046`
- **Commit date:** 2026-11-27 18:56:58 -0800
- **Captured:** 2026-11-28

## Contents

| Path | Upstream path |
|---|---|
| `sound/usb/` | `sound/usb/` (the whole directory, vendor drivers included) |
| `include/linux/usb/audio.h`, `audio-v2.h`, `audio-v3.h` | same |
| `include/uapi/linux/usb/audio.h`, `ch9.h` | same |
| `COPYING`, `LICENSES/preferred/GPL-2.0`, `LICENSES/exceptions/Linux-syscall-note` | the licence texts these files' SPDX headers name |

The files are unmodified. Each keeps its own SPDX header (GPL-2.0, GPL-2.0-only,
GPL-2.0-or-later, or GPL-2.0 WITH Linux-syscall-note for the uapi headers).
They are not built or linked into usbdac.

## Refreshing

```sh
references/linux/refresh.sh            # current master
references/linux/refresh.sh <commit>   # a specific commit
```

Then update the commit and dates above. Earlier reports cite the old commit;
`git log -- references/linux` finds the snapshot a report used.
