#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <fcntl.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ww_runner.h"
#include "window_score.h"
#include "resample24_to_16.h"
#include "resample48_to_16.h"

ww_detector_t *muse_ww_detector(ww_runner_t *runner);

typedef struct {
    ww_runner_t *runner;
    muse_ww_resampler24_t *resampler;
    muse_ww_resampler48_t *resampler48;
    int last_rate;
    bool suppressed;
    float peak_score;
    float peak_mean;
    uint8_t *model; /* ww_runner borrows this until destroy. */
} jni_ww_ctx_t;

static void select_rate(jni_ww_ctx_t *ctx, int rate) {
    if (ctx->last_rate == rate) return;
    if (ctx->last_rate == 24000) muse_ww_resampler24_reset(ctx->resampler);
    else if (ctx->last_rate == 48000) muse_ww_resampler48_reset(ctx->resampler48);
    ctx->last_rate = rate;
}

static void on_score_cb(void *user_ctx, float probability) {
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)user_ctx;
    float mean = muse_window_score(muse_ww_detector(ctx->runner), probability);
    if (mean > ctx->peak_mean) ctx->peak_mean = mean;
    if (probability > ctx->peak_score) {
        ctx->peak_score = probability;
    }
}

/* Open once, without blocking on special files. Zero bytes would select the bundled model. */
static size_t read_model(JNIEnv *env, jbyteArray path, jni_ww_ctx_t *ctx) {
    jsize n = (*env)->GetArrayLength(env, path);
    if (n < 1 || n >= 4096) return 0;
    char name[4096];
    (*env)->GetByteArrayRegion(env, path, 0, n, (jbyte *)name);
    if ((*env)->ExceptionCheck(env) || memchr(name, 0, (size_t)n)) return 0;
    name[n] = 0;
    int fd = open(name, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return 0;
    struct stat st;
    size_t size = 0;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size <= 4 * 1024 * 1024) {
        size_t expected = (size_t)st.st_size;
        ctx->model = malloc(expected);
        if (ctx->model) {
            while (size < expected) {
                ssize_t count = read(fd, ctx->model + size, expected - size);
                if (count <= 0) break;
                size += (size_t)count;
            }
            uint8_t extra;
            if (size != expected || read(fd, &extra, 1) != 0) size = 0;
        }
    }
    close(fd);
    return size;
}

