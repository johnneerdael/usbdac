#ifndef USBDAC_SID_SESSION_H
#define USBDAC_SID_SESSION_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef struct sid_session sid_session;
typedef enum sid_status { SID_OK, SID_INTERVAL_END, SID_BAD_ARGUMENT, SID_SOURCE_IO, SID_SOURCE_CHANGED, SID_CORRUPT, SID_UNSUPPORTED_PROFILE, SID_NEEDS_ASSET, SID_INVALID_SONG, SID_RESOURCE_BUSY, SID_LIMIT, SID_CANCELLED, SID_SEEK_UNAVAILABLE, SID_RENDER_FAILURE, SID_RETIREMENT_FAILED } sid_status;
typedef struct sid_source { void *context; uint64_t size; int64_t (*read_at)(void *,uint64_t,void *,size_t); int (*validate)(void *); int (*cancelled)(void *); int rom_independent_attested; } sid_source;
typedef struct sid_info { uint32_t songs, selected_song, installed_sids; uint64_t frame, generated, discarded, cycles, interval, epoch; uint8_t source_sha256[32]; } sid_info;
/* Caller-owned input bytes are copied before return; no ROM is bundled. */
typedef struct sid_roms { const uint8_t *kernal; size_t kernal_size; const uint8_t *basic; size_t basic_size; const uint8_t *character; size_t character_size; } sid_roms;
/* Only one owner may call operations other than cancel concurrently. Close waits
   for the owner and must not race with a new operation using the same pointer. */
sid_status sid_open(const sid_source *, uint64_t interval, sid_session **);
sid_status sid_open_with_roms(const sid_source *, const sid_roms *, uint64_t interval, sid_session **);
sid_status sid_inspect(sid_session *, sid_info *);
sid_status sid_render(sid_session *, size_t frames, const int16_t **pcm, size_t *available);
sid_status sid_consume(sid_session *, size_t frames);
sid_status sid_select(sid_session *, uint32_t one_based_song, uint64_t epoch);
sid_status sid_seek(sid_session *, uint64_t frame, uint64_t epoch);
sid_status sid_registers(sid_session *, uint8_t regs[32]);
void sid_request_epoch(sid_session *, uint64_t epoch);
void sid_cancel(sid_session *);
sid_status sid_close(sid_session *);
const char *sid_status_name(sid_status);
#ifdef __cplusplus
}
#endif
#endif
