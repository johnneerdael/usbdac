/* GPL-3.0-only. Uses the pinned Apache-2.0 libxaac MPEG-D DRC API. */
#include "usac_drc.h"
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include "ixheaac_type_def.h"
#include "ixheaac_error_standards.h"
#include "ixheaacd_apicmd_standards.h"
#include "impd_apicmd_standards.h"
#include "impd_drc_config_params.h"
#include "impd_drc_common.h"
#include "impd_drc_definitions.h"
#include "impd_memory_standards.h"

extern IA_ERRORCODE ia_drc_dec_api(pVOID object, WORD32 command, WORD32 index, pVOID value);
enum { DRC_MAX_TABLES = 32, DRC_BUFFER = 4096 * 4 * 8, DRC_ALLOC_LIMIT = 64 * 1024 * 1024 };
struct usac_drc {
    void *object, *tables, *memory[DRC_MAX_TABLES];
    unsigned count;
    uint8_t *input, *output;
    size_t input_capacity, output_capacity;
    size_t allocation;
    int configured;
    size_t gain_bytes_admitted;
    int gain_pending;
    unsigned channels, nominal_frames;
#ifdef USBDAC_DRC_FRAMED_INPUT
    usac_drc_frame_owner frame_owner;
    uint8_t config_snapshot[USAC_DRC_CONFIG_LIMIT], loudness_snapshot[USAC_DRC_CONFIG_LIMIT];
    size_t config_snapshot_size, loudness_snapshot_size;
    int requested_effect, requested_target, requested_normalization;
#endif
};
static int call(usac_drc *drc, int command, int index, void *value) {
    return ia_drc_dec_api(drc ? drc->object : NULL, command, index, value) == IA_NO_ERROR;
}
static void *allocate(size_t size, size_t alignment) {
    void *p = NULL;
    if (alignment < sizeof(void *)) alignment = sizeof(void *);
    if (!size || size > DRC_ALLOC_LIMIT || alignment > 65536 ||
        (alignment & (alignment - 1)) || posix_memalign(&p, alignment, size)) return NULL;
    memset(p, 0, size);
    return p;
}
void usac_drc_close(usac_drc *drc) {
    if (!drc) return;
    for (unsigned i = 0; i < drc->count; ++i) free(drc->memory[i]);
    free(drc->tables); free(drc->object); free(drc);
}
usac_drc *usac_drc_open(unsigned rate, unsigned channels, unsigned frames,
                         int effect, int target_loudness, int loudness_normalization, size_t allocation_budget) {
    if (!rate || rate > 96000 || channels < 1 || channels > 2 || !frames || frames > 4096 ||
        effect < -1 || effect > 8 || target_loudness < -63 || target_loudness > 0 ||
        (loudness_normalization != 0 && loudness_normalization != 1) || allocation_budget < sizeof(usac_drc)) return NULL;
    usac_drc *drc = calloc(1, sizeof(*drc));
    if (!drc) return NULL;
    drc->channels = channels;
    drc->nominal_frames = frames;
#ifdef USBDAC_DRC_FRAMED_INPUT
    drc->requested_effect = effect;
    drc->requested_target = target_loudness;
    drc->requested_normalization = loudness_normalization;
#endif
    UWORD32 object_size = 0, table_size = 0, count = 0;
    WORD32 width = 24, rate_value = rate, channel_value = channels, frame_value = frames;
    WORD32 effect_value = effect, target_value = target_loudness, norm_value = loudness_normalization;
    if (!call(NULL, IA_API_CMD_GET_API_SIZE, 0, &object_size) ||
        (size_t)object_size > allocation_budget - sizeof(*drc) ||
        !(drc->object = allocate(object_size, 16)) ||
        !call(drc, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_API_PRE_CONFIG_PARAMS, NULL) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_PCM_WDSZ, &width) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_SAMP_FREQ, &rate_value) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_NUM_CHANNELS, &channel_value) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_FRAME_SIZE, &frame_value) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_DRC_EFFECT_TYPE, &effect_value) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_DRC_TARGET_LOUDNESS, &target_value) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_DRC_LOUD_NORM, &norm_value) ||
        !call(drc, IA_API_CMD_GET_MEMTABS_SIZE, 0, &table_size) ||
        (size_t)table_size > allocation_budget - sizeof(*drc) - (size_t)object_size ||
        !(drc->tables = allocate(table_size, 16)) ||
        !call(drc, IA_API_CMD_SET_MEMTABS_PTR, 0, drc->tables) ||
        !call(drc, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_API_POST_CONFIG_PARAMS, NULL) ||
        !call(drc, IA_API_CMD_GET_N_MEMTABS, 0, &count) || count != 4 || count > DRC_MAX_TABLES) goto fail;
    size_t total = sizeof(*drc);
    if ((size_t)object_size > allocation_budget - total) goto fail;
    total += object_size;
    if ((size_t)table_size > allocation_budget - total) goto fail;
    total += table_size;
    if (total > DRC_ALLOC_LIMIT) goto fail;
    for (unsigned i = 0; i < count; ++i) {
        WORD32 size = 0, alignment = 0, type = 0;
        if (!call(drc, IA_API_CMD_GET_MEM_INFO_SIZE, i, &size) ||
            !call(drc, IA_API_CMD_GET_MEM_INFO_ALIGNMENT, i, &alignment) ||
            !call(drc, IA_API_CMD_GET_MEM_INFO_TYPE, i, &type) || size < 0 || alignment <= 0) goto fail;
        if ((i == IA_DRC_PERSIST_IDX && type != IA_MEMTYPE_PERSIST) ||
            (i == IA_DRC_SCRATCH_IDX && type != IA_MEMTYPE_SCRATCH) ||
            (type == IA_MEMTYPE_PERSIST && i != IA_DRC_PERSIST_IDX) ||
            (type == IA_MEMTYPE_SCRATCH && i != IA_DRC_SCRATCH_IDX) ||
            (type == IA_MEMTYPE_INPUT && i != IA_DRC_INPUT_IDX) ||
            (type == IA_MEMTYPE_OUTPUT && i != IA_DRC_OUTPUT_IDX) ||
            (i == IA_DRC_INPUT_IDX && type != IA_MEMTYPE_INPUT) ||
            (i == IA_DRC_OUTPUT_IDX && type != IA_MEMTYPE_OUTPUT)) goto fail;
        size_t required = (size_t)size;
        /* The API also accepts variable-length configuration/gain payloads in
         * its input slot, so reserve the same bounded region for both uses. */
        if ((i == IA_DRC_INPUT_IDX || i == IA_DRC_OUTPUT_IDX) && required < DRC_BUFFER) required = DRC_BUFFER;
        if (!required || required > DRC_ALLOC_LIMIT - total || required > allocation_budget - total ||
            !(drc->memory[i] = allocate(required, (size_t)alignment))) goto fail;
        total += required; drc->count = i + 1;
        if (!call(drc, IA_API_CMD_SET_MEM_PTR, i, drc->memory[i])) goto fail;
        if (i == IA_DRC_INPUT_IDX) { drc->input = drc->memory[i]; drc->input_capacity = required; }
        if (i == IA_DRC_OUTPUT_IDX) { drc->output = drc->memory[i]; drc->output_capacity = required; }
    }
    if (!drc->input || !drc->output || !call(drc, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_SET_BUFF_PTR, NULL)) goto fail;
    drc->allocation = total;
    return drc;
