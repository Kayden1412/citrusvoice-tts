#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "pdn_rt.h"

#define PDN_MAX_CALL_ARGS 16
#define PDN_MAX_IDS 512
/* Use pdn_decode() single-shot inside pdn_rt_synth_window. */
#define PDN_USE_SINGLE_SHOT 0

static char g_error[512];

static void set_error(const char *msg) {
    if (!msg) msg = "";
    snprintf(g_error, sizeof(g_error), "%s", msg);
}

static void throw_runtime(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (cls) {
        (*env)->ThrowNew(env, cls, msg ? msg : "pdn runtime error");
        (*env)->DeleteLocalRef(env, cls);
    }
}

static PdnInstance *handle_of(jlong handle) {
    return (PdnInstance *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeCreate(JNIEnv *env, jclass clazz,
                                                  jbyteArray jaot) {
    (void)clazz;
    if (!jaot) {
        set_error("aot bytes missing");
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, jaot);
    if (len <= 0) {
        set_error("aot bytes empty");
        return 0;
    }
    jbyte *tmp = (jbyte *)malloc((size_t)len);
    if (!tmp) {
        set_error("out of memory");
        return 0;
    }
    (*env)->GetByteArrayRegion(env, jaot, 0, len, tmp);
    if ((*env)->ExceptionCheck(env)) {
        free(tmp);
        set_error("could not read aot bytes");
        return 0;
    }
    char err[512];
    err[0] = '\0';
    PdnInstance *p = pdn_rt_create((const uint8_t *)tmp, (uint32_t)len, err, sizeof(err));
    free(tmp);
    if (!p) {
        set_error(err);
        return 0;
    }
    set_error("");
    return (jlong)(intptr_t)p;
}

JNIEXPORT void JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    pdn_rt_destroy(handle_of(handle));
}

JNIEXPORT jboolean JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeHasFunction(JNIEnv *env, jclass clazz,
                                                       jlong handle, jstring jname) {
    (void)clazz;
    PdnInstance *p = handle_of(handle);
    if (!p || !jname) return JNI_FALSE;
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    if (!name) return JNI_FALSE;
    jboolean found = pdn_rt_has_function(p, name) ? JNI_TRUE : JNI_FALSE;
    (*env)->ReleaseStringUTFChars(env, jname, name);
    return found;
}

JNIEXPORT jint JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeCall(JNIEnv *env, jclass clazz,
                                                jlong handle, jstring jname,
                                                jintArray jargs) {
    (void)clazz;
    PdnInstance *p = handle_of(handle);
    if (!p) {
        set_error("invalid pdn handle");
        throw_runtime(env, g_error);
        return 0;
    }
    if (!jname) {
        set_error("missing wasm export name");
        throw_runtime(env, g_error);
        return 0;
    }
    uint32_t argc = 0;
    int32_t args[PDN_MAX_CALL_ARGS];
    memset(args, 0, sizeof(args));
    if (jargs) {
        jsize n = (*env)->GetArrayLength(env, jargs);
        if (n < 0 || n > PDN_MAX_CALL_ARGS) {
            set_error("too many arguments for wasm call");
            throw_runtime(env, g_error);
            return 0;
        }
        argc = (uint32_t)n;
        if (argc > 0) {
            (*env)->GetIntArrayRegion(env, jargs, 0, (jsize)argc, (jint *)args);
            if ((*env)->ExceptionCheck(env)) {
                return 0;
            }
        }
    }
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    if (!name) {
        return 0;
    }
    int32_t ret = 0;
    char err[512];
    err[0] = '\0';
    bool ok = pdn_rt_call(p, name, args, argc, &ret, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, jname, name);
    if (!ok) {
        set_error(err);
        throw_runtime(env, g_error);
        return 0;
    }
    set_error("");
    return (jint)ret;
}

JNIEXPORT void JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeWrite(JNIEnv *env, jclass clazz,
                                                 jlong handle, jint ptr,
                                                 jbyteArray jsrc, jint off, jint len) {
    (void)clazz;
    if (len <= 0) return;
    if (!jsrc || off < 0 || len < 0) {
        set_error("invalid write arguments");
        throw_runtime(env, g_error);
        return;
    }
    jsize arr_len = (*env)->GetArrayLength(env, jsrc);
    if ((long long)off + (long long)len > (long long)arr_len) {
        set_error("write range out of bounds");
        throw_runtime(env, g_error);
        return;
    }
    PdnInstance *p = handle_of(handle);
    char err[512];
    err[0] = '\0';
    jbyte *dst = (jbyte *)pdn_rt_check_range(p, (uint32_t)ptr, (uint32_t)len,
                                             err, sizeof(err));
    if (!dst) {
        set_error(err[0] ? err : "invalid pdn handle");
        throw_runtime(env, g_error);
        return;
    }
    /* Copy straight from the Java array into wasm linear memory. */
    (*env)->GetByteArrayRegion(env, jsrc, off, len, dst);
    if ((*env)->ExceptionCheck(env)) {
        return;
    }
    set_error("");
}

JNIEXPORT void JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeReadFloats(JNIEnv *env, jclass clazz,
                                                      jlong handle, jint ptr,
                                                      jfloatArray jdst, jint dst_off,
                                                      jint count) {
    (void)clazz;
    if (count <= 0) return;
    if (!jdst || dst_off < 0 || count < 0) {
        set_error("invalid float read arguments");
        throw_runtime(env, g_error);
        return;
    }
    jsize dst_len = (*env)->GetArrayLength(env, jdst);
    if ((long long)dst_off + (long long)count > (long long)dst_len) {
        set_error("float read range out of bounds");
        throw_runtime(env, g_error);
        return;
    }
    PdnInstance *p = handle_of(handle);
    char err[512];
    err[0] = '\0';
    const jfloat *src = (const jfloat *)pdn_rt_check_range(
            p, (uint32_t)ptr, (uint32_t)count * 4u, err, sizeof(err));
    if (!src) {
        set_error(err[0] ? err : "invalid pdn handle");
        throw_runtime(env, g_error);
        return;
    }
    /* Copy straight from wasm linear memory into the Java array. */
    (*env)->SetFloatArrayRegion(env, jdst, dst_off, count, src);
    if ((*env)->ExceptionCheck(env)) {
        return;
    }
    set_error("");
}

JNIEXPORT jstring JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeReadString(JNIEnv *env, jclass clazz,
                                                      jlong handle, jint ptr, jint max_len) {
    (void)clazz;
    char buf[512];
    uint32_t cap = sizeof(buf);
    if (max_len > 0 && (uint32_t)max_len < cap) {
        cap = (uint32_t)max_len;
    }
    if (cap < 2) cap = 2;
    char err[512];
    err[0] = '\0';
    PdnInstance *p = handle_of(handle);
    if (!p || !pdn_rt_read_cstr(p, (uint32_t)ptr, buf, cap, err, sizeof(err))) {
        set_error(err[0] ? err : "could not read wasm string");
        buf[0] = '\0';
    }
    return (*env)->NewStringUTF(env, buf);
}

/*
 * One-crossing synthesis: copies its own ids, runs the whole window in C and
 * returns the waveform as a Java float[] (no per-step JNI calls, no malloc).
 */
JNIEXPORT jfloatArray JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeSynthWindow(JNIEnv *env, jclass clazz,
                                                       jlong handle, jint ids_ptr,
                                                       jintArray jids, jfloat speed) {
    (void)clazz;
    if (!jids) {
        set_error("missing phoneme ids");
        throw_runtime(env, g_error);
        return NULL;
    }
    jsize n = (*env)->GetArrayLength(env, jids);
    if (n <= 0 || n > PDN_MAX_IDS) {
        set_error("invalid phoneme id count");
        throw_runtime(env, g_error);
        return NULL;
    }
    int32_t ids[PDN_MAX_IDS];
    (*env)->GetIntArrayRegion(env, jids, 0, n, (jint *)ids);
    if ((*env)->ExceptionCheck(env)) {
        return NULL;
    }
    PdnInstance *p = handle_of(handle);
    if (!p) {
        set_error("invalid pdn handle");
        throw_runtime(env, g_error);
        return NULL;
    }
    float *wave = NULL;
    uint32_t samples = 0;
    char err[512];
    err[0] = '\0';
    if (!pdn_rt_synth_window(p, (uint32_t)ids_ptr, ids, (uint32_t)n, speed,
                             PDN_USE_SINGLE_SHOT != 0, &wave, &samples,
                             err, sizeof(err))) {
        set_error(err);
        throw_runtime(env, g_error);
        return NULL;
    }
    jfloatArray out = (*env)->NewFloatArray(env, (jsize)samples);
    if (!out) {
        return NULL;
    }
    if (samples > 0) {
        (*env)->SetFloatArrayRegion(env, out, 0, (jsize)samples,
                                    (const jfloat *)wave);
    }
    set_error("");
    return out;
}

JNIEXPORT jstring JNICALL
Java_app_citrusvoice_tts_PdnV3Engine_nativeLastError(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, g_error);
}
