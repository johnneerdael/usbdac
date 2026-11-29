/* SPDX-License-Identifier: GPL-3.0-only */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/samplefmt.h>

typedef struct { AVCodecContext *codec; AVFrame *frame; int channels, bytes_per_lane; } DstDecoder;
static void fail(JNIEnv *env, const char *reason) {
    jclass cls=(*env)->FindClass(env,"dev/usbdac/formats/archive/dsd/DsdNativeException");
    if(cls) { (*env)->ThrowNew(env,cls,reason); (*env)->DeleteLocalRef(env,cls); }
}
static void destroy(DstDecoder *d) { if(!d)return; av_frame_free(&d->frame); avcodec_free_context(&d->codec); free(d); }
static jlong open_decoder(JNIEnv *env,jclass cls,jint bit_rate,jint channels,jint frame_rate) {
    (void)cls;
    if(bit_rate<=0 || channels<1 || channels>6 || frame_rate!=75 || bit_rate%600!=0) { fail(env,"unsupported_dst_profile"); return 0; }
    int bytes_per_lane=bit_rate/frame_rate/8;
    if(bytes_per_lane<=0 || bytes_per_lane>37632 || bytes_per_lane*channels>225792) { fail(env,"dst_frame_limit"); return 0; }
    const AVCodec *codec=avcodec_find_decoder(AV_CODEC_ID_DST);
    DstDecoder *d=calloc(1,sizeof(*d));
    if(!d || !codec) { destroy(d); fail(env,"dst_decoder_unavailable"); return 0; }
    d->codec=avcodec_alloc_context3(codec); d->frame=av_frame_alloc(); d->channels=channels; d->bytes_per_lane=bytes_per_lane;
    if(!d->codec || !d->frame) { destroy(d); fail(env,"allocation_failed"); return 0; }
    d->codec->sample_rate=bit_rate/8; d->codec->request_sample_fmt=AV_SAMPLE_FMT_DSD;
    av_channel_layout_default(&d->codec->ch_layout,channels);
    if(avcodec_open2(d->codec,codec,NULL)<0 || d->codec->sample_fmt!=AV_SAMPLE_FMT_DSD) { destroy(d); fail(env,"dst_decoder_unavailable"); return 0; }
    return (jlong)(intptr_t)d;
}
static jbyteArray decode(JNIEnv *env,jclass cls,jlong handle,jbyteArray input) {
    (void)cls; DstDecoder *d=(DstDecoder *)(intptr_t)handle;
    if(!d || !input) { fail(env,"invalid_dst_frame"); return NULL; }
    jsize size=(*env)->GetArrayLength(env,input);
    if(size<2 || size>262144) { fail(env,"invalid_dst_frame"); return NULL; }
    AVPacket *packet=av_packet_alloc();
    if(!packet || av_new_packet(packet,size)<0) { av_packet_free(&packet); fail(env,"allocation_failed"); return NULL; }
    (*env)->GetByteArrayRegion(env,input,0,size,(jbyte *)packet->data);
    if((*env)->ExceptionCheck(env)) { av_packet_free(&packet); return NULL; }
    /* Uncoded frame must be complete; stock FFmpeg pads short packets with silence. */
    if(!(packet->data[0]&0x80) && size != 1+d->bytes_per_lane*d->channels) {
        av_packet_free(&packet); fail(env,"truncated_dst_frame"); return NULL;
    }
    avcodec_flush_buffers(d->codec); av_frame_unref(d->frame);
    int status=avcodec_send_packet(d->codec,packet); av_packet_free(&packet);
    if(status<0 || avcodec_receive_frame(d->codec,d->frame)<0 || d->frame->format!=AV_SAMPLE_FMT_DSD ||
       d->frame->nb_samples!=d->bytes_per_lane || d->frame->ch_layout.nb_channels!=d->channels || !d->frame->data[0]) {
        av_frame_unref(d->frame); fail(env,"invalid_dst_frame"); return NULL;
    }
    jsize length=d->bytes_per_lane*d->channels;
    jbyteArray out=(*env)->NewByteArray(env,length);
    if(out) (*env)->SetByteArrayRegion(env,out,0,length,(const jbyte *)d->frame->data[0]);
    av_frame_unref(d->frame); return out;
}
static void close_decoder(JNIEnv *env,jclass cls,jlong handle) { (void)env;(void)cls;destroy((DstDecoder *)(intptr_t)handle); }
int usbdac_register_dst(JNIEnv *env) {
    jclass cls=(*env)->FindClass(env,"dev/usbdac/formats/archive/dsd/DstNativeDecoder");
    if(!cls) return -1;
    const JNINativeMethod methods[]={ {"nativeCreate","(III)J",(void *)open_decoder}, {"nativeDecode","(J[B)[B",(void *)decode}, {"nativeClose","(J)V",(void *)close_decoder} };
    int result=(*env)->RegisterNatives(env,cls,methods,sizeof(methods)/sizeof(methods[0]));
    (*env)->DeleteLocalRef(env,cls); return result;
}
