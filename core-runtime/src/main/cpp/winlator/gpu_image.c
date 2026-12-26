#include <android/log.h>
#include <android/hardware_buffer.h>
#include <android/native_window.h>

#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <poll.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define LOG_TAG "ShioriGPUImage"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define HAL_PIXEL_FORMAT_BGRA_8888 5

typedef struct {
    EGLDisplay display;
    EGLImageKHR image;
} ImageKhrHandle;

typedef struct {
    EGLDisplay display;
    EGLSyncKHR sync;
    int fd; // Exported sync_file survives EGLDisplay teardown.
} FenceSyncHandle;

static pthread_once_t g_egl_sync_once = PTHREAD_ONCE_INIT;
static PFNEGLCREATESYNCKHRPROC g_eglCreateSyncKHR = NULL;
static PFNEGLDESTROYSYNCKHRPROC g_eglDestroySyncKHR = NULL;
static PFNEGLCLIENTWAITSYNCKHRPROC g_eglClientWaitSyncKHR = NULL;

static PFNEGLDUPNATIVEFENCEFDANDROIDPROC g_eglDupNativeFenceFDANDROID;

static int has_extension(const char *list, const char *name) {
    if (!list) return 0;
    size_t n = strlen(name);
    const char *p = list;
    while ((p = strstr(p, name)) != NULL) {
        if ((p == list || p[-1] == ' ') && (p[n] == ' ' || !p[n])) return 1;
        p += n;
    }
    return 0;
}

static void init_egl_sync_procs(void) {
    g_eglDupNativeFenceFDANDROID = (PFNEGLDUPNATIVEFENCEFDANDROIDPROC)
        eglGetProcAddress("eglDupNativeFenceFDANDROID");
    g_eglCreateSyncKHR = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    g_eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    g_eglClientWaitSyncKHR = (PFNEGLCLIENTWAITSYNCKHRPROC)eglGetProcAddress("eglClientWaitSyncKHR");
}

static int is_supported_4bpp_format(uint32_t format) {
    return format == HAL_PIXEL_FORMAT_BGRA_8888 ||
           format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM ||
           format == AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM;
}

static int validate_ahb_desc(const AHardwareBuffer_Desc *desc) {
    if (!desc) return 0;
    if (desc->layers != 1) return 0;
    if (desc->width == 0 || desc->height == 0 || desc->stride == 0) return 0;
    if (desc->stride < desc->width) return 0;
    if (desc->width > 32767 || desc->height > 32767 || desc->stride > 32767) return 0;
    if (!is_supported_4bpp_format(desc->format)) return 0;
    return 1;
}

