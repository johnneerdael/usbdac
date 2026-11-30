/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "wavpack_host_io.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
int main(void) {
    char path[]="/tmp/usbdac-wavpack-io-XXXXXX"; int fd=mkstemp(path); assert(fd>=0);
    assert(write(fd,"abcdef",6)==6); close(fd);
    wh_owner owner={0}; atomic_init(&owner.generation,1); owner.expected_generation=1;
    wh_budget(&owner,wh_now_ns()+1000000000u,8192,33554432);
    wh_lease a,b; assert(wh_open_lease(&a,&owner,path)); assert(wh_open_lease(&b,&owner,path));
    char bytes[8]={0}; assert(wh_reader.read_bytes(&a,bytes,3)==3 && !memcmp(bytes,"abc",3));
    assert(wh_reader.get_pos(&b)==0); assert(wh_reader.push_back_byte(&a,'c')=='c');
    assert(wh_reader.get_pos(&a)==2); assert(wh_reader.read_bytes(&a,bytes,2)==2 && !memcmp(bytes,"cd",2));
    assert(wh_reader.set_pos_rel(&a,-2,SEEK_END)==0); assert(wh_reader.read_bytes(&a,bytes,8)==2 && !memcmp(bytes,"ef",2));
    assert(wh_reader.read_bytes(&a,bytes,1)==0 && owner.error==WH_OK);
    atomic_store(&owner.generation,2); assert(wh_reader.read_bytes(&b,bytes,1)==0 && owner.error==WH_CANCELLED);
    wh_close_lease(&a); wh_close_lease(&a); wh_close_lease(&b); wh_close_lease(&b); unlink(path);
    return 0;
}
