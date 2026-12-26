package com.winlator.cmod.renderer;

import android.opengl.GLES20;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xserver.Drawable;

import java.nio.ByteBuffer;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Hardware-buffer-backed texture using explicit per-frame {@code AHardwareBuffer_lock/unlock}
 * (ensuring ARM64 DMA-BUF cache invalidation on reads and cache flush on writes) plus
 * cross-thread {@code EGL_KHR_fence_sync} coordination between GL sampling and CPU writes.
 */
public class GPUImage extends Texture {
    public static final long DEFAULT_GPU_WAIT_TIMEOUT_NS = 50_000_000L; // 50 ms bounded wait
    public static final int FENCE_SIGNALED = 1;
    public static final int FENCE_TIMEOUT = -1;
    public static final int FENCE_ERROR = 0;

    interface NativeBridge {
        long hardwareBufferFromSocket(int fd);
        long createHardwareBuffer(short width, short height);
        boolean describeHardwareBuffer(long hardwareBufferPtr, int[] outDims);
        ByteBuffer lockHardwareBuffer(long hardwareBufferPtr, boolean forWrite);
        void unlockHardwareBuffer(long hardwareBufferPtr);
        void releaseHardwareBuffer(long hardwareBufferPtr);
        int allocateGlTexture(GPUImage owner, short width, short height);
        void deleteGlTexture(GPUImage owner, int textureId);
        long createImageKHR(long hardwareBufferPtr, int textureId);
        void destroyImageKHR(long imageKHRPtr);
        long createFenceSync();
        int waitFenceSync(long syncHandlePtr, long timeoutNs);
        void destroyFenceSync(long syncHandlePtr);
        void glFinishFallback();
    }

    private static final class NativeLibrary {
        static {
            System.loadLibrary("winlator");
        }

        private static void ensureLoaded() {}
    }

    static final NativeBridge JNI_BRIDGE = new NativeBridge() {
        @Override public long hardwareBufferFromSocket(int fd) {
            NativeLibrary.ensureLoaded();
            return GPUImage.hardwareBufferFromSocket(fd);
        }
        @Override public long createHardwareBuffer(short width, short height) {
            NativeLibrary.ensureLoaded();
            return GPUImage.createHardwareBuffer(width, height);
        }
        @Override public boolean describeHardwareBuffer(long hardwareBufferPtr, int[] outDims) {
            NativeLibrary.ensureLoaded();
            return GPUImage.describeHardwareBuffer(hardwareBufferPtr, outDims);
        }
        @Override public ByteBuffer lockHardwareBuffer(long hardwareBufferPtr, boolean forWrite) {
            NativeLibrary.ensureLoaded();
            return GPUImage.lockHardwareBuffer(hardwareBufferPtr, forWrite);
        }
        @Override public void unlockHardwareBuffer(long hardwareBufferPtr) {
            NativeLibrary.ensureLoaded();
            GPUImage.unlockHardwareBuffer(hardwareBufferPtr);
        }
        @Override public void releaseHardwareBuffer(long hardwareBufferPtr) {
            NativeLibrary.ensureLoaded();
            GPUImage.releaseHardwareBuffer(hardwareBufferPtr);
        }
        @Override public int allocateGlTexture(GPUImage owner, short width, short height) {
            owner.allocateSuperTexture(width, height);
            return owner.textureId;
        }
        @Override public void deleteGlTexture(GPUImage owner, int textureId) {
            owner.deleteTexture(textureId);
        }
        @Override public long createImageKHR(long hardwareBufferPtr, int textureId) {
            NativeLibrary.ensureLoaded();
            return GPUImage.createImageKHR(hardwareBufferPtr, textureId);
        }
        @Override public void destroyImageKHR(long imageKHRPtr) {
            NativeLibrary.ensureLoaded();
            GPUImage.destroyImageKHR(imageKHRPtr);
        }
        @Override public long createFenceSync() {
            NativeLibrary.ensureLoaded();
            return GPUImage.createFenceSync();
        }
        @Override public int waitFenceSync(long syncHandlePtr, long timeoutNs) {
            NativeLibrary.ensureLoaded();
            return GPUImage.waitFenceSync(syncHandlePtr, timeoutNs);
        }
        @Override public void destroyFenceSync(long syncHandlePtr) {
            NativeLibrary.ensureLoaded();
            GPUImage.destroyFenceSync(syncHandlePtr);
        }
        @Override public void glFinishFallback() {
            GLES20.glFinish();
        }
    };