// Create an EGLImageKHR backed by an AHardwareBuffer, bind it to GL_TEXTURE_2D,
// and record the exact EGLDisplay on which it was created.
static ImageKhrHandle* createImageKHR(AHardwareBuffer* hardwareBuffer, int textureId) {
    if (!hardwareBuffer || textureId <= 0) {
        LOGW("createImageKHR: Invalid args ahb=%p textureId=%d", (void *)hardwareBuffer, textureId);
        return NULL;
    }
    if (eglGetCurrentContext() == EGL_NO_CONTEXT) {
        LOGW("createImageKHR: No active EGLContext");
        return NULL;
    }

    EGLDisplay eglDisplay = eglGetCurrentDisplay();
    if (eglDisplay == EGL_NO_DISPLAY) {
        LOGW("createImageKHR: No current EGLDisplay");
        return NULL;
    }

    const EGLint attribList[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    AHardwareBuffer_acquire(hardwareBuffer);

    EGLClientBuffer clientBuffer = eglGetNativeClientBufferANDROID(hardwareBuffer);
    if (!clientBuffer) {
        LOGW("createImageKHR: eglGetNativeClientBufferANDROID failed eglErr=0x%x", eglGetError());
        AHardwareBuffer_release(hardwareBuffer);
        return NULL;
    }

    EGLImageKHR imageKHR = eglCreateImageKHR(
        eglDisplay,
        EGL_NO_CONTEXT,
        EGL_NATIVE_BUFFER_ANDROID,
        clientBuffer,
        attribList
    );
    if (imageKHR == EGL_NO_IMAGE_KHR) {
        LOGW("createImageKHR: eglCreateImageKHR failed eglErr=0x%x", eglGetError());
        AHardwareBuffer_release(hardwareBuffer);
        return NULL;
    }

    // Drain any unrelated prior GL errors so only our bind/target errors fail this call.
    for (int i = 0; i < 16 && glGetError() != GL_NO_ERROR; i++) {}

    glBindTexture(GL_TEXTURE_2D, (GLuint)textureId);
    GLenum glErr = glGetError();
    if (glErr != GL_NO_ERROR) {
        LOGW("createImageKHR: glBindTexture(%d) failed glErr=0x%x", textureId, glErr);
        eglDestroyImageKHR(eglDisplay, imageKHR);
        AHardwareBuffer_release(hardwareBuffer);
        return NULL;
    }

    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, imageKHR);
    glErr = glGetError();
    if (glErr != GL_NO_ERROR) {
        LOGW("createImageKHR: glEGLImageTargetTexture2DOES failed glErr=0x%x eglErr=0x%x", glErr, eglGetError());
        glBindTexture(GL_TEXTURE_2D, 0);
        eglDestroyImageKHR(eglDisplay, imageKHR);
        AHardwareBuffer_release(hardwareBuffer);
        return NULL;
    }

    glBindTexture(GL_TEXTURE_2D, 0);
    // eglCreateImageKHR retains its own reference to the AHardwareBuffer.
    AHardwareBuffer_release(hardwareBuffer);

    ImageKhrHandle *handle = (ImageKhrHandle *)malloc(sizeof(ImageKhrHandle));
    if (!handle) {
        LOGW("createImageKHR: OOM allocating ImageKhrHandle");
        eglDestroyImageKHR(eglDisplay, imageKHR);
        return NULL;
    }
    handle->display = eglDisplay;
    handle->image = imageKHR;
    return handle;
}

// Allocate a BGRA_8888 AHardwareBuffer supporting GPU sampling plus both CPU read and CPU write.
// Never falls back to write-only allocation, which would break CPU read cache invalidation.
static AHardwareBuffer* createHardwareBuffer(int width, int height) {
    if (width <= 0 || height <= 0) {
        LOGW("createHardwareBuffer: invalid dimensions %dx%d", width, height);
        return NULL;
    }

    AHardwareBuffer_Desc buffDesc;
    memset(&buffDesc, 0, sizeof(buffDesc));
    buffDesc.width = (uint32_t)width;
    buffDesc.height = (uint32_t)height;
    buffDesc.layers = 1;
    buffDesc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
        AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
        AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;
    buffDesc.format = HAL_PIXEL_FORMAT_BGRA_8888;

    AHardwareBuffer *hardwareBuffer = NULL;
    int rc = AHardwareBuffer_allocate(&buffDesc, &hardwareBuffer);
    if (rc != 0) {
        // Fallback that still preserves valid CPU read cache invalidation semantics.
        buffDesc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN |
            AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
        rc = AHardwareBuffer_allocate(&buffDesc, &hardwareBuffer);
    }
    if (rc != 0 || !hardwareBuffer) {
        LOGW("createHardwareBuffer: AHardwareBuffer_allocate(%dx%d, fmt=%d) failed rc=%d", width, height, buffDesc.format, rc);
        return NULL;
    }

    return hardwareBuffer;
}

JNIEXPORT jlong JNICALL
Java_com_winlator_cmod_renderer_GPUImage_hardwareBufferFromSocket(JNIEnv *env, jclass obj, jint fd) {
    (void)env;
    (void)obj;
    AHardwareBuffer *ahb = NULL;
    uint8_t buf = 1;

    if (write(fd, &buf, 1) == -1) {
        LOGW("hardwareBufferFromSocket: write(fd=%d) failed errno=%d", fd, errno);
        return 0;
    }

    int rc = AHardwareBuffer_recvHandleFromUnixSocket(fd, &ahb);
    if (rc != 0 || !ahb) {
        LOGW("hardwareBufferFromSocket: AHardwareBuffer_recvHandleFromUnixSocket(fd=%d) failed rc=%d", fd, rc);
        return 0;
    }

    return (jlong)(intptr_t)ahb;
}

