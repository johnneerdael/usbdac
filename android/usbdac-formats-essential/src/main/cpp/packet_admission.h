/* GPL-3.0-only. */
#ifndef USBDAC_PACKET_ADMISSION_H
#define USBDAC_PACKET_ADMISSION_H
#include <libavcodec/packet.h>
#include <libavutil/intreadwrite.h>

enum PacketAdmission { PACKET_CLEAR, PACKET_CORRUPT, PACKET_PROTECTED, PACKET_UNQUALIFIED };
static inline enum PacketAdmission admit_packet(const AVPacket *packet, int stream_index, int max_size) {
    if (!packet || packet->side_data_elems < 0 || (packet->side_data_elems && !packet->side_data)) return PACKET_CORRUPT;
    for (int i = 0; i < packet->side_data_elems; i++) {
        enum AVPacketSideDataType type = packet->side_data[i].type;
        if (type == AV_PKT_DATA_ENCRYPTION_INFO || type == AV_PKT_DATA_ENCRYPTION_INIT_INFO) return PACKET_PROTECTED;
    }
    if (packet->stream_index != stream_index || packet->size <= 0 || !packet->data ||
        (packet->flags & AV_PKT_FLAG_CORRUPT) || packet->size > max_size) return PACKET_CORRUPT;
    return packet->side_data_elems ? PACKET_UNQUALIFIED : PACKET_CLEAR;
}
static inline enum PacketAdmission admit_caf_packet(const AVPacket *packet, int stream_index, int max_size,
    int64_t valid_frames, uint32_t remainder, uint32_t frames_per_packet) {
    enum PacketAdmission result = admit_packet(packet, stream_index, max_size);
    if (result == PACKET_PROTECTED || result == PACKET_CORRUPT) return result;
    if (valid_frames <= 0 || packet->pts < 0 || packet->duration <= 0 || packet->pts > valid_frames ||
        packet->duration > valid_frames - packet->pts || frames_per_packet == 0 || packet->pts % frames_per_packet != 0) return PACKET_CORRUPT;
    int64_t remaining = valid_frames - packet->pts;
    int64_t expected_duration = remaining < frames_per_packet ? remaining : frames_per_packet;
    if (packet->duration != expected_duration) return PACKET_CORRUPT;
    int final_packet = packet->pts + packet->duration == valid_frames;
    if (packet->side_data_elems == 1 && packet->side_data[0].type == AV_PKT_DATA_SKIP_SAMPLES &&
        packet->side_data[0].size == 10 && packet->side_data[0].data && final_packet && remainder > 0 &&
        AV_RL32(packet->side_data[0].data) == 0 && AV_RL32(packet->side_data[0].data + 4) == remainder &&
        packet->side_data[0].data[8] == 0 && packet->side_data[0].data[9] == 0) return PACKET_CLEAR;
    if (packet->side_data_elems != 0 || (final_packet && remainder > 0)) return PACKET_UNQUALIFIED;
    return PACKET_CLEAR;
}
#endif
