/* SPDX-License-Identifier: GPL-3.0-only */
#include "path_probe.h"
#include "sf2_owner.h"
#include "smf0.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#if defined(__APPLE__)
extern FILE *plain_fopen(const char *, const char *) __asm("_fopen");
#endif

static int settings(fluid_settings_t *s) {
  return fluid_settings_setnum(s, "synth.sample-rate", 48000) == FLUID_OK &&
         fluid_settings_setnum(s, "synth.gain", 0.05) == FLUID_OK &&
         fluid_settings_setint(s, "synth.polyphony", 128) == FLUID_OK &&
         fluid_settings_setint(s, "synth.cpu-cores", 1) == FLUID_OK &&
         fluid_settings_setint(s, "synth.reverb.active", 0) == FLUID_OK &&
         fluid_settings_setint(s, "synth.chorus.active", 0) == FLUID_OK &&
         fluid_settings_setint(s, "synth.dynamic-sample-loading", 0) ==
             FLUID_OK &&
         fluid_settings_setstr(s, "synth.midi-bank-select", "gm") == FLUID_OK;
}
static int render(fluid_synth_t *s, unsigned frames, unsigned chunk,
                  float *peak, FILE *out, const atomic_uint_fast64_t *epoch) {
  float buf[4096 * 2];
  while (frames) {
    if (!epoch || atomic_load(epoch) != 1 || !chunk)
      return 0;
    unsigned n = frames < chunk ? frames : chunk;
    if (n > 4096)
      n = 4096;
    if (fluid_synth_write_float(s, n, buf, 0, 2, buf, 1, 2) != FLUID_OK)
      return 0;
    for (unsigned i = 0; i < n * 2; i++) {
      if (!isfinite(buf[i]) || fabsf(buf[i]) > 1.0f)
        return 0;
      if (fabsf(buf[i]) > *peak)
        *peak = fabsf(buf[i]);
    }
    if (atomic_load(epoch) != 1)
      return 0;
    if (out && fwrite(buf, sizeof(float), n * 2, out) != n * 2)
      return 0;
    frames -= n;
  }
  return 1;
}
/* Cleanup is discarded and never included in score or release frame counts. */
static int retire_voices(fluid_synth_t *s, const atomic_uint_fast64_t *epoch,
                         unsigned *discarded) {
  int q = fluid_synth_get_internal_bufsize(s),
      before = fluid_synth_get_active_voice_count(s);
  if (q <= 0 || q > 4096 || fluid_synth_all_sounds_off(s, -1) != FLUID_OK)
    return 0;
  *discarded = 0;
  float discarded_peak = 0;
  while (fluid_synth_get_active_voice_count(s) > 0 && *discarded < 96000) {
    if (*discarded + 2u * (unsigned)q > 96000 ||
        !render(s, q, q, &discarded_peak, NULL, epoch))
      return 0;
    *discarded += (unsigned)q;
  }
  int remaining = fluid_synth_get_active_voice_count(s);
  float silence_peak = 0;
  if (remaining || !render(s, q, q, &silence_peak, NULL, epoch) ||
      silence_peak != 0.0f)
    return 0;
  *discarded += (unsigned)q;
  printf("{\"phase\":\"retirement\",\"voices_before\":%d,\"voices_after\":%d,"
         "\"discarded_frames\":%u,\"silence_peak\":%.9g}\n",
         before, remaining, *discarded, silence_peak);
  return 1;
}
static int send_event(fluid_synth_t *s, const smf_event *e) {
  int c = e->status & 15;
  switch (e->status & 0xf0) {
  case 0x80:
    return fluid_synth_noteoff(s, c, e->a);
  case 0x90:
    return e->b ? fluid_synth_noteon(s, c, e->a, e->b)
                : fluid_synth_noteoff(s, c, e->a);
  case 0xb0:
    return fluid_synth_cc(s, c, e->a, e->b);
  case 0xc0:
    return fluid_synth_program_change(s, c, e->a);
  case 0xe0:
    return fluid_synth_pitch_bend(s, c, e->a | (e->b << 7));
  default:
    return FLUID_FAILED;
  }
}
static int score(fluid_synth_t *s, const char *path, FILE *out, unsigned chunk,
                 atomic_uint_fast64_t *epoch) {
  FILE *f = fopen(path, "rb");
  if (!f)
    return 0;
  if (fseek(f, 0, SEEK_END)) {
    fclose(f);
    return 0;
  }
  long size = ftell(f);
  rewind(f);
  if (size < 0 || size > 1048576) {
    fclose(f);
    return 0;
  }
  unsigned char *d = malloc(size ? size : 1);
  if (!d || fread(d, 1, size, f) != (size_t)size) {
    free(d);
    fclose(f);
    return 0;
  }
  fclose(f);
  int q = fluid_synth_get_internal_bufsize(s);
  smf_score sc;
  int ok = smf0_parse(d, size, q, epoch, 1, &sc);
  free(d);
  if (!ok)
    return 0;
  uint64_t cursor = 0;
  float peak = 0;
  for (size_t i = 0; i < sc.count; i++) {
    smf_event *e = &sc.events[i];
    if (e->effective < cursor || e->effective - cursor > 192000 ||
        e->effective - e->desired >= (uint64_t)q || atomic_load(epoch) != 1) {
      ok = 0;
      break;
    }
    if (!render(s, (unsigned)(e->effective - cursor), chunk, &peak, out,
                epoch)) {
      ok = 0;
      break;
    }
    int voices_before = fluid_synth_get_active_voice_count(s);
    if (send_event(s, e) != FLUID_OK) {
      ok = 0;
      break;
    }
    cursor = e->effective;
    printf("{\"phase\":\"event\",\"tick\":%llu,\"numerator\":%llu,"
           "\"denominator\":%llu,\"desired\":%llu,\"effective\":%llu,"
           "\"status\":%u,\"a\":%u,\"b\":%u,\"voices_before\":%d,\"voices_"
           "after\":%d}\n",
           (unsigned long long)e->tick, (unsigned long long)e->numerator,
           (unsigned long long)e->denominator, (unsigned long long)e->desired,
           (unsigned long long)e->effective, e->status, e->a, e->b,
           voices_before, fluid_synth_get_active_voice_count(s));
    if ((e->status & 0xf0) == 0xb0 && (e->a == 7 || e->a == 11 || e->a == 64)) {
      int value = -1;
      if (fluid_synth_get_cc(s, e->status & 15, e->a, &value) != FLUID_OK ||
          value != e->b) {
        ok = 0;
        break;
      }
      printf("{\"phase\":\"control\",\"controller\":%u,\"value\":%d}\n", e->a,
             value);
    }
    if ((e->status & 0xf0) == 0xe0) {
      int value = -1, expected = e->a | (e->b << 7);
      if (fluid_synth_get_pitch_bend(s, e->status & 15, &value) != FLUID_OK ||
          value != expected) {
        ok = 0;
        break;
      }
      printf("{\"phase\":\"pitch\",\"value\":%d}\n", value);
    }
  }
  uint64_t end = ((sc.final_frame + q - 1) / q) * q;
  if (end < cursor || end + 96000 > 192000)
    ok = 0;
  if (ok)
    ok = render(s, (unsigned)(end - cursor + 96000), chunk, &peak, out, epoch);
  int voices_at_end = fluid_synth_get_active_voice_count(s);
  printf("{\"phase\":\"score\",\"frames\":%llu,\"quantum\":%d,\"peak\":%.9g,"
         "\"tail\":\"%s\",\"voices_at_end\":%d}\n",
         (unsigned long long)(end + 96000), q, peak,
         voices_at_end ? "capped_2s" : "natural", voices_at_end);
  if (fluid_synth_all_sounds_off(s, 0) != FLUID_OK)
    ok = 0;
  smf0_free(&sc);
  return ok;
}
int main(int argc, char **argv) {
  if (argc != 7) {
    fprintf(stderr, "sf2 notes midi output action chunk\n");
    return 2;
  }
  atomic_uint_fast64_t epoch;
  atomic_init(&epoch, 1);
  sf_owner owner;
  if (!sf_owner_open(&owner, argv[1], &epoch, 1)) {
    fprintf(stderr, "owner failure=%d\n", owner.error);
    sf_owner_close(&owner);
    if (!strcmp(argv[5], "identityfail")) {
      printf("{\"phase\":\"identity_failure\",\"error\":%d,\"close_count\":%d,"
             "\"close_error\":%d}\n",
             owner.error, owner.close_count, owner.close_error);
      return owner.error == SF_IDENTITY && owner.close_count == 1 &&
                     !owner.close_error
                 ? 0
                 : 1;
    }
    return 1;
  }
  if (!strcmp(argv[5], "atomicfail")) {
    int ok = sf_test_partial_failure_atomic(&owner);
    sf_owner_close(&owner);
    sf_owner_close(&owner);
    printf("{\"phase\":\"atomic_failure\",\"intact\":%d,\"error\":%d,\"close_"
           "count\":%d,\"close_error\":%d}\n",
           ok, owner.error, owner.close_count, owner.close_error);
    return ok && owner.close_count == 1 && !owner.close_error ? 0 : 1;
  }
  fluid_settings_t *cfg = new_fluid_settings();
  fluid_synth_t *s = NULL;
  int result = 0, id = -1;
  if (!cfg || !settings(cfg) || (s = new_fluid_synth(cfg)) == NULL ||
      !sf_install_loader(&owner, cfg, s))
    goto done;
  if (fluid_synth_set_interp_method(s, -1, FLUID_INTERP_4THORDER) != FLUID_OK)
    goto done;
  printf("{\"phase\":\"settings\",\"rate\":48000,\"gain\":0.05,\"polyphony\":"
         "128,\"dynamic_loading\":0,\"quantum\":%d}\n",
         fluid_synth_get_internal_bufsize(s));
  if (!strcmp(argv[5], "canary")) {
    struct stat status;
    path_probe_begin(argv[1], owner.virtual_id);
    FILE *file = fopen(argv[1], "rb");
    unsigned ext_hits = path_probe_fopen_count();
    FILE *plain_file = plain_fopen(argv[1], "rb");
    unsigned plain_hits = path_probe_fopen_count() - ext_hits;
    int plain_close = plain_file ? fclose(plain_file) : -1;
    int stat_result = stat(argv[1], &status);
    int close_result = file ? fclose(file) : -1;
    unsigned op = path_probe_fopen_count(), st = path_probe_stat_count();
    path_probe_end();
    printf("{\"phase\":\"canary\",\"fopen\":%u,\"stat\":%u,\"status\":%d,"
           "\"close\":%d,\"extended_hits\":%u,\"plain_hits\":%u}\n",
           op, st, stat_result, close_result, ext_hits, plain_hits);
    result = file && plain_file && !plain_close && !stat_result &&
             !close_result && ext_hits > 0 && plain_hits > 0 && st > 0;
    goto done;
  }
  if (!strcmp(argv[5], "path")) {
    path_probe_begin(argv[1], owner.virtual_id);
    id = sf_owner_load(&owner, s, argv[1]);
    unsigned op = path_probe_fopen_count(), st = path_probe_stat_count();
    path_probe_end();
    printf("{\"phase\":\"path\",\"id\":%d,\"fopen\":%u,\"stat\":%u,\"denied\":%"
           "d}\n",
           id, op, st, owner.denied);
    result = 1;
    goto done;
  }
  if (!strcmp(argv[5], "openfail") || !strcmp(argv[5], "readfail") ||
      !strcmp(argv[5], "cancelfail")) {
    owner.force_open_failure = !strcmp(argv[5], "openfail");
    owner.force_read_failure = !strcmp(argv[5], "readfail");
    owner.force_cancel_read = !strcmp(argv[5], "cancelfail");
    path_probe_begin(argv[1], owner.virtual_id);
    id = sf_owner_load(&owner, s, owner.virtual_id);
    unsigned op = path_probe_fopen_count(), st = path_probe_stat_count();
    path_probe_end();
    printf("{\"phase\":\"fault\",\"id\":%d,\"fopen\":%u,\"stat\":%u,\"error\":%"
           "d}\n",
           id, op, st, owner.error);
    result = id < 0 && owner.error ==
                           (!strcmp(argv[5], "cancelfail") ? SF_CANCEL : SF_IO);
    goto done;
  }
  path_probe_begin(argv[1], owner.virtual_id);
  id = sf_owner_load(&owner, s, owner.virtual_id);
  unsigned op = path_probe_fopen_count(), st = path_probe_stat_count();
  path_probe_end();
  if (id < 0 || owner.error)
    goto done;
  printf("{\"phase\":\"load\",\"id\":%d,\"fopen\":%u,\"stat\":%u}\n", id, op,
         st);
  if (!strcmp(argv[5], "cancel-render")) {
    float peak = 0;
    atomic_fetch_add(&epoch, 1);
    result = !render(s, 64, 64, &peak, NULL, &epoch);
    printf(
        "{\"phase\":\"cancel_render\",\"emitted_frames\":0,\"cancelled\":%d}\n",
        result);
    goto done;
  }
  if (!strcmp(argv[5], "load")) {
    result = 1;
    goto done;
  }
  fluid_sfont_t *font = fluid_synth_get_sfont_by_id(s, id);
  if (!font)
    goto done;
  fluid_sfont_iteration_start(font);
  fluid_preset_t *preset;
  while ((preset = fluid_sfont_iteration_next(font)))
    printf("{\"phase\":\"preset\",\"bank\":%d,\"program\":%d}\n",
           fluid_preset_get_banknum(preset), fluid_preset_get_num(preset));
  FILE *notes = fopen(argv[2], "r");
  if (!notes)
    goto done;
  unsigned discarded = 0;
  if (!retire_voices(s, &epoch, &discarded)) {
    fclose(notes);
    goto done;
  }
  for (int i = 0; i < 128; i++) {
    int program, note, velocity, actualid, bank, actualprog;
    int pre_voices = fluid_synth_get_active_voice_count(s);
    if (pre_voices != 0 ||
        fscanf(notes, "%d %d %d", &program, &note, &velocity) != 3 ||
        program != i ||
        fluid_synth_program_select(s, 0, id, 0, i) != FLUID_OK ||
        fluid_synth_get_program(s, 0, &actualid, &bank, &actualprog) !=
            FLUID_OK ||
        actualid != id || bank != 0 || actualprog != i ||
        fluid_synth_noteon(s, 0, note, velocity) != FLUID_OK) {
      fclose(notes);
      goto done;
    }
    int voices = fluid_synth_get_active_voice_count(s);
    float peak = 0;
    if (!render(s, 4096, 512, &peak, NULL, &epoch) ||
        fluid_synth_noteoff(s, 0, note) != FLUID_OK ||
        !render(s, 4096, 512, &peak, NULL, &epoch) || !voices || peak <= 0 ||
        !retire_voices(s, &epoch, &discarded)) {
      fclose(notes);
      goto done;
    }
    printf("{\"phase\":\"gm\",\"program\":%d,\"note\":%d,\"velocity\":%d,"
           "\"voices\":%d,\"peak\":%.9g,\"frames\":8192,\"tail\":\"capped\","
           "\"pre_voices\":%d,\"cleanup_frames\":%u}\n",
           i, note, velocity, voices, peak, pre_voices, discarded);
  }
  if (fclose(notes))
    goto done;
  if (fluid_synth_program_select(s, 9, id, 128, 0) != FLUID_OK)
    goto done;
  for (int i = 0; i < 3; i++) {
    int note = (int[]){35, 38, 42}[i];
    float peak = 0;
    if (fluid_synth_noteon(s, 9, note, 100) != FLUID_OK ||
        !render(s, 4096, 512, &peak, NULL, &epoch) ||
        fluid_synth_noteoff(s, 9, note) != FLUID_OK || peak <= 0 ||
        !retire_voices(s, &epoch, &discarded))
      goto done;
    printf("{\"phase\":\"drum\",\"wire_channel\":9,\"bank\":128,\"program\":0,"
           "\"note\":%d,\"peak\":%.9g}\n",
           note, peak);
  }
  if (fluid_synth_program_select(s, 0, id, 16383, 0) != FLUID_FAILED ||
      fluid_synth_program_select(s, 0, id, 0, 0) != FLUID_OK)
    goto done;
  printf("{\"phase\":\"fallback\",\"requested_bank\":16383,\"result\":"
         "\"explicit_bank0\"}\n");
  if (!strcmp(argv[5], "replay")) {
    if (fluid_synth_system_reset(s) != FLUID_OK ||
        !retire_voices(s, &epoch, &discarded))
      goto done;
  }
  FILE *output = fopen(argv[4], "wb");
  if (!output)
    goto done;
  result =
      score(s, argv[3], output, (unsigned)strtoul(argv[6], NULL, 10), &epoch);
  if (fclose(output))
    result = 0;
  if (result && !strcmp(argv[5], "replay")) {
    if (fluid_synth_cc(s, 0, 64, 127) != FLUID_OK ||
        fluid_synth_noteon(s, 0, 60, 100) != FLUID_OK ||
        fluid_synth_system_reset(s) != FLUID_OK) {
      result = 0;
      goto done;
    }
    if (!retire_voices(s, &epoch, &discarded)) {
      result = 0;
      goto done;
    }
    char replay_path[4096];
    if (snprintf(replay_path, sizeof(replay_path), "%s.replay", argv[4]) >=
        (int)sizeof(replay_path)) {
      result = 0;
      goto done;
    }
    FILE *again = fopen(replay_path, "wb");
    if (!again) {
      result = 0;
      goto done;
    }
    result =
        score(s, argv[3], again, (unsigned)strtoul(argv[6], NULL, 10), &epoch);
    if (fclose(again))
      result = 0;
    printf("{\"phase\":\"reset_replay\",\"prior_held_note_cleared\":1,"
           "\"voices\":%d}\n",
           fluid_synth_get_active_voice_count(s));
  }
done:
  if (s)
    delete_fluid_synth(s);
  if (cfg)
    delete_fluid_settings(cfg);
  struct rusage usage;
  if (getrusage(RUSAGE_SELF, &usage)) {
    memset(&usage, 0, sizeof(usage));
    result = 0;
  }
  printf(
      "{\"phase\":\"retire\",\"error\":%d,\"opens\":%d,\"closes\":%d,"
      "\"handles\":%d,\"read_bytes\":%llu,\"operations\":%llu,\"max_"
      "request\":%llu,\"staging_peak\":%llu,\"polls\":%llu,\"callback_reads\":%"
      "llu,\"kernel_reads\":%llu,\"fstats\":%llu,\"callback_seeks\":%llu,"
      "\"callback_tells\":%llu,\"max_rss\":%ld}\n",
      owner.error, owner.callback_open, owner.callback_close, owner.handles,
      (unsigned long long)owner.bytes, (unsigned long long)owner.operations,
      (unsigned long long)owner.max_request,
      (unsigned long long)owner.staging_peak, (unsigned long long)owner.polls,
      (unsigned long long)owner.callback_reads,
      (unsigned long long)owner.kernel_reads, (unsigned long long)owner.fstats,
      (unsigned long long)owner.callback_seeks,
      (unsigned long long)owner.callback_tells, usage.ru_maxrss);
  if (owner.handles || owner.callback_open != owner.callback_close ||
      usage.ru_maxrss > 1073741824L)
    result = 0;
  sf_owner_close(&owner);
  sf_owner_close(&owner);
  printf("{\"phase\":\"fd_close\",\"count\":%d,\"error\":%d}\n",
         owner.close_count, owner.close_error);
  if (owner.close_count != 1 || owner.close_error)
    result = 0;
  return result ? 0 : 1;
}
