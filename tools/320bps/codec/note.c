/* Bounded single-note and live-streaming Codec2 JNI adapter. Bytes are frame aligned, PCM is 8 kHz mono. */
#include <jni.h>
#include <codec2.h>
#include <stdint.h>
#include <stdlib.h>

#define METHOD(name) Java_com_aether_core_media_voice_LowRateVoice_##name
enum { FRAME = 320, MAX_SAMPLES = 8000 * 60, MAX_STREAM_FRAMES = 32 };

static int expected_bits(int mode) {
    if (mode == CODEC2_MODE_700C) return 28;
    if (mode == CODEC2_MODE_1300) return 52;
#ifdef CODEC2_MODE_450
    if (mode == CODEC2_MODE_450) return 18;
#endif
    return 0;
}

static struct CODEC2 *open_mode(int mode, int samples, int *stride) {
    int want_bits = expected_bits(mode);
    if (samples < 1 || samples > MAX_SAMPLES || want_bits == 0) return NULL;
    struct CODEC2 *c = codec2_create(mode);
    if (!c) return NULL;
    int bits = codec2_bits_per_frame(c);
    if (codec2_samples_per_frame(c) != FRAME || bits != want_bits) {
        codec2_destroy(c);
        return NULL;
    }
    *stride = (bits + 7) / 8;
    return c;
}

typedef struct {
    struct CODEC2 *codec;
    int stride;
} StreamCtx;

JNIEXPORT jlong JNICALL METHOD(streamOpen)(JNIEnv *env, jobject self, jint mode) {
    (void)env;
    (void)self;
    int stride = 0;
    struct CODEC2 *c = open_mode(mode, FRAME, &stride);
    if (!c) return 0;
    StreamCtx *ctx = (StreamCtx *)malloc(sizeof(StreamCtx));
    if (!ctx) {
        codec2_destroy(c);
        return 0;
    }
    ctx->codec = c;
    ctx->stride = stride;
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT jbyteArray JNICALL METHOD(streamEncode)(JNIEnv *env, jobject self, jlong handle, jshortArray pcm) {
    (void)self;
    if (!handle || !pcm) return NULL;
    StreamCtx *ctx = (StreamCtx *)(uintptr_t)handle;
    int n = (*env)->GetArrayLength(env, pcm);
    if (n < FRAME || n > FRAME * MAX_STREAM_FRAMES || (n % FRAME) != 0) return NULL;
    int frames = n / FRAME;
    jbyteArray out = (*env)->NewByteArray(env, frames * ctx->stride);
    for (int f = 0; out && f < frames; f++) {
        short frame[FRAME] = {0};
        unsigned char bytes[8] = {0};
        (*env)->GetShortArrayRegion(env, pcm, f * FRAME, FRAME, frame);
        if ((*env)->ExceptionCheck(env)) break;
        codec2_encode(ctx->codec, bytes, frame);
        (*env)->SetByteArrayRegion(env, out, f * ctx->stride, ctx->stride, (jbyte *)bytes);
        if ((*env)->ExceptionCheck(env)) break;
    }
    return out;
}

JNIEXPORT jshortArray JNICALL METHOD(streamDecode)(JNIEnv *env, jobject self, jlong handle, jbyteArray data) {
    (void)self;
    if (!handle || !data) return NULL;
    StreamCtx *ctx = (StreamCtx *)(uintptr_t)handle;
    int len = (*env)->GetArrayLength(env, data);
    if (len < ctx->stride || (len % ctx->stride) != 0) return NULL;
    int frames = len / ctx->stride;
    if (frames > MAX_STREAM_FRAMES) return NULL;
    jshortArray out = (*env)->NewShortArray(env, frames * FRAME);
    for (int f = 0; out && f < frames; f++) {
        unsigned char bytes[8] = {0};
        short frame[FRAME];
        (*env)->GetByteArrayRegion(env, data, f * ctx->stride, ctx->stride, (jbyte *)bytes);
        if ((*env)->ExceptionCheck(env)) break;
        codec2_decode(ctx->codec, frame, bytes);
        (*env)->SetShortArrayRegion(env, out, f * FRAME, FRAME, frame);
        if ((*env)->ExceptionCheck(env)) break;
    }
    return out;
}

JNIEXPORT void JNICALL METHOD(streamClose)(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    if (!handle) return;
    StreamCtx *ctx = (StreamCtx *)(uintptr_t)handle;
    codec2_destroy(ctx->codec);
    free(ctx);
}

JNIEXPORT jbyteArray JNICALL METHOD(pack)(JNIEnv *env, jobject self, jint mode, jshortArray pcm) {
    (void)self;
    if (!pcm) return NULL;
    int n = (*env)->GetArrayLength(env, pcm), stride;
    struct CODEC2 *c = open_mode(mode, n, &stride);
    if (!c) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, ((n + FRAME - 1) / FRAME) * stride);
    for (int i = 0; out && i < n; i += FRAME) {
        short frame[FRAME] = {0};
        unsigned char bytes[8] = {0};
        (*env)->GetShortArrayRegion(env, pcm, i, n-i < FRAME ? n-i : FRAME, frame);
        if ((*env)->ExceptionCheck(env)) break;
        codec2_encode(c, bytes, frame);
        (*env)->SetByteArrayRegion(env, out, (i / FRAME) * stride, stride, (jbyte *)bytes);
        if ((*env)->ExceptionCheck(env)) break;
    }
    codec2_destroy(c);
    return out;
}

JNIEXPORT jshortArray JNICALL METHOD(unpack)(JNIEnv *env, jobject self, jint mode, jint n, jbyteArray data) {
    (void)self;
    int stride;
    struct CODEC2 *c = open_mode(mode, n, &stride);
    if (!c) return NULL;
    jshortArray out = NULL;
    if (data && (*env)->GetArrayLength(env, data) == ((n + FRAME - 1) / FRAME) * stride) {
        out = (*env)->NewShortArray(env, n);
        for (int i = 0; out && i < n; i += FRAME) {
            unsigned char bytes[8] = {0};
            short frame[FRAME];
            (*env)->GetByteArrayRegion(env, data, i / FRAME * stride, stride, (jbyte *)bytes);
            if ((*env)->ExceptionCheck(env)) break;
            codec2_decode(c, frame, bytes);
            (*env)->SetShortArrayRegion(env, out, i, n-i < FRAME ? n-i : FRAME, frame);
            if ((*env)->ExceptionCheck(env)) break;
        }
    }
    codec2_destroy(c);
    return out;
}
