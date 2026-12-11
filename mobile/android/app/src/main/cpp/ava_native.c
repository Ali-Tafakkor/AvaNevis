#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <fcntl.h>
#include <jni.h>
#include <sched.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include "tinyasr.h"

#define MAX_WEIGHT_BYTES (128u * 1024u * 1024u)
#define MAX_VAD_BYTES (8u * 1024u * 1024u)
#define MAX_PCM_SAMPLES (16000 * 120)
#define MAX_THREADS 8

typedef struct {
    const uint8_t *bytes;
    size_t size;
} MappedFile;

typedef struct {
    tinyasr_models *engine;
    cpu_set_t preferred_cores;
    bool pin_cores;
} AvaModel;

typedef struct {
    tinyasr_file *engine;
    AvaModel *model;
} AvaFile;

typedef struct {
    tinyasr_session *engine;
    AvaModel *model;
} AvaLive;

static void fail(JNIEnv *env, const char *type, const char *message) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass exception = (*env)->FindClass(env, type);
    if (exception != NULL) {
        (*env)->ThrowNew(env, exception, message);
        (*env)->DeleteLocalRef(env, exception);
    }
}

static bool map_file(JNIEnv *env, jstring path, size_t limit, MappedFile *out) {
    if (path == NULL) return false;
    const char *name = (*env)->GetStringUTFChars(env, path, NULL);
    if (name == NULL) return false;
    int fd = open(name, O_RDONLY | O_CLOEXEC);
    (*env)->ReleaseStringUTFChars(env, path, name);
    if (fd < 0) return false;

    struct stat status;
    bool valid = fstat(fd, &status) == 0 && S_ISREG(status.st_mode) &&
        status.st_size > 0 && (uint64_t) status.st_size <= limit;
    if (valid) {
        size_t size = (size_t) status.st_size;
        void *bytes = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
        if (bytes != MAP_FAILED) {
            out->bytes = bytes;
            out->size = size;
        }
    }
    close(fd);
    return out->size > 0;
}

static void unmap_file(MappedFile file) {
    if (file.size != 0) munmap((void *) file.bytes, file.size);
}

static int read_core_ranks(const cpu_set_t *allowed, const char *attribute, int ranks[CPU_SETSIZE]) {
    int best = 0;
    for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
        if (!CPU_ISSET(cpu, allowed)) continue;
        char path[128];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/%s", cpu, attribute);
        FILE *file = fopen(path, "r");
        if (file == NULL) return 0;
        int rank = 0;
        int fields = fscanf(file, "%d", &rank);
        fclose(file);
        if (fields != 1 || rank <= 0) return 0;
        ranks[cpu] = rank;
        if (rank > best) best = rank;
    }
    return best;
}

static int select_threads(AvaModel *model, int ceiling) {
    cpu_set_t allowed;
    if (ceiling <= 1 || sched_getaffinity(0, sizeof(allowed), &allowed) != 0) return 1;

    int ranks[CPU_SETSIZE] = {0};
    int best = read_core_ranks(&allowed, "cpu_capacity", ranks);
    if (best == 0) best = read_core_ranks(&allowed, "cpufreq/cpuinfo_max_freq", ranks);
    if (best == 0) {
        // Avoid spreading a barrier-heavy native operation over unknown core classes.
        return CPU_COUNT(&allowed) > 2 ? 2 : 1;
    }

    int threads = 0;
    CPU_ZERO(&model->preferred_cores);
    while (threads < ceiling) {
        int candidate = -1;
        for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
            if (!CPU_ISSET(cpu, &allowed) || ranks[cpu] < best - best / 10) continue;
            if (candidate < 0 || ranks[cpu] > ranks[candidate]) candidate = cpu;
        }
        if (candidate < 0) break;
        CPU_SET(candidate, &model->preferred_cores);
        ranks[candidate] = 0;
        ++threads;
    }
    if (threads > 0) {
        cpu_set_t original;
        if (sched_getaffinity(0, sizeof(original), &original) == 0 &&
                sched_setaffinity(0, sizeof(model->preferred_cores), &model->preferred_cores) == 0) {
            model->pin_cores = true;
            sched_setaffinity(0, sizeof(original), &original);
            return threads;
        }
    }
    return CPU_COUNT(&allowed) > 2 ? 2 : 1;
}

static bool pin_caller(const AvaModel *model, cpu_set_t *old_set) {
    return model->pin_cores && sched_getaffinity(0, sizeof(*old_set), old_set) == 0 &&
        sched_setaffinity(0, sizeof(model->preferred_cores), &model->preferred_cores) == 0;
}

