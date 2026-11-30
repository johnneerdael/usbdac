#include "musepack_session.h"

#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <mpc/mpcdec.h>

struct um_session {
    um_source source;
    mpc_reader reader;
    mpc_demux *demux;
    mpc_streaminfo info;
    float samples[MPC_DECODER_BUFFER_LENGTH];
    int source_failed;
    uint64_t emitted_frames;
    int terminal_confirmed;
    int terminal_unverified;
};

static int32_t source_read(mpc_reader *reader, void *buffer, int32_t length) {
    um_session *session = reader->data;
    int32_t total = 0;
    while (total < length) {
        if (session->source.cancelled(session->source.context)) return total;
        int32_t count = session->source.read(session->source.context,
                                             (unsigned char *) buffer + total, length - total);
        if (count < 0 || count > length - total) { session->source_failed = 1; return total; }
        if (count == 0) break;
        total += count;
    }
    return total;
}

static mpc_bool_t source_seek(mpc_reader *reader, int64_t offset) {
    um_session *session = reader->data;
    if (offset < 0 || !session->source.positional || !session->source.seek(session->source.context, offset)) {
        session->source_failed = 1;
        return MPC_FALSE;
    }
    return MPC_TRUE;
}

static int64_t source_position(mpc_reader *reader) {
    um_session *session = reader->data;
    int64_t result = session->source.position(session->source.context);
    if (result < 0) session->source_failed = 1;
    return result;
}

static int64_t source_length(mpc_reader *reader) {
    um_session *session = reader->data;
    return session->source.length(session->source.context);
}

static mpc_bool_t source_can_seek(mpc_reader *reader) {
    um_session *session = reader->data;
    return session->source.positional ? MPC_TRUE : MPC_FALSE;
}

static int source_cancelled(void *context) {
    um_session *session = context;
    return session->source.cancelled(session->source.context);
}

um_status um_open(const um_source *source, um_session **out) {
    if (!source || !out || !source->read || !source->seek || !source->position ||
        !source->length || !source->cancelled) return UM_BAD_ARGUMENT;
    *out = NULL;
    if (source->cancelled(source->context)) return UM_CANCELLED;
    um_session *session = calloc(1, sizeof(*session));
    if (!session) return UM_RESOURCE_LIMIT;
    session->source = *source;
    session->reader = (mpc_reader) { source_read, source_seek, source_position,
                                    source_length, source_can_seek, session };
    session->demux = mpc_demux_init(&session->reader);
    if (!session->demux || session->source_failed || source->cancelled(source->context)) {
        um_status status = source->cancelled(source->context) ? UM_CANCELLED :
                           session->source_failed ? UM_SOURCE_IO : UM_CORRUPT;
        um_close(session);
        return status;
    }
    mpc_demux_get_info(session->demux, &session->info);
    if ((session->info.stream_version != 7 && session->info.stream_version != 8) ||
        session->info.channels < 1 || session->info.channels > 2 ||
        session->info.sample_freq == 0 || session->info.sample_freq > 384000 ||
        session->info.beg_silence > session->info.samples) {
        um_close(session);
        return UM_UNSUPPORTED;
    }
    *out = session;
    return UM_OK;
}

um_status um_get_info(const um_session *session, um_info *out) {
    if (!session || !out) return UM_BAD_ARGUMENT;
    *out = (um_info) { session->info.stream_version, session->info.sample_freq,
                       session->info.channels, session->info.is_true_gapless,
                       session->info.samples, session->info.beg_silence };
    return UM_OK;
}

um_status um_decode(um_session *session, const float **samples, uint32_t *frames) {
    if (!session || !samples || !frames) return UM_BAD_ARGUMENT;
    *samples = NULL;
    *frames = 0;
    if (session->source.cancelled(session->source.context)) return UM_CANCELLED;
    if (session->terminal_confirmed) return UM_END_VERIFIED;
    if (session->terminal_unverified) return UM_END_UNVERIFIED;
    uint64_t declared = session->info.samples - session->info.beg_silence;
    if (session->info.stream_version == 8 && session->emitted_frames == declared) {
        mpc_status end = mpc_demux_confirm_sv8_end(session->demux, source_cancelled, session);
        if (session->source.cancelled(session->source.context)) return UM_CANCELLED;
        if (session->source_failed) return UM_SOURCE_IO;
        if (end != MPC_STATUS_OK) return UM_CORRUPT;
        session->terminal_confirmed = 1;
        return UM_END_VERIFIED;
    }
    mpc_frame_info frame = {0};
    frame.buffer = session->samples;
    mpc_status result = mpc_demux_decode(session->demux, &frame);
    if (session->source.cancelled(session->source.context)) return UM_CANCELLED;
    if (session->source_failed) return UM_SOURCE_IO;
    if (result != MPC_STATUS_OK) return UM_CORRUPT;
    if (frame.bits == -1) return UM_END_UNVERIFIED;
    if (frame.samples > MPC_FRAME_LENGTH) return UM_CORRUPT;
    if (session->info.stream_version == 8 && frame.samples > declared - session->emitted_frames)
        return UM_CORRUPT;
    if (UINT64_MAX - session->emitted_frames < frame.samples) return UM_RESOURCE_LIMIT;
    session->emitted_frames += frame.samples;
    if (session->info.stream_version == 7) {
        mpc_uint64_t valid_samples = 0;
        int ending = mpc_demux_confirm_sv7_end(session->demux, &valid_samples);
        if (session->source.cancelled(session->source.context)) return UM_CANCELLED;
        if (session->source_failed) return UM_SOURCE_IO;
        if (ending < 0 || (ending == 1 && valid_samples != session->emitted_frames))
            session->terminal_unverified = 1;
        else if (ending == 1)
            session->terminal_confirmed = 1;
    }
    *samples = session->samples;
    *frames = frame.samples;
    return UM_OK;
}

void um_close(um_session *session) {
    if (!session) return;
    if (session->demux) mpc_demux_exit(session->demux);
    free(session);
}
