#include <assert.h>
#include "flac_seek_policy.h"
int main(void) {
    const int64_t cap = 1024 * 1024, max_us = 2000000;
    assert(prefer_bounded_flac_rewind(1, 0, 11307, 12000, cap, max_us));
    assert(!prefer_bounded_flac_rewind(1, 1, 11307, 12000, cap, max_us));
    assert(!prefer_bounded_flac_rewind(1, 0, cap + 1, 12000, cap, max_us));
    assert(!prefer_bounded_flac_rewind(1, 0, 11307, max_us + 1, cap, max_us));
    assert(!prefer_bounded_flac_rewind(1, 0, -1, 12000, cap, max_us));
    assert(!prefer_bounded_flac_rewind(2, 0, 11307, 12000, cap, max_us));
    return 0;
}
