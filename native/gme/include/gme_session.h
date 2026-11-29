#ifndef USBDAC_GME_SESSION_H
#define USBDAC_GME_SESSION_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef struct ug_session ug_session;
typedef enum ug_status {
  UG_OK,
  UG_INTERVAL_END,
  UG_SOURCE_IO,
  UG_SOURCE_CHANGED,
  UG_UNSUPPORTED,
  UG_INVALID_PROGRAM,
  UG_CORRUPT,
  UG_LIMIT,
  UG_CANCELLED,
  UG_SEEK_UNAVAILABLE,
  UG_RENDER_FAILED,
  UG_RETIREMENT_FAILED,
  UG_BAD_ARGUMENT
} ug_status;
typedef int64_t (*ug_read_fn)(void *, uint64_t, void *, size_t);
typedef int (*ug_validate_fn)(void *);
typedef int (*ug_cancel_fn)(void *);
typedef struct ug_source {
  void *context;
  uint64_t length;
  ug_read_fn read;
  ug_validate_fn validate;
  ug_cancel_fn cancelled;
} ug_source;
typedef struct ug_info {
  uint32_t programs, selected_program, sample_rate;
  uint64_t frame_cursor, generated_frames, interval_frames, epoch;
  int engine_ended_early, compressed, active, autoload_limit;
  unsigned char source_sha256[32], inner_sha256[32];
  int length_ms, intro_ms, loop_ms, estimated_play_ms;
  double equalizer_treble, equalizer_bass;
  char system[16385], game[16385], song[16385], author[16385], copyright[16385],
      comment[16385], dumper[16385], warning[1025];
} ug_info;
typedef enum ug_source_profile {
  UG_PROFILE_VGM_PSG = 1,
  UG_PROFILE_NSF1 = 2,
  UG_PROFILE_NSFE = 3,
  UG_PROFILE_SPC = 4, UG_PROFILE_GBS = 5, UG_PROFILE_HES = 6,
  UG_PROFILE_AY = 7, UG_PROFILE_KSS = 8, UG_PROFILE_SAP = 9,
  UG_PROFILE_VGM_YM2612 = 10
} ug_source_profile;
typedef struct ug_program_table {
  uint32_t profile, logical_count, physical_count, default_physical, auth_count;
  unsigned char map_sha256[32];
  unsigned char nsf_header_fields[96];
  char source_auth[4][16385];
} ug_program_table;
typedef struct ug_program_info {
  uint32_t logical, physical, default_physical;
  int32_t source_time_ms;
  int has_label, has_time;
  char label[16385];
} ug_program_info;
typedef enum ug_end_policy { UG_FIXED_INTERVAL = 0, UG_AUTOMATIC_END = 1 } ug_end_policy;
typedef enum ug_end_reason { UG_END_NONE = 0, UG_POLICY_INTERVAL_END = 1,
                             UG_ENGINE_END_OBSERVED_BLOCK = 2 } ug_end_reason;
typedef struct ug_termination {
  uint32_t version, policy, quantum, reason;
  uint64_t ceiling, generated, consumed;
  int has_observation, has_endpoint, cached_endpoint_ack;
  uint64_t observation_start, observation_end, endpoint;
} ug_termination;
/* One serialized owner calls all functions except cancel, which is thread-safe.
 * Source callbacks remain valid until prepare returns. render's borrowed
 * samples remain valid until consume, seek, select, or close; partial
 * consumption preserves the unconsumed bytes. Frames are signed 16-bit
 * interleaved stereo. */
ug_status ug_prepare(const ug_source *, uint64_t interval_frames,
                     ug_session **);
ug_status ug_inspect(const ug_session *, ug_info *);
ug_status ug_programs(const ug_session *, ug_program_table *);
ug_status ug_program(const ug_session *, uint32_t logical, ug_program_info *);
ug_status ug_select(ug_session *, uint32_t program, uint64_t epoch);
ug_status ug_configure_termination(ug_session *, ug_end_policy, uint64_t ceiling);
ug_status ug_termination_snapshot(const ug_session *, ug_termination *);
ug_status ug_render(ug_session *, size_t requested_frames,
                    const int16_t **samples, size_t *frames);
ug_status ug_consume(ug_session *, size_t frames);
ug_status ug_seek(ug_session *, uint64_t target_frame, uint64_t epoch);
void ug_cancel(ug_session *);
int ug_is_cancelled(const ug_session *);
void ug_close(ug_session *);
const char *ug_status_name(ug_status);
/* Bounded diagnostic from the most recent operation on this thread. */
const char *ug_error_detail(void);
#ifdef __cplusplus
}
#endif
#endif
