/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "host_io.h"
#include <errno.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>

static uint32_t rb32(const uint8_t *p)
{ return ((uint32_t)p[0]<<24)|((uint32_t)p[1]<<16)|((uint32_t)p[2]<<8)|p[3]; }
static unsigned rb16(const uint8_t *p) { return ((unsigned)p[0]<<8)|p[1]; }
static struct timespec deadline(void)
{ struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); t.tv_sec += 2; return t; }
static int append_extent(struct sacd_host_io *io, uint64_t start, uint64_t size)
{
    if (io->extent_count >= 9 || start > io->lease.grant_size ||
        size > io->lease.grant_size - start) return -1;
    io->extents[io->extent_count++] = (struct sacd_extent){start, start + size};
    return 0;
}
static int read_cb(void *opaque, uint8_t *buf, int n)
{
    struct sacd_host_io *io = opaque;
    uint64_t remaining = 0;
    if (n <= 0) return AVERROR(EINVAL);
    for (unsigned i = 0; i < io->extent_count; ++i)
        if (io->cursor >= io->extents[i].begin && io->cursor < io->extents[i].end &&
            io->extents[i].end - io->cursor > remaining)
            remaining = io->extents[i].end - io->cursor;
    if (!remaining) { io->lease.status = SACD_IO_BOUNDS; return AVERROR(EIO); }
    if ((uint64_t)n > remaining) n = (int)remaining;
    if (sacd_source_read(&io->lease, io->cursor, buf, n, io->extents, io->extent_count))
        return AVERROR(EIO);
    if (io->extent_count > io->metadata_count && io->cursor >= io->extents[io->metadata_count].begin &&
        io->cursor < io->extents[io->metadata_count].end) ++io->audio_reads;
    io->cursor += n;
    return n;
}
static int64_t seek_cb(void *opaque, int64_t off, int whence)
{
    struct sacd_host_io *io = opaque;
    int64_t base;
    if (whence == AVSEEK_SIZE) return (int64_t)io->lease.grant_size;
    whence &= ~AVSEEK_FORCE;
    if (whence == SEEK_SET) base = 0;
    else if (whence == SEEK_CUR) base = (int64_t)io->cursor;
    else if (whence == SEEK_END) base = (int64_t)io->lease.grant_size;
    else return AVERROR(EINVAL);
    if ((off < 0 && off < -base) || (off > 0 && off > INT64_MAX - base) ||
        (uint64_t)(base + off) > io->lease.grant_size) return AVERROR(EINVAL);
    io->cursor = base + off;
    return (int64_t)io->cursor;
}
static int intersects(struct sacd_extent a, struct sacd_extent b)
{ return a.begin < b.end && b.begin < a.end; }
static int sacd_host_prepare_initialized(struct sacd_host_io *io, uint64_t size)
{
    uint8_t master[2048], header[2][2048], *buffer;
    const unsigned slots[] = {0x48, 0x40};
    uint32_t toc_lsn[2] = {0}, audio_first[2] = {0}, audio_last[2] = {0};
    unsigned toc_count[2] = {0};
    if (sacd_geometry_probe(&io->lease, &io->geometry)) return -1;
    if (append_extent(io, 510u*2048u, io->geometry.sector_size == 2048 ? 2048 : 8) ||
        append_extent(io, 510u*2064u+12, io->geometry.sector_size == 2064 ? 2048 : 8) ||
        sacd_sector_read(&io->lease, &io->geometry, 510, master, io->extents, io->extent_count))
        return -1;
    if (master[0x80] && append_extent(io,
        511u * (uint64_t)io->geometry.sector_size + io->geometry.payload_offset, 2048))
        return -1;
    /* Admit both primary and backup extents before reading any TOC body. */
    for (unsigned i = 0; i < 2; ++i) {
        uint32_t primary = rb32(master + slots[i]);
        uint32_t backup = rb32(master + slots[i] + 4);
        unsigned count = rb16(master + (i ? 0x54 : 0x56));
        if (!primary && !backup && !count) continue;
        if (!primary || count < 2 || count > 64) return -1;
        toc_lsn[i] = primary; toc_count[i] = count;
        for (unsigned k = 0; k < 2; ++k) {
            uint32_t sector = k ? backup : primary;
            if (!sector) continue;
            uint64_t pos = (uint64_t)sector * io->geometry.sector_size;
            uint64_t len = (uint64_t)count * io->geometry.sector_size;
            struct sacd_extent proposed = {pos, pos + len};
            if (pos > size || len > size - pos) return -1;
            for (unsigned x = 0; x < io->extent_count; ++x)
                if (intersects(proposed, io->extents[x])) return -1;
            if (append_extent(io, pos, len)) return -1;
        }
    }
    io->metadata_count = io->extent_count;
    /* Read only the TOC headers first. Establish both audio ranges and reject
     * any overlap with either geometry's master or with any TOC copy. */
    for (unsigned i = 0; i < 2; ++i) {
        if (!toc_lsn[i]) continue;
        if (sacd_sector_read(&io->lease, &io->geometry, toc_lsn[i], header[i],
                             io->extents, io->metadata_count)) return -1;
        if (memcmp(header[i], i ? "TWOCHTOC" : "MULCHTOC", 8) ||
            rb16(header[i]+10) != toc_count[i]) return -1;
        audio_first[i] = rb32(header[i]+0x48); audio_last[i] = rb32(header[i]+0x4c);
        if (audio_first[i] > audio_last[i] || audio_last[i] >= size / io->geometry.sector_size) {
            io->lease.status = SACD_IO_BOUNDS; return -1;
        }
        struct sacd_extent audio = {(uint64_t)audio_first[i]*io->geometry.sector_size,
            ((uint64_t)audio_last[i]+1)*io->geometry.sector_size};
        for (unsigned x = 0; x < io->metadata_count; ++x)
            if (intersects(audio, io->extents[x])) { io->lease.status = SACD_IO_BOUNDS; return -1; }
        if (i && toc_lsn[0]) {
            struct sacd_extent previous = {(uint64_t)audio_first[0]*io->geometry.sector_size,
                ((uint64_t)audio_last[0]+1)*io->geometry.sector_size};
            if (intersects(audio, previous)) { io->lease.status = SACD_IO_BOUNDS; return -1; }
        }
    }
    for (unsigned i = 0; i < 2; ++i) {
        struct sacd_inventory inventory;
        struct sacd_access_list access;
        uint8_t *toc;
        if (!toc_lsn[i]) continue;
        toc = malloc((size_t)toc_count[i] * 2048);
        if (!toc) return -1;
        int bad = 0;
        for (unsigned n = 0; n < toc_count[i]; ++n)
            if (sacd_sector_read(&io->lease, &io->geometry, (uint64_t)toc_lsn[i]+n,
                                 toc + (size_t)n*2048, io->extents, io->metadata_count)) { bad = 1; break; }
        if (!bad && (sacd_inventory_area(toc, (size_t)toc_count[i]*2048, &inventory) != SACD_INVENTORY_OK ||
            sacd_program_table_read(toc, (size_t)toc_count[i]*2048, &inventory, &io->areas[io->area_count]))) bad = 1;
        if (!bad) {
            io->access_status[io->area_count] = sacd_access_list_read(toc, (size_t)toc_count[i]*2048,
                &inventory, &io->areas[io->area_count], &access);
            if (io->access_status[io->area_count] == SACD_ACCESS_INVALID) bad = 1;
        }
        free(toc);
        if (bad) return -1;
        io->program_ids[io->area_count++] = i + 1;
    }
    if (!io->area_count) return -1;
    buffer = av_malloc(2048);
    if (!buffer) return -1;
    io->avio = avio_alloc_context(buffer, 2048, 0, io, read_cb, NULL, seek_cb);
    if (!io->avio) { av_free(buffer); return -1; }
    io->avio->direct = 1;
    return 0;
}
int sacd_host_prepare(struct sacd_host_io *io, int fd, uint64_t start, uint64_t size,
                      const _Atomic uint64_t *generation, uint64_t epoch)
{
    if (!io) return -1;
    memset(io, 0, sizeof(*io));
    if (sacd_source_init(&io->lease, fd, start, size, generation, epoch,
                         8u*1024u*1024u, 8192, deadline())) return -1;
    return sacd_host_prepare_initialized(io, size);
}
int sacd_host_prepare_borrowed(struct sacd_host_io *io, void *context,
                      int (*read_at)(void *, uint64_t, void *, size_t),
                      enum sacd_io_status (*validate)(void *), uint64_t size,
                      const _Atomic uint64_t *generation, uint64_t epoch)
{
    if (!io) return -1;
    memset(io, 0, sizeof(*io));
    if (sacd_source_init_borrowed(&io->lease, context, read_at, validate, size, generation, epoch,
                                  8u*1024u*1024u, 8192, deadline())) return -1;
    return sacd_host_prepare_initialized(io, size);
}
int sacd_host_enable_audio(struct sacd_host_io *io, unsigned program_id)
{
    struct sacd_program_table *a = NULL;
    if (!io || !io->avio || io->lease.status != SACD_IO_OK) return -1;
    for (unsigned i = 0; i < io->area_count; ++i)
        if (io->program_ids[i] == program_id) a = &io->areas[i];
    if (!a) return -1;
    io->extent_count = io->metadata_count;
    if (append_extent(io, (uint64_t)a->audio_start_lsn * io->geometry.sector_size,
        ((uint64_t)a->audio_end_lsn - a->audio_start_lsn + 1) * io->geometry.sector_size)) return -1;
    /* No cached bytes from an old selected area survive the ownership switch. */
    io->avio->buf_ptr = io->avio->buf_end = io->avio->buffer;
    io->avio->eof_reached = 0;
    io->cursor = (uint64_t)a->audio_start_lsn * io->geometry.sector_size;
    io->avio->pos = io->cursor;
    return sacd_source_rearm(&io->lease, 8u*1024u*1024u, 8192, deadline());
}
enum sacd_access_status sacd_host_seek_admission(const struct sacd_host_io *io,
                                                 unsigned program_id)
{
    if (!io) return SACD_ACCESS_INVALID;
    for (unsigned i = 0; i < io->area_count; ++i)
        if (io->program_ids[i] == program_id) return io->access_status[i];
    return SACD_ACCESS_INVALID;
}
int sacd_host_baseline_master_probe(struct sacd_host_io *io)
{
    uint64_t offset;
    struct sacd_extent extra;
    if (!io || !io->avio || io->extent_count != io->metadata_count) return -1;
    offset = io->geometry.sector_size == 2064 ? 510u*2048u : 510u*2064u+12;
    if (offset > io->lease.grant_size || 2048 > io->lease.grant_size - offset) return -1;
    extra = (struct sacd_extent){offset, offset + 2048};
    for (unsigned i = 0; i < io->area_count; ++i) {
        struct sacd_extent audio = {
            (uint64_t)io->areas[i].audio_start_lsn * io->geometry.sector_size,
            ((uint64_t)io->areas[i].audio_end_lsn + 1) * io->geometry.sector_size};
        if (intersects(extra, audio)) return -1;
    }
    if (append_extent(io, offset, 2048)) return -1;
    io->metadata_count = io->extent_count;
    return 0;
}
void sacd_host_retire(struct sacd_host_io *io)
{
    if (io && io->avio) { av_freep(&io->avio->buffer); avio_context_free(&io->avio); }
}
