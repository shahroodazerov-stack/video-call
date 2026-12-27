/* Bounded, single-note JNI adapter. Bytes are frame aligned, PCM is 8 kHz mono. */
#include <jni.h>
#include <codec2.h>
#include <stdint.h>

#define METHOD(name) Java_com_aether_core_media_voice_LowRateVoice_##name
enum { FRAME = 320, MAX_SAMPLES = 8000 * 60 };

static struct CODEC2 *open_mode(int mode, int samples, int *stride) {
    if (samples < 1 || samples > MAX_SAMPLES ||
        (mode != CODEC2_MODE_700C && mode != CODEC2_MODE_1300)) return NULL;
    struct CODEC2 *c = codec2_create(mode);
    if (!c) return NULL;
    int bits = codec2_bits_per_frame(c);
    if (codec2_samples_per_frame(c) != FRAME ||
        bits != (mode == CODEC2_MODE_700C ? 28 : 52)) {
        codec2_destroy(c);
        return NULL;
    }
    *stride = (bits + 7) / 8;
    return c;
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
        unsigned char bytes[7] = {0};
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
            unsigned char bytes[7] = {0};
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
