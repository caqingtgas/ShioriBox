package com.winlator.cmod.xserver;

import android.graphics.Bitmap;

import com.winlator.cmod.core.Callback;
import com.winlator.cmod.math.Mathf;
import com.winlator.cmod.renderer.DoubleBufferedGPUImage;
import com.winlator.cmod.renderer.GPUImage;
import com.winlator.cmod.renderer.PresentationMetrics;
import com.winlator.cmod.renderer.Texture;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.Executor;

public class Drawable extends XResource {
    public final short width;
    public final short height;
    public final Visual visual;
    private volatile Texture texture = new Texture();
    private volatile long softwareOnlyGeneration = -1;
    private short dataStride;
    private volatile GPUImage.DisplayLease direct;
    private boolean softwareDirty, writing;
    private volatile long revision;
    private volatile boolean removed;
    private int readers;
    private Executor cleanup;
    private volatile ByteBuffer data;
    private volatile Runnable onDrawListener;
    private Callback<Drawable> onDestroyListener;
    public final Object renderLock = new Object();
    private final Object presentWriteLock = new Object();

    interface PixelCopier {
        void copy(short srcX, short srcY, short dstX, short dstY,
                  short width, short height, short srcStride, short dstStride,
                  ByteBuffer srcData, ByteBuffer dstData);
    }

    private static final PixelCopier NATIVE_COPIER = Drawable::copyArea;
    private static volatile PixelCopier pixelCopier = NATIVE_COPIER;

    static void setPixelCopierForTesting(PixelCopier copier) {
        pixelCopier = copier != null ? copier : NATIVE_COPIER;
    }

    private static final class NativeLibrary {
        static {
            System.loadLibrary("winlator");
        }

        private static void ensureLoaded() {}
    }

    public Drawable(int id, int width, int height, Visual visual) {
        this(id, width, height, visual, true);
    }

    Drawable(int id, int width, int height, Visual visual, boolean loadNative) {
        this(id, width, height, visual, loadNative, true);
    }

    Drawable(int id, int width, int height, Visual visual, boolean loadNative, boolean allocateData) {
        super(id);
        if (loadNative) {
            NativeLibrary.ensureLoaded();
        }
        this.width = (short)width;
        this.height = (short)height;
        this.visual = visual;
        this.dataStride = this.width;
        if (allocateData) this.data = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
    }

    // The lifetime monitor never encloses GL, CPU mappings or callbacks. It is safe to pin
    // while the X resource managers are locked; dropping an XID prevents any new pins.
    public synchronized boolean retainPixels() {
        if (removed) return false;
        readers++;
        return true;
    }

    public synchronized void releasePixels() {
        if (--readers < 0) throw new IllegalStateException("Unbalanced drawable reference");
        if (removed && readers == 0) cleanup.execute(this::destroyStorage);
    }

    synchronized void dispose(Executor executor) {
        if (removed) return;
        removed = true;
        cleanup = executor;
        onDrawListener = null;
        if (readers == 0) cleanup.execute(this::destroyStorage);
    }

    private void destroyStorage() {
        Texture old;
        synchronized (renderLock) {
            replaceDirect(null);
            old = texture;
            texture = null;
        }
        if (old != null) old.destroy(); // Texture defers GL deletion to the owning generation.
        if (onDestroyListener != null) onDestroyListener.call(this);
        data = null;
    }

    public boolean isRemoved() { return removed; }
    public boolean hasDirectDisplay() { return direct != null; }
    public long getRevision() { return revision; }

    /** All reads from this texture through the final GL fence submission hold renderLock. */
    public Texture getDisplayTexture() {
        GPUImage.DisplayLease current = direct;
        return current != null ? current.image() : texture;
    }

    /** Called under renderLock by both Present adoption and drawing. Keep a working
     * single slot when possible. If both bindings failed, preserve the latest frame
     * (including partial updates) and use normal Texture uploads for this context. */
    public Texture resolveDisplayTextureOnGlThread() {
        Texture backing = getDisplayTexture();
        if (!(backing instanceof GPUImage)) return backing;
        GPUImage resolved = ((GPUImage)backing).resolveDisplayableBuffer(this);
        if (resolved != null || !(backing instanceof DoubleBufferedGPUImage)) return resolved;

        DoubleBufferedGPUImage pair = (DoubleBufferedGPUImage)backing;
        if (!pair.bothSlotsFailed() || !pair.hasPublishedFrame() || writing || removed || direct != null) {
            return null;
        }
        GPUImage front = pair.getFrontBuffer();
        ByteBuffer read = front.lockForRead();
        if (read == null) return null;
        try {
            ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
            pixelCopier.copy((short)0, (short)0, (short)0, (short)0, width, height,
                front.getStride(), width, read, pixels);
            pixels.rewind();
            setData(pixels);
        } finally {
            front.unlock();
        }
        softwareOnlyGeneration = Texture.getActiveContextGeneration();
        texture = new Texture();
        pair.destroy();
        return texture;
    }

    public boolean canUpgradeToGpuTexture() {
        return !(texture instanceof GPUImage) && softwareOnlyGeneration != Texture.getActiveContextGeneration();
    }

