package com.winlator.cmod.renderer;

import com.winlator.cmod.xserver.Drawable;

import java.nio.ByteBuffer;

/**
 * Tear-free Front/Back ping-pong pair of {@link GPUImage} hardware buffers for X11 Present windows.
 *
 * <p>Thread contract:
 * <ul>
 *   <li>GL thread calls {@link #resolveDisplayableBuffer(Drawable)} under {@code drawable.renderLock}
 *       (recovering any faulted slot via {@code glFinish()}). If one slot fails EGLImage binding,
 *       it marks that slot failed and reverts {@code frontIndex} to the healthy slot so degraded
 *       single-slot rendering serializes GL submission with CPU writes via {@link GPUImage#runWithCpuAccessLock}.</li>
 *   <li>XServer thread selects the write target via {@link #selectWriteSlotIndex()} under
 *       {@code drawable.renderLock}, releases {@code drawable.renderLock}, waits on that slot's
 *       fence (cross-thread safe), writes pixels via paired {@code lockForWrite}/{@code unlock},
 *       and calls {@link #publishWrittenSlot(int)} under {@code drawable.renderLock}.</li>
 * </ul>
 */
public class DoubleBufferedGPUImage extends GPUImage {
    private final GPUImage[] slots;
    private final boolean[] slotEglFailed = new boolean[2];
    private long bindingGeneration;
    private volatile int frontIndex = 0;
    private volatile int lastDisplayableIndex = -1;
    private volatile boolean hasPublishedFrame = false;

    public DoubleBufferedGPUImage(short width, short height) {
        this(width, height, GPUImage.JNI_BRIDGE);
    }

    DoubleBufferedGPUImage(short width, short height, NativeBridge bridge) {
        super(width, height, false, bridge);
        GPUImage first = new GPUImage(width, height, true, bridge);
        GPUImage second = first.isValid() ? new GPUImage(width, height, true, bridge) : null;
        if (first.isValid() && second != null && second.isValid()) {
            this.slots = new GPUImage[]{first, second};
        } else {
            first.destroy();
            if (second != null) second.destroy();
            this.slots = new GPUImage[0];
        }
    }

    @Override
    public void setPresentationMetrics(PresentationMetrics metrics) {
        for (GPUImage slot : slots) slot.setPresentationMetrics(metrics);
    }

    @Override
    public boolean isValid() {
        return slots.length == 2 && slots[0].isValid() && slots[1].isValid();
    }

    @Override
    public GPUImage getFrontBuffer() {
        return slots.length == 2 ? slots[frontIndex] : null;
    }

    public GPUImage getBackBuffer() {
        return slots.length == 2 ? slots[1 - frontIndex] : null;
    }

    public GPUImage getSlot(int index) {
        return (slots.length == 2 && (index == 0 || index == 1)) ? slots[index] : null;
    }

    public int getFrontIndex() {
        return frontIndex;
    }

    /**
     * Selects the slot index that {@code Drawable.presentFrom} should write into; must be called
     * under {@code drawable.renderLock}. Normally returns the back slot ({@code 1 - frontIndex});
     * if the other slot has failed EGLImage binding, stays on the healthy {@code frontIndex} slot
     * (serialized with GL via {@link GPUImage#runWithCpuAccessLock} and GPU fences).
     */
    public int selectWriteSlotIndex() {
        if (slots.length != 2) return -1;
        int backIdx = 1 - frontIndex;
        if (slotEglFailed[backIdx] && !slotEglFailed[frontIndex]) {
            return frontIndex;
        }
        return backIdx;
    }

    /** Returns {@code true} when one slot failed EGLImage binding and rendering fell back to single-slot mode. */
    public boolean isDegradedSingleSlot() {
        return slotEglFailed[0] || slotEglFailed[1];
    }

    public boolean bothSlotsFailed() {
        return slotEglFailed[0] && slotEglFailed[1];
    }

    public boolean hasPublishedFrame() {
        return hasPublishedFrame;
    }

    /** Publishes {@code slotIndex} as the active front buffer; must be called under {@code renderLock}. */
    public void publishWrittenSlot(int slotIndex) {
        if (slots.length != 2 || (slotIndex != 0 && slotIndex != 1)) return;
        if (slotEglFailed[slotIndex] && !slotEglFailed[1 - slotIndex]) {
            // Never flip front back onto a slot known to fail EGLImage binding.
            hasPublishedFrame = true;
            return;
        }
        frontIndex = slotIndex;
        hasPublishedFrame = true;
    }