    private final NativeBridge bridge;
    private final Object nativeLock = new Object();
    private final ReentrantLock cpuAccessLock = new ReentrantLock();
    private long hardwareBufferPtr;
    private long imageKHRPtr;
    private long gpuReadSyncPtr;
    private boolean gpuReadFenceFaulted;
    private boolean fenceRecoveryWakeupPending;
    private short stride;
    private short width;
    private short height;
    private boolean destroyed;
    private boolean cpuLocked;
    private static boolean supported = false;

    /** Protected constructor for composite wrappers (e.g. {@link DoubleBufferedGPUImage}). */
    protected GPUImage(short width, short height, boolean allocateNative) {
        this(width, height, allocateNative, JNI_BRIDGE);
    }

    GPUImage(short width, short height, boolean allocateNative, NativeBridge bridge) {
        this.bridge = bridge;
        this.width = width;
        this.height = height;
        if (allocateNative) {
            initAllocatedBuffer(width, height);
        }
    }

    public GPUImage(short width, short height) {
        this(width, height, true, JNI_BRIDGE);
    }

    public GPUImage(int socketFd) {
        this(socketFd, JNI_BRIDGE);
    }

    GPUImage(int socketFd, NativeBridge bridge) {
        this.bridge = bridge;
        this.width = 0;
        this.height = 0;
        long ptr = bridge.hardwareBufferFromSocket(socketFd);
        if (ptr != 0L) {
            int[] dims = new int[3];
            if (bridge.describeHardwareBuffer(ptr, dims) && dims[2] > 0) {
                this.hardwareBufferPtr = ptr;
                this.width = (short) dims[0];
                this.height = (short) dims[1];
                this.stride = (short) dims[2];
            } else {
                XServerTelemetry.log("GPUImage", "describeHardwareBuffer(socket) failed fd=" + socketFd);
                bridge.releaseHardwareBuffer(ptr);
            }
        } else {
            System.err.println("Error: Failed to create hardware buffer");
            XServerTelemetry.log("GPUImage", "hardwareBufferFromSocket failed fd=" + socketFd);
        }
    }

    private void initAllocatedBuffer(short w, short h) {
        long ptr = bridge.createHardwareBuffer(w, h);
        if (ptr != 0L) {
            int[] dims = new int[3];
            if (bridge.describeHardwareBuffer(ptr, dims) && dims[2] > 0) {
                this.hardwareBufferPtr = ptr;
                this.stride = (short) dims[2];
            } else {
                XServerTelemetry.log("GPUImage", "describeHardwareBuffer failed size=" + w + "x" + h);
                bridge.releaseHardwareBuffer(ptr);
            }
        } else {
            System.err.println("Error: Failed to create hardware buffer");
            XServerTelemetry.log("GPUImage", "createHardwareBuffer failed size=" + w + "x" + h);
        }
    }

    private void allocateSuperTexture(short width, short height) {
        super.allocateTexture(width, height, null);
    }

    public boolean isValid() {
        synchronized (nativeLock) {
            return !destroyed && hardwareBufferPtr != 0L && stride > 0 && height > 0;
        }
    }

    /** Returns the active front {@link GPUImage} to bind for GL sampling or CPU inspection. */
    public GPUImage getFrontBuffer() {
        return this;
    }

    /**
     * Resolves a GL-displayable buffer on the GL thread, recovering any faulted fence state and
     * returning {@code null} if EGLImage binding fails.
     */
    public GPUImage resolveDisplayableBuffer(Drawable drawable) {
        recoverFenceFaultOnGlThread();
        updateFromDrawable(drawable);
        return isAllocated() ? this : null;
    }

    @Override
    public boolean isAllocated() {
        synchronized (nativeLock) {
            return !destroyed
                && hardwareBufferPtr != 0L
                && imageKHRPtr != 0L
                && super.isAllocated();
        }
    }