static jstring from_utf8(JNIEnv *env, const char *text) {
    // JNI's NewStringUTF uses modified UTF-8. Decode the recognizer's standard UTF-8 in Java.
    jclass string_class = (*env)->FindClass(env, "java/lang/String");
    if (string_class == NULL) return NULL;
    jmethodID constructor = (*env)->GetMethodID(env, string_class, "<init>", "([BLjava/lang/String;)V");
    if (constructor == NULL) return NULL;

    jsize size = (jsize) strlen(text);
    jbyteArray bytes = (*env)->NewByteArray(env, size);
    if (bytes == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, bytes, 0, size, (const jbyte *) text);
    if ((*env)->ExceptionCheck(env)) return NULL;
    jstring encoding = (*env)->NewStringUTF(env, "UTF-8");
    if (encoding == NULL) return NULL;
    return (jstring) (*env)->NewObject(env, string_class, constructor, bytes, encoding);
}

JNIEXPORT jlong JNICALL Java_org_avanevis_mobile_NativeAva_open(
        JNIEnv *env, jobject instance, jstring asr_path, jstring vad_path, jint max_threads) {
    (void) instance;
    if (tinyasr_version() != 9) {
        fail(env, "java/lang/IllegalStateException", "Unsupported TinyASR engine version");
        return 0;
    }

    MappedFile weights = {0};
    MappedFile vad = {0};
    if (!map_file(env, asr_path, MAX_WEIGHT_BYTES, &weights) ||
            !map_file(env, vad_path, MAX_VAD_BYTES, &vad)) {
        unmap_file(weights);
        unmap_file(vad);
        fail(env, "java/io/IOException", "Could not open Ava model files");
        return 0;
    }

    char error[512] = {0};
    tinyasr_models *engine = tinyasr_load(weights.bytes, weights.size, vad.bytes, vad.size, error, sizeof(error));
    unmap_file(weights);
    unmap_file(vad);
    if (engine == NULL) {
        fail(env, "java/io/IOException", *error ? error : "Could not load Ava model");
        return 0;
    }

    AvaModel *model = calloc(1, sizeof(*model));
    if (model == NULL) {
        tinyasr_free(engine);
        fail(env, "java/lang/OutOfMemoryError", "Could not allocate Ava model handle");
        return 0;
    }
    model->engine = engine;
    int ceiling = max_threads > MAX_THREADS ? MAX_THREADS : max_threads;
    tinyasr_set_threads(engine, (uint32_t) select_threads(model, ceiling));
    return (jlong) (intptr_t) model;
}

JNIEXPORT jlong JNICALL Java_org_avanevis_mobile_NativeAva_start(
        JNIEnv *env, jobject instance, jlong handle, jfloatArray pcm, jstring language, jint beam) {
    (void) instance;
    AvaModel *model = (AvaModel *) (intptr_t) handle;
    if (model == NULL || pcm == NULL || language == NULL || beam < 1 || beam > 8) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid Ava recognition parameters");
        return 0;
    }
    jsize samples = (*env)->GetArrayLength(env, pcm);
    if (samples < 1 || samples > MAX_PCM_SAMPLES) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid number of Ava audio samples");
        return 0;
    }
    const char *code = (*env)->GetStringUTFChars(env, language, NULL);
    if (code == NULL) return 0;
    bool supported = false;
    uint32_t lang_count = tinyasr_lang_count(model->engine);
    for (uint32_t index = 0; index < lang_count; ++index) {
        if (strcmp(code, tinyasr_lang(model->engine, index)) == 0) supported = true;
    }
    if (!supported) {
        (*env)->ReleaseStringUTFChars(env, language, code);
        fail(env, "java/lang/IllegalArgumentException", "Ava language is missing from this model package");
        return 0;
    }

    jfloat *input = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (input == NULL) {
        (*env)->ReleaseStringUTFChars(env, language, code);
        return 0;
    }
    cpu_set_t old_set;
    bool pinned = pin_caller(model, &old_set);
    tinyasr_file *engine = tinyasr_file_new(model->engine, input, (size_t) samples, code, (uint32_t) beam);
    if (pinned) sched_setaffinity(0, sizeof(old_set), &old_set);
    (*env)->ReleaseFloatArrayElements(env, pcm, input, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, language, code);
    if (engine == NULL) {
        fail(env, "java/lang/IllegalStateException", "Could not start Ava recognition");
        return 0;
    }

    AvaFile *file = malloc(sizeof(*file));
    if (file == NULL) {
        tinyasr_file_free(engine);
        fail(env, "java/lang/OutOfMemoryError", "Could not allocate Ava recognition handle");
        return 0;
    }
    file->engine = engine;
    file->model = model;
    return (jlong) (intptr_t) file;
}