JNIEXPORT jlong JNICALL
Java_com_winlator_cmod_renderer_GPUImage_createHardwareBuffer(JNIEnv *env, jclass obj, jshort width, jshort height) {
    (void)env;
    (void)obj;
    AHardwareBuffer *buffer = createHardwareBuffer((int)width, (int)height);
    if (!buffer) {
        LOGW("createHardwareBuffer JNI: failed for %dx%d", (int)width, (int)height);
        return 0;
    }
    return (jlong)(intptr_t)buffer;
}

JNIEXPORT jboolean JNICALL
Java_com_winlator_cmod_renderer_GPUImage_describeHardwareBuffer(
    JNIEnv *env,
    jclass obj,
    jlong hardwareBufferPtr,
    jintArray outDims
) {
    (void)obj;
    AHardwareBuffer *hardwareBuffer = (AHardwareBuffer *)(intptr_t)hardwareBufferPtr;
    if (!hardwareBuffer || !outDims) {
        return JNI_FALSE;
    }
    if ((*env)->GetArrayLength(env, outDims) < 3) {
        return JNI_FALSE;
    }

    AHardwareBuffer_Desc buffDesc;
    memset(&buffDesc, 0, sizeof(buffDesc));
    AHardwareBuffer_describe(hardwareBuffer, &buffDesc);
    if (!validate_ahb_desc(&buffDesc)) {
        LOGW("describeHardwareBuffer: unsupported/invalid AHB w=%u h=%u stride=%u layers=%u fmt=%u",
             buffDesc.width, buffDesc.height, buffDesc.stride, buffDesc.layers, buffDesc.format);
        return JNI_FALSE;
    }

    jint dims[] = {(jint)buffDesc.width, (jint)buffDesc.height, (jint)buffDesc.stride,
                   (jint)buffDesc.format, (jint)buffDesc.usage, (jint)(buffDesc.usage >> 32)};
    (*env)->SetIntArrayRegion(env, outDims, 0, (*env)->GetArrayLength(env, outDims) >= 6 ? 6 : 3, dims);
    return JNI_TRUE;
}