    public boolean canPresentDirect(Drawable src, int xOff, int yOff) {
        if (removed || src == null || xOff != 0 || yOff != 0 || width <= 0 || height <= 0
                || width != src.width || height != src.height) return false;
        Texture source = src.texture;
        if (!(source instanceof GPUImage)) return false;
        GPUImage image = (GPUImage) source;
        return image.canBindForDisplay() && image.getWidth() >= width
            && image.getHeight() >= height && image.getStride() >= width;
    }

    /** Called on the GL thread after checking the request's geometry. */
    public GPUImage.DisplayLease adoptDirect(GPUImage image, long expectedRevision, Runnable onRetired) {
        synchronized (renderLock) {
            if (removed || writing || softwareDirty || revision != expectedRevision) return null;
            if (image.resolveDisplayableBuffer(this) == null || removed) return null;
            GPUImage.DisplayLease next = image.acquireForDisplay(onRetired);
            if (next == null) return null;
            replaceDirect(next);
            revision++;
            return next;
        }
    }

    private void replaceDirect(GPUImage.DisplayLease next) {
        GPUImage.DisplayLease previous = direct;
        direct = next;
        if (previous != null) previous.retire();
    }

    public void markDisplayedOnGlThread(GPUImage sampled) {
        if (direct != null) direct.sampledOnGlThread();
        else if (sampled != null) sampled.markGpuReadSubmittedOnGlThread();
        softwareDirty = false;
    }

