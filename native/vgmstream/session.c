#include "session.h"

#include <limits.h>
#include <math.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

typedef struct snapshot { libvgmstream_format_t format; struct snapshot *next; } snapshot;
/* The worker owns its engine; streamfile wrappers own only source leases. */
struct vgm_host_session {
    vgm_source_set *sources;
    char *name;
    libvgmstream_t *engine;
    libvgmstream_format_t format;
    snapshot *snapshots;
    libvgmstream_config_t config;
    vgm_profile profile;
    const uint8_t *pending;
    size_t pending_bytes, pending_offset;
    int pending_done;
    atomic_int cancelled;
    atomic_uint_fast64_t generation;
    vgm_io_status io_status;
    int retiring, unusable;
};
typedef struct {
    libstreamfile_t api;
    vgm_source_set *sources;
    vgm_source_lease *source;
} lease;
static int source_read(void *opaque, uint8_t *dst, int64_t offset, int length) {
    lease *l = opaque;
    if (offset < 0 || length < 0) return 0;
    size_t actual = 0;
    if (vgm_source_read(l->source, (uint64_t)offset, dst, (size_t)length, &actual) != VGM_SOURCE_OK) return 0;
    return (int)actual;
}
static int64_t source_size(void *opaque) {
    return (int64_t)vgm_source_length(((lease *)opaque)->source);
}
static const char *source_name(void *opaque) {
    return vgm_source_name(((lease *)opaque)->source);
}
static void source_close(libstreamfile_t *file) {
    lease *l = (lease *)file;
    vgm_source_close(l->source);
    free(l);
}
static libstreamfile_t *source_open(void *opaque, const char *name);
static libstreamfile_t *wrap_source(vgm_source_set *sources, vgm_source_lease *child) {
    lease *l = calloc(1, sizeof(*l));
    if (!l) { vgm_source_close(child); return NULL; }
    l->sources = sources;
    l->source = child;
    l->api.user_data = l;
    l->api.read = source_read;
    l->api.get_size = source_size;
    l->api.get_name = source_name;
    l->api.open = source_open;
    l->api.close = source_close;
    return &l->api;
}
static libstreamfile_t *source_open(void *opaque, const char *name) {
    lease *current = opaque;
    vgm_source_lease *child = NULL;
    const char *parent = current->source ? vgm_source_name(current->source) : NULL;
    if (vgm_source_open(current->sources, parent, name, &child) != VGM_SOURCE_OK) return NULL;
    return wrap_source(current->sources, child);
}

typedef struct { atomic_uint refs; size_t size; uint8_t bytes[]; } memory_cap;
static void memory_retain(void *cap) { atomic_fetch_add(&((memory_cap *)cap)->refs, 1); }
static void memory_release(void *cap) {
    memory_cap *m = cap;
    if (atomic_fetch_sub(&m->refs, 1) == 1) free(m);
}
static int memory_read(void *cap, uint64_t offset, void *dst, size_t count, size_t *actual) {
    memory_cap *m = cap;
    if (offset > m->size || count > m->size - (size_t)offset) return -1;
    memcpy(dst, m->bytes + (size_t)offset, count); *actual = count; return 0;
}