    @Override
    public void allocateTexture(short width, short height, ByteBuffer data) {
        if (isAllocated()) return;
        final long ahbPtr;
        long staleImageToDestroy = 0L;
        synchronized (nativeLock) {
            if (destroyed || hardwareBufferPtr == 0L) {
                XServerTelemetry.log("GPUImage", "allocateTexture skipped createImageKHR: hardwareBufferPtr==0 size=" +
                    width + "x" + height);
                return;
            }
            // Clear stale EGLImage/GL name if Android recreated the EGLContext on a new generation.
            if (imageKHRPtr != 0L && !super.isAllocated()) {
                staleImageToDestroy = imageKHRPtr;
                imageKHRPtr = 0L;
                synchronized (this) {
                    textureId = 0;
                    allocatedContextGeneration = 0L;
                }
            }
            ahbPtr = hardwareBufferPtr;
        }
        if (staleImageToDestroy != 0L) {
            bridge.destroyImageKHR(staleImageToDestroy);
        }

        int generatedId = bridge.allocateGlTexture(this, width, height);
        synchronized (this) {
            textureId = generatedId;
            if (generatedId > 0 && allocatedContextGeneration == 0L) {
                allocatedContextGeneration = recordCurrentContextGeneration();
            }
        }
        if (generatedId <= 0) {
            XServerTelemetry.logFirst("GPUImage", "allocateGlTexture failed size=" + width + "x" + height, 5);
            return;
        }

        long imgPtr = bridge.createImageKHR(ahbPtr, generatedId);
        if (imgPtr == 0L) {
            System.err.println("Error: Failed to create EGL image");
            XServerTelemetry.logFirst("GPUImage", "createImageKHR failed size=" + width + "x" + height +
                " textureId=" + generatedId + ", releasing GL texture name", 10);
            synchronized (this) {
                if (textureId == generatedId) {
                    textureId = 0;
                    allocatedContextGeneration = 0L;
                }
            }
            bridge.deleteGlTexture(this, generatedId);
            return;
        }

        boolean destroyImmediately = false;
        synchronized (nativeLock) {
            if (destroyed) {
                destroyImmediately = true;
                synchronized (this) {
                    if (textureId == generatedId) {
                        textureId = 0;
                        allocatedContextGeneration = 0L;
                    }
                }
            } else {
                imageKHRPtr = imgPtr;
            }
        }
        if (destroyImmediately) {
            bridge.destroyImageKHR(imgPtr);
            bridge.deleteGlTexture(this, generatedId);
        } else {
            XServerTelemetry.logFirst("GPUImage", "createImageKHR ok size=" + width + "x" + height +
                " stride=" + (stride & 0xFFFF) + " textureId=" + generatedId, 10);
        }
    }

    @Override
    public void updateFromDrawable(Drawable drawable) {
        if (!isAllocated()) allocateTexture(drawable.width, drawable.height, null);
        needsUpdate = false;
    }

    /**
     * Records an {@code EGL_KHR_fence_sync} on the active GL thread right after issuing
     * {@code glDrawArrays} for this buffer (and immediately flushes the command stream).
     * Falls back to {@code glFinish()} if the driver does not expose {@code EGL_KHR_fence_sync}.
     */
    public void markGpuReadSubmittedOnGlThread() {
        long newSync = bridge.createFenceSync();
        if (newSync == 0L) {
            bridge.glFinishFallback();
            return;
        }
        long oldSyncToDestroy = 0L;
        synchronized (nativeLock) {
            if (destroyed) {
                oldSyncToDestroy = newSync;
            } else {
                oldSyncToDestroy = gpuReadSyncPtr;
                gpuReadSyncPtr = newSync;
            }
        }
        if (oldSyncToDestroy != 0L) {
            bridge.destroyFenceSync(oldSyncToDestroy);
        }
    }

    public boolean isFenceFaulted() {
        synchronized (nativeLock) {
            return gpuReadFenceFaulted;
        }
    }

    /**
     * Returns {@code true} at most once per fault transition so callers can coalesce a single
     * {@code requestRender()} wake-up under {@code RENDERMODE_WHEN_DIRTY} to trigger GL recovery.
     */
    public boolean consumeFenceRecoveryWakeup() {
        synchronized (nativeLock) {
            if (!destroyed && fenceRecoveryWakeupPending) {
                fenceRecoveryWakeupPending = false;
                return true;
            }
            return false;
        }
    }

    /**
     * Executes {@code action} while holding this buffer's CPU access lock so GL draw submission +
     * fence recording cannot overlap a concurrent CPU write on a degraded single-slot fallback.
     */
    public void runWithCpuAccessLock(Runnable action) {
        cpuAccessLock.lock();
        try {
            action.run();
        } finally {
            cpuAccessLock.unlock();
        }
    }

    /**
     * Recovers a slot isolated by a prior fence wait error by draining the active GL pipeline
     * on the GL thread via {@code glFinish()}.
     */
    public void recoverFenceFaultOnGlThread() {
        boolean needsFinish;
        synchronized (nativeLock) {
            needsFinish = !destroyed && gpuReadFenceFaulted;
        }
        if (!needsFinish) return;
        bridge.glFinishFallback();
        long staleSync = 0L;
        synchronized (nativeLock) {
            if (!destroyed) {
                gpuReadFenceFaulted = false;
                fenceRecoveryWakeupPending = false;
                staleSync = gpuReadSyncPtr;
                gpuReadSyncPtr = 0L;
            }
        }
        if (staleSync != 0L) {
            bridge.destroyFenceSync(staleSync);
        }
    }

