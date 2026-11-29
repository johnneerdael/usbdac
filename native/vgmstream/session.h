#ifndef USBDAC_VGMSTREAM_SESSION_H
#define USBDAC_VGMSTREAM_SESSION_H

#include <stddef.h>
#include <stdint.h>
#include "libvgmstream.h"
#include "host_io.h"

/* Private analytical host interface. Memory open copies input; source-set open
 * retains explicit capabilities. Serialize engine operations. Cross-thread
 * cancellation uses a separately retained source-set handle. */
#define VGM_ADMISSION_VERSION 1
typedef struct vgm_host_session vgm_host_session;
enum { VGM_HOST_ERROR = -1, VGM_HOST_CANCELLED = -2, VGM_HOST_RETIRING = -3,
       VGM_HOST_NO_PROGRESS = -4, VGM_HOST_SOURCE_IO = -5 };
typedef enum { VGM_IO_OK, VGM_IO_DENIED, VGM_IO_LEASE_LIMIT, VGM_IO_CANCELLED,
               VGM_IO_RANGE, VGM_IO_NO_MEMORY, VGM_IO_FAILURE } vgm_io_status;
typedef enum { VGM_OPEN_OK, VGM_OPEN_BAD_ARGUMENT, VGM_OPEN_UNSUPPORTED,
               VGM_OPEN_NO_MEMORY, VGM_OPEN_ENGINE_ERROR, VGM_OPEN_SOURCE_IO,
               VGM_OPEN_CANCELLED, VGM_OPEN_LIMIT, VGM_OPEN_MALFORMED,
               VGM_OPEN_ENCRYPTED, VGM_OPEN_NEEDS_COMPANION } vgm_open_status;
typedef enum { VGM_PROFILE_NONE, VGM_PROFILE_BRSTM_PCM16, VGM_PROFILE_FSB_PCM16,
               VGM_PROFILE_BCSTM_PCM16LE, VGM_PROFILE_BFSTM_PCM16LE,
               VGM_PROFILE_BFSTM_PCM16BE, VGM_PROFILE_WEM_PCM16LE,
               VGM_PROFILE_WEM_PCM16BE, VGM_PROFILE_ADX_FIXED2,
               VGM_PROFILE_ADX_STANDARD3 } vgm_profile;
typedef struct {
    double loop_count, fade_time, fade_delay;
    int ignore_loop, ignore_fade, play_forever;
} vgm_host_policy;

vgm_host_session *vgm_host_open(const char *name, const uint8_t *bytes,
                                size_t length, int program,
                                const vgm_host_policy *policy);
vgm_host_session *vgm_host_open_checked(const char *name, const uint8_t *bytes,
                                        size_t length, int program,
                                        const vgm_host_policy *policy, vgm_open_status *status);
vgm_host_session *vgm_host_open_set(vgm_source_set *sources, const char *main_name,
                                   int program, const vgm_host_policy *policy,
                                   vgm_open_status *status);
const libvgmstream_format_t *vgm_host_format(const vgm_host_session *session);
vgm_profile vgm_host_profile(const vgm_host_session *session);
vgm_io_status vgm_host_io_status(const vgm_host_session *session);
/* Test an explicit virtual-name request against the same bounded resolver. */
vgm_io_status vgm_host_check_name(vgm_host_session *session, const char *name);
/* Validate one engine buffer before exposing it to a caller. */
int vgm_host_buffer_status(int frames, int bytes, size_t stride, int done);
/* Copies one engine buffer; the final buffer may be nonempty with done set. */
int vgm_host_render(vgm_host_session *session, void *buffer, size_t capacity,
                    size_t *bytes, int *frames, int *done);
uint64_t vgm_host_generation(const vgm_host_session *session);
/* A consumer must synchronize generation validation with committing output;
 * a returned buffer alone cannot prevent cancellation immediately afterward. */
int vgm_host_render_generation(vgm_host_session *session, uint64_t generation,
                               void *buffer, size_t capacity, size_t *bytes,
                               int *frames, int *done);
int64_t vgm_host_seek(vgm_host_session *session, int64_t frame);
int vgm_host_select(vgm_host_session *session, int program);
int vgm_host_reset_checked(vgm_host_session *session);
void vgm_host_reset(vgm_host_session *session);
/* Use a retained source-set handle for cross-thread cancellation. Session close
 * must run on its worker after an in-flight call returns. */
void vgm_host_cancel(vgm_host_session *session);
/* Frees the session; a caller-retained source set independently reports child retirement. */
int vgm_host_close(vgm_host_session *session);

#endif
