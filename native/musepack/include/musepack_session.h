#ifndef USBDAC_MUSEPACK_SESSION_H
#define USBDAC_MUSEPACK_SESSION_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct um_session um_session;
typedef enum um_status {
    UM_OK, UM_END_VERIFIED, UM_END_UNVERIFIED, UM_SOURCE_IO, UM_CANCELLED, UM_UNSUPPORTED,
    UM_CORRUPT, UM_RESOURCE_LIMIT, UM_BAD_ARGUMENT
} um_status;

/* A source stays owned by the caller through um_close. Reads return bytes, zero
 * only at EOF, and a negative value for failure. All offsets are relative to
 * the previously granted source. */
typedef struct um_source {
    void *context;
    int32_t (*read)(void *context, void *buffer, int32_t length);
    int (*seek)(void *context, int64_t offset);
    int64_t (*position)(void *context);
    int64_t (*length)(void *context);
    int (*cancelled)(void *context);
    int positional;
} um_source;

typedef struct um_info {
    uint32_t version, sample_rate, channels, true_gapless;
    uint64_t declared_samples, beginning_silence;
} um_info;

/* Normal EOS is reported only after a complete encoded-ending receipt. */
um_status um_open(const um_source *source, um_session **out);
um_status um_get_info(const um_session *session, um_info *out);
um_status um_decode(um_session *session, const float **samples, uint32_t *frames);
void um_close(um_session *session);

#ifdef __cplusplus
}
#endif
#endif