    /** Publishes the current back buffer as the new front buffer; must be called under {@code renderLock}. */
    public void swapBuffers() {
        if (slots.length == 2) {
            publishWrittenSlot(1 - frontIndex);
        }
    }

    /** Marks that a frame was directly written to the front slot (e.g. migration or 2D draw). */
    public void markFrontPublished() {
        hasPublishedFrame = true;
    }

    /**
     * Recovers any faulted back slot on the active GL thread so a transient fence error cannot
     * permanently isolate one side of the ping-pong pair.
     */
    public void recoverFaultedBackSlotOnGlThread() {
        if (slots.length != 2) return;
        GPUImage back = slots[1 - frontIndex];
        if (back.isFenceFaulted()) {
            back.recoverFenceFaultOnGlThread();
        }
    }

    @Override
    public GPUImage resolveDisplayableBuffer(Drawable drawable) {
        if (slots.length != 2) return null;
        long generation = getActiveContextGeneration();
        if (bindingGeneration != generation) {
            slotEglFailed[0] = slotEglFailed[1] = false;
            lastDisplayableIndex = -1;
            bindingGeneration = generation;
        }
        recoverFaultedBackSlotOnGlThread();
        int currentFrontIdx = frontIndex;
        GPUImage front = slots[currentFrontIdx];
        front.recoverFenceFaultOnGlThread();
        front.updateFromDrawable(drawable);
        if (front.isAllocated()) {
            slotEglFailed[currentFrontIdx] = false;
            lastDisplayableIndex = currentFrontIdx;
            return front;
        }
        slotEglFailed[currentFrontIdx] = true;
        int fallbackIdx = lastDisplayableIndex;
        if (fallbackIdx >= 0 && fallbackIdx != currentFrontIdx) {
            GPUImage fallback = slots[fallbackIdx];
            if (fallback.isAllocated()) {
                // Revert frontIndex to the healthy slot under renderLock so subsequent Presents
                // never treat it as an unlocked async back slot.
                frontIndex = fallbackIdx;
                return fallback;
            }
        }
        return null;
    }

    @Override
    public short getStride() {
        GPUImage front = getFrontBuffer();
        return front != null ? front.getStride() : 0;
    }

    @Override
    public void allocateTexture(short width, short height, ByteBuffer data) {
        GPUImage front = getFrontBuffer();
        if (front != null) front.allocateTexture(width, height, data);
    }

    @Override
    public void updateFromDrawable(Drawable drawable) {
        GPUImage front = getFrontBuffer();
        if (front != null) front.updateFromDrawable(drawable);
        needsUpdate = false;
    }

    @Override
    public int getTextureId() {
        GPUImage front = getFrontBuffer();
        return front != null ? front.getTextureId() : 0;
    }

    @Override
    public boolean isAllocated() {
        GPUImage front = getFrontBuffer();
        return front != null && front.isAllocated();
    }

    @Override
    public void markGpuReadSubmittedOnGlThread() {
        GPUImage front = getFrontBuffer();
        if (front != null) front.markGpuReadSubmittedOnGlThread();
    }

    @Override
    public boolean waitForGpuReadComplete(long timeoutNs) {
        boolean allOk = true;
        for (GPUImage slot : slots) {
            if (!slot.waitForGpuReadComplete(timeoutNs)) {
                allOk = false;
            }
        }
        return allOk;
    }

    @Override
    public ByteBuffer lockForRead() {
        throw new UnsupportedOperationException("Lock front/back GPUImage slot explicitly via getFrontBuffer()");
    }

    @Override
    public ByteBuffer lockForWrite() {
        throw new UnsupportedOperationException("Lock front/back GPUImage slot explicitly via getBackBuffer()/getFrontBuffer()");
    }

    @Override
    public void unlock() {
        throw new UnsupportedOperationException("Unlock the exact GPUImage slot that was locked");
    }

    @Override
    public void destroy() {
        lastDisplayableIndex = -1;
        slotEglFailed[0] = false;
        slotEglFailed[1] = false;
        for (GPUImage slot : slots) {
            slot.destroy();
        }
    }
}
