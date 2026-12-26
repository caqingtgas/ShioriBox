package com.winlator.cmod.xserver.extensions;

import com.winlator.cmod.renderer.DoubleBufferedGPUImage;
import com.winlator.cmod.renderer.GPUImage;
import com.winlator.cmod.renderer.GpuImageTestAccess;
import com.winlator.cmod.renderer.Texture;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.DrawableTestAccess;
import com.winlator.cmod.xserver.Pixmap;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class PresentPipelineTest implements PresentExtension.Display {
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private final BlockingQueue<Boolean> requests = new LinkedBlockingQueue<>();
    private final PresentPipeline pipeline = new PresentPipeline();
    private volatile boolean active = true;
    private volatile boolean deferGlEvents;
    private final BlockingQueue<Runnable> glEvents = new LinkedBlockingQueue<>();

    @Before public void setup() {
        DrawableTestAccess.installCopier(true);
        GpuImageTestAccess.installFakeGlContext("owner");
    }

    @After public void reset() {
        DrawableTestAccess.installCopier(false);
        GpuImageTestAccess.resetGlBridge();
    }

    @Override public boolean isSurfaceActive() { return active; }
    @Override public void requestPresentation() { requests.add(true); }
    @Override public void queuePresentationEvent(Runnable action) {
        if (deferGlEvents) glEvents.add(action);
        else action.run();
    }

    private static Drawable drawable(int id) { return DrawableTestAccess.drawable(id, 4, 4); }
    private static GpuImageTestAccess.FakeBridgeHolder bridge() {
        return GpuImageTestAccess.createFakeBridge((short)4, (short)4, (short)8);
    }

    private void submit(Drawable target, Pixmap src, int serial, int offset, boolean whole) {
        long now = System.nanoTime();
        pipeline.metrics.arrived(now);
        pipeline.new Frame(target, src, this, (short)offset, (short)0, now,
            mode -> events.add(mode + ":" + serial), () -> events.add("idle:" + serial)).submit(whole);
    }

    private void draw() throws Exception {
        assertNotNull(requests.poll(2, TimeUnit.SECONDS));
        pipeline.onGlFrame(this);
    }

    private void expect(String event) throws Exception {
        assertEquals(event, events.poll(2, TimeUnit.SECONDS));
    }

    @Test public void fullPresentMapsNothingCompletesOnAdoptionAndWaitsForLastReadBeforeIdle() throws Exception {
        Drawable target = drawable(1), a = drawable(2), b = drawable(3);
        GpuImageTestAccess.FakeBridgeHolder source = bridge();
        GPUImage image = source.imported();
        a.setTexture(image);
        b.setTexture(bridge().imported());
        CountDownLatch wait = new CountDownLatch(1);
        source.onFenceWait(wait::countDown);
        source.setWaitReturnStatus(GPUImage.FENCE_TIMEOUT);
        submit(target, new Pixmap(a), 1, 0, true);
        assertTrue(events.isEmpty());
        draw();
        expect("FLIP:1");
        assertSame(image, target.getDisplayTexture());
        assertFalse(source.mapped());
        synchronized (target.renderLock) { target.markDisplayedOnGlThread(image); }
        DrawableTestAccess.dispose(a); // FreePixmap before the next Present.
        assertTrue(image.isValid());
        submit(target, new Pixmap(b), 2, 0, true);
        draw();
        expect("FLIP:2");
        assertTrue(wait.await(2, TimeUnit.SECONDS));
        assertTrue(events.isEmpty());
        source.setWaitReturnStatus(GPUImage.FENCE_SIGNALED);
        expect("idle:1");
        assertFalse(image.isValid());
        assertFalse(source.mapped());
        DrawableTestAccess.dispose(target);
        expect("idle:2");
        assertTrue(pipeline.metrics.summary().contains("zeroCopy=2 copy=0 skip=0"));
    }

    @Test public void partialCopySeedsPaddedBackBufferFromCurrentImportedImage() throws Exception {
        Drawable target = drawable(1), source = drawable(2), partial = drawable(3);
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short)4, (short)4, bridge());
        assertTrue(target.upgradeToGpuTexture(db));
        GPUImage image = bridge().imported();
        source.setTexture(image);
        ByteBuffer initial = image.lockForRead();
        initial.put(3 * 8 * 4, (byte)77);
        image.unlock();
        partial.getData().put(3 * 4 * 4, (byte)88);
        submit(target, new Pixmap(source), 1, 0, true);
        draw();
        expect("FLIP:1");
        submit(target, new Pixmap(partial), 2, 1, true);
        draw();
        String first = events.poll(2, TimeUnit.SECONDS);
        String second = events.poll(2, TimeUnit.SECONDS);
        String third = events.poll(2, TimeUnit.SECONDS);
        assertTrue(java.util.List.of(first, second, third).containsAll(java.util.List.of("idle:1", "COPY:2", "idle:2")));
        assertFalse(target.hasDirectDisplay());
        GPUImage front = db.getFrontBuffer();
        ByteBuffer result = front.lockForRead();
        try {
            assertEquals(77, result.get(3 * 8 * 4));
            assertEquals(88, result.get((3 * 8 + 1) * 4));
        } finally { front.unlock(); }
    }

    @Test public void bindFailureFallsBackToDoubleBufferAndDoesNotReturnBeforeCopy() throws Exception {
        Drawable target = drawable(1), source = drawable(2);
        GpuImageTestAccess.FakeBridgeHolder failed = bridge();
        source.setTexture(failed.imported());
        failed.failCreateImageForAhb(100L);
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short)4, (short)4, bridge());
        assertTrue(target.upgradeToGpuTexture(db));
        submit(target, new Pixmap(source), 7, 0, true);
        draw(); // Reject import, schedule a copy.
        assertTrue(events.isEmpty());
        draw(); // Adopt the copied frame.
        expect("COPY:7");
        expect("idle:7");
        assertEquals(1, db.getFrontIndex());
        assertTrue(failed.mapped());
        assertSame(db, target.getDisplayTexture());
    }

    @Test public void detachDrainsPendingAndReleasesOnlyAfterFinalWindowStopsSampling() throws Exception {
        Drawable one = drawable(1), two = drawable(2), source = drawable(3);
        source.setTexture(bridge().imported());
        Pixmap pixmap = new Pixmap(source);
        submit(one, pixmap, 1, 0, true);
        draw();
        expect("FLIP:1");
        submit(two, pixmap, 2, 0, true);
        draw();
        expect("FLIP:2");
        DrawableTestAccess.dispose(one);
        assertTrue(events.isEmpty());
        submit(two, pixmap, 3, 0, true);
        active = false;
        pipeline.onDetach(this);
        expect("SKIP:3");
        java.util.Set<String> idles = new java.util.HashSet<>();
        for (int i = 0; i < 3; i++) idles.add(events.poll(2, TimeUnit.SECONDS));
        assertEquals(java.util.Set.of("idle:1", "idle:2", "idle:3"), idles);
        assertFalse(two.hasDirectDisplay());
    }

    @Test public void detachDrainsSampledFrameOnItsOriginalContextBeforeTeardown() throws Exception {
        Drawable target = drawable(1), src = drawable(2);
        GpuImageTestAccess.FakeBridgeHolder owner = bridge();
        GPUImage image = owner.imported();
        src.setTexture(image);
        submit(target, new Pixmap(src), 1, 0, true);
        draw();
        expect("FLIP:1");
        synchronized (target.renderLock) { target.markDisplayedOnGlThread(image); }
        DrawableTestAccess.dispose(src);
        active = false;
        pipeline.onDetach(this);
        expect("idle:1");
        assertEquals(0, pipeline.liveFrameCount());
        assertFalse(owner.hasLiveHandles());
        assertTrue(pipeline.metrics.summary().contains("glFinish=1"));
    }

    @Test public void lostGlQueueCannotStrandFailedFencesOnReplacementOrFinalDetach() throws Exception {
        Drawable target = drawable(1), a = drawable(2), b = drawable(3);
        GpuImageTestAccess.FakeBridgeHolder first = bridge(), second = bridge();
        GPUImage old = first.imported(), next = second.imported();
        first.setWaitReturnStatus(GPUImage.FENCE_ERROR);
        second.setWaitReturnStatus(GPUImage.FENCE_ERROR);
        a.setTexture(old);
        b.setTexture(next);
        submit(target, new Pixmap(a), 1, 0, true);
        draw();
        expect("FLIP:1");
        synchronized (target.renderLock) { target.markDisplayedOnGlThread(old); }
        DrawableTestAccess.dispose(a);

        deferGlEvents = true;
        submit(target, new Pixmap(b), 2, 0, true);
        draw();
        expect("FLIP:2");
        Runnable oldRecovery = glEvents.poll(2, TimeUnit.SECONDS);
        assertNotNull(oldRecovery);
        assertTrue(events.isEmpty()); // The owner can still finish, no premature Idle.
        assertTrue(old.isValid());
        assertEquals(2, pipeline.liveFrameCount());

        Texture.onGlContextCreated(); // Even the same native handle is a different generation.
        pipeline.retryFaultedRetirements();
        expect("idle:1");
        assertEquals(1, pipeline.liveFrameCount());
        assertFalse(first.hasLiveHandles());
        oldRecovery.run(); // A late callback must not double-release or return another Idle.

        synchronized (target.renderLock) {
            assertSame(next, target.resolveDisplayTextureOnGlThread());
            target.markDisplayedOnGlThread(next);
        }
        DrawableTestAccess.dispose(b);
        active = false;
        pipeline.onDetach(this);
        assertNotNull(glEvents.poll(2, TimeUnit.SECONDS)); // Queued pre-pause drain.
        assertNotNull(glEvents.poll(2, TimeUnit.SECONDS)); // Queued fence-error recovery.
        assertTrue(events.isEmpty());
        GpuImageTestAccess.destroyGlContext(); // GL exits without servicing either callback.
        pipeline.retryFaultedRetirements();
        expect("idle:2");
        assertEquals(0, pipeline.liveFrameCount());
        assertFalse(second.hasLiveHandles());
        assertFalse(target.hasDirectDisplay());
        assertTrue(pipeline.metrics.summary().contains("fenceError=2 glFinish=0"));
    }

    @Test public void twoUnbindableSlotsRestoreLatestPaddedPixelsAndContinueSoftwarePresents() throws Exception {
        Drawable target = drawable(1), src = drawable(2);
        GpuImageTestAccess.FakeBridgeHolder slots = bridge();
        slots.failCreateImageForAhb(100);
        slots.failCreateImageForAhb(101);
        DoubleBufferedGPUImage pair = GpuImageTestAccess.createDoubleBuffered((short)4, (short)4, slots);
        assertTrue(target.upgradeToGpuTexture(pair));
        Pixmap pixmap = new Pixmap(src);
        src.getData().put(3 * 4 * 4, (byte)41);
        submit(target, pixmap, 1, 0, false);
        draw();
        expect("SKIP:1");
        expect("idle:1");
        assertSame(pair, target.getTexture());

        src.getData().put(3 * 4 * 4, (byte)52);
        submit(target, pixmap, 2, 1, false); // Preserve the left column from the failed first slot.
        draw();
        expect("COPY:2");
        expect("idle:2");
        assertEquals(2, slots.getDeletedGlTextureCount());
        assertFalse(slots.hasLiveHandles());
        assertEquals(Texture.class, target.getTexture().getClass());
        assertFalse(target.canUpgradeToGpuTexture());
        assertEquals(4, target.getStride());
        assertEquals(41, target.getData().get(3 * 4 * 4));
        assertEquals(52, target.getData().get((3 * 4 + 1) * 4));

        Texture software = target.getTexture();
        src.getData().put(3 * 4 * 4, (byte)63);
        submit(target, pixmap, 3, 2, false);
        draw();
        expect("COPY:3");
        expect("idle:3");
        assertSame(software, target.resolveDisplayTextureOnGlThread());
        assertTrue(software.isNeedsUpdate());
        assertEquals(63, target.getData().get((3 * 4 + 2) * 4));
        Texture.onGlContextCreated();
        assertTrue(target.canUpgradeToGpuTexture());
    }

    @Test public void softwareWriteAndRegionFlagsForceCopyAndRetainUntouchedPixels() throws Exception {
        Drawable target = drawable(1), source = drawable(2);
        source.setTexture(bridge().imported());
        target.copyArea((short)0, (short)0, (short)1, (short)1, (short)1, (short)1, drawable(3));
        submit(target, new Pixmap(source), 1, 0, true);
        draw();
        draw();
        expect("COPY:1");
        expect("idle:1");
        submit(target, new Pixmap(source), 2, 0, false);
        draw();
        expect("COPY:2");
        expect("idle:2");
    }

    @Test public void contextRebindFailureRestoresReadOnlyFrameToWritableStorage() throws Exception {
        Drawable target = drawable(1), source = drawable(2);
        GPUImage image = bridge().imported();
        source.setTexture(image);
        ByteBuffer initial = image.lockForRead();
        initial.put(8 * 4, (byte)93);
        image.unlock();
        submit(target, new Pixmap(source), 1, 0, true);
        draw();
        expect("FLIP:1");
        pipeline.bindingFailed(target);
        expect("idle:1");
        assertFalse(target.hasDirectDisplay());
        assertEquals(93, target.getData().get(4 * 4));
    }

    @Test public void softwarePartialAfterDirectPreservesPixelsAndAdvancesOnlyOneFrame() throws Exception {
        Drawable target = drawable(1), source = drawable(2), patch = drawable(3);
        GPUImage image = bridge().imported();
        source.setTexture(image);
        ByteBuffer initial = image.lockForRead();
        initial.put(8 * 4, (byte)11);
        image.unlock();
        patch.getData().put(4 * 4, (byte)22);
        submit(target, new Pixmap(source), 1, 0, true);
        draw();
        expect("FLIP:1");
        submit(target, new Pixmap(patch), 2, 1, false);
        draw();
        java.util.Set<String> done = new java.util.HashSet<>();
        for (int i = 0; i < 3; i++) done.add(events.poll(2, TimeUnit.SECONDS));
        assertEquals(java.util.Set.of("idle:1", "idle:2", "COPY:2"), done);
        assertEquals(11, target.getData().get(4 * 4));
        assertEquals(22, target.getData().get(5 * 4));
        assertEquals(2, target.getRevision());
    }

    @Test public void pendingRequestCannotPublishOverNewerSoftwareEditsOrResurrectAFreedWindow() throws Exception {
        Drawable target = drawable(1), source = drawable(2), patch = drawable(3);
        source.setTexture(bridge().imported());
        submit(target, new Pixmap(source), 1, 0, true);
        target.copyArea((short)0, (short)0, (short)1, (short)1, (short)1, (short)1, patch);
        draw();
        expect("SKIP:1");
        expect("idle:1");
        submit(target, new Pixmap(source), 2, 0, true);
        DrawableTestAccess.dispose(target);
        draw();
        expect("SKIP:2");
        expect("idle:2");
        assertNull(target.getTexture());
    }

    @Test public void linearFdPixmapUsesRowPitchButMatchesOnlyLogicalPixels() throws Exception {
        Drawable target = drawable(1), linear = drawable(2);
        ByteBuffer fd = ByteBuffer.allocateDirect(4 * 8 * 4);
        for (int row = 0; row < 4; row++) {
            fd.put(row * 8 * 4, (byte)(10 + row));
            fd.put((row * 8 + 4) * 4, (byte)99);
        }
        linear.setTexture(null);
        linear.setData(fd, (short)8);
        assertFalse(target.canPresentDirect(linear, 0, 0));
        submit(target, new Pixmap(linear), 1, 0, true);
        draw();
        expect("COPY:1");
        expect("idle:1");
        for (int row = 0; row < 4; row++) assertEquals(10 + row, target.getData().get(row * 4 * 4));
    }

    @Test public void blockedCopyFenceCannotStallAnotherWindowsDirectCompletion() throws Exception {
        Drawable slow = drawable(1), fast = drawable(2), direct = drawable(3);
        GpuImageTestAccess.FakeBridgeHolder holder = bridge();
        DoubleBufferedGPUImage db = GpuImageTestAccess.createDoubleBuffered((short)4, (short)4, holder);
        assertTrue(slow.upgradeToGpuTexture(db));
        db.getBackBuffer().markGpuReadSubmittedOnGlThread();
        CountDownLatch inWait = new CountDownLatch(1), resume = new CountDownLatch(1);
        holder.onFenceWait(() -> {
            inWait.countDown();
            try {
                if (!resume.await(3, TimeUnit.SECONDS)) throw new AssertionError("copy worker stuck");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        try {
            submit(slow, new Pixmap(drawable(4)), 1, 0, false);
            assertTrue(inWait.await(2, TimeUnit.SECONDS));
            direct.setTexture(bridge().imported());
            submit(fast, new Pixmap(direct), 2, 0, true);
            draw();
            expect("FLIP:2");
            assertTrue(events.isEmpty());
        } finally {
            resume.countDown();
        }
        draw();
        expect("COPY:1");
        expect("idle:1");
        DrawableTestAccess.dispose(fast);
        expect("idle:2");
    }
}
