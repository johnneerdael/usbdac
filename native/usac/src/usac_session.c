/* GPL-3.0-only. Decoder is the pinned Apache-2.0 libxaac implementation. */
#include "usac_session.h"
#include "usac_drc.h"

#include <limits.h>
#include <stdlib.h>
#include <string.h>

#include "ixheaac_type_def.h"
#include "ixheaac_error_standards.h"
#include "ixheaacd_apicmd_standards.h"
#include "ixheaacd_memory_standards.h"
#include "ixheaacd_aac_config.h"
#include "ixheaacd_error_codes.h"

extern IA_ERRORCODE ixheaacd_dec_api(pVOID object, WORD32 command,
                                    WORD32 index, pVOID value);

enum { MAX_TABLES = 32, MAX_ALLOC = 64 * 1024 * 1024,
       MAX_TOTAL_ALLOC = 128 * 1024 * 1024,
       MAX_BUFFER = 16 * 1024 * 1024, MAX_SLICES = 32 };
struct usac_session {
    void *object;
    void *tables;
    void *memory[MAX_TABLES];
    unsigned count;
    unsigned char *input;
    unsigned char *output;
    size_t input_capacity;
    size_t output_capacity;
    int32_t *normalized;
    size_t normalized_capacity;
    size_t allocation;
    int initialized;
    int input_over;
    int finished;
    int failed;
    usac_settings settings;
    uint8_t expected_drc_config[768], expected_drc_loudness[768];
    usac_drc *drc;
    unsigned drc_rate, drc_channels;
#ifdef USBDAC_DRC_FRAMED_INPUT
    uint64_t access_unit, drc_sequence;
#endif
};

static int command(usac_session *s, int command_id, int index, void *value) {
    return ixheaacd_dec_api(s ? s->object : NULL, command_id, index, value) == IA_NO_ERROR;
}

static void *allocate_aligned(size_t size, size_t alignment) {
    void *pointer = NULL;
    if (alignment < sizeof(void *)) alignment = sizeof(void *);
    if (!size || size > MAX_ALLOC || alignment > 65536 ||
        (alignment & (alignment - 1)) != 0 || posix_memalign(&pointer, alignment, size)) return NULL;
    memset(pointer, 0, size);
    return pointer;
}

void usac_close(usac_session *s) {
    if (!s) return;
    for (unsigned i = 0; i < s->count; ++i) free(s->memory[i]);
    free(s->tables);
    free(s->object);
    free(s->normalized);
    usac_drc_close(s->drc);
    free(s);
}

size_t usac_input_capacity(const usac_session *s) {
    return s ? s->input_capacity : 0;
}
int usac_reserve_temporary(usac_session *s, size_t bytes) {
    if (!s || bytes > MAX_TOTAL_ALLOC - s->allocation) return 0;
    s->allocation += bytes;
    return 1;
}
void usac_release_temporary(usac_session *s, size_t bytes) {
    if (s && bytes <= s->allocation) s->allocation -= bytes;
}