JNIEXPORT jobject JNICALL
Java_com_winlator_cmod_renderer_GPUImage_lockHardwareBuffer(
    JNIEnv *env,
    jclass obj,
    jlong hardwareBufferPtr,
    jboolean forWrite
) {
    (void)obj;
    AHardwareBuffer *hardwareBuffer = (AHardwareBuffer *)(intptr_t)hardwareBufferPtr;
    if (!hardwareBuffer) {
        LOGW("lockHardwareBuffer: Invalid AHardwareBuffer pointer");
        return NULL;
    }

    AHardwareBuffer_Desc buffDesc;
    memset(&buffDesc, 0, sizeof(buffDesc));
    AHardwareBuffer_describe(hardwareBuffer, &buffDesc);
    if (!validate_ahb_desc(&buffDesc)) {
        LOGW("lockHardwareBuffer: unsupported AHB w=%u h=%u stride=%u layers=%u fmt=%u",
             buffDesc.width, buffDesc.height, buffDesc.stride, buffDesc.layers, buffDesc.format);
        return NULL;
    }

    jlong size = (jlong)buffDesc.stride * (jlong)buffDesc.height * 4LL;
    if (size <= 0 || size > (jlong)INT32_MAX) {
        LOGW("lockHardwareBuffer: invalid byte size=%lld (stride=%u height=%u)",
             (long long)size, buffDesc.stride, buffDesc.height);
        return NULL;
    }

    uint64_t usage = forWrite
        ? AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN
        : AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;

    void *virtualAddr = NULL;
    int rc = AHardwareBuffer_lock(hardwareBuffer, usage, -1, NULL, &virtualAddr);
    if (rc != 0 && !forWrite) {
        // Fallback only to CPU_READ_RARELY; never use CPU_WRITE_OFTEN for reads.
        rc = AHardwareBuffer_lock(hardwareBuffer, AHARDWAREBUFFER_USAGE_CPU_READ_RARELY, -1, NULL, &virtualAddr);
    }
    if (rc != 0 || !virtualAddr) {
        LOGW("lockHardwareBuffer: AHardwareBuffer_lock(forWrite=%d) failed rc=%d", (int)forWrite, rc);
        return NULL;
    }

    jobject buffer = (*env)->NewDirectByteBuffer(env, virtualAddr, size);
    if (!buffer) {
        LOGW("lockHardwareBuffer: NewDirectByteBuffer failed size=%lld", (long long)size);
        AHardwareBuffer_unlock(hardwareBuffer, NULL);
        return NULL;
    }

    return buffer;
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_renderer_GPUImage_unlockHardwareBuffer(JNIEnv *env, jclass obj, jlong hardwareBufferPtr) {
    (void)env;
    (void)obj;
    AHardwareBuffer *hardwareBuffer = (AHardwareBuffer *)(intptr_t)hardwareBufferPtr;
    if (hardwareBuffer) {
        int rc = AHardwareBuffer_unlock(hardwareBuffer, NULL);
        if (rc != 0) {
            LOGW("unlockHardwareBuffer: AHardwareBuffer_unlock failed rc=%d", rc);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_renderer_GPUImage_acquireHardwareBuffer(JNIEnv *env, jclass obj, jlong ptr) {
    (void)env;
    (void)obj;
    if (ptr) AHardwareBuffer_acquire((AHardwareBuffer *)(intptr_t)ptr);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_renderer_GPUImage_releaseHardwareBuffer(JNIEnv *env, jclass obj, jlong hardwareBufferPtr) {
    (void)env;
    (void)obj;
    AHardwareBuffer *hardwareBuffer = (AHardwareBuffer *)(intptr_t)hardwareBufferPtr;
    if (hardwareBuffer) {
        AHardwareBuffer_release(hardwareBuffer);
    }
}

JNIEXPORT jlong JNICALL
Java_com_winlator_cmod_renderer_GPUImage_createImageKHR(JNIEnv *env, jclass obj, jlong hardwareBufferPtr, jint textureId) {
    (void)env;
    (void)obj;
    AHardwareBuffer *hardwareBuffer = (AHardwareBuffer *)(intptr_t)hardwareBufferPtr;
    if (!hardwareBuffer) {
        LOGW("createImageKHR JNI: Invalid AHardwareBuffer pointer");
        return 0;
    }
    return (jlong)(intptr_t)createImageKHR(hardwareBuffer, textureId);
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_renderer_GPUImage_destroyImageKHR(JNIEnv *env, jclass obj, jlong imageKHRPtr) {
    (void)env;
    (void)obj;
    ImageKhrHandle *handle = (ImageKhrHandle *)(intptr_t)imageKHRPtr;
    if (handle) {
        if (handle->display != EGL_NO_DISPLAY && handle->image != EGL_NO_IMAGE_KHR) {
            eglDestroyImageKHR(handle->display, handle->image);
        }
        free(handle);
    }
}

// Create an EGL_KHR_fence_sync on the active GL thread, capture its exact EGLDisplay,
// and immediately glFlush() so non-GL threads can safely wait via eglClientWaitSyncKHR(flags=0).
JNIEXPORT jlong JNICALL
Java_com_winlator_cmod_renderer_GPUImage_createFenceSync(JNIEnv *env, jclass obj) {
    (void)env;
    (void)obj;
    pthread_once(&g_egl_sync_once, init_egl_sync_procs);
    if (!g_eglCreateSyncKHR || !g_eglClientWaitSyncKHR || !g_eglDestroySyncKHR) {
        return 0;
    }
    if (eglGetCurrentContext() == EGL_NO_CONTEXT) {
        return 0;
    }
    EGLDisplay eglDisplay = eglGetCurrentDisplay();
    if (eglDisplay == EGL_NO_DISPLAY) {
        return 0;
    }

    const char *ext = eglQueryString(eglDisplay, EGL_EXTENSIONS);
    if (!has_extension(ext, "EGL_KHR_fence_sync")) return 0;
    EGLSyncKHR sync = EGL_NO_SYNC_KHR;
    if (g_eglDupNativeFenceFDANDROID && has_extension(ext, "EGL_ANDROID_native_fence_sync")) {
        sync = g_eglCreateSyncKHR(eglDisplay, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
    }
    int native = sync != EGL_NO_SYNC_KHR;
    if (!native) sync = g_eglCreateSyncKHR(eglDisplay, EGL_SYNC_FENCE_KHR, NULL);
    if (sync == EGL_NO_SYNC_KHR) return 0;
    FenceSyncHandle *handle = (FenceSyncHandle *)malloc(sizeof(FenceSyncHandle));
    if (!handle) {
        g_eglDestroySyncKHR(eglDisplay, sync);
        return 0;
    }
    handle->display = eglDisplay;
    handle->sync = sync;
    glFlush();
    handle->fd = native ? g_eglDupNativeFenceFDANDROID(eglDisplay, sync) : -1;
    if (handle->fd >= 0) {
        g_eglDestroySyncKHR(eglDisplay, sync);
        handle->sync = EGL_NO_SYNC_KHR;
    }
    return (jlong)(intptr_t)handle;
}

// Thread-safe cross-thread wait using the sync's original EGLDisplay (flags=0, no current context needed).
// Returns:
//   1 = signaled (native sync + handle ALREADY destroyed)
//  -1 = timed out (native sync + handle KEPT ALIVE; caller retains ownership)
//   0 = error (native sync + handle ALREADY destroyed; caller must isolate slot until GL recovery)
JNIEXPORT jint JNICALL
Java_com_winlator_cmod_renderer_GPUImage_waitFenceSync(
    JNIEnv *env,
    jclass obj,
    jlong syncHandlePtr,
    jlong timeoutNs
) {
    (void)env;
    (void)obj;
    if (syncHandlePtr == 0) {
        return 1;
    }
    FenceSyncHandle *handle = (FenceSyncHandle *)(intptr_t)syncHandlePtr;
    pthread_once(&g_egl_sync_once, init_egl_sync_procs);
    if (handle->fd >= 0) {
        struct pollfd fd = {.fd = handle->fd, .events = POLLIN};
        int ms = timeoutNs <= 0 ? 0 : (timeoutNs / 1000000 >= INT_MAX ? INT_MAX :
                                      (int)((timeoutNs + 999999) / 1000000));
        int rc = poll(&fd, 1, ms);
        if (rc == 0 || (rc < 0 && errno == EINTR)) return -1;
        close(handle->fd);
        free(handle);
        return rc > 0 && (fd.revents & POLLIN) && !(fd.revents & (POLLERR | POLLNVAL)) ? 1 : 0;
    }
    if (!g_eglClientWaitSyncKHR || !g_eglDestroySyncKHR || handle->display == EGL_NO_DISPLAY) {
        if (g_eglDestroySyncKHR && handle->display != EGL_NO_DISPLAY && handle->sync != EGL_NO_SYNC_KHR) {
            g_eglDestroySyncKHR(handle->display, handle->sync);
        }
        free(handle);
        return 0;
    }

    EGLTimeKHR waitNs = timeoutNs <= 0 ? 0 : (EGLTimeKHR)timeoutNs;
    EGLint status = g_eglClientWaitSyncKHR(handle->display, handle->sync, 0, waitNs);

    if (status == EGL_CONDITION_SATISFIED_KHR) {
        g_eglDestroySyncKHR(handle->display, handle->sync);
        free(handle);
        return 1;
    }
    if (status == EGL_TIMEOUT_EXPIRED_KHR) {
        // Keep handle and EGLSyncKHR alive so caller can retry without overwriting in-flight GPU memory.
        return -1;
    }

    g_eglDestroySyncKHR(handle->display, handle->sync);
    free(handle);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_winlator_cmod_renderer_GPUImage_destroyFenceSync(JNIEnv *env, jclass obj, jlong syncHandlePtr) {
    (void)env;
    (void)obj;
    if (syncHandlePtr == 0) {
        return;
    }
    FenceSyncHandle *handle = (FenceSyncHandle *)(intptr_t)syncHandlePtr;
    pthread_once(&g_egl_sync_once, init_egl_sync_procs);
    if (handle->fd >= 0) close(handle->fd);
    if (g_eglDestroySyncKHR && handle->display != EGL_NO_DISPLAY && handle->sync != EGL_NO_SYNC_KHR) {
        g_eglDestroySyncKHR(handle->display, handle->sync);
    }
    free(handle);
}
