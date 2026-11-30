#include <zlib.h>

/* CRC-32 as stored in the SV8 stream header. */
unsigned long mpc_crc32(unsigned char *buffer, int length) {
    if (length < 0) return 0;
    return crc32(crc32(0L, Z_NULL, 0), buffer, (uInt) length);
}