    /** Backup exactly once on detach; a newer Present must never be overwritten. */
    public boolean detachDisplay(GPUImage.DisplayLease lease) {
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (lease != direct) return false;
                try {
                    return !removed && materializeDirect();
                } finally {
                    if (lease == direct) replaceDirect(null);
                }
            }
        }
    }

    // Preserve untouched pixels when X11 starts painting over an imported, read-only frame.
    private boolean materializeDirect() {
        if (direct == null) return true;
        GPUImage src = direct.image();
        GPUImage dst = backingFront();
        ByteBuffer read = src.lockForRead();
        if (read == null) return false;
        try {
            ByteBuffer write = dst == null ? data : dst.lockForWrite();
            if (write == null) return false;
            try {
                pixelCopier.copy((short)0, (short)0, (short)0, (short)0, width, height,
                    src.getStride(), getStride(), read, write);
            } finally {
                if (dst != null) dst.unlock();
            }
        } finally {
            src.unlock();
        }
        if (texture instanceof DoubleBufferedGPUImage) ((DoubleBufferedGPUImage)texture).markFrontPublished();
        if (texture != null) texture.setNeedsUpdate(true);
        replaceDirect(null);
        // Storage changed, but the logical frame has not. Its next partial write advances revision.
        return true;
    }

    public static Drawable fromBitmap(Bitmap bitmap) {
        Drawable drawable = new Drawable(0, bitmap.getWidth(), bitmap.getHeight(), null);
        fromBitmap(bitmap, drawable.data);
        return drawable;
    }

    public Texture getTexture() {
        return texture;
    }

    public void setTexture(Texture texture) {
        // Manager lookups do not take renderLock. Publish the new storage before dropping
        // the CPU buffer so a concurrent lookup never observes an empty drawable mid-upgrade.
        this.texture = texture;
        if (texture instanceof GPUImage) this.data = null;
    }

    /**
     * Migrates existing pixel contents into {@code newTexture}'s front buffer before switching
     * storage so an immediate partial Present preserves untouched areas. Must be called under
     * {@link #renderLock}. Returns {@code false} (leaving the existing texture untouched) if the
     * source or destination buffer cannot be locked.
     */
    public boolean upgradeToGpuTexture(GPUImage newTexture) {
        if (newTexture == null || !newTexture.isValid() || width <= 0 || height <= 0) {
            return false;
        }
        GPUImage dstFront = newTexture.getFrontBuffer();
        if (dstFront == null || !dstFront.isValid()) {
            return false;
        }

        GPUImage oldFront = backingFront();
        ByteBuffer srcBuf = oldFront != null ? oldFront.lockForRead() : this.data;
        if (srcBuf == null) {
            return false;
        }
        try {
            short srcStride = oldFront != null ? oldFront.getStride() : dataStride;
            ByteBuffer dstBuf = dstFront.lockForWrite();
            if (dstBuf == null) {
                return false;
            }
            try {
                pixelCopier.copy((short) 0, (short) 0, (short) 0, (short) 0,
                    this.width, this.height, srcStride, dstFront.getStride(), srcBuf, dstBuf);
                srcBuf.rewind();
                dstBuf.rewind();
            } finally {
                dstFront.unlock();
            }
        } finally {
            if (oldFront != null) oldFront.unlock();
        }

        setTexture(newTexture);
        if (newTexture instanceof DoubleBufferedGPUImage) {
            ((DoubleBufferedGPUImage) newTexture).markFrontPublished();
        }
        return true;
    }

    private static void zeroBuffer(ByteBuffer buf, int byteCount) {
        int limit = Math.min(buf.capacity(), Math.max(0, byteCount));
        if (limit <= 0) return;
        byte[] zeros = new byte[Math.min(limit, 16384)];
        buf.clear();
        int remaining = limit;
        while (remaining > 0) {
            int chunk = Math.min(remaining, zeros.length);
            buf.put(zeros, 0, chunk);
            remaining -= chunk;
        }
        buf.rewind();
    }

    public ByteBuffer getData() {
        return data;
    }

    public boolean hasPixelStorage() {
        if (data != null) return true;
        Texture backing = texture;
        return backing instanceof GPUImage && ((GPUImage)backing).isValid();
    }

    public void setData(ByteBuffer data) {
        setData(data, width);
    }

    public void setData(ByteBuffer data, short stride) {
        this.dataStride = stride;
        if (data == null) {
            throw new IllegalArgumentException("Attempting to set Drawable.data to null!");
        }
        this.data = data;
    }

    public short getStride() {
        return texture instanceof GPUImage ? ((GPUImage)texture).getStride() : dataStride;
    }

    private GPUImage backingFront() {
        return texture instanceof GPUImage ? ((GPUImage) texture).getFrontBuffer() : null;
    }

    private GPUImage activeFrontGpuImage() {
        return direct != null ? direct.image() : backingFront();
    }

    private void changed(int x, int y, int w, int h) {
        if (texture != null) texture.markDirty(x, y, w, h);
        softwareDirty = x != 0 || y != 0 || w < width || h < height;
        revision++;
        Runnable listener = onDrawListener;
        if (listener != null) listener.run();
    }

    public Runnable getOnDrawListener() {
        return onDrawListener;
    }

    public void setOnDrawListener(Runnable onDrawListener) {
        this.onDrawListener = onDrawListener;
    }

    public Callback<Drawable> getOnDestroyListener() {
        return onDestroyListener;
    }

    public void setOnDestroyListener(Callback<Drawable> onDestroyListener) {
        this.onDestroyListener = onDestroyListener;
    }

    public void drawImage(short srcX, short srcY, short dstX, short dstY, short width, short height, byte depth, ByteBuffer data, short totalWidth, short totalHeight) {
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (!removed && materializeDirect()) drawImageLocked(srcX, srcY, dstX, dstY, width, height, depth, data, totalWidth, totalHeight);
            }
        }
    }

    private void drawImageLocked(short srcX, short srcY, short dstX, short dstY, short width, short height, byte depth, ByteBuffer data, short totalWidth, short totalHeight) {
        GPUImage gpuDst = activeFrontGpuImage();
        ByteBuffer dstBuffer = gpuDst != null ? gpuDst.lockForWrite() : this.data;
        if (dstBuffer == null) return;
        short dstStride = gpuDst != null ? gpuDst.getStride() : dataStride;
        try {
            if (depth == 1) {
                drawBitmap(width, height, data, dstBuffer);
            }
            else if (depth == 24 || depth == 32) {
                dstX = (short)Mathf.clamp(dstX, 0, this.width-1);
                dstY = (short)Mathf.clamp(dstY, 0, this.height-1);
                if ((dstX + width) > this.width) width = (short)((this.width - dstX));
                if ((dstY + height) > this.height) height = (short)((this.height - dstY));

                copyArea(srcX, srcY, dstX, dstY, width, height, totalWidth, dstStride, data, dstBuffer);
            }

            dstBuffer.rewind();
            data.rewind();
            if (texture instanceof DoubleBufferedGPUImage) {
                ((DoubleBufferedGPUImage) texture).markFrontPublished();
            }
        } finally {
            if (gpuDst != null) gpuDst.unlock();
        }

        if (depth == 1) changed(0, 0, this.width, this.height);
        else changed(dstX, dstY, width, height);
    }

    public ByteBuffer getImage(short x, short y, short width, short height) {
        synchronized (renderLock) {
            return getImageLocked(x, y, width, height);
        }
    }

    private ByteBuffer getImageLocked(short x, short y, short width, short height) {
        ByteBuffer dstData = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);

        x = (short)Mathf.clamp(x, 0, this.width-1);
        y = (short)Mathf.clamp(y, 0, this.height-1);
        if ((x + width) > this.width) width = (short)(this.width - x);
        if ((y + height) > this.height) height = (short)(this.height - y);

        GPUImage gpuSrc = activeFrontGpuImage();
        ByteBuffer srcBuffer = gpuSrc != null ? gpuSrc.lockForRead() : this.data;
        if (srcBuffer != null) {
            short srcStride = gpuSrc != null ? gpuSrc.getStride() : dataStride;
            try {
                copyArea(x, y, (short)0, (short)0, width, height, srcStride, width, srcBuffer, dstData);
                srcBuffer.rewind();
            } finally {
                if (gpuSrc != null) gpuSrc.unlock();
            }
        }
        dstData.rewind();
        return dstData;
    }

    /**
     * Presents pixels from {@code src} into this drawable. When backed by a
     * {@link DoubleBufferedGPUImage}, waits for the back buffer's cross-thread EGLSync fence and
     * performs paired CPU-cache-coherent copy strictly outside {@link #renderLock}, then swaps
     * Front &harr; Back atomically under {@link #renderLock}.
     */
    public boolean presentFrom(Drawable src, short dstX, short dstY) {
        return presentFrom(src, dstX, dstY, -1, null);
    }

    public boolean presentFrom(Drawable src, short dstX, short dstY, long expectedRevision,
                               PresentationMetrics metrics) {
        if (src == null) return false;
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (removed || (expectedRevision >= 0 && expectedRevision != revision)) return false;
                writing = true;
            }
            try {
                return copyPresent(src, dstX, dstY, metrics);
            } finally {
                synchronized (renderLock) { writing = false; }
            }
        }
    }

    private boolean copyPresent(Drawable src, short dstX, short dstY, PresentationMetrics metrics) {
        final DoubleBufferedGPUImage db;
        final int writeSlotIdx;
        final GPUImage targetSlot;
        final GPUImage front;
        final boolean needPrimeFromFront;
        synchronized (renderLock) {
            if (texture instanceof DoubleBufferedGPUImage) {
                db = (DoubleBufferedGPUImage) texture;
                if (!db.isValid()) return false;
                writeSlotIdx = db.selectWriteSlotIndex();
                targetSlot = db.getSlot(writeSlotIdx);
                front = activeFrontGpuImage();
                needPrimeFromFront = (direct != null || db.hasPublishedFrame()) && front != null && front != targetSlot;
            } else {
                db = null;
                writeSlotIdx = -1;
                targetSlot = null;
                front = null;
                needPrimeFromFront = false;
            }
        }

        if (db == null || targetSlot == null) {
            boolean copied;
            boolean wakeGl = false;
            synchronized (renderLock) {
                if (!hasPixelStorage() || !src.hasPixelStorage()) return false;
                if (direct != null && (dstX != 0 || dstY != 0 || src.width < width || src.height < height)
                        && !materializeDirect()) return false;
                copied = copyAreaInternal((short)0, (short)0, dstX, dstY, src.width, src.height, src, GraphicsContext.Function.COPY, metrics);
                if (copied) replaceDirect(null);
                else {
                    GPUImage singleGpu = activeFrontGpuImage();
                    wakeGl = singleGpu != null && singleGpu.consumeFenceRecoveryWakeup();
                }
            }
            Runnable listener = onDrawListener;
            if (wakeGl && listener != null) {
                listener.run();
            }
            return copied;
        }

        int[] area = clipCopyArea(0, 0, dstX, dstY, src.width, src.height,
                                  src.width, src.height, this.width, this.height);
        if (area == null) return false;

        boolean isPartial = area[2] != 0 || area[3] != 0 || area[4] != this.width || area[5] != this.height;
        ByteBuffer dstBuf = targetSlot.lockForWrite();
        if (dstBuf == null) {
            Runnable listener = onDrawListener;
            if (targetSlot.consumeFenceRecoveryWakeup() && listener != null) {
                // Coalesced wake-up so RENDERMODE_WHEN_DIRTY GL thread runs recoverFenceFaultOnGlThread().
                listener.run();
            }
            return false;
        }
        boolean copySucceeded = false;
        long copyNanos = 0;
        try {
            short dstStride = targetSlot.getStride();
            if (isPartial) {
                if (needPrimeFromFront) {
                    if (front == null || front == targetSlot) return false;
                    ByteBuffer frontBuf = front.lockForRead();
                    if (frontBuf == null) return false;
                    try {
                        long start = System.nanoTime();
                        pixelCopier.copy((short)0, (short)0, (short)0, (short)0, this.width, this.height,
                                 front.getStride(), dstStride, frontBuf, dstBuf);
                        copyNanos += System.nanoTime() - start;
                        frontBuf.rewind();
                        dstBuf.rewind();
                    } finally {
                        front.unlock();
                    }
                } else if (!db.hasPublishedFrame()) {
                    zeroBuffer(dstBuf, (dstStride & 0xFFFF) * (this.height & 0xFFFF) * 4);
                }
            }

            GPUImage srcGpu = src.activeFrontGpuImage();
            ByteBuffer srcBuf = srcGpu != null ? srcGpu.lockForRead() : src.data;
            if (srcBuf != null) {
                short srcStride = srcGpu != null ? srcGpu.getStride() : src.dataStride;
                try {
                    long start = System.nanoTime();
                    pixelCopier.copy((short)area[0], (short)area[1], (short)area[2], (short)area[3],
                             (short)area[4], (short)area[5], srcStride, dstStride, srcBuf, dstBuf);
                    copyNanos += System.nanoTime() - start;
                    dstBuf.rewind();
                    srcBuf.rewind();
                    copySucceeded = true;
                } finally {
                    if (srcGpu != null) srcGpu.unlock();
                }
            }
        } finally {
            targetSlot.unlock();
        }

        if (!copySucceeded) return false;
        if (metrics != null) metrics.copy(copyNanos);

        boolean published;
        synchronized (renderLock) {
            if (!removed && texture == db && db.isValid()) {
                db.publishWrittenSlot(writeSlotIdx);
                published = db.getFrontIndex() == writeSlotIdx;
                if (published) {
                    replaceDirect(null);
                    softwareDirty = false;
                    revision++;
                }
            } else {
                published = false;
            }
        }
        Runnable listener = onDrawListener;
        if (published && listener != null) listener.run();
        return published;
    }

    public void copyArea(short srcX, short srcY, short dstX, short dstY, short width, short height, Drawable drawable) {
        copyArea(srcX, srcY, dstX, dstY, width, height, drawable, GraphicsContext.Function.COPY);
    }

    /** Intersects the same pixel offsets in both drawables, keeping source and destination aligned. */
    public static int[] clipCopyArea(int srcX, int srcY, int dstX, int dstY, int width, int height,
                                     int srcWidth, int srcHeight, int dstWidth, int dstHeight) {
        long left = Math.max(0L, Math.max(-(long)srcX, -(long)dstX));
        long top = Math.max(0L, Math.max(-(long)srcY, -(long)dstY));
        long right = Math.min(width, Math.min((long)srcWidth - srcX, (long)dstWidth - dstX));
        long bottom = Math.min(height, Math.min((long)srcHeight - srcY, (long)dstHeight - dstY));
        if (right <= left || bottom <= top) return null;

        return new int[] {(int)(srcX + left), (int)(srcY + top), (int)(dstX + left), (int)(dstY + top),
                          (int)(right - left), (int)(bottom - top)};
    }

    public void copyArea(short srcX, short srcY, short dstX, short dstY, short width, short height, Drawable drawable, GraphicsContext.Function gcFunction) {
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (removed || !materializeDirect()) return;
                synchronized (drawable.renderLock) {
                    copyAreaInternal(srcX, srcY, dstX, dstY, width, height, drawable, gcFunction, null);
                }
            }
        }
    }

    private boolean copyAreaInternal(short srcX, short srcY, short dstX, short dstY, short width, short height,
                                     Drawable drawable, GraphicsContext.Function gcFunction, PresentationMetrics metrics) {
        int[] area = clipCopyArea(srcX, srcY, dstX, dstY, width, height,
                                 drawable.width, drawable.height, this.width, this.height);
        if (area == null) return false;
        srcX = (short)area[0];
        srcY = (short)area[1];
        dstX = (short)area[2];
        dstY = (short)area[3];
        width = (short)area[4];
        height = (short)area[5];

        GPUImage dstGpu = backingFront();
        GPUImage srcGpu = drawable.activeFrontGpuImage();
        boolean sameGpu = dstGpu != null && dstGpu == srcGpu;
        ByteBuffer dstBuf = dstGpu != null ? dstGpu.lockForWrite() : this.data;
        if (dstBuf == null) return false;
        try {
            ByteBuffer srcBuf = sameGpu ? dstBuf : (srcGpu != null ? srcGpu.lockForRead() : drawable.data);
            if (srcBuf == null) return false;
            try {
                short srcStride = srcGpu != null ? srcGpu.getStride() : drawable.dataStride;
                short dstStride = dstGpu != null ? dstGpu.getStride() : dataStride;
                if (gcFunction == GraphicsContext.Function.COPY) {
                    long start = metrics == null ? 0 : System.nanoTime();
                    pixelCopier.copy(srcX, srcY, dstX, dstY, width, height, srcStride, dstStride, srcBuf, dstBuf);
                    if (metrics != null) metrics.copy(System.nanoTime() - start);
                } else {
                    copyAreaOp(srcX, srcY, dstX, dstY, width, height, srcStride, dstStride, srcBuf, dstBuf, gcFunction.ordinal());
                }
                dstBuf.rewind();
                srcBuf.rewind();
                if (texture instanceof DoubleBufferedGPUImage) {
                    ((DoubleBufferedGPUImage) texture).markFrontPublished();
                }
            } finally {
                if (!sameGpu && srcGpu != null) srcGpu.unlock();
            }
        } finally {
            if (dstGpu != null) dstGpu.unlock();
        }

        changed(dstX, dstY, width, height);
        return true;
    }

    public void fillColor(int color) {
        fillRect(0, 0, width, height, color);
    }

    public void fillRect(int x, int y, int width, int height, int color) {
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (!removed && materializeDirect()) fillRectLocked(x, y, width, height, color);
            }
        }
    }

    private void fillRectLocked(int x, int y, int width, int height, int color) {
        x = (short)Mathf.clamp(x, 0, this.width-1);
        y = (short)Mathf.clamp(y, 0, this.height-1);
        if ((x + width) > this.width) width = (short)((this.width - x));
        if ((y + height) > this.height) height = (short)((this.height - y));

        GPUImage gpuDst = activeFrontGpuImage();
        ByteBuffer dstBuf = gpuDst != null ? gpuDst.lockForWrite() : this.data;
        if (dstBuf == null) return;
        short dstStride = gpuDst != null ? gpuDst.getStride() : dataStride;
        try {
            fillRect((short)x, (short)y, (short)width, (short)height, color, dstStride, dstBuf);
            dstBuf.rewind();
            if (texture instanceof DoubleBufferedGPUImage) {
                ((DoubleBufferedGPUImage) texture).markFrontPublished();
            }
        } finally {
            if (gpuDst != null) gpuDst.unlock();
        }

        changed(x, y, width, height);
    }

    public void drawLines(int color, int lineWidth, short... points) {
        for (int i = 2; i < points.length; i += 2) {
            drawLine(points[i-2], points[i-1], points[i+0], points[i+1], color, (short)lineWidth);
        }
    }

    public void drawLine(int x0, int y0, int x1, int y1, int color, int lineWidth) {
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (!removed && materializeDirect()) drawLineLocked(x0, y0, x1, y1, color, lineWidth);
            }
        }
    }

    private void drawLineLocked(int x0, int y0, int x1, int y1, int color, int lineWidth) {
        if (lineWidth <= 0 || lineWidth > width || lineWidth > height) return;
        x0 = Mathf.clamp(x0, 0, width-lineWidth);
        y0 = Mathf.clamp(y0, 0, height-lineWidth);
        x1 = Mathf.clamp(x1, 0, width-lineWidth);
        y1 = Mathf.clamp(y1, 0, height-lineWidth);

        GPUImage gpuDst = activeFrontGpuImage();
        ByteBuffer dstBuf = gpuDst != null ? gpuDst.lockForWrite() : this.data;
        if (dstBuf == null) return;
        short dstStride = gpuDst != null ? gpuDst.getStride() : dataStride;
        try {
            drawLine((short)x0, (short)y0, (short)x1, (short)y1, color, (short)lineWidth, dstStride, dstBuf);
            dstBuf.rewind();
            if (texture instanceof DoubleBufferedGPUImage) {
                ((DoubleBufferedGPUImage) texture).markFrontPublished();
            }
        } finally {
            if (gpuDst != null) gpuDst.unlock();
        }

        changed(Math.min(x0, x1), Math.min(y0, y1),
            Math.abs(x1 - x0) + lineWidth, Math.abs(y1 - y0) + lineWidth);
    }

    public void drawAlphaMaskedBitmap(byte foreRed, byte foreGreen, byte foreBlue, byte backRed, byte backGreen, byte backBlue, Drawable srcDrawable, Drawable maskDrawable) {
        synchronized (presentWriteLock) {
            synchronized (renderLock) {
                if (!removed && materializeDirect()) drawAlphaMaskedBitmapLocked(foreRed, foreGreen, foreBlue, backRed, backGreen, backBlue, srcDrawable, maskDrawable);
            }
        }
    }

    private void drawAlphaMaskedBitmapLocked(byte foreRed, byte foreGreen, byte foreBlue, byte backRed, byte backGreen, byte backBlue, Drawable srcDrawable, Drawable maskDrawable) {
        GPUImage gpuDst = activeFrontGpuImage();
        GPUImage gpuSrc = srcDrawable.activeFrontGpuImage();
        GPUImage gpuMask = maskDrawable.activeFrontGpuImage();
        ByteBuffer dstBuf = gpuDst != null ? gpuDst.lockForWrite() : this.data;
        if (dstBuf == null) return;
        try {
            ByteBuffer srcBuf = (gpuSrc != null && gpuSrc == gpuDst) ? dstBuf : (gpuSrc != null ? gpuSrc.lockForRead() : srcDrawable.data);
            if (srcBuf == null) return;
            try {
                ByteBuffer maskBuf = (gpuMask != null && (gpuMask == gpuDst || gpuMask == gpuSrc))
                    ? (gpuMask == gpuDst ? dstBuf : srcBuf)
                    : (gpuMask != null ? gpuMask.lockForRead() : maskDrawable.data);
                if (maskBuf == null) return;
                try {
                    drawAlphaMaskedBitmap(foreRed, foreGreen, foreBlue, backRed, backGreen, backBlue, srcBuf, maskBuf, dstBuf);
                    dstBuf.rewind();
                    if (texture instanceof DoubleBufferedGPUImage) {
                        ((DoubleBufferedGPUImage) texture).markFrontPublished();
                    }
                } finally {
                    if (gpuMask != null && gpuMask != gpuDst && gpuMask != gpuSrc) gpuMask.unlock();
                }
            } finally {
                if (gpuSrc != null && gpuSrc != gpuDst) gpuSrc.unlock();
            }
        } finally {
            if (gpuDst != null) gpuDst.unlock();
        }

        changed(0, 0, width, height);
    }

    private static native void drawBitmap(short width, short height, ByteBuffer srcData, ByteBuffer dstData);

    private static native void drawAlphaMaskedBitmap(byte foreRed, byte foreGreen, byte foreBlue, byte backRed, byte backGreen, byte backBlue, ByteBuffer srcData, ByteBuffer maskData, ByteBuffer dstData);

    private static native void copyArea(short srcX, short srcY, short dstX, short dstY, short width, short height, short srcStride, short dstStride, ByteBuffer srcData, ByteBuffer dstData);

    private static native void copyAreaOp(short srcX, short srcY, short dstX, short dstY, short width, short height, short srcStride, short dstStride, ByteBuffer srcData, ByteBuffer dstData, int gcFunction);

    private static native void fillRect(short x, short y, short width, short height, int color, short stride, ByteBuffer data);

    private static native void drawLine(short x0, short y0, short x1, short y1, int color, short lineWidth, short stride, ByteBuffer data);

    private static native void fromBitmap(Bitmap bitmap, ByteBuffer data);
}

