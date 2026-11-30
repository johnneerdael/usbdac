/* SPDX-License-Identifier: GPL-3.0-only */
#include <jni.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "host_io.h"
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/samplefmt.h>

typedef struct {
    JavaVM *vm; jobject source; jbyteArray scratch; jmethodID read, validate;
    atomic_uint_fast64_t generation; atomic_bool cancelled; uint64_t length, bits, emitted;
    unsigned program, track; uint64_t first_frame; int reaches_area_end;
    int stream, channels, active, eof_verified, failed;
    struct sacd_host_io io; AVFormatContext *format; AVCodecContext *codec; AVFrame *frame;
} SacdInput;
static JNIEnv *current(SacdInput *s) { JNIEnv *env=NULL; return (*s->vm)->GetEnv(s->vm,(void **)&env,JNI_VERSION_1_6)==JNI_OK ? env : NULL; }
static int clear(JNIEnv *e) { if(!(*e)->ExceptionCheck(e))return 0; (*e)->ExceptionClear(e); return 1; }
static void fail(JNIEnv *e,const char *reason) { jclass c=(*e)->FindClass(e,"dev/usbdac/formats/archive/dsd/DsdNativeException"); if(c){(*e)->ThrowNew(e,c,reason);(*e)->DeleteLocalRef(e,c);} }
static enum sacd_io_status validate_owner(void *ctx) {
    SacdInput *s=ctx; JNIEnv *env=current(s); if(!env)return SACD_IO_ERROR;
    jint result=(*env)->CallIntMethod(env,s->source,s->validate);
    if(clear(env))return SACD_IO_ERROR;
    return result==0?SACD_IO_OK:result==3?SACD_IO_MUTATED:result==4?SACD_IO_CANCELLED:SACD_IO_ERROR;
}
static int read_owner(void *ctx,uint64_t offset,void *target,size_t n) {
    SacdInput *s=ctx; JNIEnv *env=current(s);
    if(!env || offset>INT64_MAX || n==0 || n>65536)return 3;
    jint result=(*env)->CallIntMethod(env,s->source,s->read,(jlong)offset,s->scratch,(jint)n);
    if(clear(env))return 3;
    if(result!=(jint)n)return result==-3?2:result==-4?1:3;
    (*env)->GetByteArrayRegion(env,s->scratch,0,result,(jbyte *)target);
    return clear(env)?3:0;
}
static int healthy(JNIEnv *env, SacdInput *s) {
    uint64_t expected=s->io.lease.expected_generation;
    if (atomic_load_explicit(&s->cancelled,memory_order_acquire) ||
        atomic_load_explicit(&s->generation,memory_order_acquire)!=expected) {
        s->failed=1; fail(env,"cancelled"); return 0;
    }
    enum sacd_io_status latched=s->io.lease.status;
    if(latched!=SACD_IO_OK) {
        s->failed=1; fail(env,latched==SACD_IO_CANCELLED?"cancelled":latched==SACD_IO_MUTATED?"source_changed":
            latched==SACD_IO_BUDGET?"source_limit":latched==SACD_IO_BOUNDS?"source_bounds":"source_io"); return 0;
    }
    enum sacd_io_status status=validate_owner(s);
    if (atomic_load_explicit(&s->cancelled,memory_order_acquire) ||
        atomic_load_explicit(&s->generation,memory_order_acquire)!=expected) {
        s->failed=1; fail(env,"cancelled"); return 0;
    }
    if(status!=SACD_IO_OK) {
        s->failed=1; fail(env,status==SACD_IO_CANCELLED?"cancelled":status==SACD_IO_MUTATED?"source_changed":"source_io"); return 0;
    }
    return 1;
}
static void terminal(JNIEnv *env, SacdInput *s, const char *reason) { if(s)s->failed=1; fail(env,reason); }
static void reset(SacdInput *s) {
    av_frame_free(&s->frame); avcodec_free_context(&s->codec);
    if(s->format)avformat_close_input(&s->format);
    sacd_host_retire(&s->io); memset(&s->io,0,sizeof(s->io)); s->active=0; s->stream=-1; s->eof_verified=0;
}
static void destroy(JNIEnv *env,SacdInput *s) {
    if(!s)return; reset(s);
    if(s->scratch)(*env)->DeleteGlobalRef(env,s->scratch);
    if(s->source)(*env)->DeleteGlobalRef(env,s->source); free(s);
}
static int prepare(SacdInput *s) {
    uint64_t generation=atomic_load(&s->generation);
    if(sacd_host_prepare_borrowed(&s->io,s,read_owner,validate_owner,s->length,&s->generation,generation))return -1;
    s->format=avformat_alloc_context(); if(!s->format)return -1;
    s->format->pb=s->io.avio; s->format->flags|=AVFMT_FLAG_CUSTOM_IO;
    const AVInputFormat *type=av_find_input_format("sacd");
    if(!type || avformat_open_input(&s->format,NULL,type,NULL)<0 || s->io.audio_reads)return -1;
    int index=-1;
    for(unsigned i=0;i<s->format->nb_programs;i++) {
        AVProgram *p=s->format->programs[i];
        if(p->id==(int)s->program && p->nb_stream_indexes==1)index=p->stream_index[0];
    }
    if(index<0 || index>=(int)s->format->nb_streams)return -1;
    struct sacd_program_table *area=NULL;
    for(unsigned i=0;i<s->io.area_count;i++)if(s->io.program_ids[i]==s->program)area=&s->io.areas[i];
    if(!area || area->end_frame<=area->first_frame)return -1;
    AVStream *stream=s->format->streams[index];
    /* Multichannel speaker identities remain unspecified here and require caller evidence. */
    if((area->channels!=2 && area->channels!=5 && area->channels!=6) || stream->codecpar->ch_layout.nb_channels!=(int)area->channels || stream->codecpar->sample_rate!=352800 ||
       (stream->codecpar->codec_id!=AV_CODEC_ID_DST && stream->codecpar->codec_id!=AV_CODEC_ID_DSD_MSBF))return -1;
    uint64_t begin=area->first_frame, end=area->end_frame;
    if(s->track) {
        if(s->track>area->track_count)return -1;
        const struct sacd_track *track=&area->tracks[s->track-1];
        begin=track->start_frame; end=track->end_frame;
        if(begin<area->first_frame || end>area->end_frame || begin>=end)return -1;
    }
    uint64_t first=begin-area->first_frame, frames=end-begin;
    if(frames>UINT64_MAX/(4704u*8u))return -1;
    uint64_t bits=frames*4704u*8u;
    if(s->bits && (s->bits!=bits || s->channels!=(int)area->channels || s->first_frame!=first))return -1;
    s->bits=bits; s->first_frame=first; s->reaches_area_end=(end==area->end_frame); s->channels=area->channels; s->stream=index; s->emitted=0;
    for(unsigned i=0;i<s->format->nb_streams;i++)s->format->streams[i]->discard=(int)i==index?AVDISCARD_DEFAULT:AVDISCARD_ALL;
    return 0;
}
static jlong open_input(JNIEnv *env,jclass cls,jobject source,jlong length,jint program,jint track) {
    (void)cls;
    if(!source || length<=0 || (program!=1 && program!=2) || track<0 || track>255){fail(env,"invalid_sacd_request");return 0;}
    SacdInput *s=calloc(1,sizeof(*s)); if(!s){fail(env,"allocation_failed");return 0;}
    s->length=(uint64_t)length; s->program=(unsigned)program; s->track=(unsigned)track; s->stream=-1; atomic_init(&s->generation,1); atomic_init(&s->cancelled,0);
    if((*env)->GetJavaVM(env,&s->vm)!=JNI_OK){free(s);fail(env,"source_io");return 0;}
    s->source=(*env)->NewGlobalRef(env,source);
    jbyteArray scratch=(*env)->NewByteArray(env,65536);
    if(scratch){s->scratch=(*env)->NewGlobalRef(env,scratch);(*env)->DeleteLocalRef(env,scratch);}
    jclass io=(*env)->GetObjectClass(env,source);
    if(io){s->read=(*env)->GetMethodID(env,io,"readNative","(J[BI)I");s->validate=(*env)->GetMethodID(env,io,"validateNative","()I");(*env)->DeleteLocalRef(env,io);}
    if(clear(env)||!s->source||!s->scratch||!s->read||!s->validate||prepare(s)){destroy(env,s);fail(env,"sacd_admission_failed");return 0;}
    return (jlong)(intptr_t)s;
}
static jlong bits(JNIEnv *env,jclass cls,jlong handle){(void)env;(void)cls;SacdInput*s=(SacdInput *)(intptr_t)handle;return s?(jlong)s->bits:0;}
static jint channels(JNIEnv *env,jclass cls,jlong handle){(void)env;(void)cls;SacdInput*s=(SacdInput *)(intptr_t)handle;return s?s->channels:0;}
static void activate(JNIEnv *env,jclass cls,jlong handle,jlong epoch){
    (void)cls; SacdInput*s=(SacdInput *)(intptr_t)handle;
    if(!s || s->active || atomic_load_explicit(&s->cancelled,memory_order_acquire) || epoch<=0 || (uint64_t)epoch!=atomic_load(&s->generation)){fail(env,"invalid_sacd_activation");return;}
    const AVCodec *decoder=avcodec_find_decoder(s->format->streams[s->stream]->codecpar->codec_id);
    if(!decoder || !(s->codec=avcodec_alloc_context3(decoder)) || !(s->frame=av_frame_alloc()) ||
       avcodec_parameters_to_context(s->codec,s->format->streams[s->stream]->codecpar)<0){fail(env,"sacd_decoder_unavailable");return;}
    s->codec->request_sample_fmt=AV_SAMPLE_FMT_DSD;
    if(avcodec_open2(s->codec,decoder,NULL)<0 || s->codec->sample_fmt!=AV_SAMPLE_FMT_DSD || sacd_host_enable_audio(&s->io,s->program)){fail(env,"sacd_decoder_unavailable");return;}
    if(s->first_frame) {
        if(s->codec->codec_id==AV_CODEC_ID_DST && sacd_host_seek_admission(&s->io,s->program)!=SACD_ACCESS_OK) { fail(env,"sacd_needs_seek_index"); return; }
        struct timespec until; if(clock_gettime(CLOCK_MONOTONIC,&until)){fail(env,"source_io");return;} until.tv_sec+=2;
        if(sacd_source_rearm(&s->io.lease,64u*2064u,8192,until) ||
           avformat_seek_file(s->format,s->stream,INT64_MIN,(int64_t)(s->first_frame*4704u),(int64_t)(s->first_frame*4704u),AVSEEK_FLAG_BACKWARD)<0) {
            fail(env,"sacd_track_seek_failed"); return;
        }
        avcodec_flush_buffers(s->codec);
    }
    if(!healthy(env,s))return;
    s->active=1;
}
static jbyteArray next(JNIEnv *env,jclass cls,jlong handle){
    (void)cls; SacdInput*s=(SacdInput *)(intptr_t)handle;
    if(!s || !s->active){fail(env,"sacd_not_active");return NULL;}
    if(s->failed){fail(env,"sacd_terminal_failure");return NULL;}
    if(!healthy(env,s))return NULL;
    if(s->eof_verified)return NULL;
    struct timespec until; if(clock_gettime(CLOCK_MONOTONIC,&until)){terminal(env,s,"source_io");return NULL;} until.tv_sec+=2;
    if(sacd_source_rearm(&s->io.lease,8u*1024u*1024u,8192,until)){terminal(env,s,"source_io");return NULL;}
    AVPacket *packet=av_packet_alloc(); if(!packet){terminal(env,s,"allocation_failed");return NULL;}
    if(s->emitted==s->bits && !s->reaches_area_end){av_packet_free(&packet);if(!healthy(env,s))return NULL;s->eof_verified=1;return NULL;}
    int result=av_read_frame(s->format,packet);
    if(s->emitted==s->bits) {
        av_packet_free(&packet);
        if(!healthy(env,s))return NULL;
        if(result!=AVERROR_EOF){terminal(env,s,"sacd_unexpected_tail");return NULL;}
        s->eof_verified=1; return NULL;
    }
    if(result<0 || packet->stream_index!=s->stream || packet->duration!=4704 || packet->pts!=(int64_t)((s->first_frame+s->emitted/(4704u*8u))*4704u) || packet->size<=1 || packet->size>32720 ||
       (s->codec->codec_id==AV_CODEC_ID_DST && !(packet->data[0]&0x80) && packet->size!=1+4704*s->channels)) {
        av_packet_free(&packet);if(!healthy(env,s))return NULL;terminal(env,s,"invalid_sacd_frame");return NULL;
    }
    result=avcodec_send_packet(s->codec,packet); av_packet_free(&packet);
    if(result<0 || avcodec_receive_frame(s->codec,s->frame)<0 || s->frame->format!=AV_SAMPLE_FMT_DSD ||
       s->frame->nb_samples!=4704 || s->frame->ch_layout.nb_channels!=s->channels || !s->frame->data[0] ||
       s->bits-s->emitted<4704u*8u){av_frame_unref(s->frame);if(!healthy(env,s))return NULL;terminal(env,s,"invalid_sacd_frame");return NULL;}
    if(!healthy(env,s)){av_frame_unref(s->frame);return NULL;}
    jbyteArray out=(*env)->NewByteArray(env,4704*s->channels);
    if(out)(*env)->SetByteArrayRegion(env,out,0,4704*s->channels,(const jbyte *)s->frame->data[0]);
    av_frame_unref(s->frame);
    if((*env)->ExceptionCheck(env))return NULL;
    if(!healthy(env,s)){if(out)(*env)->DeleteLocalRef(env,out);return NULL;}
    if(!out){terminal(env,s,"allocation_failed");return NULL;}
    s->emitted+=4704u*8u; return out;
}
static void restart(JNIEnv *env,jclass cls,jlong handle,jlong epoch){
    (void)cls;SacdInput*s=(SacdInput *)(intptr_t)handle;
    if(!s || s->failed || atomic_load_explicit(&s->cancelled,memory_order_acquire) || epoch<=0){fail(env,"invalid_sacd_epoch");return;}
    uint_fast64_t old=atomic_load_explicit(&s->generation,memory_order_acquire);
    if((uint64_t)epoch<=old){fail(env,"invalid_sacd_epoch");return;}
    reset(s);
    if(atomic_load_explicit(&s->cancelled,memory_order_acquire) ||
       !atomic_compare_exchange_strong(&s->generation,&old,(uint_fast64_t)epoch)) { s->failed=1; fail(env,"cancelled"); return; }
    if(prepare(s)){s->failed=1;fail(env,atomic_load(&s->cancelled)?"cancelled":"sacd_restart_failed");return;}
    if(!healthy(env,s))return;
    activate(env,cls,handle,epoch);
}
static void cancel(JNIEnv *env,jclass cls,jlong handle){(void)env;(void)cls;SacdInput*s=(SacdInput *)(intptr_t)handle;if(s){atomic_store_explicit(&s->cancelled,1,memory_order_release);atomic_fetch_add(&s->generation,1);}}
static void close_input(JNIEnv *env,jclass cls,jlong handle){(void)cls;destroy(env,(SacdInput *)(intptr_t)handle);}
int usbdac_register_sacd(JNIEnv *env){
    jclass cls=(*env)->FindClass(env,"dev/usbdac/formats/archive/dsd/SacdNativeInput"); if(!cls)return -1;
    const JNINativeMethod methods[]={ {"nativeOpen","(Ldev/usbdac/formats/archive/dsf/DsfNativeIo;JII)J",(void *)open_input},
      {"nativeBits","(J)J",(void *)bits},{"nativeChannels","(J)I",(void *)channels},{"nativeActivate","(JJ)V",(void *)activate},{"nativeNext","(J)[B",(void *)next},
      {"nativeRestart","(JJ)V",(void *)restart},{"nativeCancel","(J)V",(void *)cancel},{"nativeClose","(J)V",(void *)close_input} };
    int r=(*env)->RegisterNatives(env,cls,methods,sizeof(methods)/sizeof(methods[0]));(*env)->DeleteLocalRef(env,cls);return r;
}
