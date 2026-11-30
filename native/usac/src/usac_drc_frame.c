/* Private adapter for the exact patched libxaac pin; no public ABI. */
#include "usac_drc_frame.h"
#include <limits.h>
#include <string.h>
#include "impd_type_def.h"
#include "impd_error_standards.h"
#include "impd_apicmd_standards.h"
#include "impd_memory_standards.h"
#include "impd_drc_bitbuffer.h"
#include "impd_drc_extr_delta_coded_info.h"
#include "ixheaac_constants.h"
#include "impd_drc_common.h"
#include "impd_drc_struct.h"
#include "impd_drc_interface.h"
#include "impd_parametric_drc_dec.h"
#include "impd_drc_gain_dec.h"
#include "impd_drc_filter_bank.h"
#include "impd_drc_multi_band.h"
#include "impd_drc_process_audio.h"
#include "impd_drc_eq.h"
#include "impd_drc_gain_decoder.h"
#include "impd_drc_config_params.h"
#include "impd_drc_api_defs.h"
#include "impd_drc_definitions.h"
#include "impd_drc_hashdefines.h"
#include "impd_drc_peak_limiter.h"
#include "impd_drc_selection_process.h"
#include "impd_drc_api_struct_def.h"
extern IA_ERRORCODE ia_drc_dec_api(pVOID, WORD32, WORD32, pVOID);
_Static_assert(MAX_DRC_BS_BUF_SIZE == 2304, "wrong libxaac DRC pin");

int usac_drc_frame_status_snapshot(const usac_drc_frame_owner *owner, usac_drc_effective_status *out) {
    if (!owner || !owner->object || !out) return 0;
    const ia_drc_api_struct *d = owner->object;
    const ia_drc_sel_proc_output_struct *selection = d->str_payload.pstr_drc_sel_proc_output;
    if (!d->p_state || !selection || selection->num_sel_drc_sets < 0 || selection->num_sel_drc_sets > 3 ||
        selection->num_sel_drc_sets > SUB_DRC_COUNT || d->str_config.sampling_rate < 0 ||
        d->str_config.num_ch_in < 0 || d->str_config.num_ch_out < 0 || d->str_config.frame_size < 0 ||
        d->str_config.pcm_size < 0) return 0;
    memset(out, 0, sizeof(*out));
    out->rate = (unsigned)d->str_config.sampling_rate;
    out->input_channels = (unsigned)d->str_config.num_ch_in; out->output_channels = (unsigned)d->str_config.num_ch_out;
    out->pcm_bits = (unsigned)d->str_config.pcm_size; out->nominal_frames = (unsigned)d->str_config.frame_size;
    out->configured_effect = d->str_config.effect_type; out->configured_target_loudness = d->str_config.target_loudness;
    out->configured_normalization = d->str_config.loud_norm_flag; out->limiter = d->str_config.peak_limiter;
    out->downmix = selection->downmix_matrix_present; out->delay_frames = d->p_state->delay_in_output;
    out->boost = selection->boost; out->compress = selection->compress;
    out->applied_loudness_gain = selection->loudness_normalization_gain_db;
    out->selected_count = selection->num_sel_drc_sets;
    for (int i = 0; i < out->selected_count; ++i) {
        out->selected_drc[i] = selection->sel_drc_set_ids[i];
        out->selected_downmix[i] = selection->sel_downmix_ids[i];
    }
    return 1;
}