usac_status usac_open(const usac_settings *settings, usac_session **out) {
    if (!out || !settings || (settings->drc_enabled != 0 && settings->drc_enabled != 1) ||
        settings->drc_effect < -1 || settings->drc_effect > 8 || settings->target_loudness < -63 ||
        settings->target_loudness > 0 || (settings->loudness_normalization != 0 && settings->loudness_normalization != 1) ||
        (settings->drc_enabled && (!settings->drc_config || !settings->drc_loudness ||
            settings->drc_config_bytes == 0 || settings->drc_config_bytes > 768 ||
            settings->drc_loudness_bytes == 0 || settings->drc_loudness_bytes > 768)))
        return USAC_INVALID;
    *out = NULL;
#ifndef USBDAC_DRC_FRAMED_INPUT
    if (settings->drc_enabled) return USAC_UNSUPPORTED;
#endif
    usac_session *s = calloc(1, sizeof(*s));
    if (!s) return USAC_LIMIT;
    s->settings = *settings;
    if (settings->drc_enabled) {
        memcpy(s->expected_drc_config, settings->drc_config, settings->drc_config_bytes);
        memcpy(s->expected_drc_loudness, settings->drc_loudness, settings->drc_loudness_bytes);
        s->settings.drc_config = s->expected_drc_config;
        s->settings.drc_loudness = s->expected_drc_loudness;
    }
    UWORD32 object_size = 0, table_size = 0, count = 0;
    size_t total_alloc = 0;
    if (!command(NULL, IA_API_CMD_GET_API_SIZE, 0, &object_size) ||
        object_size > MAX_TOTAL_ALLOC - sizeof(*s) ||
        !(s->object = allocate_aligned(object_size, 16)) ||
        !command(s, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_API_PRE_CONFIG_PARAMS, NULL)) goto fail;
    WORD32 width = 24, enabled = 1, disabled = 0;
    if (!command(s, IA_API_CMD_SET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_PCM_WDSZ, &width) ||
        !command(s, IA_API_CMD_SET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_MP4FLAG, &enabled) ||
        !command(s, IA_API_CMD_SET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_DOWNMIX, &disabled) ||
        !command(s, IA_API_CMD_SET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_TOSTEREO, &disabled) ||
        !command(s, IA_API_CMD_SET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_ERROR_CONCEALMENT, &disabled) ||
        !command(s, IA_API_CMD_SET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_PEAK_LIMITER, &enabled) ||
        !command(s, IA_API_CMD_GET_MEMTABS_SIZE, 0, &table_size) ||
        table_size > MAX_TOTAL_ALLOC - sizeof(*s) - (size_t)object_size ||
        !(s->tables = allocate_aligned(table_size, 16)) ||
        !command(s, IA_API_CMD_SET_MEMTABS_PTR, 0, s->tables) ||
        !command(s, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_API_POST_CONFIG_PARAMS, NULL) ||
        !command(s, IA_API_CMD_GET_N_MEMTABS, 0, &count) || count == 0 || count > MAX_TABLES) goto fail;
    total_alloc = sizeof(*s);
#ifdef USBDAC_DRC_FRAMED_INPUT
    if (sizeof(usac_drc_slice) > MAX_TOTAL_ALLOC - total_alloc) goto fail;
    total_alloc += sizeof(usac_drc_slice);
#endif
    if ((size_t)object_size > MAX_TOTAL_ALLOC - total_alloc) goto fail;
    total_alloc += (size_t)object_size;
    if ((size_t)table_size > MAX_TOTAL_ALLOC - total_alloc) goto fail;
    total_alloc += (size_t)table_size;
    for (unsigned i = 0; i < count; ++i) {
        WORD32 size = 0, alignment = 0, type = 0;
        if (!command(s, IA_API_CMD_GET_MEM_INFO_SIZE, i, &size) ||
            !command(s, IA_API_CMD_GET_MEM_INFO_ALIGNMENT, i, &alignment) ||
            !command(s, IA_API_CMD_GET_MEM_INFO_TYPE, i, &type) || size <= 0 || alignment <= 0 ||
            (size_t)size > MAX_TOTAL_ALLOC - total_alloc ||
            !(s->memory[i] = allocate_aligned((size_t)size, (size_t)alignment))) goto fail;
        total_alloc += (size_t)size;
        s->count = i + 1;
        if (!command(s, IA_API_CMD_SET_MEM_PTR, i, s->memory[i])) goto fail;
        if (type == IA_MEMTYPE_INPUT) { s->input = s->memory[i]; s->input_capacity = (size_t)size; }
        if (type == IA_MEMTYPE_OUTPUT) { s->output = s->memory[i]; s->output_capacity = (size_t)size; }
    }
    if (!s->input || !s->output || s->input_capacity > MAX_BUFFER || s->output_capacity > MAX_BUFFER) goto fail;
    s->allocation = total_alloc;
    *out = s;
    return USAC_OK;
fail:
    usac_close(s);
    return USAC_DECODER_ERROR;
}

