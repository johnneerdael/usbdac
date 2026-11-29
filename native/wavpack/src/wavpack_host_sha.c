/* SPDX-License-Identifier: GPL-3.0-only; host proof only, not playback. */
#include "wavpack_host_sha.h"
#include <openssl/evp.h>
#include <string.h>
int wh_host_verify_sha256(wh_lease *l, const unsigned char expected[32]) {
    wh_owner *o=l->owner; EVP_MD_CTX *ctx=EVP_MD_CTX_new();
    unsigned char buf[65536], hash[EVP_MAX_MD_SIZE]; unsigned int len=0; int ok=1;
    if (!ctx || EVP_DigestInit_ex(ctx,EVP_sha256(),NULL)!=1) { EVP_MD_CTX_free(ctx); if(!o->error)o->error=WH_IO; return 0; }
    wh_budget(o,wh_now_ns()+60000000000ull,(uint64_t)(l->length/65536+2)*3,(uint64_t)l->length);
    for(int64_t p=0;p<l->length;) { int n=(int)((l->length-p)>sizeof(buf)?sizeof(buf):(l->length-p));
        if (wh_read_at(l,p,buf,n)!=n || EVP_DigestUpdate(ctx,buf,n)!=1) { ok=0; break; } p+=n;
    }
    if (ok && (EVP_DigestFinal_ex(ctx,hash,&len)!=1 || len!=32 || memcmp(hash,expected,32))) { if(!o->error)o->error=WH_ASSOCIATION; ok=0; }
    EVP_MD_CTX_free(ctx); return ok && wh_stable(l);
}