/* Versioned, deliberately narrow clear-source gate before decoder entry. */
static uint32_t number(const uint8_t *p, int width, int big) {
    uint32_t v = 0;
    for (int i = 0; i < width; i++) v = (v << 8) | p[big ? i : width - 1 - i];
    return v;
}
static int admitted(const uint8_t *b, size_t n, size_t total, const char *name) {
    const char *dot = strrchr(name, '.');
    if (!dot || n < 16) return 0;
    if (!strcmp(dot, ".brstm") && !memcmp(b, "RSTM", 4)) {
        if (n < 0x20 || b[4] != 0xfe || b[5] != 0xff || number(b + 8, 4, 1) != total) return 0;
        uint32_t version = number(b + 6, 2, 1);
        if (version != 1 && version != 0x100) return 0;
        uint32_t head = version == 1 ? number(b + 12, 2, 1) : number(b + 16, 4, 1);
        if (head > n || n - head < 4) return 0;
        uint32_t info = head + (version == 1 ? 8 : 0x20);
        if (memcmp(b + head, "HEAD", 4) || info > n || n - info < 0x2c ||
            b[info] != 1 || b[info + 2] < 1 || b[info + 2] > 8) return 0;
        uint32_t start = number(b + info + 0x10, 4, 1), samples = number(b + info + 0x0c, 4, 1);
        return number(b + info + 4, 2, 1) && samples && samples <= INT32_MAX && start <= total &&
               (uint64_t)samples * b[info + 2] * 2 <= total - start;
    }
    if (!strcmp(dot, ".fsb") && !memcmp(b, "FSB1", 4)) {
        if (n < 0x50 || number(b + 4, 4, 0) != 1) return 0;
        uint32_t mode = number(b + 0x44, 4, 0);
        uint32_t samples = number(b + 0x30, 4, 0), size = number(b + 0x34, 4, 0);
        unsigned channels = mode & 0x40 ? 2 : 1;
        return (mode & 0x10) && !(mode & ~0x177u) && samples && samples <= INT32_MAX &&
               (uint64_t)samples * channels * 2 <= size && (uint64_t)size + 0x50 <= total;
    }
    if (!strcmp(dot, ".fsb") && !memcmp(b, "FSB2", 4)) {
        uint32_t count = number(b + 4, 4, 0), size = number(b + 8, 4, 0);
        if (!count || count > 3 || size > n - 16 || (uint64_t)size + 16 > total) return 0;
        uint32_t off = 16; uint64_t data_size = 0;
        for (uint32_t i = 0; i < count; i++) {
            if (off > n || n - off < 0x40) return 0;
            uint32_t len = number(b + off, 2, 0), mode = number(b + off + 0x30, 4, 0);
            uint32_t samples = number(b + off + 0x20, 4, 0), bytes = number(b + off + 0x24, 4, 0);
            uint32_t channels = number(b + off + 0x3e, 2, 0);
            if (len < 0x40 || len > n - off || !(mode & 0x10) || (mode & ~0x177u) ||
                !channels || channels > 8 || !samples || samples > INT32_MAX ||
                (uint64_t)samples * channels * 2 > bytes) return 0;
            data_size += bytes;
            off += len;
        }
        return off == size + 16 && data_size == number(b + 12, 4, 0) && data_size <= total - off;
    }
    if ((!strcmp(dot, ".bcstm") && !memcmp(b, "CSTM", 4)) ||
        (!strcmp(dot, ".bfstm") && !memcmp(b, "FSTM", 4))) {
        if (n < 0x30) return 0;
        int big = b[4] == 0xfe && b[5] == 0xff;
        if (!big && !(b[4] == 0xff && b[5] == 0xfe)) return 0;
        if (!strcmp(dot, ".bcstm") && big) return 0;
        uint32_t count = number(b + 0x10, 2, big), info = 0, data = 0;
        if (count > 16 || 0x14 + count * 12 > n || number(b + 12, 4, big) != total) return 0;
        for (uint32_t i = 0; i < count; i++) {
            const uint8_t *e = b + 0x14 + i * 12;
            uint32_t id = number(e, 2, big), off = number(e + 4, 4, big);
            if (id == 0x4000 && !info) info = off;
            else if (id == 0x4002 && !data) data = off;
            else return 0;
        }
        if (!info || info > n || n - info < 0x48 || !data || data > n || n - data < 4 ||
            memcmp(b + data, "DATA", 4) || data > total ||
            total - data < 0x20 || memcmp(b + info, "INFO", 4) || b[info + 0x20] != 1 ||
            !b[info + 0x22] || b[info + 0x22] > 8 || b[info + 0x23]) return 0;
        uint32_t samples = number(b + info + 0x2c, 4, big);
        uint32_t rate = number(b + info + 0x24, 4, big);
        return samples && samples <= INT32_MAX && rate && rate <= 192000 &&
               (uint64_t)samples * b[info + 0x22] * 2 <= total - data - 0x20;
    }
    if (!strcmp(dot, ".wem") && n >= 44 && (!memcmp(b, "RIFF", 4) || !memcmp(b, "RIFX", 4))) {
        int big = b[3] == 'X';
        uint32_t size = number(b + 4, 4, big), channels = number(b + 22, 2, big);
        return (uint64_t)size + 8u == total && !memcmp(b + 8, "WAVEfmt ", 8) &&
            number(b + 16, 4, big) == 16 && number(b + 20, 2, big) == 1 &&
            channels >= 1 && channels <= 8 && number(b + 24, 4, big) &&
            number(b + 24, 4, big) <= 192000 && number(b + 32, 2, big) == channels * 2 &&
            number(b + 34, 2, big) == 16 && (total - 44) % (channels * 2) == 0 &&
            !memcmp(b + 36, "data", 4) && number(b + 40, 4, big) == total - 44;
    }
    if (!strcmp(dot, ".adx") && n >= 0x20 && b[0] == 0x80 && !b[1]) {
        uint32_t start = number(b + 2, 2, 1) + 4, samples = number(b + 12, 4, 1);
        uint32_t channels = b[7];
        return (b[4] == 2 || b[4] == 3) && b[5] == 0x12 && b[6] == 4 &&
            channels >= 1 && channels <= 8 && number(b + 8, 4, 1) &&
            number(b + 8, 4, 1) <= 192000 && b[0x12] == 3 && !b[0x13] &&
            start >= 0x1a && start <= n && start <= total && !memcmp(b + start - 6, "(c)CRI", 6) &&
            samples && samples <= INT32_MAX && ((uint64_t)samples + 31) / 32 * 0x12 * channels <= total - start;
    }
    return 0;
}

