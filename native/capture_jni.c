#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#ifndef SUBTITLE_DEBUG
#define SUBTITLE_DEBUG 0
#endif

enum { MAX_INPUT = 4096, WAV_CAPACITY = 44 + (16000 * 10 * 2), MAX_EVENT_BYTES = 8192 };
typedef struct Capture Capture;
extern Capture *subtitle_capture_create(uint32_t rate, uint8_t diagnostics);
extern int32_t subtitle_capture_push(Capture *, const int16_t *, size_t);
extern size_t subtitle_capture_snapshot(const Capture *, uint8_t *, size_t);
extern void subtitle_capture_destroy(Capture *);
extern uint8_t subtitle_capture_enable_asr(Capture *, const char *, int32_t, int32_t, int32_t, int32_t, uint8_t, uint8_t, uint8_t);
extern void subtitle_cloud_result(const Capture *, uint64_t, const uint8_t *, size_t, uint8_t);
extern void subtitle_cloud_draft_result(const Capture *, uint64_t, const uint8_t *, size_t, uint8_t);
extern size_t subtitle_capture_poll_asr(const Capture *, uint8_t *, size_t);

JNIEXPORT jlong JNICALL Java_com_harness_subtitlelite_NativeCapture_create(
        JNIEnv *env, jclass type, jint rate) {
    (void)env;
    (void)type;
    if (rate != 16000 && rate != 48000) return 0;
    return (jlong)(intptr_t)subtitle_capture_create((uint32_t)rate, SUBTITLE_DEBUG);
}

JNIEXPORT jint JNICALL Java_com_harness_subtitlelite_NativeCapture_push(
        JNIEnv *env, jclass type, jlong handle, jshortArray samples, jint count) {
    (void)type;
    if (!handle || !samples || count < 0 || count > MAX_INPUT ||
            count > (*env)->GetArrayLength(env, samples)) return -1;
    jshort scratch[MAX_INPUT];
    if (count > 0) {
        (*env)->GetShortArrayRegion(env, samples, 0, count, scratch);
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    return subtitle_capture_push((Capture *)(intptr_t)handle, scratch, (size_t)count);
}

JNIEXPORT jbyteArray JNICALL Java_com_harness_subtitlelite_NativeCapture_snapshotWav(
        JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    (void)handle;
#if SUBTITLE_DEBUG
    if (!handle) return NULL;
    uint8_t *out = calloc(WAV_CAPACITY, 1);
    if (!out) return NULL;
    size_t size = subtitle_capture_snapshot((Capture *)(intptr_t)handle, out, WAV_CAPACITY);
    jbyteArray result = NULL;
    if (size > 0 && size <= WAV_CAPACITY) {
        result = (*env)->NewByteArray(env, (jsize)size);
        if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)size, (const jbyte *)out);
        if ((*env)->ExceptionCheck(env)) result = NULL;
    }
    free(out);
    return result;
#else
    return NULL;
#endif
}

JNIEXPORT void JNICALL Java_com_harness_subtitlelite_NativeCapture_destroy(
        JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    if (handle) subtitle_capture_destroy((Capture *)(intptr_t)handle);
}

JNIEXPORT jboolean JNICALL Java_com_harness_subtitlelite_NativeCapture_enableAsr(
        JNIEnv *env, jclass type, jlong handle, jstring directory, jint mode, jint source, jint target,
        jint profile,
        jboolean local, jboolean refine, jboolean allow_cloud_draft) {
    (void)type;
    if (!handle || !directory) return JNI_FALSE;
    /* Android's app-private filesDir for this ASCII package uses ASCII. */
    const char *path = (*env)->GetStringUTFChars(env, directory, NULL);
    if (!path) return JNI_FALSE;
    uint8_t success = subtitle_capture_enable_asr((Capture *)(intptr_t)handle, path, mode, source, target,
                                                  profile,
                                                  local, refine, allow_cloud_draft);
    (*env)->ReleaseStringUTFChars(env, directory, path);
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_harness_subtitlelite_NativeCapture_cloudDraftResult(
        JNIEnv *env, jclass type, jlong handle, jlong request_id, jbyteArray text, jboolean done) {
    (void)type;
    if (!handle || !text || request_id <= 0) return;
    jsize n = (*env)->GetArrayLength(env, text);
    if (n < 0 || n > 16384) return;
    if (n == 0) {
        subtitle_cloud_draft_result((Capture *)(intptr_t)handle, (uint64_t)request_id,
                                    (const uint8_t *)"", 0, done);
        return;
    }
    jbyte *p = (*env)->GetByteArrayElements(env, text, NULL);
    if (!p) return;
    subtitle_cloud_draft_result((Capture *)(intptr_t)handle, (uint64_t)request_id,
                                (const uint8_t *)p, (size_t)n, done);
    (*env)->ReleaseByteArrayElements(env, text, p, JNI_ABORT);
}

JNIEXPORT void JNICALL Java_com_harness_subtitlelite_NativeCapture_cloudResult(
        JNIEnv *env, jclass type, jlong handle, jlong seq, jbyteArray text, jboolean done) {
    (void)type;
    if (!handle || !text || seq <= 0) return;
    jsize n = (*env)->GetArrayLength(env, text);
    if (n < 0 || n > 16384) return;
    if (n == 0) {
        subtitle_cloud_result((Capture *)(intptr_t)handle, (uint64_t)seq, (const uint8_t *)"", 0, done);
        return;
    }
    jbyte *p = (*env)->GetByteArrayElements(env, text, NULL);
    if (!p) return;
    subtitle_cloud_result((Capture *)(intptr_t)handle, (uint64_t)seq, (const uint8_t *)p, (size_t)n, done);
    (*env)->ReleaseByteArrayElements(env, text, p, JNI_ABORT);
}

JNIEXPORT jstring JNICALL Java_com_harness_subtitlelite_NativeCapture_pollAsr(
        JNIEnv *env, jclass type, jlong handle) {
    (void)type;
    if (!handle) return NULL;
    uint8_t buffer[MAX_EVENT_BYTES] = {0};
    size_t size = subtitle_capture_poll_asr((Capture *)(intptr_t)handle, buffer, sizeof(buffer));
    if (size == 0 || size > sizeof(buffer)) return NULL;
    /* NewStringUTF would expect modified UTF-8, not UTF-8 from Sherpa. */
    jclass string_class = (*env)->FindClass(env, "java/lang/String");
    if (!string_class) return NULL;
    jmethodID constructor = (*env)->GetMethodID(env, string_class, "<init>", "([BLjava/lang/String;)V");
    if (!constructor) return NULL;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)size);
    if (!bytes) return NULL;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)size, (const jbyte *)buffer);
    if ((*env)->ExceptionCheck(env)) return NULL;
    jstring charset = (*env)->NewStringUTF(env, "UTF-8");
    if (!charset) return NULL;
    return (jstring)(*env)->NewObject(env, string_class, constructor, bytes, charset);
}