static usac_status usac_feed_internal(usac_session *s, const uint8_t *input, size_t bytes,
                      int input_over, size_t *consumed, usac_output *output) {
    if (!s || !consumed || !output || (bytes && !input) || bytes > s->input_capacity || bytes > INT_MAX ||
        (input_over && bytes) || s->finished || (s->input_over && bytes)) return USAC_INVALID;
    *consumed = 0;
    memset(output, 0, sizeof(*output));
    output->initialized = s->initialized;
    if (input_over && !s->initialized) return USAC_DECODER_ERROR;
    if (input_over && !s->input_over) {
        if (!command(s, IA_API_CMD_INPUT_OVER, 0, NULL)) return USAC_DECODER_ERROR;
        s->input_over = 1;
    }
    if (bytes) memcpy(s->input, input, bytes);
    WORD32 supplied = (WORD32)bytes, used = 0, done = 0;
    if (!command(s, IA_API_CMD_SET_INPUT_BYTES, 0, &supplied)) return USAC_DECODER_ERROR;
    if (!s->initialized) {
        IA_ERRORCODE result = ixheaacd_dec_api(s->object, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_PROCESS, NULL);
        if ((result != IA_NO_ERROR && result != IA_XHEAAC_DEC_INIT_NONFATAL_INSUFFICIENT_INPUT_BYTES &&
             result != IA_XHEAAC_DEC_EXE_NONFATAL_INSUFFICIENT_INPUT_BYTES) ||
            !command(s, IA_API_CMD_INIT, IA_CMD_TYPE_INIT_DONE_QUERY, &done) ||
            !command(s, IA_API_CMD_GET_CURIDX_INPUT_BUF, 0, &used) || used < 0 || used > supplied) return USAC_DECODER_ERROR;
        *consumed = (size_t)used;
        s->initialized = done != 0;
        output->initialized = s->initialized;
        return s->initialized ? USAC_OK : USAC_NEED_INPUT;
    }
    IA_ERRORCODE execution = ixheaacd_dec_api(s->object, IA_API_CMD_EXECUTE, IA_CMD_TYPE_DO_EXECUTE, NULL);
    if ((execution != IA_NO_ERROR && execution != IA_XHEAAC_DEC_EXE_NONFATAL_INSUFFICIENT_INPUT_BYTES) ||
        !command(s, IA_API_CMD_EXECUTE, IA_CMD_TYPE_DONE_QUERY, &done) ||
        !command(s, IA_API_CMD_GET_CURIDX_INPUT_BUF, 0, &used) || used < 0 || used > supplied) return USAC_DECODER_ERROR;
    *consumed = (size_t)used;
    if (execution == IA_XHEAAC_DEC_EXE_NONFATAL_INSUFFICIENT_INPUT_BYTES)
        return s->input_over || bytes ? USAC_DECODER_ERROR : USAC_NEED_INPUT;
    /* The pinned USAC input-over branch emits no PCM and leaves preroll
     * counters unchanged. Querying them here would reuse the preceding AU. */
    if (s->input_over) {
        if (!done || used != 0) return USAC_DECODER_ERROR;
        s->finished = 1;
        return USAC_FINISHED;
    }
    if (bytes && used != supplied) return USAC_DECODER_ERROR;
    WORD32 slices = 0, rate = 0, channels = 0, width = 0, aot = 0, channel_mask = 0;
    if (!command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_ENHAACPLUS_DEC_CONFIG_GET_NUM_PRE_ROLL_FRAMES, &slices) ||
        !command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_SAMP_FREQ, &rate) ||
        !command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_NUM_CHANNELS, &channels) ||
        !command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_CHANNEL_MASK, &channel_mask) ||
        !command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_PCM_WDSZ, &width) ||
        !command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_XHEAAC_DEC_CONFIG_PARAM_AOT, &aot) ||
        slices < 0 || slices > MAX_SLICES || rate < 1 || rate > 384000 || channels < 1 || channels > 2 ||
        (channels == 1 && channel_mask != 4) || (channels == 2 && channel_mask != 3) || width != 24 || aot != 42) return USAC_UNSUPPORTED;
    size_t offset = 0, final_offset = 0, final_bytes = 0;
    const unsigned char *final_pcm = NULL;
#ifdef USBDAC_DRC_FRAMED_INPUT
    WORD32 config_changed = 0, crossfade = 0;
    if (s->settings.drc_enabled &&
        (!command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_ENHAACPLUS_DEC_DRC_IS_CONFIG_CHANGED, &config_changed) ||
         !command(s, IA_API_CMD_GET_CONFIG_PARAM, IA_ENHAACPLUS_DEC_DRC_APPLY_CROSSFADE, &crossfade) ||
         config_changed || crossfade || rate > 96000 || s->access_unit == UINT64_MAX)) return USAC_UNSUPPORTED;
#endif
    for (int i = 0; i < slices; ++i) {
#ifdef USBDAC_DRC_FRAMED_INPUT
        usac_drc_slice slice;
        if (s->settings.drc_enabled &&
            (!usac_drc_slice_capture(s->object, s->access_unit, s->drc_sequence, (unsigned)i, i + 1 < slices, &slice) ||
             slice.sample_rate != (unsigned)rate || slice.channels != (unsigned)channels || slice.channel_layout != (unsigned)channels ||
             slice.config_bytes != s->settings.drc_config_bytes || slice.loudness_bytes != s->settings.drc_loudness_bytes ||
             memcmp(slice.config, s->expected_drc_config, slice.config_bytes) ||
             memcmp(slice.loudness, s->expected_drc_loudness, slice.loudness_bytes)))
            return USAC_UNSUPPORTED;
#endif
        WORD32 length = 0;
        if (!command(s, IA_API_CMD_GET_OUTPUT_BYTES, 0, &length) || length < 0 ||
            (size_t)length > s->output_capacity - offset || length % (channels * 3)) return USAC_DECODER_ERROR;
        final_offset = offset; final_bytes = (size_t)length;
        final_pcm = s->output + offset;
#ifdef USBDAC_DRC_FRAMED_INPUT
        if (s->settings.drc_enabled) {
            size_t frames = (size_t)length / ((size_t)channels * 3);
            if (!frames || frames > 4096 || s->drc_sequence == UINT64_MAX) return USAC_UNSUPPORTED;
            slice.pcm = s->output + offset; slice.pcm_bytes = (size_t)length;
            slice.frames = (unsigned)frames;
            if (!s->drc) {
                s->drc = usac_drc_open((unsigned)rate, (unsigned)channels, (unsigned)frames,
                    s->settings.drc_effect, s->settings.target_loudness, s->settings.loudness_normalization,
                    MAX_TOTAL_ALLOC - s->allocation);
                if (!s->drc) return USAC_UNSUPPORTED;
                s->allocation += usac_drc_allocation(s->drc);
            }
            usac_drc_frame_output processed;
            /* Source policy has not established the meaning of absent gain. */
            usac_drc_frame_status status = usac_drc_process_slice(s->drc, &slice, 0, &processed);
            if (status != USAC_DRC_FRAME_OK || processed.pcm_bytes != (size_t)length) return USAC_UNSUPPORTED;
            final_pcm = processed.pcm;
            ++s->drc_sequence;
        }
#endif
        offset += (size_t)length;
    }