JNIEXPORT jlong JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeCreate(
    JNIEnv *env,
    jclass clazz,
    jint sensitivity,
    jbyteArray model_path
) {
    (void)clazz;
    if (sensitivity < WW_SENSITIVITY_LOW || sensitivity > WW_SENSITIVITY_HIGH) {
        return 0;
    }
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)calloc(1, sizeof(jni_ww_ctx_t));
    if (ctx == NULL) {
        return 0;
    }
    size_t size = model_path ? read_model(env, model_path, ctx) : 0;
    if (model_path && !size) {
        free(ctx->model);
        free(ctx);
        return 0;
    }
    ww_config_t cfg = {
        .model = ctx->model,
        .model_len = size,
        .sample_rate_hz = 16000,
        .sensitivity = (ww_sensitivity_t)sensitivity,
        .vad = WW_VAD_ENERGY,
    };
    ctx->runner = ww_runner_create(&cfg);
    if (ctx->runner == NULL) {
        free(ctx->model);
        free(ctx);
        return 0;
    }
    ctx->resampler = muse_ww_resampler24_create();
    ctx->resampler48 = muse_ww_resampler48_create();
    if (ctx->resampler == NULL || ctx->resampler48 == NULL) {
        if (ctx->resampler != NULL) muse_ww_resampler24_destroy(ctx->resampler);
        if (ctx->resampler48 != NULL) muse_ww_resampler48_destroy(ctx->resampler48);
        ww_runner_destroy(ctx->runner);
        free(ctx->model);
        free(ctx);
        return 0;
    }
    ww_runner_set_score_hook(ctx->runner, on_score_cb, ctx);
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeDestroy(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    if (ctx->resampler != NULL) {
        muse_ww_resampler24_destroy(ctx->resampler);
        ctx->resampler = NULL;
    }
    if (ctx->resampler48 != NULL) {
        muse_ww_resampler48_destroy(ctx->resampler48);
        ctx->resampler48 = NULL;
    }
    if (ctx->runner != NULL) {
        ww_runner_destroy(ctx->runner);
        ctx->runner = NULL;
    }
    free(ctx->model);
    free(ctx);
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeReset(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || ctx->resampler == NULL || ctx->resampler48 == NULL) {
        return JNI_FALSE;
    }
    if (threshold != 0.0f && !(threshold > 0.0f && threshold < 1.0f)) {
        return JNI_FALSE;
    }
    muse_ww_resampler24_reset(ctx->resampler);
    muse_ww_resampler48_reset(ctx->resampler48);
    ctx->last_rate = 0;
    ctx->suppressed = false;
    ww_runner_set_suppressed(ctx->runner, false);
    ww_runner_reset(ctx->runner);
    if (threshold > 0.0f) muse_ww_detector(ctx->runner)->cutoff = threshold;
    ctx->peak_score = 0.0f;
    ctx->peak_mean = 0.0f;
    return ww_runner_ok(ctx->runner) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeResetWindow(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL) {
        return JNI_FALSE;
    }
    if (threshold != 0.0f && !(threshold > 0.0f && threshold < 1.0f)) {
        return JNI_FALSE;
    }
    ww_detector_t *det = muse_ww_detector(ctx->runner);
    ww_detector_reset(det);
    if (threshold > 0.0f) det->cutoff = threshold;
    ctx->peak_score = 0.0f;
    ctx->peak_mean = 0.0f;
    return ww_runner_ok(ctx->runner) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeSetSuppressed(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jboolean suppressed
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || ctx->resampler == NULL || ctx->resampler48 == NULL) {
        return JNI_FALSE;
    }
    bool want = suppressed == JNI_TRUE;
    if (ctx->suppressed == want) {
        return ww_runner_ok(ctx->runner) ? JNI_TRUE : JNI_FALSE;
    }
    ctx->suppressed = want;
    muse_ww_resampler24_reset(ctx->resampler);
    muse_ww_resampler48_reset(ctx->resampler48);
    ctx->last_rate = 0;
    ctx->peak_score = 0.0f;
    ctx->peak_mean = 0.0f;
    ww_runner_set_suppressed(ctx->runner, want);
    if (!want) {
        ww_runner_reset(ctx->runner);
    }
    return ww_runner_ok(ctx->runner) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeIsSuppressed(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    return (ctx != NULL && ctx->suppressed) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeSetThreshold(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jfloat threshold
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || !(threshold > 0.0f && threshold < 1.0f)) {
        return JNI_FALSE;
    }
    muse_ww_detector(ctx->runner)->cutoff = threshold;
    return ww_runner_ok(ctx->runner) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeGetThreshold(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL) {
        return 0.0f;
    }
    return muse_ww_detector(ctx->runner)->cutoff;
}

/*
 * Feeds 16 kHz mono signed 16-bit PCM frames directly to ExecuTorch + ESP-NN
 * wake-word detection without resampling.
 * Returns: 1 = wake detected, 0 = no wake, -1 = error.
 */
JNIEXPORT jint JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeFeed16k(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jshortArray pcm16k,
    jint frames
) {
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || pcm16k == NULL || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        select_rate(ctx, 16000);
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, pcm16k);
    if (frames > len) {
        return -1;
    }
    if (ctx->suppressed) {
        return 0;
    }
    jshort *in_ptr = (*env)->GetShortArrayElements(env, pcm16k, NULL);
    if (in_ptr == NULL) {
        return -1;
    }
    select_rate(ctx, 16000);

    int result = 0;
    int offset = 0;
    while (offset < frames) {
        int chunk = frames - offset;
        if (chunk > 16000) {
            chunk = 16000;
        }
        ww_event_t ev = ww_runner_feed(ctx->runner, (const int16_t *)(in_ptr + offset), (size_t)chunk);
        if (ev == WW_EVENT_WAKE) {
            result = 1;
        }
        if (!ww_runner_ok(ctx->runner)) {
            result = -1;
            break;
        }
        offset += chunk;
    }

    (*env)->ReleaseShortArrayElements(env, pcm16k, in_ptr, JNI_ABORT);
    return result;
}