    /**
     * Cross-thread bounded wait for any prior GL draw reading this buffer to complete.
     * Returns {@code true} ONLY when the buffer is confirmed idle for CPU writes.
     * On timeout, preserves the live fence and returns {@code false}; on error, isolates the slot
     * until GL-thread recovery and returns {@code false}.
     */
    public boolean waitForGpuReadComplete(long timeoutNs) {
        cpuAccessLock.lock();
        try {
            return waitForGpuReadCompleteLocked(timeoutNs);
        } finally {
            cpuAccessLock.unlock();
        }
    }

    private boolean waitForGpuReadCompleteLocked(long timeoutNs) {
        final long sync;
        synchronized (nativeLock) {
            if (destroyed || hardwareBufferPtr == 0L || gpuReadFenceFaulted) {
                return false;
            }
            sync = gpuReadSyncPtr;
            if (sync == 0L) {
                return true;
            }
            // Move ownership exclusively to this waiter so destroy()/GL cannot UAF the handle mid-wait.
            gpuReadSyncPtr = 0L;
        }

        int status = bridge.waitFenceSync(sync, timeoutNs);
        long syncToDestroy = 0L;
        long extraSyncToDestroy = 0L;
        final boolean ready;

        synchronized (nativeLock) {
            if (status == FENCE_SIGNALED) {
                // Native waitFenceSync already destroyed 'sync'.
                if (destroyed) {
                    extraSyncToDestroy = gpuReadSyncPtr;
                    gpuReadSyncPtr = 0L;
                    ready = false;
                } else {
                    // Only safe if GL did not submit a newer read fence while we were waiting.
                    ready = (gpuReadSyncPtr == 0L);
                }
            } else if (status == FENCE_TIMEOUT) {
                // Native waitFenceSync kept 'sync' alive! Preserve unless destroyed or superseded.
                if (destroyed) {
                    syncToDestroy = sync;
                    extraSyncToDestroy = gpuReadSyncPtr;
                    gpuReadSyncPtr = 0L;
                } else if (gpuReadSyncPtr != 0L) {
                    syncToDestroy = sync;
                } else {
                    gpuReadSyncPtr = sync;
                }
                ready = false;
            } else {
                // Error: native waitFenceSync already destroyed 'sync'; isolate slot until GL recovery.
                if (!gpuReadFenceFaulted) {
                    gpuReadFenceFaulted = true;
                    fenceRecoveryWakeupPending = true;
                }
                if (destroyed) {
                    extraSyncToDestroy = gpuReadSyncPtr;
                    gpuReadSyncPtr = 0L;
                }
                ready = false;
            }
        }

        if (syncToDestroy != 0L) {
            bridge.destroyFenceSync(syncToDestroy);
        }
        if (extraSyncToDestroy != 0L) {
            bridge.destroyFenceSync(extraSyncToDestroy);
        }
        if (status == FENCE_TIMEOUT) {
            XServerTelemetry.logFirst("GPUImage", "eglClientWaitSyncKHR timed out (" +
                (timeoutNs / 1_000_000L) + "ms), preserving fence and skipping frame overwrite", 5);
        } else if (status != FENCE_SIGNALED) {
            XServerTelemetry.logFirst("GPUImage", "eglClientWaitSyncKHR error status=" + status +
                ", isolating slot until GL recovery", 5);
        }
        return ready;
    }

    /**
     * Acquires a paired CPU-readable mapping ({@code CPU_READ_OFTEN}, invalidating ARM64 CPU caches).
     * Caller MUST invoke {@link #unlock()} in a {@code finally} block whenever non-null is returned.
     */
    public ByteBuffer lockForRead() {
        cpuAccessLock.lock();
        return lockInternalAlreadyHeld(false);
    }

    /**
     * Waits for any in-flight GPU sampling fence and acquires a paired CPU-writable mapping
     * ({@code CPU_WRITE_OFTEN}). Returns {@code null} if the fence times out or faults so callers
     * skip overwriting a buffer still read by the GPU. Caller MUST invoke {@link #unlock()} in a
     * {@code finally} block whenever non-null is returned.
     */
    public ByteBuffer lockForWrite() {
        cpuAccessLock.lock();
        if (!waitForGpuReadCompleteLocked(DEFAULT_GPU_WAIT_TIMEOUT_NS)) {
            cpuAccessLock.unlock();
            return null;
        }
        return lockInternalAlreadyHeld(true);
    }