/* Refine only unambiguous structural failures of named families. Keep unknown
 * codecs and wrappers unsupported and never relax the admission allowlist. */
static int structural_malformed(const uint8_t *b, size_t n, uint64_t total, const char *name) {
    if (n < 4) return 0;
    const char *ext = strrchr(name, '.');
    if (!ext) return 0;
    if (!strcmp(ext, ".brstm") && !memcmp(b, "RSTM", 4)) {
        if (n < 0x20 || total < 0x20) return 1;
        unsigned version = ((unsigned)b[6] << 8) | b[7];
        if (version != 1 && version != 0x100) return 0;
        uint32_t head = version == 1 ? ((unsigned)b[12] << 8) | b[13] :
            ((uint32_t)b[16] << 24) | ((uint32_t)b[17] << 16) | ((uint32_t)b[18] << 8) | b[19];
        uint64_t info = (uint64_t)head + (version == 1 ? 8 : 0x20);
        if (head > total || total - head < 4 || info > total || total - info < 0x2c) return 1;
        if (head > n || n - head < 4 || info > n || n - info < 0x2c) return 0;
        if (memcmp(b + head, "HEAD", 4)) return 1;
        if (b[info] != 1) return 0;
        return b[info + 2] == 0 || b[info + 2] > 8 || (b[info + 4] == 0 && b[info + 5] == 0);
    }
    if (!strcmp(ext, ".fsb") && (!memcmp(b, "FSB1", 4) || !memcmp(b, "FSB2", 4))) return total < 0x50;
    if ((!strcmp(ext, ".bcstm") && !memcmp(b, "CSTM", 4)) ||
        (!strcmp(ext, ".bfstm") && !memcmp(b, "FSTM", 4))) return total < 0x30;
    if (!strcmp(ext, ".wem") && (!memcmp(b, "RIFF", 4) || !memcmp(b, "RIFX", 4))) return total < 44;
    if (!strcmp(ext, ".adx") && b[0] == 0x80 && b[1] == 0 && (b[2] || b[3])) return total < 0x20;
    return 0;
}
vgm_host_session *vgm_host_open(const char *name, const uint8_t *bytes,
                                size_t length, int program,
                                const vgm_host_policy *policy) {
    vgm_open_status ignored;
    return vgm_host_open_checked(name, bytes, length, program, policy, &ignored);
}
static int valid_policy(const vgm_host_policy *p) {
    return p && isfinite(p->loop_count) && isfinite(p->fade_time) && isfinite(p->fade_delay) &&
           p->loop_count >= 0 && p->loop_count <= 16 && p->fade_time >= 0 && p->fade_time <= 60 &&
           p->fade_delay >= 0 && p->fade_delay <= 60;
}
vgm_host_session *vgm_host_open_checked(const char *name, const uint8_t *bytes,
                                        size_t length, int program,
                                        const vgm_host_policy *policy, vgm_open_status *status) {
    if (!status) return NULL;
    *status = VGM_OPEN_BAD_ARGUMENT;
    if (!name || !bytes || !length || length > 64u * 1024u * 1024u ||
        !memchr(name, 0, 256) || program < 0 || !valid_policy(policy)) return NULL;
    memory_cap *m = malloc(sizeof(*m) + length);
    if (!m) { *status = VGM_OPEN_NO_MEMORY; return NULL; }
    atomic_init(&m->refs, 1); m->size = length; memcpy(m->bytes, bytes, length);
    vgm_source_member member = {0};
    member.name = name; member.length = length; member.capability = m;
    member.callbacks.retain = memory_retain; member.callbacks.release = memory_release;
    member.callbacks.read = memory_read;
    vgm_source_set *set = NULL;
    vgm_source_status result = vgm_source_create(&member, 1, 1, &set);
    memory_release(m);
    if (result != VGM_SOURCE_OK) { *status = VGM_OPEN_UNSUPPORTED; return NULL; }
    vgm_host_session *s = vgm_host_open_set(set, name, program, policy, status);
    vgm_source_release(set);
    return s;
}
vgm_host_session *vgm_host_open_set(vgm_source_set *sources, const char *main_name,
                                   int program, const vgm_host_policy *policy,
                                   vgm_open_status *status) {
    if (!status) return NULL;
    *status = VGM_OPEN_BAD_ARGUMENT;
    if (!sources || !main_name || program < 0 || !valid_policy(policy)) return NULL;
    uint64_t error_serial = vgm_source_thread_error_serial();
    vgm_source_lease *main = NULL;
    vgm_source_status source_status = vgm_source_open(sources, NULL, main_name, &main);
    if (source_status != VGM_SOURCE_OK) {
        *status = source_status == VGM_SOURCE_LIMIT ? VGM_OPEN_LIMIT :
                  source_status == VGM_SOURCE_CANCELLED ? VGM_OPEN_CANCELLED :
                  source_status == VGM_SOURCE_NOMEM ? VGM_OPEN_NO_MEMORY : VGM_OPEN_UNSUPPORTED;
        return NULL;
    }
    libstreamfile_t *file = wrap_source(sources, main);
    if (!file) { vgm_source_retire(sources); *status = VGM_OPEN_NO_MEMORY; return NULL; }
    uint8_t header[256];
    int64_t size = file->get_size(file->user_data);
    int wanted = size < (int64_t)sizeof(header) ? (int)size : (int)sizeof(header);
    int read_count = wanted > 0 ? file->read(file->user_data, header, 0, wanted) : 0;
    const char *canonical_name = file->get_name(file->user_data);
    if (read_count >= 0x14 && header[0] == 0x80 && header[1] == 0 &&
        header[0x12] == 4 && (header[0x13] == 8 || header[0x13] == 9)) {
        file->close(file); vgm_source_retire(sources); *status = VGM_OPEN_ENCRYPTED; return NULL;
    }
    if (read_count != wanted || !admitted(header, (size_t)read_count, (size_t)size, canonical_name) ||
        libvgmstream_get_version() != 0x01010001) {
        file->close(file); vgm_source_retire(sources);
        *status = vgm_source_cancelled(sources) ? VGM_OPEN_CANCELLED :
                  vgm_source_thread_error_serial() != error_serial ? VGM_OPEN_SOURCE_IO :
                  structural_malformed(header, (size_t)read_count, (uint64_t)size, canonical_name) ? VGM_OPEN_MALFORMED : VGM_OPEN_UNSUPPORTED;
        return NULL;
    }
    *status = VGM_OPEN_NO_MEMORY;
    vgm_host_session *s = calloc(1, sizeof(*s));
    if (!s) { file->close(file); vgm_source_retire(sources); return NULL; }
    atomic_init(&s->cancelled, 0); atomic_init(&s->generation, 1);
    size_t name_len = strlen(canonical_name) + 1;
    s->name = malloc(name_len);
    if (!s->name) { file->close(file); vgm_source_retire(sources); free(s); return NULL; }
    memcpy(s->name, canonical_name, name_len);
    s->sources = sources; vgm_source_retain(sources);
    s->engine = libvgmstream_init();
    if (!s->engine) { file->close(file); vgm_host_close(s); return NULL; }
    libvgmstream_config_t cfg = {0};
    cfg.disable_config_override = true; cfg.loop_count = policy->loop_count;
    cfg.fade_time = policy->fade_time; cfg.fade_delay = policy->fade_delay;
    cfg.ignore_loop = policy->ignore_loop != 0; cfg.ignore_fade = policy->ignore_fade != 0;
    cfg.allow_play_forever = cfg.play_forever = policy->play_forever != 0;
    s->config = cfg;
    libvgmstream_setup(s->engine, &cfg);
    int result = libvgmstream_open_stream(s->engine, file, program);
    file->close(file);
    if (result < 0 || vgm_source_cancelled(sources) || vgm_source_thread_error_serial() != error_serial) {
        *status = vgm_source_cancelled(sources) ? VGM_OPEN_CANCELLED :
                  vgm_source_thread_error_serial() != error_serial ? VGM_OPEN_SOURCE_IO : VGM_OPEN_MALFORMED;
        vgm_host_close(s); return NULL;
    }
    s->format = *s->engine->format;
    s->snapshots = malloc(sizeof(*s->snapshots));
    if (!s->snapshots) { *status = VGM_OPEN_NO_MEMORY; vgm_host_close(s); return NULL; }
    s->snapshots->format = s->format; s->snapshots->next = NULL;
    if (!memcmp(header, "RSTM", 4)) s->profile = VGM_PROFILE_BRSTM_PCM16;
    else if (!memcmp(header, "FSB", 3)) s->profile = VGM_PROFILE_FSB_PCM16;
    else if (!memcmp(header, "CSTM", 4)) s->profile = VGM_PROFILE_BCSTM_PCM16LE;
    else if (!memcmp(header, "FSTM", 4)) s->profile = header[4] == 0xfe ? VGM_PROFILE_BFSTM_PCM16BE : VGM_PROFILE_BFSTM_PCM16LE;
    else if (!memcmp(header, "RIFF", 4)) s->profile = VGM_PROFILE_WEM_PCM16LE;
    else if (!memcmp(header, "RIFX", 4)) s->profile = VGM_PROFILE_WEM_PCM16BE;
    else s->profile = header[4] == 2 ? VGM_PROFILE_ADX_FIXED2 : VGM_PROFILE_ADX_STANDARD3;
    *status = VGM_OPEN_OK; return s;
}
const libvgmstream_format_t *vgm_host_format(const vgm_host_session *s) {
    return s && s->snapshots ? &s->snapshots->format : NULL;
}
vgm_profile vgm_host_profile(const vgm_host_session *s) { return s ? s->profile : VGM_PROFILE_NONE; }
vgm_io_status vgm_host_io_status(const vgm_host_session *s) {
    if (!s) return VGM_IO_DENIED;
    if (vgm_source_last_error(s->sources) == VGM_SOURCE_IO) return VGM_IO_FAILURE;
    return s->io_status;
}
vgm_io_status vgm_host_check_name(vgm_host_session *s, const char *name) {
    if (!s || s->retiring) return VGM_IO_DENIED;
    vgm_source_lease *child = NULL;
    vgm_source_status status = vgm_source_open(s->sources, s->name, name, &child);
    if (child) vgm_source_close(child);
    if (status == VGM_SOURCE_OK) return VGM_IO_OK;
    if (status == VGM_SOURCE_LIMIT) return VGM_IO_LEASE_LIMIT;
    if (status == VGM_SOURCE_CANCELLED) return VGM_IO_CANCELLED;
    if (status == VGM_SOURCE_NOMEM) return VGM_IO_NO_MEMORY;
    return VGM_IO_DENIED;
}
int vgm_host_buffer_status(int frames, int bytes, size_t stride, int done) {
    if (frames < 0 || bytes < 0 || !stride || (size_t)frames > SIZE_MAX / stride ||
        (size_t)frames * stride != (size_t)bytes) return VGM_HOST_ERROR;
    if (!frames && !done) return VGM_HOST_NO_PROGRESS;
    return 0;
}
int vgm_host_render(vgm_host_session *s, void *buffer, size_t capacity,
                    size_t *bytes, int *frames, int *done) {
    return vgm_host_render_generation(s, vgm_host_generation(s), buffer, capacity, bytes, frames, done);
}
uint64_t vgm_host_generation(const vgm_host_session *s) {
    return s && !vgm_source_cancelled(s->sources) ? atomic_load(&s->generation) : 0;
}
int vgm_host_render_generation(vgm_host_session *s, uint64_t generation,
                               void *buffer, size_t capacity, size_t *bytes,
                               int *frames, int *done) {
    if (!s || !buffer || !bytes || !frames || !done) return -1;
    if (s->retiring) return VGM_HOST_RETIRING;
    if (s->unusable) return VGM_HOST_ERROR;
    if (atomic_load(&s->cancelled) || vgm_source_cancelled(s->sources) || generation != atomic_load(&s->generation)) return VGM_HOST_CANCELLED;
    if (s->format.channels <= 0 || s->format.sample_size <= 0) return -1;
    size_t stride = (size_t)s->format.channels * (size_t)s->format.sample_size;
    if (capacity < stride) return -1;
    if (s->pending_offset == s->pending_bytes) {
        if (s->pending_done) {
            *bytes = 0; *frames = 0; *done = 1;
            return 0;
        }
        uint64_t errors = vgm_source_thread_error_serial();
        int64_t before = libvgmstream_get_play_position(s->engine);
        if (before < 0) return -1;
        int rendered = libvgmstream_render(s->engine);
        if (atomic_load(&s->cancelled) || vgm_source_cancelled(s->sources)) return VGM_HOST_CANCELLED;
        if (vgm_source_thread_error_serial() != errors) return VGM_HOST_SOURCE_IO;
        if (rendered < 0) return VGM_HOST_ERROR;
        const libvgmstream_decoder_t *d = s->engine->decoder;
        int status = vgm_host_buffer_status(d->buf_samples, d->buf_bytes, stride, d->done);
        if (status == VGM_HOST_NO_PROGRESS &&
            libvgmstream_get_play_position(s->engine) != before) return VGM_HOST_ERROR;
        if (status) return status;
        if (d->buf_bytes && !d->buf) return -1;
        s->pending = d->buf;
        s->pending_bytes = (size_t)d->buf_bytes;
        s->pending_offset = 0;
        s->pending_done = d->done;
    }
    size_t available = s->pending_bytes - s->pending_offset;
    size_t count = capacity / stride;
    if (count > 1024) count = 1024;
    if (count > available / stride) count = available / stride;
    *bytes = count * stride;
    if (*bytes) memcpy(buffer, s->pending + s->pending_offset, *bytes);
    if (atomic_load(&s->cancelled) || vgm_source_cancelled(s->sources) || generation != atomic_load(&s->generation)) {
        *bytes = 0; *frames = 0; *done = 0; return VGM_HOST_CANCELLED;
    }
    s->pending_offset += *bytes;
    *frames = (int)count;
    *done = s->pending_done && s->pending_offset == s->pending_bytes;
    return 0;
}
int64_t vgm_host_seek(vgm_host_session *s, int64_t frame) {
    if (!s) return -1;
    if (s->retiring) return VGM_HOST_RETIRING;
    if (s->unusable) return VGM_HOST_ERROR;
    if (atomic_load(&s->cancelled) || vgm_source_cancelled(s->sources)) return VGM_HOST_CANCELLED;
    atomic_fetch_add(&s->generation, 1);
    s->pending = NULL; s->pending_bytes = s->pending_offset = 0; s->pending_done = 0;
    uint64_t errors = vgm_source_thread_error_serial();
    libvgmstream_seek(s->engine, frame);
    if (vgm_source_cancelled(s->sources)) return VGM_HOST_CANCELLED;
    if (vgm_source_thread_error_serial() != errors) return VGM_HOST_SOURCE_IO;
    return libvgmstream_get_play_position(s->engine);
}
int vgm_host_reset_checked(vgm_host_session *s) {
    if (!s || s->unusable) return VGM_HOST_ERROR;
    if (s->retiring) return VGM_HOST_RETIRING;
    if (atomic_load(&s->cancelled) || vgm_source_cancelled(s->sources)) return VGM_HOST_CANCELLED;
    atomic_fetch_add(&s->generation, 1);
    s->pending = NULL; s->pending_bytes = s->pending_offset = 0; s->pending_done = 0;
    uint64_t errors = vgm_source_thread_error_serial();
    libvgmstream_reset(s->engine);
    return vgm_source_cancelled(s->sources) ? VGM_HOST_CANCELLED :
           vgm_source_thread_error_serial() != errors ? VGM_HOST_SOURCE_IO : 0;
}
void vgm_host_reset(vgm_host_session *s) { (void)vgm_host_reset_checked(s); }
int vgm_host_select(vgm_host_session *s, int program) {
    if (!s || program < 0 || s->unusable) return VGM_HOST_ERROR;
    if (s->retiring) return VGM_HOST_RETIRING;
    if (atomic_load(&s->cancelled) || vgm_source_cancelled(s->sources)) return VGM_HOST_CANCELLED;
    if (program && (!s->format.subsong_count || program > s->format.subsong_count)) return VGM_HOST_ERROR;
    snapshot *next = malloc(sizeof(*next));
    if (!next) return VGM_HOST_ERROR;
    vgm_source_lease *main = NULL;
    if (vgm_source_open(s->sources, NULL, s->name, &main) != VGM_SOURCE_OK) { free(next); return VGM_HOST_ERROR; }
    libstreamfile_t *file = wrap_source(s->sources, main);
    if (!file) { free(next); return VGM_HOST_ERROR; }
    atomic_fetch_add(&s->generation, 1);
    s->pending = NULL; s->pending_bytes = s->pending_offset = 0; s->pending_done = 0;
    uint64_t errors = vgm_source_thread_error_serial();
    libvgmstream_setup(s->engine, &s->config);
    int result = libvgmstream_open_stream(s->engine, file, program);
    file->close(file);
    if (result < 0 || vgm_source_cancelled(s->sources) || vgm_source_thread_error_serial() != errors) {
        free(next); s->unusable = 1;
        return vgm_source_cancelled(s->sources) ? VGM_HOST_CANCELLED :
               vgm_source_thread_error_serial() != errors ? VGM_HOST_SOURCE_IO : VGM_HOST_ERROR;
    }
    s->format = *s->engine->format; next->format = s->format;
    next->next = s->snapshots; s->snapshots = next;
    return 0;
}
void vgm_host_cancel(vgm_host_session *s) {
    if (s) { atomic_store(&s->cancelled, 1); atomic_fetch_add(&s->generation, 1); vgm_source_cancel(s->sources); }
}
int vgm_host_close(vgm_host_session *s) {
    if (!s) return 0;
    s->retiring = 1;
    vgm_source_retire(s->sources);
    if (s->engine) { libvgmstream_free(s->engine); s->engine = NULL; }
    vgm_source_release(s->sources);
    while (s->snapshots) { snapshot *next = s->snapshots->next; free(s->snapshots); s->snapshots = next; }
    free(s->name);
    free(s);
    return 0;
}
