/*
 * JNI bridge between com.portal.pebblebridge.home.NativeHeyMuseDetector and
 * Meta's official Hey Muse streaming MixedNet wake-word runner (ww_runner.h).
 *
 * All runner methods (feed, reset, setSuppressed, ok, destroy) MUST be called
 * from a single owning audio thread (matching ww_runner.h's lock-free contract).
 */

#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "ww_runner.h"

static ww_sensitivity_t to_sensitivity(jint s) {
    switch (s) {
    case 0:
        return WW_SENSITIVITY_LOW;
    case 2:
        return WW_SENSITIVITY_HIGH;
    case 1:
    default:
        return WW_SENSITIVITY_DEFAULT;
    }
}

JNIEXPORT jlong JNICALL
Java_com_portal_pebblebridge_home_NativeHeyMuseDetector_nativeCreate(
    JNIEnv *env, jclass clazz, jint sensitivity) {
    (void)env;
    (void)clazz;
    ww_config_t cfg;
    cfg.model = NULL;
    cfg.model_len = 0;
    cfg.sample_rate_hz = 16000;
    cfg.sensitivity = to_sensitivity(sensitivity);
    cfg.vad = WW_VAD_ENERGY;
    ww_runner_t *r = ww_runner_create(&cfg);
    if (r == NULL) {
        return 0;
    }
    if (!ww_runner_ok(r)) {
        ww_runner_destroy(r);
        return 0;
    }
    ww_runner_set_listening(r, true);
    return (jlong)(uintptr_t)r;
}

JNIEXPORT void JNICALL
Java_com_portal_pebblebridge_home_NativeHeyMuseDetector_nativeDestroy(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0) return;
    ww_runner_destroy((ww_runner_t *)(uintptr_t)handle);
}

JNIEXPORT void JNICALL
Java_com_portal_pebblebridge_home_NativeHeyMuseDetector_nativeReset(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0) return;
    ww_runner_reset((ww_runner_t *)(uintptr_t)handle);
}

JNIEXPORT void JNICALL
Java_com_portal_pebblebridge_home_NativeHeyMuseDetector_nativeSetSuppressed(
    JNIEnv *env, jclass clazz, jlong handle, jboolean suppressed) {
    (void)env;
    (void)clazz;
    if (handle == 0) return;
    ww_runner_set_suppressed((ww_runner_t *)(uintptr_t)handle, suppressed == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_portal_pebblebridge_home_NativeHeyMuseDetector_nativeOk(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle == 0) return JNI_FALSE;
    return ww_runner_ok((ww_runner_t *)(uintptr_t)handle) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_portal_pebblebridge_home_NativeHeyMuseDetector_nativeFeed(
    JNIEnv *env, jclass clazz, jlong handle, jshortArray pcmArray, jint count) {
    (void)clazz;
    if (handle == 0 || pcmArray == NULL || count <= 0) {
        return (jint)WW_EVENT_NONE;
    }
    jsize len = (*env)->GetArrayLength(env, pcmArray);
    if (count > len) {
        count = len;
    }
    jshort *samples = (*env)->GetShortArrayElements(env, pcmArray, NULL);
    if (samples == NULL) {
        return (jint)WW_EVENT_NONE;
    }
    ww_event_t ev = ww_runner_feed((ww_runner_t *)(uintptr_t)handle, (const int16_t *)samples, (size_t)count);
    (*env)->ReleaseShortArrayElements(env, pcmArray, samples, JNI_ABORT);
    return (jint)ev;
}
