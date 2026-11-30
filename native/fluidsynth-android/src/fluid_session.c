/* SPDX-License-Identifier: GPL-3.0-only */
#define _FILE_OFFSET_BITS 64
#include "fluid_session.h"
#include "smf0.h"
#include <math.h>
#include <stdlib.h>

struct fluid_session {
    sf2_borrowed owner;
    fluid_settings_t *settings;
    fluid_synth_t *synth;
    smf_score score;
    atomic_uint_fast64_t *generation;
    uint64_t expected, rendered, emitted, end;
    size_t next;
    unsigned quantum, pending, consumed;
    float block[1024 * 2];
#ifdef USBDAC_SESSION_PROBES
    uint64_t event_frames[8192];
#endif
};
static int valid(fluid_session *s) { return atomic_load(s->generation) == s->expected && sf2_borrowed_resource_ok(&s->owner); }
static int event(fluid_synth_t *s, const smf_event *e) {
    int c = e->status & 15;
    switch (e->status & 0xf0) {
    case 0x80: return fluid_synth_noteoff(s,c,e->a);
    case 0x90: return e->b ? fluid_synth_noteon(s,c,e->a,e->b) : fluid_synth_noteoff(s,c,e->a);
    case 0xa0: return fluid_synth_key_pressure(s,c,e->a,e->b);
    case 0xb0: return fluid_synth_cc(s,c,e->a,e->b);
    case 0xc0: return fluid_synth_program_change(s,c,e->a);
    case 0xd0: return fluid_synth_channel_pressure(s,c,e->a);
    case 0xe0: return fluid_synth_pitch_bend(s,c,e->a | (e->b << 7));
    default: return FLUID_FAILED;
    }
}
int fluid_session_create(fluid_session **out, int fd, int64_t base, int64_t length, const struct stat *identity,
                                    atomic_uint_fast64_t *generation, uint64_t epoch, uint64_t lease,
                                    const uint8_t *midi, size_t size) {
    if (!out) return 0;
    *out = NULL;
    fluid_session *s = calloc(1, sizeof(*s));
    if (!s) return 0;
    *out = s;
    s->generation = generation; s->expected = epoch;
    if (!midi || size > 1048576 || !sf2_borrowed_init(&s->owner,fd,base,length,identity,generation,epoch,lease)) goto fail;
    s->settings = new_fluid_settings();
    if (!s->settings ||
        fluid_settings_setnum(s->settings,"synth.sample-rate",48000) != FLUID_OK ||
        fluid_settings_setnum(s->settings,"synth.gain",0.05) != FLUID_OK ||
        fluid_settings_setint(s->settings,"synth.polyphony",128) != FLUID_OK ||
        fluid_settings_setint(s->settings,"synth.cpu-cores",1) != FLUID_OK ||
        fluid_settings_setint(s->settings,"synth.reverb.active",0) != FLUID_OK ||
        fluid_settings_setint(s->settings,"synth.chorus.active",0) != FLUID_OK ||
        fluid_settings_setint(s->settings,"synth.dynamic-sample-loading",0) != FLUID_OK ||
        fluid_settings_setstr(s->settings,"synth.midi-bank-select","gm") != FLUID_OK) goto fail;
    s->synth = new_fluid_synth(s->settings);
    if (!s->synth || !sf2_borrowed_install(&s->owner,s->settings,s->synth) ||
        fluid_synth_set_interp_method(s->synth,-1,FLUID_INTERP_4THORDER) != FLUID_OK) goto fail;
    int q = fluid_synth_get_internal_bufsize(s->synth);
    if (q != 64) goto fail;
    if (!smf0_parse(midi,size,(unsigned)q,generation,epoch,&s->score)) return atomic_load(generation) == epoch ? -2 : 0;
    for (size_t i = 0; i < s->score.count; ++i) {
        int kind = s->score.events[i].status & 0xf0;
        if (kind != 0x80 && kind != 0x90 && kind != 0xa0 && kind != 0xb0 && kind != 0xc0 && kind != 0xd0 && kind != 0xe0) return -2;
    }
    s->quantum = (unsigned)q;
    if (s->score.final_frame > UINT64_MAX - (unsigned)q - 96000) goto fail;
    s->end = ((s->score.final_frame + (unsigned)q - 1) / (unsigned)q) * (unsigned)q + 96000;
    if (!valid(s) || sf2_borrowed_load(&s->owner,s->synth) < 0 || !valid(s)) goto fail;
    return 1;
fail:
    return 0;
}
int fluid_session_pull(fluid_session *s, const float **out) {
    if (!s || !out || !valid(s)) return -1;
    if (s->pending > s->consumed) { *out = s->block + 2 * s->consumed; return (int)(s->pending - s->consumed); }
    while (s->next < s->score.count && s->score.events[s->next].effective == s->rendered) {
        if (!valid(s)) return -1;
#ifdef USBDAC_SESSION_PROBES
        s->event_frames[s->next] = s->rendered;
#endif
        if (event(s->synth, &s->score.events[s->next++]) != FLUID_OK) return -1;
    }
    if (s->next < s->score.count && s->score.events[s->next].effective < s->rendered) return -1;
    if (s->rendered >= s->end) return 0;
    uint64_t limit = s->end - s->rendered;
    if (s->next < s->score.count && s->score.events[s->next].effective - s->rendered < limit)
        limit = s->score.events[s->next].effective - s->rendered;
    unsigned n = (unsigned)(limit < 1024 ? limit : 1024);
    if (!n || fluid_synth_write_float(s->synth,n,s->block,0,2,s->block,1,2) != FLUID_OK || !valid(s)) return -1;
    for (unsigned i = 0; i < n * 2; ++i) if (!isfinite(s->block[i]) || fabsf(s->block[i]) > 1.0f) return -1;
    s->rendered += n; s->pending = n; s->consumed = 0; *out = s->block; return (int)n;
}
int fluid_session_ack(fluid_session *s, unsigned n) {
    if (!s || !valid(s) || n > s->pending - s->consumed) return 0;
    s->consumed += n; s->emitted += n; return 1;
}
uint64_t fluid_session_emitted(const fluid_session *s) { return s ? s->emitted : 0; }
int fluid_session_resource_limit(const fluid_session *s) { return s ? s->owner.resource_limit : 0; }
void fluid_session_timeline(const fluid_session *s, uint64_t out[4]) {
    out[0] = s->score.final_frame;
    out[1] = s->score.count ? s->score.events[s->score.count - 1].effective : 0;
    out[2] = s->end;
    out[3] = s->emitted;
}
int fluid_session_retire_voices(fluid_session *s, uint64_t *discarded, int *voices_before) {
    *discarded = 0; *voices_before = 0;
    if (!s || !s->synth) return 1;
    int q = fluid_synth_get_internal_bufsize(s->synth);
    if (q <= 0 || q > 1024) return 0;
    *voices_before = fluid_synth_get_active_voice_count(s->synth);
    if (*voices_before < 0 || fluid_synth_all_sounds_off(s->synth,-1) != FLUID_OK) return 0;
    float buf[1024 * 2];
    while (fluid_synth_get_active_voice_count(s->synth) > 0) {
        if (*discarded + (uint64_t)q > 96000 || fluid_synth_write_float(s->synth,q,buf,0,2,buf,1,2) != FLUID_OK) return 0;
        *discarded += (uint64_t)q;
    }
    if (*discarded + (uint64_t)q > 96000 || fluid_synth_write_float(s->synth,q,buf,0,2,buf,1,2) != FLUID_OK) return 0;
    *discarded += (uint64_t)q;
    for (int i=0;i<q*2;i++) if (buf[i] != 0.0f) return 0;
    return 1;
}
#ifdef USBDAC_SESSION_PROBES
size_t fluid_session_dispatched(const fluid_session *s) { return s ? s->next : 0; }
const smf_event *fluid_session_event_at(const fluid_session *s, size_t i) {
    return s && i < s->next ? &s->score.events[i] : NULL;
}
const sf2_borrowed *fluid_session_owner_stats(const fluid_session *s) { return s ? &s->owner : NULL; }
uint64_t fluid_session_event_frame(const fluid_session *s, size_t i) {
    return s && i < s->next ? s->event_frames[i] : UINT64_MAX;
}
#endif
int fluid_session_destroy(fluid_session *s) {
    if (!s) return 1;
    if (s->synth) { delete_fluid_synth(s->synth); s->synth = NULL; }
    if (s->settings) { delete_fluid_settings(s->settings); s->settings = NULL; }
    smf0_free(&s->score);
    s->score.events = NULL; s->score.count = 0;
    int retired = sf2_borrowed_callbacks_quiescent(&s->owner);
    if (retired) free(s);
    return retired;
}