    private ByteBuffer lockInternalAlreadyHeld(boolean forWrite) {
        final long ptr;
        synchronized (nativeLock) {
            if (destroyed || hardwareBufferPtr == 0L) {
                cpuAccessLock.unlock();
                return null;
            }
            ptr = hardwareBufferPtr;
            cpuLocked = true;
        }
        ByteBuffer buf = null;
        try {
            buf = bridge.lockHardwareBuffer(ptr, forWrite);
        } finally {
            if (buf == null) {
                long ahbToRelease = 0L;
                synchronized (nativeLock) {
                    cpuLocked = false;
                    if (destroyed && hardwareBufferPtr != 0L) {
                        ahbToRelease = hardwareBufferPtr;
                        hardwareBufferPtr = 0L;
                    }
                }
                cpuAccessLock.unlock();
                if (ahbToRelease != 0L) {
                    bridge.releaseHardwareBuffer(ahbToRelease);
                }
            }
        }
        return buf;
    }

    /** Releases a mapping acquired via {@link #lockForRead()} or {@link #lockForWrite()}. */
    public void unlock() {
        if (!cpuAccessLock.isHeldByCurrentThread()) return;
        long ahbToUnlock = 0L;
        long ahbToRelease = 0L;
        try {
            synchronized (nativeLock) {
                if (cpuLocked && hardwareBufferPtr != 0L) {
                    ahbToUnlock = hardwareBufferPtr;
                }
            }
            if (ahbToUnlock != 0L) {
                bridge.unlockHardwareBuffer(ahbToUnlock);
            }
            synchronized (nativeLock) {
                cpuLocked = false;
                if (destroyed && hardwareBufferPtr != 0L) {
                    ahbToRelease = hardwareBufferPtr;
                    hardwareBufferPtr = 0L;
                }
            }
        } finally {
            cpuAccessLock.unlock();
        }
        if (ahbToRelease != 0L) {
            bridge.releaseHardwareBuffer(ahbToRelease);
        }
    }

    public short getStride() {
        return stride;
    }

    public short getWidth() {
        return width;
    }

    public short getHeight() {
        return height;
    }

    @Override
    public void destroy() {
        final long syncToDestroy;
        final long imageToDestroy;
        long ahbToRelease = 0L;
        synchronized (nativeLock) {
            destroyed = true;
            syncToDestroy = gpuReadSyncPtr;
            gpuReadSyncPtr = 0L;
            imageToDestroy = imageKHRPtr;
            imageKHRPtr = 0L;
            if (!cpuLocked && hardwareBufferPtr != 0L) {
                ahbToRelease = hardwareBufferPtr;
                hardwareBufferPtr = 0L;
            }
        }
        if (syncToDestroy != 0L) {
            bridge.destroyFenceSync(syncToDestroy);
        }
        if (imageToDestroy != 0L) {
            bridge.destroyImageKHR(imageToDestroy);
        }
        if (ahbToRelease != 0L) {
            bridge.releaseHardwareBuffer(ahbToRelease);
        }
        super.destroy();
    }

    public static boolean isSupported() {
        return supported;
    }

    public static void checkIsSupported() {
        final short size = 8;
        GPUImage gpuImage = new GPUImage(size, size);
        boolean ok = false;
        try {
            if (gpuImage.isValid()) {
                ByteBuffer writeBuf = gpuImage.lockForWrite();
                if (writeBuf != null) {
                    gpuImage.unlock();
                    ByteBuffer readBuf = gpuImage.lockForRead();
                    if (readBuf != null) {
                        gpuImage.unlock();
                        gpuImage.allocateTexture(size, size, null);
                        ok = gpuImage.isAllocated();
                    }
                }
            }
        } finally {
            gpuImage.destroy();
        }
        supported = ok;
    }

    private static native long hardwareBufferFromSocket(int fd);

    private static native long createHardwareBuffer(short width, short height);

    private static native boolean describeHardwareBuffer(long hardwareBufferPtr, int[] outDims);

    private static native ByteBuffer lockHardwareBuffer(long hardwareBufferPtr, boolean forWrite);

    private static native void unlockHardwareBuffer(long hardwareBufferPtr);

    private static native void releaseHardwareBuffer(long hardwareBufferPtr);

    private static native long createImageKHR(long hardwareBufferPtr, int textureId);

    private static native void destroyImageKHR(long imageKHRPtr);

    private static native long createFenceSync();

    private static native int waitFenceSync(long syncHandlePtr, long timeoutNs);

    private static native void destroyFenceSync(long syncHandlePtr);
}