JNIEXPORT jstring JNICALL Java_org_avanevis_mobile_NativeAva_next(JNIEnv *env, jobject instance, jlong handle) {
    (void) instance;
    AvaFile *file = (AvaFile *) (intptr_t) handle;
    if (file == NULL) return NULL;
    cpu_set_t old_set;
    bool pinned = pin_caller(file->model, &old_set);
    const char *text = tinyasr_file_next(file->engine);
    if (pinned) sched_setaffinity(0, sizeof(old_set), &old_set);
    return text == NULL ? NULL : from_utf8(env, text);
}

JNIEXPORT jfloat JNICALL Java_org_avanevis_mobile_NativeAva_progress(JNIEnv *env, jobject instance, jlong handle) {
    (void) env;
    (void) instance;
    AvaFile *file = (AvaFile *) (intptr_t) handle;
    return file == NULL ? -1.0f : tinyasr_file_progress(file->engine);
}

JNIEXPORT void JNICALL Java_org_avanevis_mobile_NativeAva_closeFile(JNIEnv *env, jobject instance, jlong handle) {
    (void) env;
    (void) instance;
    AvaFile *file = (AvaFile *) (intptr_t) handle;
    if (file == NULL) return;
    tinyasr_file_free(file->engine);
    free(file);
}

JNIEXPORT void JNICALL Java_org_avanevis_mobile_NativeAva_close(JNIEnv *env, jobject instance, jlong handle) {
    (void) env;
    (void) instance;
    AvaModel *model = (AvaModel *) (intptr_t) handle;
    if (model == NULL) return;
    tinyasr_free(model->engine);
    free(model);
}

JNIEXPORT jlong JNICALL Java_org_avanevis_mobile_NativeAva_openLive(
        JNIEnv *env, jobject instance, jlong handle, jstring language, jint beam) {
    (void) instance;
    AvaModel *model = (AvaModel *) (intptr_t) handle;
    if (model == NULL || language == NULL || beam < 1 || beam > 8) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid live recognition options");
        return 0;
    }
    const char *code = (*env)->GetStringUTFChars(env, language, NULL);
    if (code == NULL) return 0;
    cpu_set_t old_set;
    bool pinned = pin_caller(model, &old_set);
    tinyasr_session *session = tinyasr_session_new(model->engine, code, code, NULL, (uint32_t) beam, 1);
    if (pinned) sched_setaffinity(0, sizeof(old_set), &old_set);
    (*env)->ReleaseStringUTFChars(env, language, code);
    if (session == NULL) {
        fail(env, "java/io/IOException", "Could not open live recognition");
        return 0;
    }
    AvaLive *live = malloc(sizeof(*live));
    if (live == NULL) {
        tinyasr_session_free(session);
        fail(env, "java/lang/OutOfMemoryError", "Could not allocate a live session");
        return 0;
    }
    *live = (AvaLive) {session, model};
    return (jlong) (intptr_t) live;
}

JNIEXPORT jstring JNICALL Java_org_avanevis_mobile_NativeAva_pushLive(
        JNIEnv *env, jobject instance, jlong handle, jfloatArray pcm) {
    (void) instance;
    AvaLive *live = (AvaLive *) (intptr_t) handle;
    jsize samples = pcm == NULL ? 0 : (*env)->GetArrayLength(env, pcm);
    if (live == NULL || samples < 1 || samples > 16000) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid live audio chunk");
        return NULL;
    }
    jfloat *input = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (input == NULL) return NULL;
    cpu_set_t old_set;
    bool pinned = pin_caller(live->model, &old_set);
    const char *events = tinyasr_session_push(live->engine, input, (size_t) samples);
    if (pinned) sched_setaffinity(0, sizeof(old_set), &old_set);
    (*env)->ReleaseFloatArrayElements(env, pcm, input, JNI_ABORT);
    if (events == NULL) {
        fail(env, "java/io/IOException", "Live recognition returned no events");
        return NULL;
    }
    return from_utf8(env, events);
}

JNIEXPORT jstring JNICALL Java_org_avanevis_mobile_NativeAva_finishLive(
        JNIEnv *env, jobject instance, jlong handle) {
    (void) instance;
    AvaLive *live = (AvaLive *) (intptr_t) handle;
    if (live == NULL) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid live session");
        return NULL;
    }
    cpu_set_t old_set;
    bool pinned = pin_caller(live->model, &old_set);
    const char *events = tinyasr_session_finish(live->engine);
    if (pinned) sched_setaffinity(0, sizeof(old_set), &old_set);
    if (events == NULL) {
        fail(env, "java/io/IOException", "Could not finish live recognition");
        return NULL;
    }
    return from_utf8(env, events);
}

JNIEXPORT void JNICALL Java_org_avanevis_mobile_NativeAva_closeLive(JNIEnv *env, jobject instance, jlong handle) {
    (void) env;
    (void) instance;
    AvaLive *live = (AvaLive *) (intptr_t) handle;
    if (live == NULL) return;
    tinyasr_session_free(live->engine);
    free(live);
}