/*
 * Feeds 24 kHz mono signed 16-bit PCM frames, resamples to 16 kHz in native C,
 * and runs ExecuTorch + ESP-NN wake-word detection.
 * Returns: 1 = wake detected, 0 = no wake, -1 = error.
 */
JNIEXPORT jint JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeFeed24k(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jshortArray pcm24k,
    jint frames
) {
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || ctx->resampler == NULL || pcm24k == NULL || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        select_rate(ctx, 24000);
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, pcm24k);
    if (frames > len) {
        return -1;
    }
    if (ctx->suppressed) {
        return 0;
    }
    jshort *in_ptr = (*env)->GetShortArrayElements(env, pcm24k, NULL);
    if (in_ptr == NULL) {
        return -1;
    }
    select_rate(ctx, 24000);

    int16_t stack_out[1600];
    int result = 0;
    int offset = 0;
    while (offset < frames) {
        int chunk = frames - offset;
        if (chunk > 2394) {
            chunk = 2394; /* <= 1597 output samples at 2:3 ratio */
        }
        size_t n16 = muse_ww_resampler24_feed(
            ctx->resampler,
            (const int16_t *)(in_ptr + offset),
            (size_t)chunk,
            stack_out
        );
        if (n16 > 0) {
            ww_event_t ev = ww_runner_feed(ctx->runner, stack_out, n16);
            if (ev == WW_EVENT_WAKE) {
                result = 1;
            }
            if (!ww_runner_ok(ctx->runner)) {
                result = -1;
                break;
            }
        }
        offset += chunk;
    }

    (*env)->ReleaseShortArrayElements(env, pcm24k, in_ptr, JNI_ABORT);
    return result;
}

/*
 * Feeds 48 kHz mono signed 16-bit PCM frames, decimates 3:1 to 16 kHz in native C
 * in a single low-pass stage, and runs ExecuTorch + ESP-NN wake-word detection.
 * Returns: 1 = wake detected, 0 = no wake, -1 = error.
 */
JNIEXPORT jint JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeFeed48k(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jshortArray pcm48k,
    jint frames
) {
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || ctx->resampler48 == NULL || pcm48k == NULL || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        select_rate(ctx, 48000);
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, pcm48k);
    if (frames > len) {
        return -1;
    }
    if (ctx->suppressed) {
        return 0;
    }
    jshort *in_ptr = (*env)->GetShortArrayElements(env, pcm48k, NULL);
    if (in_ptr == NULL) {
        return -1;
    }
    select_rate(ctx, 48000);

    int16_t stack_out[1600];
    int result = 0;
    int offset = 0;
    while (offset < frames) {
        int chunk = frames - offset;
        if (chunk > 4797) {
            chunk = 4797; /* <= 1599 output samples at 1:3 ratio */
        }
        size_t n16 = muse_ww_resampler48_feed(
            ctx->resampler48,
            (const int16_t *)(in_ptr + offset),
            (size_t)chunk,
            stack_out
        );
        if (n16 > 0) {
            ww_event_t ev = ww_runner_feed(ctx->runner, stack_out, n16);
            if (ev == WW_EVENT_WAKE) {
                result = 1;
            }
            if (!ww_runner_ok(ctx->runner)) {
                result = -1;
                break;
            }
        }
        offset += chunk;
    }

    (*env)->ReleaseShortArrayElements(env, pcm48k, in_ptr, JNI_ABORT);
    return result;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeTakePeakScore(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL) {
        return 0.0f;
    }
    float score = ctx->peak_score;
    ctx->peak_score = 0.0f;
    return score;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeTakePeakWindowMean(
    JNIEnv *env, jclass clazz, jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL) return 0.0f;
    float mean = ctx->peak_mean;
    ctx->peak_mean = 0.0f;
    return mean;
}
