/*
 * ShioriBox (栞匣) — libvnzstd.so JNI streaming bridge
 *
 * Clean-room MIT JNI wrapper over Meta/Facebook Zstandard v1.5.7 single-file
 * decompressor (zstddeclib.c, BSD-3-Clause), compiled directly with Android
 * NDK r27 flexible 16 KiB ELF page alignment (LOAD + GNU_RELRO).
 */

#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include "zstd.h"

static void throw_io_exception(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg ? msg : "Zstandard decompression error");
    }
}

JNIEXPORT jlong JNICALL
Java_io_github_caqingtgas_shioribox_runtime_NativeZstdInputStream_nativeCreateDStream(
    JNIEnv *env, jclass clazz
) {
    (void)env;
    (void)clazz;
    ZSTD_DStream *ds = ZSTD_createDStream();
    return (jlong)(uintptr_t)ds;
}

JNIEXPORT void JNICALL
Java_io_github_caqingtgas_shioribox_runtime_NativeZstdInputStream_nativeFreeDStream(
    JNIEnv *env, jclass clazz, jlong handle
) {
    (void)env;
    (void)clazz;
    if (handle != 0) {
        ZSTD_freeDStream((ZSTD_DStream *)(uintptr_t)handle);
    }
}

JNIEXPORT jint JNICALL
Java_io_github_caqingtgas_shioribox_runtime_NativeZstdInputStream_nativeRecommendedInSize(
    JNIEnv *env, jclass clazz
) {
    (void)env;
    (void)clazz;
    return (jint)ZSTD_DStreamInSize();
}

JNIEXPORT jint JNICALL
Java_io_github_caqingtgas_shioribox_runtime_NativeZstdInputStream_nativeDecompressStep(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jbyteArray srcArray,
    jint srcPos,
    jint srcLimit,
    jbyteArray dstArray,
    jint dstOffset,
    jint dstLen,
    jintArray stateOut
) {
    (void)clazz;
    if (handle == 0 || srcArray == NULL || dstArray == NULL || stateOut == NULL) {
        throw_io_exception(env, "Invalid zstd stream argument");
        return -1;
    }
    jsize srcCap = (*env)->GetArrayLength(env, srcArray);
    jsize dstCap = (*env)->GetArrayLength(env, dstArray);
    jsize stateCap = (*env)->GetArrayLength(env, stateOut);
    if (srcPos < 0 || srcLimit < srcPos || srcLimit > srcCap ||
        dstOffset < 0 || dstLen < 0 || dstOffset > dstCap - dstLen ||
        stateCap < 2) {
        throw_io_exception(env, "Zstd buffer bounds out of range");
        return -1;
    }

    jbyte *srcBytes = (*env)->GetByteArrayElements(env, srcArray, NULL);
    if (srcBytes == NULL) return -1;
    jbyte *dstBytes = (*env)->GetByteArrayElements(env, dstArray, NULL);
    if (dstBytes == NULL) {
        (*env)->ReleaseByteArrayElements(env, srcArray, srcBytes, JNI_ABORT);
        return -1;
    }

    ZSTD_DStream *ds = (ZSTD_DStream *)(uintptr_t)handle;
    ZSTD_inBuffer inBuf = { srcBytes, (size_t)srcLimit, (size_t)srcPos };
    ZSTD_outBuffer outBuf = { dstBytes + dstOffset, (size_t)dstLen, 0 };

    size_t ret = ZSTD_decompressStream(ds, &outBuf, &inBuf);

    (*env)->ReleaseByteArrayElements(env, srcArray, srcBytes, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, dstArray, dstBytes, 0);

    if (ZSTD_isError(ret)) {
        throw_io_exception(env, ZSTD_getErrorName(ret));
        return -1;
    }

    jint state[2];
    state[0] = (jint)inBuf.pos;
    state[1] = (ret == 0) ? 1 : 0;
    (*env)->SetIntArrayRegion(env, stateOut, 0, 2, state);

    return (jint)outBuf.pos;
}