usac_drc_frame_status usac_drc_frame(usac_drc_frame_owner *owner, const usac_drc_frame_input *in, usac_drc_frame_output *out) {
    if (!owner || !in || !out || owner->failed) return USAC_DRC_FRAME_FAILED;
    memset(out, 0, sizeof(*out));
    ia_drc_api_struct *d = owner->object;
    if (!d || !d->p_state || !d->pp_mem || !d->str_bit_handler.it_bit_buf || !d->str_payload.pstr_drc_sel_proc_output ||
        d->pp_mem[IA_DRC_INPUT_IDX] != owner->input || d->pp_mem[IA_DRC_OUTPUT_IDX] != owner->output ||
        in->sequence != owner->next_sequence || owner->next_sequence == UINT64_MAX ||
        in->gain_state == USAC_DRC_GAIN_UNAVAILABLE || in->configuration_changed || in->crossfade ||
        owner->rate == 0 || owner->rate > 96000 || owner->channels < 1 || owner->channels > 2 ||
        !in->frames || in->frames != owner->nominal_frames || in->frames > 4096 ||
        !in->pcm || in->pcm_bytes != (size_t)in->frames * owner->channels * 3 ||
        in->pcm_bytes > owner->input_capacity || in->pcm_bytes > owner->output_capacity ||
        (in->gain_state == USAC_DRC_GAIN_PRESENT && (!in->gain || !in->gain_bytes || in->gain_bytes > MAX_DRC_BS_BUF_SIZE)) ||
        (in->gain_state == USAC_DRC_GAIN_ABSENT && (in->gain || in->gain_bytes || !owner->have_gain_history)) ||
        (in->gain_state != USAC_DRC_GAIN_PRESENT && in->gain_state != USAC_DRC_GAIN_ABSENT) ||
        d->str_config.sampling_rate != (WORD32)owner->rate || d->str_config.num_ch_in != (WORD32)owner->channels ||
        d->str_config.num_ch_out != (WORD32)owner->channels || d->str_config.pcm_size != 24 ||
        d->str_config.frame_size != (WORD32)owner->nominal_frames || d->p_state->delay_in_output != 0 ||
        d->str_config.peak_limiter || d->str_payload.pstr_drc_sel_proc_output->downmix_matrix_present ||
        d->str_config.parametric_drc_delay || d->str_config.eq_delay || d->str_config.audio_delay_samples) {
        owner->failed = 1; return USAC_DRC_FRAME_UNSUPPORTED;
    }
    ia_drc_bits_handler_struct *b = &d->str_bit_handler;
    if (in->gain_bytes) memcpy(b->it_bit_buf, in->gain, in->gain_bytes);
    b->num_bytes_bs = b->num_total_bytes = b->num_byts_cur = (WORD32)in->gain_bytes;
    b->num_bytes_offset_bs = b->num_bits_offset_bs = b->num_bits_read_bs = 0;
    b->num_bytes_read_bs = b->byte_index_bs = b->cpy_over = 0;
    b->usbdac_gain_present = in->gain_state == USAC_DRC_GAIN_PRESENT;
    b->usbdac_exact_gain_bits = 0;
    memcpy(owner->input, in->pcm, in->pcm_bytes);
    WORD32 input_bytes = (WORD32)in->pcm_bytes, output_bytes = 0;
    if (ia_drc_dec_api(d, IA_API_CMD_SET_INPUT_BYTES, 0, &input_bytes) != IA_NO_ERROR ||
        ia_drc_dec_api(d, IA_API_CMD_EXECUTE, IA_CMD_TYPE_DO_EXECUTE, NULL) != IA_NO_ERROR ||
        ia_drc_dec_api(d, IA_API_CMD_GET_OUTPUT_BYTES, 0, &output_bytes) != IA_NO_ERROR ||
        output_bytes < 0 || (size_t)output_bytes != in->pcm_bytes || d->p_state->delay_in_output != 0 ||
        d->str_config.num_ch_out != (WORD32)owner->channels || d->str_config.pcm_size != 24 ||
        b->usbdac_exact_gain_bits < 0 || (size_t)b->usbdac_exact_gain_bits > in->gain_bytes * 8) {
        owner->failed = 1; return USAC_DRC_FRAME_FAILED;
    }
    if (in->gain_state == USAC_DRC_GAIN_PRESENT) {
        /* Pinned in-band USAC producer fills the unused low bits of the last
         * byte with ones. A whole unread byte is never alignment stuffing. */
        size_t trailing = in->gain_bytes * 8 - (size_t)b->usbdac_exact_gain_bits;
        if (trailing > 7 || (trailing &&
            (in->gain[in->gain_bytes - 1] & ((1U << trailing) - 1U)) != ((1U << trailing) - 1U))) {
            owner->failed = 1; return USAC_DRC_FRAME_FAILED;
        }
    }
    out->pcm = owner->output; out->pcm_bytes = (size_t)output_bytes; out->frames = in->frames;
    out->channels = owner->channels; out->rate = owner->rate; out->consumed_gain_bits = (size_t)b->usbdac_exact_gain_bits;
    if (in->gain_state == USAC_DRC_GAIN_PRESENT) owner->have_gain_history = 1;
    b->num_bytes_bs = b->num_total_bytes = b->num_byts_cur = b->num_bytes_offset_bs = 0;
    b->num_bits_offset_bs = b->num_bits_read_bs = b->num_bytes_read_bs = b->byte_index_bs = b->cpy_over = 0;
    b->usbdac_gain_present = b->usbdac_exact_gain_bits = 0;
    ++owner->next_sequence;
    return USAC_DRC_FRAME_OK;
}
