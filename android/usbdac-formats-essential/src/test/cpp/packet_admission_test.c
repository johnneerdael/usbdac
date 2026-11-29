/* Task-specific regression probe for the same packet gate used before native decoder export. */
#include <assert.h>
#include "packet_admission.h"
int main(void) {
    uint8_t sample = 7;
    AVPacket packet = {0}; packet.stream_index = 1; packet.data = &sample; packet.size = 1;
    assert(admit_packet(&packet, 1, 1024) == PACKET_CLEAR);
    AVPacketSideData side = {0}; side.type = AV_PKT_DATA_ENCRYPTION_INFO;
    packet.side_data = &side; packet.side_data_elems = 1;
    assert(admit_packet(&packet, 1, 1024) == PACKET_PROTECTED);
    side.type = AV_PKT_DATA_ENCRYPTION_INIT_INFO;
    assert(admit_packet(&packet, 1, 1024) == PACKET_PROTECTED);
    side.type = AV_PKT_DATA_NEW_EXTRADATA;
    assert(admit_packet(&packet, 1, 1024) == PACKET_UNQUALIFIED);
    uint8_t skip[10] = {0};
    skip[4] = 0x80; skip[5] = 0x0c; /* 3200 remainder frames */
    side.type = AV_PKT_DATA_SKIP_SAMPLES; side.data = skip; side.size = sizeof(skip);
    packet.pts = 0; packet.duration = 896;
    assert(admit_caf_packet(&packet, 1, 1024, 896, 3200, 4096) == PACKET_CLEAR);
    assert(admit_caf_packet(&packet, 1, 1024, 896, 3199, 4096) == PACKET_UNQUALIFIED);
    packet.duration = 895;
    assert(admit_caf_packet(&packet, 1, 1024, 896, 3200, 4096) == PACKET_CORRUPT);
    packet.duration = 896;
    packet.pts = 1;
    assert(admit_caf_packet(&packet, 1, 1024, 896, 3200, 4096) == PACKET_CORRUPT);
    packet.pts = 0;
    AVPacketSideData both[2] = {side, {0}};
    both[1].type = AV_PKT_DATA_ENCRYPTION_INFO;
    packet.side_data = both; packet.side_data_elems = 2; packet.data = NULL;
    assert(admit_caf_packet(&packet, 1, 1024, 896, 3200, 4096) == PACKET_PROTECTED);
    packet.data = &sample; packet.side_data_elems = 0; packet.flags = AV_PKT_FLAG_CORRUPT;
    assert(admit_packet(&packet, 1, 1024) == PACKET_CORRUPT);
    return 0;
}
