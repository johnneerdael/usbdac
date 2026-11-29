/* SPDX-License-Identifier: GPL-3.0-only; scoped macOS host probe only. */
#ifndef USB_DAC_PATH_PROBE_H
#define USB_DAC_PATH_PROBE_H
void path_probe_begin(const char *real_path, const char *opaque_id);
void path_probe_end(void);
unsigned path_probe_fopen_count(void);
unsigned path_probe_stat_count(void);
#endif
