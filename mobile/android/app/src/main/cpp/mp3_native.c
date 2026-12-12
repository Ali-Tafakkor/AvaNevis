#include "shine/layer3.h"

#include <jni.h>
#include <stdint.h>

JNIEXPORT jlong JNICALL
Java_org_avanevis_mobile_NativeMp3_open(JNIEnv *env, jobject self, jint rate, jint bitrate) {
    (void)env;
    (void)self;
    if (shine_check_config(rate, bitrate) < 0) return 0;
    shine_config_t config = {0};
    shine_set_config_mpeg_defaults(&config.mpeg);
    config.wave.channels = PCM_MONO;
    config.wave.samplerate = rate;
    config.mpeg.mode = MONO;
    config.mpeg.bitr = bitrate;
    return (jlong)(intptr_t)shine_initialise(&config);
}

JNIEXPORT jint JNICALL
Java_org_avanevis_mobile_NativeMp3_frameSize(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    return shine_samples_per_pass((shine_t)(intptr_t)handle);
}

JNIEXPORT jbyteArray JNICALL
Java_org_avanevis_mobile_NativeMp3_encode(JNIEnv *env, jobject self, jlong handle, jshortArray input) {
    (void)self;
    shine_t encoder = (shine_t)(intptr_t)handle;
    int bytes = 0;
    unsigned char *data;
    if (input == NULL) {
        data = shine_flush(encoder, &bytes);
    } else {
        int samples = shine_samples_per_pass(encoder);
        if (samples > SHINE_MAX_SAMPLES || (*env)->GetArrayLength(env, input) != samples) return NULL;
        int16_t pcm[SHINE_MAX_SAMPLES];
        (*env)->GetShortArrayRegion(env, input, 0, samples, pcm);
        if ((*env)->ExceptionCheck(env)) return NULL;
        data = shine_encode_buffer_interleaved(encoder, pcm, &bytes);
    }
    if (bytes < 0 || (bytes > 0 && data == NULL)) return NULL;
    jbyteArray encoded = (*env)->NewByteArray(env, bytes);
    if (encoded != NULL && bytes > 0) (*env)->SetByteArrayRegion(env, encoded, 0, bytes, (const jbyte *)data);
    return encoded;
}

JNIEXPORT void JNICALL
Java_org_avanevis_mobile_NativeMp3_close(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    shine_close((shine_t)(intptr_t)handle);
}
