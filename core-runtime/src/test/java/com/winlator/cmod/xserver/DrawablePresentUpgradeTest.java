package com.winlator.cmod.xserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.winlator.cmod.renderer.DoubleBufferedGPUImage;
import com.winlator.cmod.renderer.GPUImage;
import com.winlator.cmod.renderer.GpuImageTestAccess;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class DrawablePresentUpgradeTest {

    private static final Drawable.PixelCopier JAVA_COPIER =
        (srcX, srcY, dstX, dstY, width, height, srcStride, dstStride, srcData, dstData) -> {
            byte[] row = new byte[width * 4];
            for (int y = 0; y < height; y++) {
                int srcOff = ((srcY + y) * srcStride + srcX) * 4;
                int dstOff = ((dstY + y) * dstStride + dstX) * 4;
                for (int i = 0; i < row.length; i++) {
                    row[i] = srcData.get(srcOff + i);
                }
                for (int i = 0; i < row.length; i++) {
                    dstData.put(dstOff + i, row[i]);
                }
            }
        };

    @Before
    public void installCopier() {
        Drawable.setPixelCopierForTesting(JAVA_COPIER);
    }

    @After
    public void cleanup() {
        Drawable.setPixelCopierForTesting(null);
        GpuImageTestAccess.resetGlBridge();
    }

    private static void fillSolid(ByteBuffer buf, int stride, int width, int height, int bgra) {
        byte b = (byte) (bgra & 0xFF);
        byte g = (byte) ((bgra >> 8) & 0xFF);
        byte r = (byte) ((bgra >> 16) & 0xFF);
        byte a = (byte) ((bgra >> 24) & 0xFF);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int off = (y * stride + x) * 4;
                buf.put(off, b);
                buf.put(off + 1, g);
                buf.put(off + 2, r);
                buf.put(off + 3, a);
            }
        }
    }

    private static int readPixel(ByteBuffer buf, int stride, int x, int y) {
        int off = (y * stride + x) * 4;
        int b = buf.get(off) & 0xFF;
        int g = buf.get(off + 1) & 0xFF;
        int r = buf.get(off + 2) & 0xFF;
        int a = buf.get(off + 3) & 0xFF;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    @Test
    public void upgradePreservesExistingPixelsForFirstPartialPresentAndAbortsIfPrimeReadLockFails() {
        // Window is 4x4, backed initially by software Drawable.data painted solid BLUE.
        final int BLUE = 0xFF1122CC;
        final int RED = 0xFFDD3344;
        final int GREEN = 0xFF22EE55;

        Drawable win = new Drawable(1, 4, 4, null, false);
        fillSolid(win.getData(), 4, 4, 4, BLUE);

        // Upgrade to DoubleBufferedGPUImage with padded stride=8 (stride != width).
        GpuImageTestAccess.FakeBridgeHolder holder = GpuImageTestAccess.createFakeBridge((short) 4, (short) 4, (short) 8);
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short) 4, (short) 4, holder);
        assertTrue(win.upgradeToGpuTexture(db));
        assertTrue("Upgrade must mark front published so first partial Present primes from it",
            db.hasPublishedFrame());

        // First Present updates ONLY the 2x2 bottom-right corner with RED.
        Drawable partialRed = new Drawable(2, 2, 2, null, false);
        fillSolid(partialRed.getData(), 2, 2, 2, RED);
        assertTrue(win.presentFrom(partialRed, (short) 2, (short) 2));

        // Verify new front buffer preserved BLUE in (0,0) and painted RED in (3,3).
        GPUImage frontAfter1 = db.getFrontBuffer();
        ByteBuffer frontBuf1 = frontAfter1.lockForRead();
        try {
            assertEquals("Untouched corner must keep migrated background pixel", BLUE, readPixel(frontBuf1, 8, 0, 0));
            assertEquals("Updated corner must have partial Present pixel", RED, readPixel(frontBuf1, 8, 3, 3));
        } finally {
            frontAfter1.unlock();
        }

        // Now fail front read lock during a second partial Present (GREEN in top-left 2x2):
        // must abort without flipping to stale back buffer!
        Drawable partialGreen = new Drawable(3, 2, 2, null, false);
        fillSolid(partialGreen.getData(), 2, 2, 2, GREEN);
        holder.setFailReadLock(true);
        assertFalse("Partial Present must abort when front prime read lock fails",
            win.presentFrom(partialGreen, (short) 0, (short) 0));
        assertSame("Front slot must NOT flip when partial prime fails", frontAfter1, db.getFrontBuffer());

        // Restore read lock and confirm partial Present succeeds cleanly.
        holder.setFailReadLock(false);
        assertTrue(win.presentFrom(partialGreen, (short) 0, (short) 0));
        GPUImage frontAfter2 = db.getFrontBuffer();
        ByteBuffer frontBuf2 = frontAfter2.lockForRead();
        try {
            assertEquals(GREEN, readPixel(frontBuf2, 8, 0, 0));
            assertEquals(RED, readPixel(frontBuf2, 8, 3, 3));
            assertEquals(BLUE, readPixel(frontBuf2, 8, 0, 3));
        } finally {
            frontAfter2.unlock();
        }
        db.destroy();
    }

    @Test
    public void resolveDisplayableBufferHoldsLastGoodSlotWhenNewFrontFailsEglImageBind() {
        GpuImageTestAccess.installFakeGlContext("ctx-1");
        GpuImageTestAccess.FakeBridgeHolder holder = GpuImageTestAccess.createFakeBridge((short) 4, (short) 4, (short) 4);
        // Slot 0 gets AHB 100 (succeeds), slot 1 gets AHB 101 (fails createImageKHR).
        holder.failCreateImageForAhb(101L);
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short) 4, (short) 4, holder);
        Drawable win = new Drawable(10, 4, 4, null, false);
        assertTrue(win.upgradeToGpuTexture(db));

        GPUImage slot0 = db.getFrontBuffer();
        GPUImage resolved0 = db.resolveDisplayableBuffer(win);
        assertSame(slot0, resolved0);
        assertTrue(slot0.isAllocated());

        // Swap to broken slot1: resolveDisplayableBuffer must hold slot0 instead of returning unallocated slot1.
        db.swapBuffers();
        GPUImage slot1 = db.getFrontBuffer();
        GPUImage resolvedAfterSwap = db.resolveDisplayableBuffer(win);
        assertFalse("Broken slot1 must remain unallocated", slot1.isAllocated());
        assertEquals(0, slot1.getTextureId());
        assertEquals("Failed GL texture must be deleted immediately", 1, holder.getDeletedGlTextureCount());
        assertSame("Must hold last displayable slot0 instead of flashing black", slot0, resolvedAfterSwap);
        assertTrue("Single-slot fallback must mark degraded mode", db.isDegradedSingleSlot());
        assertSame("frontIndex must revert to healthy slot0", slot0, db.getFrontBuffer());
        db.destroy();
    }

    @Test
    public void fenceErrorTriggersCoalescedGlWakeupUnderRenderWhenDirtyAndRecoversWithoutInput() {
        GpuImageTestAccess.installFakeGlContext("ctx-1");
        GpuImageTestAccess.FakeBridgeHolder holder = GpuImageTestAccess.createFakeBridge((short) 4, (short) 4, (short) 4);
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short) 4, (short) 4, holder);
        Drawable win = new Drawable(20, 4, 4, null, false);
        assertTrue(win.upgradeToGpuTexture(db));

        // Simulate RENDERMODE_WHEN_DIRTY: GL only runs when onDrawListener fires.
        AtomicInteger renderRequests = new AtomicInteger(0);
        win.setOnDrawListener(renderRequests::incrementAndGet);

        GPUImage backSlot = db.getBackBuffer();
        backSlot.markGpuReadSubmittedOnGlThread();
        holder.setWaitReturnStatus(GPUImage.FENCE_ERROR);

        Drawable frame = new Drawable(21, 4, 4, null, false);
        fillSolid(frame.getData(), 4, 4, 4, 0xFF336699);

        // First Present hits FENCE_ERROR: skips frame AND emits ONE coalesced GL wake-up.
        assertFalse(win.presentFrom(frame, (short) 0, (short) 0));
        assertTrue(backSlot.isFenceFaulted());
        assertEquals("Initial fence fault must trigger a coalesced GL render wake-up", 1, renderRequests.get());

        // Second Present before GL consumes the wake-up: still skips and does NOT spam wake-ups.
        assertFalse(win.presentFrom(frame, (short) 0, (short) 0));
        assertEquals("Repeated SKIP while recovery pending must stay coalesced", 1, renderRequests.get());

        // GL thread consumes the single wake-up (no user input!) and recovers the faulted back slot.
        synchronized (win.renderLock) {
            db.resolveDisplayableBuffer(win);
        }
        assertFalse("GL wake-up must recover faulted back slot", backSlot.isFenceFaulted());

        // Next Present immediately succeeds and publishes the frame cleanly.
        holder.setWaitReturnStatus(GPUImage.FENCE_SIGNALED);
        assertTrue("Present must recover and publish after GL wake-up", win.presentFrom(frame, (short) 0, (short) 0));
        assertEquals(2, renderRequests.get());
        db.destroy();
    }

    @Test
    public void degradedSingleSlotSerializesConcurrentCpuWriteAndGlDrawWithoutBlackFrames() throws Exception {
        GpuImageTestAccess.installFakeGlContext("ctx-1");
        GpuImageTestAccess.FakeBridgeHolder holder = GpuImageTestAccess.createFakeBridge((short) 4, (short) 4, (short) 4);
        // Slot 0 (AHB 100) succeeds EGLImage; Slot 1 (AHB 101) permanently fails createImageKHR.
        holder.failCreateImageForAhb(101L);
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short) 4, (short) 4, holder);
        Drawable win = new Drawable(30, 4, 4, null, false);
        assertTrue(win.upgradeToGpuTexture(db));

        GPUImage slot0 = db.getFrontBuffer();
        synchronized (win.renderLock) {
            assertSame(slot0, db.resolveDisplayableBuffer(win));
        }

        // Flip to broken slot1 so slot0 becomes the back target for the overlapping Present.
        synchronized (win.renderLock) {
            db.swapBuffers();
        }
        assertEquals(1, db.getFrontIndex());

        // Pause inside CPU copy to slot0 while GL thread concurrently hits slot1 failure and falls back to slot0.
        AtomicBoolean cpuCopyInProgress = new AtomicBoolean(false);
        CountDownLatch cpuEnteredCopy = new CountDownLatch(1);
        CountDownLatch releaseCpuCopy = new CountDownLatch(1);
        Drawable.setPixelCopierForTesting((srcX, srcY, dstX, dstY, w, h, srcS, dstS, srcBuf, dstBuf) -> {
            cpuCopyInProgress.set(true);
            cpuEnteredCopy.countDown();
            try {
                releaseCpuCopy.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            JAVA_COPIER.copy(srcX, srcY, dstX, dstY, w, h, srcS, dstS, srcBuf, dstBuf);
            cpuCopyInProgress.set(false);
        });

        Drawable frame1 = new Drawable(31, 4, 4, null, false);
        fillSolid(frame1.getData(), 4, 4, 4, 0xFF11AA22);
        AtomicReference<Throwable> threadErr = new AtomicReference<>();
        AtomicBoolean presentResult = new AtomicBoolean(false);

        Thread presentThread = new Thread(() -> {
            try {
                presentResult.set(win.presentFrom(frame1, (short) 0, (short) 0));
            } catch (Throwable t) {
                threadErr.set(t);
            }
        });
        presentThread.start();
        assertTrue("Present thread must enter CPU copy into slot0", cpuEnteredCopy.await(2, TimeUnit.SECONDS));

        AtomicBoolean glSawConcurrentCpuWrite = new AtomicBoolean(false);
        AtomicReference<GPUImage> glDrawnSlot = new AtomicReference<>();
        CountDownLatch glStarted = new CountDownLatch(1);
        Thread glThread = new Thread(() -> {
            try {
                synchronized (win.renderLock) {
                    glStarted.countDown();
                    GPUImage resolved = db.resolveDisplayableBuffer(win);
                    glDrawnSlot.set(resolved);
                    assertTrue(db.isDegradedSingleSlot());
                    resolved.runWithCpuAccessLock(() -> {
                        if (cpuCopyInProgress.get()) {
                            glSawConcurrentCpuWrite.set(true);
                        }
                        resolved.markGpuReadSubmittedOnGlThread();
                    });
                }
            } catch (Throwable t) {
                threadErr.set(t);
            }
        });
        glThread.start();
        assertTrue(glStarted.await(2, TimeUnit.SECONDS));
        // Briefly yield to ensure GL thread is genuinely waiting on slot0's cpuAccessLock, then release CPU copy.
        Thread.sleep(25L);
        releaseCpuCopy.countDown();

        presentThread.join(2000);
        glThread.join(2000);
        assertNull(threadErr.get());
        assertTrue(presentResult.get());
        assertSame("GL must display healthy slot0 instead of black frame", slot0, glDrawnSlot.get());
        assertFalse("GL draw submission must NEVER overlap in-flight CPU copy to fallback slot0",
            glSawConcurrentCpuWrite.get());
        assertSame("Publishing degraded frame must stay on slot0 and never flip back to broken slot1",
            slot0, db.getFrontBuffer());

        // Subsequent frames stay on healthy slot0 with zero black frames.
        Drawable.setPixelCopierForTesting(JAVA_COPIER);
        Drawable frame2 = new Drawable(32, 4, 4, null, false);
        fillSolid(frame2.getData(), 4, 4, 4, 0xFFEE5511);
        for (int i = 0; i < 3; i++) {
            assertTrue(win.presentFrom(frame2, (short) 0, (short) 0));
            synchronized (win.renderLock) {
                GPUImage resolved = db.resolveDisplayableBuffer(win);
                assertSame(slot0, resolved);
                assertTrue(resolved.isAllocated());
                resolved.runWithCpuAccessLock(resolved::markGpuReadSubmittedOnGlThread);
            }
        }
        db.destroy();
    }
}
