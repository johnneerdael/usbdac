#include "host_io.h"
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

typedef struct { char name[256]; vgm_source_member source; } member;
struct vgm_source_set {
    atomic_uint refs;
    atomic_int cancelled;
    atomic_int last_error;
    atomic_uint error_member;
    atomic_uint_fast64_t error_serial;
    pthread_mutex_t lock;
    int closing;
    unsigned live, attempts, denied, limited;
    size_t count;
    uint64_t generation;
    member items[16];
};
struct vgm_source_lease { vgm_source_set *set; size_t index; };
static _Thread_local uint64_t thread_errors;

/* Case-sensitive ASCII namespace; reject non-ASCII rather than guessing a
 * Unicode normalization/case-fold policy. Resolve dot segments inside root. */
static int canonical(const char *parent, const char *name, char out[256]) {
    char joined[512]; size_t n = 0, starts[128], depth = 0;
    if (!name || !memchr(name, 0, 256) || !*name || *name == '/' || *name == '\\') return 0;
    for (const unsigned char *p = (const unsigned char *)name; *p; p++)
        if (*p < 32 || *p > 126 || *p == ':') return 0;
    if (parent) {
        const char *slash = strrchr(parent, '/');
        size_t prefix = slash ? (size_t)(slash - parent + 1) : 0;
        if (prefix && strncmp(name, parent, prefix) != 0) {
            memcpy(joined, parent, prefix); n = prefix;
        }
    }
    size_t len = strlen(name);
    if (n + len >= sizeof(joined)) return 0;
    memcpy(joined + n, name, len + 1);
    n += len;
    size_t o = 0;
    for (size_t i = 0; i < n;) {
        while (i < n && (joined[i] == '/' || joined[i] == '\\')) i++;
        size_t start = i;
        while (i < n && joined[i] != '/' && joined[i] != '\\') i++;
        size_t part = i - start;
        if (!part || (part == 1 && joined[start] == '.')) continue;
        if (part == 2 && joined[start] == '.' && joined[start + 1] == '.') {
            if (!depth) return 0;
            o = starts[--depth]; continue;
        }
        if (depth == 128 || o + (o != 0) + part >= 256) return 0;
        starts[depth++] = o;
        if (o) out[o++] = '/';
        memcpy(out + o, joined + start, part); o += part;
    }
    if (!o) return 0;
    out[o] = 0;
    return 1;
}
static int equal_fold(const char *a, const char *b) {
    for (; *a && *b; a++, b++) {
        unsigned char x = (unsigned char)*a, y = (unsigned char)*b;
        if (x >= 'A' && x <= 'Z') x += 'a' - 'A';
        if (y >= 'A' && y <= 'Z') y += 'a' - 'A';
        if (x != y) return 0;
    }
    return *a == *b;
}
static int prohibited(const char *name) {
    const char *base = strrchr(name, '/'); base = base ? base + 1 : name;
    const char *dot = strrchr(base, '.');
    size_t len = strlen(base);
    return equal_fold(base, ".filemap") || equal_fold(base, "!tags.m3u") ||
           (len >= 3 && equal_fold(base + len - 3, "key")) ||
           (dot && (equal_fold(dot, ".key") || equal_fold(dot, ".txth") ||
                    equal_fold(dot, ".txtp") || equal_fold(dot, ".txtm") ||
                    equal_fold(dot, ".filemap")));
}