fail:
    usac_drc_close(drc); return NULL;
}
size_t usac_drc_allocation(const usac_drc *drc) { return drc ? drc->allocation : 0; }
static int copy_payload(usac_drc *drc, const uint8_t *data, size_t bytes, int length_command, int copy_command) {
    if (!data || !bytes || bytes > drc->input_capacity || bytes > INT_MAX) return 0;
    WORD32 length = (WORD32)bytes, split = 1;
    memcpy(drc->input, data, bytes);
    return call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_BITS_FORMAT, &split) &&
           call(drc, length_command, 0, &length) && call(drc, IA_API_CMD_INIT, copy_command, NULL);
}
int usac_drc_configure(usac_drc *drc, const uint8_t *const *loudness,
                       const size_t *loudness_sizes, unsigned loudness_count,
                       const uint8_t *const *configs, const size_t *config_sizes,
                       unsigned config_count) {
    if (!drc || loudness_count > 16 || config_count > 16 ||
        (loudness_count && (!loudness || !loudness_sizes)) || (config_count && (!configs || !config_sizes))) return 0;
    int present = 0;
    unsigned present_loudness = 0, present_configs = 0;
    for (unsigned i = 0; i < loudness_count; ++i) present_loudness += loudness_sizes[i] != 0;
    for (unsigned i = 0; i < config_count; ++i) present_configs += config_sizes[i] != 0;
    /* Multiple records need a specified identity/composition, not last-wins. */
    if (present_loudness > 1 || present_configs > 1 || present_loudness != present_configs) return 0;
    for (unsigned i = 0; i < loudness_count; ++i)
        if (loudness_sizes[i]) {
            if (loudness_sizes[i] > MAX_BS_BUF_SIZE || !copy_payload(drc, loudness[i], loudness_sizes[i],
                IA_API_CMD_SET_INPUT_BYTES_IL_BS, IA_CMD_TYPE_INIT_CPY_IL_BSF_BUFF)) return 0;
            present = 1;
        }
    for (unsigned i = 0; i < config_count; ++i)
        if (config_sizes[i]) {
            if (config_sizes[i] > MAX_BS_BUF_SIZE || !copy_payload(drc, configs[i], config_sizes[i],
                IA_API_CMD_SET_INPUT_BYTES_IC_BS, IA_CMD_TYPE_INIT_CPY_IC_BSF_BUFF)) return 0;
            present = 1;
        }
    if (!present) { drc->configured = 0; return 1; }
    if (!call(drc, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_PROCESS, NULL)) return 0;
#ifdef USBDAC_DRC_FRAMED_INPUT
    drc->frame_owner = (usac_drc_frame_owner){
        .object = drc->object, .input = drc->input, .output = drc->output,
        .input_capacity = drc->input_capacity, .output_capacity = drc->output_capacity,
        .channels = drc->channels, .nominal_frames = drc->nominal_frames,
    };
    /* Public GET returns the configured rate. The other effective settings
     * require internal inspection, not successful setters. */
    WORD32 actual_rate = 0;
    if (!call(drc, IA_API_CMD_GET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_SAMP_FREQ, &actual_rate) ||
        actual_rate <= 0 || actual_rate > 96000) return 0;
    drc->frame_owner.rate = (unsigned)actual_rate;
    usac_drc_effective_status effective;
    if (!usac_drc_frame_status_snapshot(&drc->frame_owner, &effective) ||
        effective.configured_effect != drc->requested_effect || effective.configured_target_loudness != drc->requested_target ||
        effective.configured_normalization != drc->requested_normalization || effective.limiter || effective.downmix ||
        effective.rate != (unsigned)actual_rate || effective.input_channels != drc->channels ||
        effective.output_channels != drc->channels || effective.pcm_bits != 24 ||
        effective.nominal_frames != drc->nominal_frames || effective.delay_frames) return 0;
#endif
    drc->configured = 1; return 1;
}
#ifdef USBDAC_DRC_FRAMED_INPUT
usac_drc_frame_status usac_drc_process_frame(usac_drc *drc, const usac_drc_frame_input *input, usac_drc_frame_output *output) {
    if (!drc || !drc->configured) return USAC_DRC_FRAME_FAILED;
    return usac_drc_frame(&drc->frame_owner, input, output);
}
int usac_drc_effective_snapshot(const usac_drc *drc, usac_drc_effective_status *status) {
    return drc && drc->configured && usac_drc_frame_status_snapshot(&drc->frame_owner, status);
}
usac_drc_frame_status usac_drc_process_slice(usac_drc *drc, const usac_drc_slice *slice,
                                              int permit_absence, usac_drc_frame_output *output) {
    if (!drc || drc->frame_owner.failed || !slice || !output || (permit_absence != 0 && permit_absence != 1) ||
        !slice->pcm || !slice->config_bytes || slice->config_bytes > USAC_DRC_CONFIG_LIMIT ||
        !slice->loudness_bytes || slice->loudness_bytes > USAC_DRC_CONFIG_LIMIT ||
        slice->gain_bytes > USAC_DRC_GAIN_LIMIT || slice->config_changed || slice->crossfade ||
        (slice->gain_state == USAC_DRC_GAIN_ABSENT && !permit_absence)) {
        if (drc) drc->frame_owner.failed = 1;
        return USAC_DRC_FRAME_UNSUPPORTED;
    }
    if (!drc->configured) {
        const uint8_t *config[] = { slice->config }, *loudness[] = { slice->loudness };
        if (!usac_drc_configure(drc, loudness, &slice->loudness_bytes, 1,
                                config, &slice->config_bytes, 1)) {
            drc->frame_owner.failed = 1;
            return USAC_DRC_FRAME_FAILED;
        }
        memcpy(drc->config_snapshot, slice->config, slice->config_bytes);
        memcpy(drc->loudness_snapshot, slice->loudness, slice->loudness_bytes);
        drc->config_snapshot_size = slice->config_bytes;
        drc->loudness_snapshot_size = slice->loudness_bytes;
    } else if (drc->config_snapshot_size != slice->config_bytes ||
               drc->loudness_snapshot_size != slice->loudness_bytes ||
               memcmp(drc->config_snapshot, slice->config, slice->config_bytes) ||
               memcmp(drc->loudness_snapshot, slice->loudness, slice->loudness_bytes)) {
        drc->frame_owner.failed = 1;
        return USAC_DRC_FRAME_UNSUPPORTED;
    }
    if (slice->sample_rate != drc->frame_owner.rate || slice->channels != drc->channels) {
        drc->frame_owner.failed = 1;
        return USAC_DRC_FRAME_UNSUPPORTED;
    }
    const usac_drc_frame_input input = {
        .sequence = slice->sequence, .gain_state = slice->gain_state,
        .gain = slice->gain_state == USAC_DRC_GAIN_PRESENT ? slice->gain : NULL,
        .gain_bytes = slice->gain_bytes, .pcm = slice->pcm, .pcm_bytes = slice->pcm_bytes,
        .frames = slice->frames, .configuration_changed = slice->config_changed, .crossfade = slice->crossfade,
    };
    return usac_drc_frame(&drc->frame_owner, &input, output);
}
#endif
int usac_drc_gain(usac_drc *drc, const uint8_t *gain, size_t size) {
    if (!drc || drc->gain_pending) return 0;
    /* A zero getter length does not establish explicit USAC absence. The
     * upstream setter below is a no-op in this pin and cannot make it safe. */
    if (!size) return 0;
    WORD32 present = size ? 1 : 0;
    if (!call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_GAIN_STREAM_FLAG, &present)) return 0;
    if (!drc->configured) return 0;
    /* The upstream bit handler accumulates byte counts across calls; the
     * wrapper must never let its append exceed the actual persistent array. */
    if (size > MAX_DRC_BS_BUF_SIZE - drc->gain_bytes_admitted ||
        !copy_payload(drc, gain, size, IA_API_CMD_SET_INPUT_BYTES_BS, IA_CMD_TYPE_INIT_CPY_BSF_BUFF)) return 0;
    drc->gain_bytes_admitted += size;
    drc->gain_pending = 1;
    return 1;
}
int usac_drc_process(usac_drc *drc, const uint8_t *input, size_t bytes,
                     unsigned frames, int config_changed, int crossfade,
                     const uint8_t **output, size_t *output_bytes) {
    if (!drc || !input || !output || !output_bytes || bytes > drc->input_capacity || bytes > INT_MAX ||
        frames == 0 || frames != drc->nominal_frames || config_changed || crossfade ||
        bytes != (size_t)frames * drc->channels * 3) return 0;
    if (!drc->configured) { *output = input; *output_bytes = bytes; return 1; }
    WORD32 length = (WORD32)bytes, frame_value = (WORD32)frames, changed = config_changed, fade = crossfade, actual = 0;
    memcpy(drc->input, input, bytes);
    if (!call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_FRAME_SIZE, &frame_value) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_CONFIG_CHANGED, &changed) ||
        !call(drc, IA_API_CMD_SET_CONFIG_PARAM, IA_DRC_DEC_CONFIG_PARAM_APPLY_CROSSFADE, &fade) ||
        !call(drc, IA_API_CMD_SET_INPUT_BYTES, 0, &length) ||
        !call(drc, IA_API_CMD_EXECUTE, IA_CMD_TYPE_DO_EXECUTE, NULL) ||
        !call(drc, IA_API_CMD_GET_OUTPUT_BYTES, 0, &actual) || actual < 0 || (size_t)actual != bytes ||
        (size_t)actual > drc->output_capacity) return 0;
    drc->gain_pending = 0;
    *output = drc->output; *output_bytes = (size_t)actual; return 1;
}