#ifdef USBDAC_DRC_FRAMED_INPUT
    if (s->settings.drc_enabled) ++s->access_unit;
#endif
    size_t sample_count = final_bytes / 3;
    if (bytes && sample_count == 0) return USAC_DECODER_ERROR;
    if (sample_count > s->normalized_capacity) {
        size_t extra = (sample_count - s->normalized_capacity) * sizeof(*s->normalized);
        /* realloc may temporarily retain the old block alongside the new. */
        if (sample_count > (MAX_TOTAL_ALLOC - s->allocation) / sizeof(*s->normalized)) return USAC_LIMIT;
        int32_t *resized = realloc(s->normalized, sample_count * sizeof(*resized));
        if (!resized) return USAC_LIMIT;
        s->normalized = resized; s->normalized_capacity = sample_count; s->allocation += extra;
    }
    for (size_t i = 0; i < sample_count; ++i) {
        const unsigned char *p = final_pcm + i * 3;
        uint32_t value = (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16);
        s->normalized[i] = (int32_t)(value << 8);
    }
    output->samples = s->normalized;
    output->frames = sample_count / (size_t)channels;
    output->sample_rate = (unsigned)rate;
    output->channels = (unsigned)channels;
    output->preroll_slices = slices > 0 ? (unsigned)slices - 1 : 0;
    output->preroll_frames = final_offset / ((size_t)channels * 3);
#ifdef USBDAC_DRC_FRAMED_INPUT
    if (s->settings.drc_enabled && sample_count) {
        usac_drc_effective_status effective;
        if (!usac_drc_effective_snapshot(s->drc, &effective) || effective.limiter || effective.downmix ||
            effective.delay_frames || effective.selected_count < 1 || effective.selected_count > 3) return USAC_UNSUPPORTED;
        int active_set = 0;
        for (int i = 0; i < effective.selected_count; ++i) {
            if (effective.selected_drc[i] > 0) active_set = 1;
            if (effective.selected_drc[i] < -1 || effective.selected_drc[i] > 63 ||
                effective.selected_downmix[i] < 0 || effective.selected_downmix[i] > 127) return USAC_UNSUPPORTED;
        }
        if (!active_set) return USAC_UNSUPPORTED;
        output->drc_applied = 1;
        output->drc_effect = effective.configured_effect;
        output->drc_target_loudness = effective.configured_target_loudness;
        output->drc_normalization = effective.configured_normalization;
        output->drc_selected_count = effective.selected_count;
        for (int i = 0; i < effective.selected_count; ++i) {
            output->drc_selected[i] = effective.selected_drc[i];
            output->drc_downmix[i] = effective.selected_downmix[i];
        }
        output->drc_boost = effective.boost; output->drc_compress = effective.compress;
        output->drc_loudness_gain = effective.applied_loudness_gain;
    }
#endif
    if (done) { s->finished = 1; return USAC_FINISHED; }
    return bytes && !used && !final_bytes ? USAC_NEED_INPUT : USAC_OK;
}

usac_status usac_feed(usac_session *s, const uint8_t *input, size_t bytes,
                      int input_over, size_t *consumed, usac_output *output) {
    if (s && s->failed) return USAC_DECODER_ERROR;
    usac_status status = usac_feed_internal(s, input, bytes, input_over, consumed, output);
    if (s && (status == USAC_INVALID || status == USAC_LIMIT || status == USAC_UNSUPPORTED || status == USAC_DECODER_ERROR))
        s->failed = 1;
    return status;
}
