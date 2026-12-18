#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "opus.h"

#define OPUS_SAMPLE_RATE 48000
#define OPUS_CHANNELS 1
#define OPUS_MAX_FRAME_SAMPLES 5760
#define OPUS_MAX_PACKET_BYTES 1500

JNIEXPORT jlong JNICALL
Java_jp_nuits_echomuse_rtc_MuseOpusNative_nativeCreateEncoder(
    JNIEnv *env, jclass clazz, jint bitrate
) {
    (void)env;
    (void)clazz;
    int err = OPUS_OK;
    OpusEncoder *enc = opus_encoder_create(OPUS_SAMPLE_RATE, OPUS_CHANNELS, OPUS_APPLICATION_VOIP, &err);
    if (err != OPUS_OK || !enc) {
        return 0;
    }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE((opus_int32)bitrate));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(5));
    return (jlong)(uintptr_t)enc;
}

JNIEXPORT void JNICALL
Java_jp_nuits_echomuse_rtc_MuseOpusNative_nativeDestroyEncoder(
    JNIEnv *env, jclass clazz, jlong handle
) {
    (void)env;
    (void)clazz;
    OpusEncoder *enc = (OpusEncoder *)(uintptr_t)handle;
    if (enc) {
        opus_encoder_destroy(enc);
    }
}

JNIEXPORT jbyteArray JNICALL
Java_jp_nuits_echomuse_rtc_MuseOpusNative_nativeEncode(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray pcm48kLe, jint frameSamples
) {
    (void)clazz;
    OpusEncoder *enc = (OpusEncoder *)(uintptr_t)handle;
    if (!enc || !pcm48kLe || frameSamples <= 0) {
        return NULL;
    }
    jsize inLen = (*env)->GetArrayLength(env, pcm48kLe);
    if (inLen < frameSamples * 2) {
        return NULL;
    }
    jbyte *inBytes = (*env)->GetByteArrayElements(env, pcm48kLe, NULL);
    if (!inBytes) {
        return NULL;
    }
    unsigned char outBuf[OPUS_MAX_PACKET_BYTES];
    opus_int32 n = opus_encode(enc, (const opus_int16 *)inBytes, (int)frameSamples, outBuf, OPUS_MAX_PACKET_BYTES);
    (*env)->ReleaseByteArrayElements(env, pcm48kLe, inBytes, JNI_ABORT);
    if (n < 0) {
        return NULL;
    }
    jbyteArray result = (*env)->NewByteArray(env, (jsize)n);
    if (result && n > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)n, (const jbyte *)outBuf);
    }
    return result;
}

JNIEXPORT jlong JNICALL
Java_jp_nuits_echomuse_rtc_MuseOpusNative_nativeCreateDecoder(
    JNIEnv *env, jclass clazz
) {
    (void)env;
    (void)clazz;
    int err = OPUS_OK;
    OpusDecoder *dec = opus_decoder_create(OPUS_SAMPLE_RATE, OPUS_CHANNELS, &err);
    if (err != OPUS_OK || !dec) {
        return 0;
    }
    return (jlong)(uintptr_t)dec;
}

JNIEXPORT void JNICALL
Java_jp_nuits_echomuse_rtc_MuseOpusNative_nativeDestroyDecoder(
    JNIEnv *env, jclass clazz, jlong handle
) {
    (void)env;
    (void)clazz;
    OpusDecoder *dec = (OpusDecoder *)(uintptr_t)handle;
    if (dec) {
        opus_decoder_destroy(dec);
    }
}

JNIEXPORT jbyteArray JNICALL
Java_jp_nuits_echomuse_rtc_MuseOpusNative_nativeDecode(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray packet
) {
    (void)clazz;
    OpusDecoder *dec = (OpusDecoder *)(uintptr_t)handle;
    if (!dec) {
        return NULL;
    }
    jbyte *pktBytes = NULL;
    jsize pktLen = 0;
    if (packet) {
        pktLen = (*env)->GetArrayLength(env, packet);
        pktBytes = (*env)->GetByteArrayElements(env, packet, NULL);
        if (!pktBytes) {
            return NULL;
        }
    }
    opus_int16 outPcm[OPUS_MAX_FRAME_SAMPLES];
    int decoded = opus_decode(
        dec,
        (const unsigned char *)pktBytes,
        (opus_int32)pktLen,
        outPcm,
        OPUS_MAX_FRAME_SAMPLES,
        0
    );
    if (pktBytes) {
        (*env)->ReleaseByteArrayElements(env, packet, pktBytes, JNI_ABORT);
    }
    if (decoded < 0) {
        return NULL;
    }
    jsize outBytes = (jsize)(decoded * 2);
    jbyteArray result = (*env)->NewByteArray(env, outBytes);
    if (result && outBytes > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, outBytes, (const jbyte *)outPcm);
    }
    return result;
}