//package com.winlator.cmod.xserver;
//
//import android.graphics.Bitmap;
//import com.winlator.cmod.core.Callback;
//import com.winlator.cmod.math.Mathf;
//import com.winlator.cmod.renderer.GPUImage;
//import com.winlator.cmod.renderer.Texture;
//
//import java.nio.ByteBuffer;
//import java.nio.ByteOrder;
//
///**
// * Merged Drawable class based on original + new Smali changes:
// * - Adds a 'blank' field (default true).
// * - Adds a 'useSharedData' field (default false).
// * - Adds a new method 'forceUpdate()' that sets the texture to need an update,
// *   sets blank = false, and triggers onDrawListener if present.
// * - Adds isBlank(), isUseSharedData(), setUseSharedData(...) from Smali.
// */
//public class Drawable extends XResource {
//    public final short width;
//    public final short height;
//    public final Visual visual;
//
//    // The texture bound to this Drawable.
//    private Texture texture = new Texture();
//
//    // Pixel data for this Drawable (e.g., RGBA).
//    private ByteBuffer data;
//
//    // Optional callback if something needs to be run after a draw.
//    private Runnable onDrawListener;
//
//    // Optional callback if something needs to be run on destroy.
//    private Callback<Drawable> onDestroyListener;
//
//    /**
//     * Locks concurrency for rendering. In many places, code calls synchronized(renderLock).
//     */
//    public final Object renderLock = new Object();
//
//    /**
//     * Whether this Drawable is "blank" (unused).
//     * Smali indicates it starts true, then set to false once we write or draw to it.
//     */
//    private boolean blank = true;
//
//    /**
//     * Whether this Drawable is using shared data externally, introduced in new Smali.
//     */
//    private boolean useSharedData = false;
//
//    static {
//        System.loadLibrary("winlator");
//    }
//
//    /**
//     * Main constructor. Allocates a ByteBuffer for the image data sized width*height*4.
//     */
//    public Drawable(int id, int width, int height, Visual visual) {
//        super(id);
//        this.width = (short) width;
//        this.height = (short) height;
//        this.visual = visual;
//
//        // Allocate local buffer (4 bytes per pixel)
//        this.data = ByteBuffer
//                .allocateDirect(width * height * 4)
//                .order(ByteOrder.LITTLE_ENDIAN);
//    }
//
//    /**
//     * Creates a Drawable from a Bitmap by copying its data into a newly allocated buffer.
//     * Also sets blank = false in the new Smali code.
//     */
//    public static Drawable fromBitmap(Bitmap bitmap) {
//        Drawable drawable = new Drawable(
//                0,
//                bitmap.getWidth(),
//                bitmap.getHeight(),
//                null
//        );
//        fromBitmap(bitmap, drawable.data);
//        drawable.blank = false; // Smali sets blank to false once we fill data
//        return drawable;
//    }
//
//    /**
//     * Force the Texture to be updated on the next render pass (based on new Smali).
//     * Also sets blank = false and calls onDrawListener if not null.
//     */
//    public void forceUpdate() {
//        texture.setNeedsUpdate(true);
//        blank = false;
//        if (onDrawListener != null) {
//            onDrawListener.run();
//        }
//    }
//
//    // -------------------------------------------------------------------------
//    // Getters & Setters
//    // -------------------------------------------------------------------------
//
//    public Texture getTexture() {
//        return texture;
//    }
//
//    /**
//     * If the Texture is a GPUImage, we also sync its ByteBuffer with this Drawable’s data.
//     */
//    public void setTexture(Texture texture) {
//        if (texture instanceof GPUImage) {
//            this.data = ((GPUImage) texture).getVirtualData();
//        }
//        this.texture = texture;
//    }
//
//    public ByteBuffer getData() {
//        return data;
//    }
//
//    public void setData(ByteBuffer data) {
//        this.data = data;
//        this.blank = false; // If we manually set data, it's no longer blank
//    }
//
//    /**
//     * New from Smali: isBlank() returns whether this Drawable has never been drawn to.
//     */
//    public boolean isBlank() {
//        return blank;
//    }
//
//    /**
//     * New from Smali: track whether we share data externally. Default is false.
//     */
//    public boolean isUseSharedData() {
//        return useSharedData;
//    }
//
//    public void setUseSharedData(boolean useSharedData) {
//        this.useSharedData = useSharedData;
//    }
//
//    public Runnable getOnDrawListener() {
//        return onDrawListener;
//    }
//
//    public void setOnDrawListener(Runnable onDrawListener) {
//        this.onDrawListener = onDrawListener;
//    }
//
//    public Callback<Drawable> getOnDestroyListener() {
//        return onDestroyListener;
//    }
//
//    public void setOnDestroyListener(Callback<Drawable> onDestroyListener) {
//        this.onDestroyListener = onDestroyListener;
//    }
//
//    // -------------------------------------------------------------------------
//    // Drawing & Copy Methods
//    // -------------------------------------------------------------------------
//
//    /**
//     * Draw an image into this Drawable.
//     * Depth 1 => drawBitmap(), Depth 24/32 => copy color data, etc.
//     */
//    public void drawImage(short srcX, short srcY, short dstX, short dstY,
//                          short width, short height, byte depth,
//                          ByteBuffer data, short totalWidth, short totalHeight) {
//        if (depth == 1) {
//            drawBitmap(width, height, data, this.data);
//        } else if (depth == 24 || depth == 32) {
//            dstX = (short) Mathf.clamp(dstX, 0, this.width - 1);
//            dstY = (short) Mathf.clamp(dstY, 0, this.height - 1);
//            if ((dstX + width) > this.width) width = (short) (this.width - dstX);
//            if ((dstY + height) > this.height) height = (short) (this.height - dstY);
//
//            copyArea(srcX, srcY, dstX, dstY, width, height,
//                    totalWidth, getStride(), data, this.data);
//        }
//
//        this.data.rewind();
//        data.rewind();
//
//        forceUpdate(); // Replaces older setNeedsUpdate + onDrawListener run
//    }
//
//    /**
//     * Extract an image from this Drawable.
//     */
//    public ByteBuffer getImage(short x, short y, short width, short height) {
//        ByteBuffer dstData = ByteBuffer
//                .allocateDirect(width * height * 4)
//                .order(ByteOrder.LITTLE_ENDIAN);
//
//        x = (short) Mathf.clamp(x, 0, this.width - 1);
//        y = (short) Mathf.clamp(y, 0, this.height - 1);
//        if ((x + width) > this.width) width = (short) (this.width - x);
//        if ((y + height) > this.height) height = (short) (this.height - y);
//
//        copyArea(x, y, (short) 0, (short) 0, width, height,
//                getStride(), width, this.data, dstData);
//
//        this.data.rewind();
//        dstData.rewind();
//        return dstData;
//    }
//
//    /**
//     * Copy from another Drawable into this Drawable, possibly applying a GC function.
//     */
//    public void copyArea(short srcX, short srcY, short dstX, short dstY,
//                         short width, short height, Drawable drawable) {
//        copyArea(srcX, srcY, dstX, dstY, width, height, drawable, GraphicsContext.Function.COPY);
//    }
//
//    public void copyArea(short srcX, short srcY, short dstX, short dstY,
//                         short width, short height, Drawable drawable,
//                         GraphicsContext.Function gcFunction) {
//        dstX = (short) Mathf.clamp(dstX, 0, this.width - 1);
//        dstY = (short) Mathf.clamp(dstY, 0, this.height - 1);
//        if ((dstX + width) > this.width) width = (short) (this.width - dstX);
//        if ((dstY + height) > this.height) height = (short) (this.height - dstY);
//
//        if (gcFunction == GraphicsContext.Function.COPY) {
//            copyArea(srcX, srcY, dstX, dstY, width, height,
//                    drawable.getStride(), getStride(),
//                    drawable.data, this.data);
//        } else {
//            copyAreaOp(srcX, srcY, dstX, dstY, width, height,
//                    drawable.getStride(), getStride(),
//                    drawable.data, this.data,
//                    gcFunction.ordinal());
//        }
//
//        this.data.rewind();
//        drawable.data.rewind();
//
//        forceUpdate();
//    }
//
//    public void fillColor(int color) {
//        fillRect(0, 0, width, height, color);
//    }
//
//    public void fillRect(int x, int y, int width, int height, int color) {
//        x = (short) Mathf.clamp(x, 0, this.width - 1);
//        y = (short) Mathf.clamp(y, 0, this.height - 1);
//        if ((x + width) > this.width) width = (short) (this.width - x);
//        if ((y + height) > this.height) height = (short) (this.height - y);
//
//        fillRect((short) x, (short) y, (short) width, (short) height,
//                color, getStride(), this.data);
//        this.data.rewind();
//
//        forceUpdate();
//    }
//
//    public void drawLines(int color, int lineWidth, short... points) {
//        for (int i = 2; i < points.length; i += 2) {
//            drawLine(points[i - 2], points[i - 1], points[i], points[i + 1], color, lineWidth);
//        }
//    }
//
//    public void drawLine(int x0, int y0, int x1, int y1, int color, int lineWidth) {
//        x0 = Mathf.clamp(x0, 0, width - lineWidth);
//        y0 = Mathf.clamp(y0, 0, height - lineWidth);
//        x1 = Mathf.clamp(x1, 0, width - lineWidth);
//        y1 = Mathf.clamp(y1, 0, height - lineWidth);
//
//        drawLine((short) x0, (short) y0, (short) x1, (short) y1,
//                color, (short) lineWidth, getStride(), this.data);
//
//        this.data.rewind();
//
//        forceUpdate();
//    }
//
//    public void drawAlphaMaskedBitmap(byte foreRed, byte foreGreen, byte foreBlue,
//                                      byte backRed, byte backGreen, byte backBlue,
//                                      Drawable srcDrawable, Drawable maskDrawable) {
//        drawAlphaMaskedBitmap(foreRed, foreGreen, foreBlue,
//                backRed, backGreen, backBlue,
//                srcDrawable.data, maskDrawable.data, this.data);
//        this.data.rewind();
//
//        forceUpdate();
//    }
//
//    // -------------------------------------------------------------------------
//    // Private / Native Helpers
//    // -------------------------------------------------------------------------
//
//    private short getStride() {
//        return (texture instanceof GPUImage)
//                ? ((GPUImage) texture).getStride()
//                : width;
//    }
//
//    private static native void drawBitmap(short width, short height,
//                                          ByteBuffer srcData, ByteBuffer dstData);
//
//    private static native void drawAlphaMaskedBitmap(byte foreRed, byte foreGreen, byte foreBlue,
//                                                     byte backRed, byte backGreen, byte backBlue,
//                                                     ByteBuffer srcData, ByteBuffer maskData,
//                                                     ByteBuffer dstData);
//
//    private static native void copyArea(short srcX, short srcY, short dstX, short dstY,
//                                        short width, short height,
//                                        short srcStride, short dstStride,
//                                        ByteBuffer srcData, ByteBuffer dstData);
//
//    private static native void copyAreaOp(short srcX, short srcY, short dstX, short dstY,
//                                          short width, short height,
//                                          short srcStride, short dstStride,
//                                          ByteBuffer srcData, ByteBuffer dstData,
//                                          int gcFunction);
//
//    private static native void fillRect(short x, short y, short width, short height,
//                                        int color, short stride, ByteBuffer data);
//
//    private static native void drawLine(short x0, short y0, short x1, short y1,
//                                        int color, short lineWidth,
//                                        short stride, ByteBuffer data);
//
//    private static native void fromBitmap(Bitmap bitmap, ByteBuffer data);
//}
