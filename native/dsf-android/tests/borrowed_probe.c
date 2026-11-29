/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "dsf_host.h"
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

typedef struct { int fd, mode, media_reads; uint64_t base, length; atomic_uint_fast64_t *token; } Owner;
static int read_at(void *opaque, uint64_t offset, uint8_t *dst, int count) {
  Owner *o=opaque;
  if (o->mode == 2) return INT_MIN;
  if (o->mode == 3) { atomic_fetch_add(o->token, 1); return -DSF_CANCELLED; }
  if (offset >= 92 && offset < o->length) ++o->media_reads;
  ssize_t n=pread(o->fd, dst, count, (off_t)(o->base+offset));
  if (o->mode == 4) o->mode=1;
  return n < 0 ? -DSF_IO : (int)n;
}
static dsf_error validate(void *opaque) { Owner *o=opaque; return o->mode == 1 ? DSF_CHANGED : DSF_OK; }
int main(int argc, char **argv) {
  if (argc != 5) return 2;
  uint64_t target=strtoull(argv[3], NULL, 10);
  int fd=open(argv[1], O_RDONLY | O_NONBLOCK | O_CLOEXEC);
  struct stat st;
  if (fd < 0 || fstat(fd, &st)) return 2;
  atomic_uint_fast64_t generation; atomic_init(&generation, 1);
  uint64_t base=!strcmp(argv[4],"subrange") ? 16 : 0;
  if (st.st_size < (off_t)base) return 2;
  Owner owner={fd,0,0,base,(uint64_t)st.st_size-base,&generation};
  dsf_borrowed_source source={&owner,read_at,validate,owner.length};
  dsf_error error=DSF_OK;
  dsf_host *host=dsf_open_borrowed(&source,&generation,1,&error);
  if (!host) { fprintf(stderr,"metadata open failed %d\n", error); close(fd); return 1; }
  const dsf_ledger *ledger=dsf_get_ledger(host);
  uint64_t total=ledger->valid_bits; unsigned channels=ledger->channels;
  if (dsf_is_activated(host) || owner.media_reads || ledger->padding_bytes ||
      ledger->header_media_bytes || target > total) return 1;
  /* A queued bit/epoch is local state and performs no native work. */
  uint64_t queued_bit=target, queued_epoch=2, reads=ledger->reads;
  if (dsf_is_activated(host) || dsf_get_ledger(host)->reads != reads || owner.media_reads) return 1;
  const uint8_t *premature=(const uint8_t *)1; int premature_size=7;
  if (dsf_next(host,&premature,&premature_size) != -1 || dsf_get_error(host)!=DSF_NOT_ACTIVATED ||
      premature || premature_size || dsf_seek(host,queued_bit,queued_epoch) ||
      dsf_get_error(host)!=DSF_NOT_ACTIVATED || atomic_load(&generation)!=1 ||
      dsf_is_activated(host) || dsf_get_ledger(host)->reads!=reads || owner.media_reads) return 1;
  if (!strcmp(argv[4],"changed")) owner.mode=1;
  if (!strcmp(argv[4],"minimum")) owner.mode=2;
  if (!strcmp(argv[4],"cancel")) owner.mode=3;
  if (!strcmp(argv[4],"changed_during_read")) owner.mode=4;
  int activated=dsf_activate_worker(host,queued_epoch,queued_bit);
  if (strcmp(argv[4],"normal") && strcmp(argv[4],"subrange")) {
    dsf_error expected=!strcmp(argv[4],"badpad") ? DSF_INVALID :
      (!strcmp(argv[4],"changed") || !strcmp(argv[4],"changed_during_read")) ? DSF_CHANGED :
      !strcmp(argv[4],"minimum") ? DSF_IO : DSF_CANCELLED;
    int ok=!activated && dsf_get_error(host)==expected && !dsf_is_activated(host);
    dsf_close(host); close(fd); return ok ? 0 : 1;
  }
  if (!activated || !dsf_is_activated(host)) return 1;
  FILE *ref=fopen(argv[2],"rb");
  if (!ref || fseek(ref,0,SEEK_END)) return 2;
  long refsize=ftell(ref); if (refsize < 0 || fseek(ref,0,SEEK_SET)) return 2;
  uint8_t *expected=malloc((size_t)refsize+1), *actual=malloc((size_t)refsize+1);
  if (!expected || !actual || fread(expected,1,(size_t)refsize,ref)!=(size_t)refsize) return 2;
  fclose(ref);
  size_t offset=(size_t)(target/8)*channels;
  if (offset > (size_t)refsize) return 1;
  size_t remaining=target==total ? 0 : (size_t)refsize-offset;
  memmove(expected,expected+offset,remaining);
  if (remaining && target%8) for (unsigned i=0;i<channels;i++) expected[i]&=(uint8_t)(0xffu>>(target%8));
  size_t used=0; const uint8_t *data; int n, rc;
  while ((rc=dsf_next(host,&data,&n))==1) {
    if (n < 0 || (size_t)n > remaining-used) return 1;
    memcpy(actual+used,data,(size_t)n); used+=(size_t)n;
  }
  ledger=dsf_get_ledger(host);
  int ok=rc==0 && dsf_get_error(host)==DSF_OK && used==remaining &&
    !memcmp(actual,expected,remaining) && ledger->emitted_valid_bits==total-target &&
    ledger->first_valid_bit==target%8 && ledger->header_media_bytes==0;
  printf("borrowed metadata_media_reads=0 activation=worker bits=%llu lanes=%u emitted=%llu padding_bytes=%llu\n",
    (unsigned long long)total,channels,(unsigned long long)ledger->emitted_valid_bits,
    (unsigned long long)ledger->padding_bytes);
  free(expected);free(actual);dsf_close(host);close(fd);return ok ? 0 : 1;
}
