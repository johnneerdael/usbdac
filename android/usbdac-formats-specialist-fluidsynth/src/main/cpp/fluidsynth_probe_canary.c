/* SPDX-License-Identifier: GPL-3.0-only. Linked only into test probe DSOs. */
#define _FILE_OFFSET_BITS 64
#define _POSIX_C_SOURCE 200809L
#include <fluidsynth.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include "sf2_borrowed.h"

static const char *const path = "/proc/self/stat";
static atomic_int path_calls;
FILE *__real_fopen(const char *, const char *);
int __real_open(const char *, int, ...);
int __real_stat(const char *, struct stat *);
FILE *__wrap_fopen(const char *name, const char *mode) {
    if (name && !strcmp(name,path)) atomic_fetch_add(&path_calls,1);
    return __real_fopen(name,mode);
}
int __wrap_open(const char *name, int flags, ...) {
    if (name && !strcmp(name,path)) atomic_fetch_add(&path_calls,1);
    if (flags & O_CREAT) {
        va_list ap; va_start(ap,flags); mode_t mode = (mode_t)va_arg(ap,int); va_end(ap);
        return __real_open(name,flags,mode);
    }
    return __real_open(name,flags);
}
int __wrap_stat(const char *name, struct stat *out) {
    if (name && !strcmp(name,path)) atomic_fetch_add(&path_calls,1);
    return __real_stat(name,out);
}
/* Bit 1: real readable-path canary was intercepted. Bit 2: sfload reached
 * a wrapped path operation. Private result must be 1; stock result must be 3. */
int fluid_probe_canary(int fd, int64_t base, int64_t length) {
    atomic_store(&path_calls,0);
    FILE *file = fopen(path,"rb");
    if (!file) return 0;
    fclose(file);
    int result = atomic_load(&path_calls) ? 1 : 0;
    atomic_store(&path_calls,0);
    struct stat identity;
    atomic_uint_fast64_t epoch;
    atomic_init(&epoch,1);
    sf2_borrowed owner;
    if (fstat(fd,&identity) || !sf2_borrowed_init(&owner,fd,base,length,&identity,&epoch,1,1)) return 0;
    fluid_settings_t *settings = new_fluid_settings();
    fluid_synth_t *synth = settings ? new_fluid_synth(settings) : NULL;
    if (!synth || !sf2_borrowed_install(&owner,settings,synth)) result = 0;
    else {
        /* No TLS owner: the sole callback loader rejects this readable name. */
        (void)fluid_synth_sfload(synth,path,1);
        if (atomic_load(&path_calls)) result |= 2;
    }
    if (synth) delete_fluid_synth(synth);
    if (settings) delete_fluid_settings(settings);
    return sf2_borrowed_callbacks_quiescent(&owner) ? result : 0;
}
