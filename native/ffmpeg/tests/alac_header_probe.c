/* Host-only proof: FFmpeg's real header parser over a payload-denying AVIO. */
#include <errno.h>
#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>

typedef struct { int fd; int64_t size, pos, media_start, media_end; unsigned reads, seeks, denied; int64_t bytes; } Input;
static uint32_t be32(const uint8_t *p) { return ((uint32_t)p[0]<<24)|((uint32_t)p[1]<<16)|((uint32_t)p[2]<<8)|p[3]; }
static uint64_t be64(const uint8_t *p) { return ((uint64_t)be32(p)<<32)|be32(p+4); }
static int extent(Input *in, int caf) {
    int64_t p = caf ? 8 : 0; uint8_t h[16]; int found = 0;
    while (p < in->size) {
        int n = caf ? 12 : 8;
        if (in->size-p < n || pread(in->fd,h,n,p) != n) return -1;
        uint64_t len = caf ? be64(h+4) : be32(h); int hdr = n;
        if (!caf && len == 1) { if (in->size-p < 16 || pread(in->fd,h+8,8,p+8)!=8) return -1; len=be64(h+8); hdr=16; }
        if ((caf && len == UINT64_MAX) || (!caf && len == 0)) len = (uint64_t)(in->size-p-hdr);
        else if (!caf) { if (len < (uint64_t)hdr) return -1; len -= hdr; }
        if (len > (uint64_t)(in->size-p-hdr)) return -1;
        if (!memcmp(h+(caf?0:4), caf?"data":"mdat",4)) {
            if (found++ || (caf && len < 4)) return -1;
            in->media_start=p+hdr+(caf?4:0); in->media_end=p+hdr+(int64_t)len;
        }
        p += hdr + (int64_t)len;
    }
    return p == in->size && found == 1 && in->media_end-in->media_start > 1048576 ? 0 : -1;
}
static int read_guard(void *opaque, uint8_t *buf, int count) {
    Input *in=opaque; if (in->pos == in->size) return AVERROR_EOF;
    if (in->pos >= in->media_start && in->pos < in->media_end) { in->denied++; fprintf(stderr,"payload_read_denied offset=%"PRId64"\n",in->pos); return AVERROR(EACCES); }
    int64_t end=in->size; if (in->pos < in->media_start) end=in->media_start;
    if (count > end-in->pos) count=(int)(end-in->pos);
    ssize_t n=pread(in->fd,buf,(size_t)count,in->pos); if (n <= 0) return AVERROR(n ? errno : EIO);
    fprintf(stderr,"read offset=%"PRId64" bytes=%zd\n",in->pos,n); in->pos+=n; in->reads++; in->bytes+=n; return (int)n;
}
static int64_t seek_guard(void *opaque, int64_t offset, int whence) {
    Input *in=opaque; if (whence == AVSEEK_SIZE) return in->size;
    whence &= ~AVSEEK_FORCE; int64_t base = whence == SEEK_SET ? 0 : whence == SEEK_CUR ? in->pos : whence == SEEK_END ? in->size : -1;
    if (base < 0 || (offset > 0 && offset > INT64_MAX-base) || (offset < 0 && offset < -base)) return AVERROR(EINVAL);
    int64_t next=base+offset; if (next > in->size) return AVERROR(EINVAL);
    fprintf(stderr,"seek from=%"PRId64" to=%"PRId64"\n",in->pos,next); in->seeks++; return in->pos=next;
}
int main(int argc, char **argv) {
    if (argc != 3) return 2; int caf=!strcmp(argv[1],"caf"); if (!caf && strcmp(argv[1],"mov")) return 2;
    void *iter=NULL; const AVCodec *codec; while ((codec=av_codec_iterate(&iter))) if (av_codec_is_decoder(codec)) { fprintf(stderr,"decoder enabled: %s\n",codec->name); return 2; }
    Input in={.fd=open(argv[2],O_RDONLY)}; struct stat st;
    if (in.fd<0 || fstat(in.fd,&st) || !S_ISREG(st.st_mode)) return 2; in.size=st.st_size;
    if (extent(&in,caf)) { fprintf(stderr,"invalid or small media extent\n"); return 2; }
    unsigned char *buffer=av_malloc(4096); AVIOContext *io=avio_alloc_context(buffer,4096,0,&in,read_guard,NULL,seek_guard);
    if (!io) return 2; io->seekable=AVIO_SEEKABLE_NORMAL; io->direct=1;
    AVFormatContext *format=avformat_alloc_context(); if (!format) return 2; format->pb=io; format->flags |= AVFMT_FLAG_CUSTOM_IO; format->max_index_size=8*1024*1024;
    const AVInputFormat *type=av_find_input_format(argv[1]); if (!type) return 2;
    int result=avformat_open_input(&format,NULL,type,NULL); int valid=result>=0 && format->nb_streams==1;
    if (valid) {
        AVCodecParameters *p=format->streams[0]->codecpar; const uint8_t *c=p->extradata;
        valid=p->codec_type==AVMEDIA_TYPE_AUDIO && p->codec_id==AV_CODEC_ID_ALAC && p->sample_rate==48000 && p->ch_layout.nb_channels==2 &&
            c && p->extradata_size==36 && be32(c)==36 && !memcmp(c+4,"alac",4) && be32(c+8)==0 &&
            be32(c+12)>0 && c[16]==0 && c[17]==24 && c[21]==2 && be32(c+32)==48000 &&
            (!p->bits_per_raw_sample || p->bits_per_raw_sample==24);
        fprintf(stderr,"codec=%d rate=%d channels=%d bits=%d extra=%d cookie_valid=%d\n",p->codec_id,p->sample_rate,p->ch_layout.nb_channels,p->bits_per_raw_sample,p->extradata_size,valid);
    }
    char error[AV_ERROR_MAX_STRING_SIZE]; av_strerror(result,error,sizeof(error));
    printf("format=%s result=%d detail=%s valid=%d payload_denials=%u decoder_registry=0 metadata_reads=%u metadata_bytes=%"PRId64" seeks=%u media=[%"PRId64",%"PRId64")\n",argv[1],result,error,valid,in.denied,in.reads,in.bytes,in.seeks,in.media_start,in.media_end);
    avformat_close_input(&format); av_freep(&io->buffer); avio_context_free(&io); close(in.fd); return valid && !in.denied ? 0 : 1;
}