vgm_source_status vgm_source_create(const vgm_source_member *input, size_t count,
                                    uint64_t generation, vgm_source_set **out) {
    if (!out) return VGM_SOURCE_INVALID;
    *out = NULL;
    if (!input || !count || count > 16) return VGM_SOURCE_INVALID;
    vgm_source_set *s = calloc(1, sizeof(*s));
    if (!s) return VGM_SOURCE_NOMEM;
    if (pthread_mutex_init(&s->lock, NULL)) { free(s); return VGM_SOURCE_NOMEM; }
    atomic_init(&s->refs, 1); atomic_init(&s->cancelled, 0);
    atomic_init(&s->last_error, VGM_SOURCE_OK); s->generation = generation;
    atomic_init(&s->error_member, 0);
    atomic_init(&s->error_serial, 0);
    uint64_t aggregate = 0;
    for (size_t i = 0; i < count; i++) {
        const vgm_source_member *m = &input[i];
        if (!m->capability || !m->callbacks.retain || !m->callbacks.release || !m->callbacks.read ||
            !canonical(NULL, m->name, s->items[i].name) || prohibited(s->items[i].name) ||
            m->offset > UINT64_MAX - m->length || m->length > 64u * 1024u * 1024u - aggregate) {
            vgm_source_release(s); return VGM_SOURCE_INVALID;
        }
        for (size_t j = 0; j < i; j++) {
            if (equal_fold(s->items[i].name, s->items[j].name)) {
                vgm_source_release(s); return VGM_SOURCE_INVALID;
            }
        }
        aggregate += m->length;
        s->items[i].source = *m;
        s->items[i].source.name = s->items[i].name;
        m->callbacks.retain(m->capability);
        s->count++;
    }
    *out = s; return VGM_SOURCE_OK;
}
void vgm_source_retain(vgm_source_set *s) { if (s) atomic_fetch_add(&s->refs, 1); }
void vgm_source_release(vgm_source_set *s) {
    if (!s || atomic_fetch_sub(&s->refs, 1) != 1) return;
    for (size_t i = 0; i < s->count; i++) s->items[i].source.callbacks.release(s->items[i].source.capability);
    pthread_mutex_destroy(&s->lock); free(s);
}
void vgm_source_cancel(vgm_source_set *s) {
    if (!s || atomic_exchange(&s->cancelled, 1)) return;
    for (size_t i = 0; i < s->count; i++)
        if (s->items[i].source.callbacks.cancel) s->items[i].source.callbacks.cancel(s->items[i].source.capability);
}
int vgm_source_cancelled(vgm_source_set *s) { return s ? atomic_load(&s->cancelled) : 1; }
void vgm_source_retire(vgm_source_set *s) {
    if (!s) return;
    pthread_mutex_lock(&s->lock); s->closing = 1; pthread_mutex_unlock(&s->lock);
}
size_t vgm_source_pending(vgm_source_set *s) {
    if (!s) return 0;
    pthread_mutex_lock(&s->lock); size_t n = s->live; pthread_mutex_unlock(&s->lock); return n;
}
vgm_source_stats vgm_source_get_stats(vgm_source_set *s) {
    vgm_source_stats stats = {0};
    if (!s) return stats;
    pthread_mutex_lock(&s->lock);
    stats.attempts = s->attempts; stats.denied = s->denied;
    stats.limited = s->limited; stats.live = s->live;
    pthread_mutex_unlock(&s->lock);
    return stats;
}
vgm_source_status vgm_source_last_error(vgm_source_set *s) {
    return s ? (vgm_source_status)atomic_load(&s->last_error) : VGM_SOURCE_INVALID;
}
uint64_t vgm_source_error_serial(vgm_source_set *s) { return s ? atomic_load(&s->error_serial) : 0; }
uint64_t vgm_source_thread_error_serial(void) { return thread_errors; }
vgm_source_error vgm_source_error_detail(vgm_source_set *s) {
    vgm_source_error result = {VGM_SOURCE_INVALID, 0, 0, 0, "none"};
    if (!s) return result;
    pthread_mutex_lock(&s->lock);
    result.status = (vgm_source_status)atomic_load(&s->last_error);
    result.generation = s->generation;
    unsigned index = atomic_load(&s->error_member);
    if (result.status == VGM_SOURCE_IO && index < s->count) {
        result.identity = s->items[index].source.identity;
        result.version = s->items[index].source.version;
        result.operation = "read";
    }
    pthread_mutex_unlock(&s->lock);
    return result;
}
vgm_source_status vgm_source_open(vgm_source_set *s, const char *parent,
                                 const char *name, vgm_source_lease **out) {
    if (!s || !out) return VGM_SOURCE_INVALID;
    *out = NULL;
    pthread_mutex_lock(&s->lock);
    if (atomic_load(&s->cancelled) || s->closing) { pthread_mutex_unlock(&s->lock); return VGM_SOURCE_CANCELLED; }
    if (s->attempts >= 4096) { if (s->limited != UINT_MAX) s->limited++; pthread_mutex_unlock(&s->lock); return VGM_SOURCE_LIMIT; }
    s->attempts++;
    if (s->live >= 16) { if (s->limited != UINT_MAX) s->limited++; pthread_mutex_unlock(&s->lock); return VGM_SOURCE_LIMIT; }
    if (parent) {
        char checked_parent[256]; size_t i;
        if (!canonical(NULL, parent, checked_parent)) { s->denied++; pthread_mutex_unlock(&s->lock); return VGM_SOURCE_DENIED; }
        for (i = 0; i < s->count && strcmp(s->items[i].name, checked_parent); i++) {}
        if (i == s->count) { s->denied++; pthread_mutex_unlock(&s->lock); return VGM_SOURCE_DENIED; }
    }
    char normalized[256];
    if (!canonical(parent, name, normalized) || prohibited(normalized)) { s->denied++; pthread_mutex_unlock(&s->lock); return VGM_SOURCE_DENIED; }
    size_t i;
    for (i = 0; i < s->count && strcmp(s->items[i].name, normalized); i++) {}
    if (i == s->count) { s->denied++; pthread_mutex_unlock(&s->lock); return VGM_SOURCE_DENIED; }
    vgm_source_lease *l = malloc(sizeof(*l));
    if (!l) { pthread_mutex_unlock(&s->lock); return VGM_SOURCE_NOMEM; }
    l->set = s; l->index = i; s->live++; vgm_source_retain(s);
    pthread_mutex_unlock(&s->lock); *out = l; return VGM_SOURCE_OK;
}
vgm_source_status vgm_source_read(vgm_source_lease *l, uint64_t offset, void *buffer,
                                 size_t length, size_t *actual) {
    if (!l || !actual || (!buffer && length)) return VGM_SOURCE_INVALID;
    *actual = 0;
    vgm_source_set *s = l->set; member *m = &s->items[l->index];
    if (atomic_load(&s->cancelled)) return VGM_SOURCE_CANCELLED;
    if (offset >= m->source.length || !length) return VGM_SOURCE_OK;
    uint64_t remaining = m->source.length - offset;
    if (length > remaining) length = (size_t)remaining;
    size_t n = 0;
    int error = m->source.callbacks.read(m->source.capability, m->source.offset + offset, buffer, length, &n);
    if (atomic_load(&s->cancelled)) return VGM_SOURCE_CANCELLED;
    if (error || n > length || n != length) {
        pthread_mutex_lock(&s->lock);
        atomic_store(&s->error_member, (unsigned)l->index);
        atomic_store(&s->last_error, VGM_SOURCE_IO);
        atomic_fetch_add(&s->error_serial, 1);
        thread_errors++;
        pthread_mutex_unlock(&s->lock);
        return VGM_SOURCE_IO;
    }
    *actual = n; return VGM_SOURCE_OK;
}
const char *vgm_source_name(const vgm_source_lease *l) { return l ? l->set->items[l->index].name : NULL; }
uint64_t vgm_source_length(const vgm_source_lease *l) { return l ? l->set->items[l->index].source.length : 0; }
void vgm_source_close(vgm_source_lease *l) {
    if (!l) return;
    vgm_source_set *s = l->set;
    pthread_mutex_lock(&s->lock); s->live--; pthread_mutex_unlock(&s->lock);
    free(l); vgm_source_release(s);
}
