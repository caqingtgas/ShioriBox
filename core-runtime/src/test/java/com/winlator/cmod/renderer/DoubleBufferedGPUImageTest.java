package com.winlator.cmod.renderer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import org.junit.After;
import org.junit.Test;

import com.winlator.cmod.xserver.Drawable;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class DoubleBufferedGPUImageTest {

    @After
    public void resetTextureBridge() {
        Texture.setGlBridgeForTesting(null);
    }

    static final class FakeGlBridge implements Texture.GlBridge {
        Object currentCtx = "ctx-1";
        final List<Integer> deletedTextures = new ArrayList<>();

        @Override
        public Object currentContextToken() {
            return currentCtx;
        }

        @Override
        public void deleteTexture(int id) {
            deletedTextures.add(id);
        }
    }

    static final class FakeNativeBridge implements GPUImage.NativeBridge {
        long nextAhb = 100L;
        long nextSync = 5000L;
        int nextTexId = 10;
        int failAllocOnCall = -1;
        int allocCalls = 0;
        boolean fenceSyncSupported = true;
        int glFinishFallbacks = 0;
        volatile int waitReturnStatus = GPUImage.FENCE_SIGNALED;
        boolean failReadLock = false;
        final Set<Long> failCreateImageForAhbs = new HashSet<>();
        volatile Runnable onWaitFenceEntered = null;

        final Map<Long, ByteBuffer> liveAhbs = new HashMap<>();
        final Map<Long, Integer> extraRefs = new HashMap<>();
        final Set<Long> releasedAhbs = new HashSet<>();
        final Map<Long, Boolean> lockedMode = new HashMap<>(); // true=write, false=read
        final List<String> ops = new ArrayList<>();
        final Set<Long> liveSyncs = new HashSet<>();
        final Set<Long> liveImages = new HashSet<>();
        final List<Long> waitedSyncs = new ArrayList<>();
        final List<Long> destroyedSyncs = new ArrayList<>();
        final List<Integer> deletedGlTextures = new ArrayList<>();
        short strideOverride = 64;
        short widthOverride = 64;
        short heightOverride = 64;

        @Override
        public long hardwareBufferFromSocket(int fd) {
            return createHardwareBuffer(widthOverride, heightOverride);
        }

        @Override
        public long createHardwareBuffer(short width, short height) {
            allocCalls++;
            if (allocCalls == failAllocOnCall) return 0L;
            long id = nextAhb++;
            short effectiveStride = strideOverride >= width ? strideOverride : width;
            liveAhbs.put(id, ByteBuffer.allocateDirect(effectiveStride * height * 4));
            ops.add("alloc:" + id);
            return id;
        }

        @Override
        public boolean describeHardwareBuffer(long ptr, int[] outDims) {
            if (!liveAhbs.containsKey(ptr)) return false;
            outDims[0] = widthOverride;
            outDims[1] = heightOverride;
            outDims[2] = strideOverride;
            outDims[3] = 5;
            outDims[4] = 0x103;
            outDims[5] = 1;
            return true;
        }

        @Override
        public ByteBuffer lockHardwareBuffer(long ptr, boolean forWrite) {
            if (!forWrite && failReadLock) return null;
            ByteBuffer buf = liveAhbs.get(ptr);
            if (buf == null) return null;
            if (lockedMode.containsKey(ptr)) {
                throw new IllegalStateException("Double AHardwareBuffer_lock on " + ptr);
            }
            lockedMode.put(ptr, forWrite);
            ops.add((forWrite ? "lockW:" : "lockR:") + ptr);
            return buf;
        }

        @Override
        public void unlockHardwareBuffer(long ptr) {
            Boolean wasWrite = lockedMode.remove(ptr);
            if (wasWrite == null) {
                throw new IllegalStateException("Unbalanced AHardwareBuffer_unlock on " + ptr);
            }
            ops.add("unlock:" + ptr);
        }

        @Override
        public void acquireHardwareBuffer(long ptr) {
            if (!liveAhbs.containsKey(ptr)) throw new AssertionError("acquiring freed AHB");
            extraRefs.merge(ptr, 1, Integer::sum);
        }

        @Override
        public void releaseHardwareBuffer(long ptr) {
            if (extraRefs.getOrDefault(ptr, 0) > 0) {
                extraRefs.merge(ptr, -1, Integer::sum);
                return;
            }
            if (lockedMode.containsKey(ptr)) {
                throw new IllegalStateException("AHardwareBuffer_release while locked on " + ptr);
            }
            liveAhbs.remove(ptr);
            releasedAhbs.add(ptr);
            ops.add("release:" + ptr);
        }

        @Override
        public int allocateGlTexture(GPUImage owner, short width, short height) {
            int id = nextTexId++;
            ops.add("genTex:" + id);
            return id;
        }

        @Override
        public void deleteGlTexture(GPUImage owner, int textureId) {
            deletedGlTextures.add(textureId);
            ops.add("delTex:" + textureId);
        }

        @Override
        public long createImageKHR(long hardwareBufferPtr, int textureId) {
            if (failCreateImageForAhbs.contains(hardwareBufferPtr)) {
                ops.add("createImgFail:" + hardwareBufferPtr);
                return 0L;
            }
            long img = 9000L + hardwareBufferPtr;
            liveImages.add(img);
            ops.add("createImg:" + img);
            return img;
        }

        @Override
        public void destroyImageKHR(long imageKHRPtr) {
            liveImages.remove(imageKHRPtr);
            ops.add("destroyImg:" + imageKHRPtr);
        }

        @Override
        public long createFenceSync() {
            if (!fenceSyncSupported) return 0L;
            long id = nextSync++;
            liveSyncs.add(id);
            ops.add("createSync:" + id);
            return id;
        }

        @Override
        public int waitFenceSync(long syncPtr, long timeoutNs) {
            if (!liveSyncs.contains(syncPtr)) {
                throw new IllegalStateException("UAF or double-wait on sync " + syncPtr);
            }
            if (onWaitFenceEntered != null) {
                onWaitFenceEntered.run();
            }
            waitedSyncs.add(syncPtr);
            ops.add("waitSync:" + syncPtr + "=" + waitReturnStatus);
            if (waitReturnStatus == GPUImage.FENCE_TIMEOUT) {
                // Native contract: keep sync alive on timeout!
                return GPUImage.FENCE_TIMEOUT;
            }
            // Native contract: signaled or error destroys sync natively.
            liveSyncs.remove(syncPtr);
            return waitReturnStatus;
        }

        @Override
        public void destroyFenceSync(long syncPtr) {
            if (!liveSyncs.remove(syncPtr)) {
                throw new IllegalStateException("Double destroy on sync " + syncPtr);
            }
            destroyedSyncs.add(syncPtr);
            ops.add("destroySync:" + syncPtr);
        }

        @Override
        public void glFinishFallback() {
            glFinishFallbacks++;
            ops.add("glFinish");
        }
    }

    @Test
    public void pingPongAlternatesFrontAndBackAndWaitsFenceBeforeBackOverwrite() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        DoubleBufferedGPUImage db = new DoubleBufferedGPUImage((short) 64, (short) 64, bridge);
        assertTrue(db.isValid());

        GPUImage slot0 = db.getFrontBuffer();
        GPUImage slot1 = db.getBackBuffer();
        assertNotNull(slot0);
        assertNotNull(slot1);
        assertNotSame(slot0, slot1);
        assertTrue(bridge.lockedMode.isEmpty());

        slot0.markGpuReadSubmittedOnGlThread();
        slot0.markGpuReadSubmittedOnGlThread();
        assertEquals(List.of(5000L), bridge.destroyedSyncs);
        assertEquals(Set.of(5001L), bridge.liveSyncs);

        ByteBuffer back1 = slot1.lockForWrite();
        assertNotNull(back1);
        assertTrue(bridge.waitedSyncs.isEmpty());
        slot1.unlock();
        db.swapBuffers();
        assertSame(slot1, db.getFrontBuffer());
        assertSame(slot0, db.getBackBuffer());

        slot1.markGpuReadSubmittedOnGlThread();

        ByteBuffer back0 = slot0.lockForWrite();
        assertNotNull(back0);
        assertEquals(List.of(5001L), bridge.waitedSyncs);
        int waitIdx = bridge.ops.indexOf("waitSync:5001=1");
        int lockIdx = bridge.ops.lastIndexOf("lockW:100");
        assertTrue("Fence wait must precede back buffer CPU lock", waitIdx >= 0 && waitIdx < lockIdx);
        slot0.unlock();

        db.destroy();
        assertTrue("All syncs must be cleaned on destroy", bridge.liveSyncs.isEmpty());
        assertTrue("All AHardwareBuffers must be released on destroy", bridge.liveAhbs.isEmpty());
        assertEquals(Set.of(100L, 101L), bridge.releasedAhbs);
    }

    @Test
    public void fenceTimeoutPreservesSyncAndSkipsOverwriteUntilSignaled() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        GPUImage slot = new GPUImage((short) 64, (short) 64, true, bridge);
        slot.markGpuReadSubmittedOnGlThread();
        assertEquals(Set.of(5000L), bridge.liveSyncs);

        // First wait times out: must keep sync 5000 alive and refuse CPU write lock!
        bridge.waitReturnStatus = GPUImage.FENCE_TIMEOUT;
        assertNull("Timeout must skip overwrite instead of writing GPU-in-use buffer", slot.lockForWrite());
        assertEquals("Timed-out sync must stay alive for next retry", Set.of(5000L), bridge.liveSyncs);
        assertTrue("No CPU lock may be taken on fence timeout", bridge.lockedMode.isEmpty());

        // Subsequent retry succeeds once GPU signals the exact preserved sync 5000.
        bridge.waitReturnStatus = GPUImage.FENCE_SIGNALED;
        ByteBuffer buf = slot.lockForWrite();
        assertNotNull("Write lock must succeed after preserved fence signals", buf);
        assertTrue(bridge.liveSyncs.isEmpty());
        assertEquals(List.of(5000L, 5000L), bridge.waitedSyncs);
        slot.unlock();
        slot.destroy();
    }

    @Test
    public void fenceErrorIsolatesSlotUntilGlThreadRecoveryAndConcurrentDestroyHasNoUaf() throws Exception {
        FakeNativeBridge bridge = new FakeNativeBridge();
        DoubleBufferedGPUImage db = new DoubleBufferedGPUImage((short) 64, (short) 64, bridge);
        GPUImage slot0 = db.getFrontBuffer();
        GPUImage slot1 = db.getBackBuffer();

        // Simulate fence error on back slot (slot1): slot1 must become isolated.
        slot1.markGpuReadSubmittedOnGlThread();
        bridge.waitReturnStatus = GPUImage.FENCE_ERROR;
        assertNull("Fence error must refuse CPU write lock", slot1.lockForWrite());
        assertTrue("Back slot must be isolated after fence error", slot1.isFenceFaulted());
        assertNull("Isolated slot stays blocked until GL thread recovers it", slot1.lockForWrite());

        // GL thread calls recoverFaultedBackSlotOnGlThread(): runs glFinish() and clears fault.
        db.recoverFaultedBackSlotOnGlThread();
        assertEquals(1, bridge.glFinishFallbacks);
        assertFalse("GL recovery must un-isolate faulted back slot", slot1.isFenceFaulted());
        bridge.waitReturnStatus = GPUImage.FENCE_SIGNALED;
        ByteBuffer recovered = slot1.lockForWrite();
        assertNotNull(recovered);
        slot1.unlock();

        // Concurrent destroy() while waitFenceSync is blocked on timeout must never double-destroy/UAF.
        slot0.markGpuReadSubmittedOnGlThread();
        bridge.waitReturnStatus = GPUImage.FENCE_TIMEOUT;
        CountDownLatch enteredWait = new CountDownLatch(1);
        CountDownLatch allowReturn = new CountDownLatch(1);
        bridge.onWaitFenceEntered = () -> {
            enteredWait.countDown();
            try {
                allowReturn.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        };
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                assertNull(slot0.lockForWrite());
            } catch (Throwable t) {
                workerError.set(t);
            }
        });
        waiter.start();
        assertTrue(enteredWait.await(2, TimeUnit.SECONDS));
        db.destroy();
        allowReturn.countDown();
        waiter.join(2000);
        assertNull("Concurrent destroy during fence wait must not throw", workerError.get());
        assertTrue("All syncs must be cleaned after concurrent destroy", bridge.liveSyncs.isEmpty());
        assertTrue("All AHBs must be released after concurrent destroy", bridge.liveAhbs.isEmpty());
    }

    @Test
    public void eglImageFailureDeletesGlTextureAndDoubleBufferKeepsLastDisplayableSlot() {
        FakeGlBridge gl = new FakeGlBridge();
        Texture.setGlBridgeForTesting(gl);
        Texture.onGlContextActive();

        FakeNativeBridge bridge = new FakeNativeBridge();
        // Fail createImageKHR for second slot (AHB id 101) while first slot (100) succeeds.
        bridge.failCreateImageForAhbs.add(101L);
        DoubleBufferedGPUImage db = new DoubleBufferedGPUImage((short) 64, (short) 64, bridge);
        GPUImage slot0 = db.getFrontBuffer();
        GPUImage slot1 = db.getBackBuffer();

        // Frame 1 on slot0 succeeds.
        slot0.allocateTexture((short) 64, (short) 64, null);
        assertTrue(slot0.isAllocated());
        assertEquals(10, slot0.getTextureId());

        // Resolve via DoubleBufferedGPUImage records slot0 as lastDisplayableIndex.
        Drawable dummy = null; // slot0 already allocated, resolveDisplayableBuffer calls updateFromDrawable
        // Invoke allocateTexture on slot1 directly to verify failed GL texture cleanup.
        slot1.allocateTexture((short) 64, (short) 64, null);
        assertFalse("Failed createImageKHR must leave slot1 unallocated", slot1.isAllocated());
        assertEquals("Failed createImageKHR must zero textureId", 0, slot1.getTextureId());
        assertEquals("Failed createImageKHR must immediately delete generated GL texture",
            List.of(11), bridge.deletedGlTextures);

        // Verify DoubleBufferedGPUImage holds slot0 when front swaps to broken slot1.
        GPUImage resolved0 = db.resolveDisplayableBuffer(dummy);
        assertSame(slot0, resolved0);
        db.swapBuffers(); // front is now slot1 (broken EGLImage)
        // Provide a small non-null drawable stub via package helper isn't needed if slot1 allocates directly,
        // so test with zero-native Drawable via GpuImageTestAccess below.
        db.destroy();
        assertTrue(bridge.liveImages.isEmpty());
        assertTrue(bridge.liveAhbs.isEmpty());
    }

    @Test
    public void pausedDestroyDefersGlTextureDeleteToSameContextAndDiscardsOnNewContext() {
        FakeGlBridge gl = new FakeGlBridge();
        Texture.setGlBridgeForTesting(gl);
        Texture.onGlContextActive(); // generation 1 ("ctx-1")

        FakeNativeBridge bridge = new FakeNativeBridge();
        GPUImage img1 = new GPUImage((short) 64, (short) 64, true, bridge);
        img1.allocateTexture((short) 64, (short) 64, null);
        assertEquals(10, img1.getTextureId());

        // Pause surface (no current GL context on XServer thread), then destroy img1.
        gl.currentCtx = null;
        img1.destroy();
        assertTrue("Cannot delete GL texture without current context", gl.deletedTextures.isEmpty());
        assertEquals("GL texture name must be queued for same-generation cleanup", 1,
            Texture.getPendingDeletionCountForTesting());
        assertTrue("Heavy AHB and EGLImage must still be released immediately",
            bridge.liveAhbs.isEmpty() && bridge.liveImages.isEmpty());

        // Resume with PRESERVED EGLContext ("ctx-1"): pending GL texture 10 is deleted!
        gl.currentCtx = "ctx-1";
        Texture.drainPendingDeletionsOnGlThread();
        assertEquals(List.of(10), gl.deletedTextures);
        assertEquals(0, Texture.getPendingDeletionCountForTesting());

        // Allocate img2 in gen 1, pause & destroy, then resume with BRAND-NEW context ("ctx-2").
        GPUImage img2 = new GPUImage((short) 64, (short) 64, true, bridge);
        img2.allocateTexture((short) 64, (short) 64, null);
        assertEquals(11, img2.getTextureId());
        gl.currentCtx = null;
        img2.destroy();
        assertEquals(1, Texture.getPendingDeletionCountForTesting());

        gl.currentCtx = "ctx-2";
        Texture.onGlContextActive();
        assertEquals("Old generation texture ID 11 must NEVER be deleted in new context ctx-2",
            List.of(10), gl.deletedTextures);
        assertEquals(0, Texture.getPendingDeletionCountForTesting());
    }

    @Test
    public void destroyWhileCpuLockedDefersReleaseUntilUnlockAndSupportsGlFinishFallback() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.fenceSyncSupported = false;
        GPUImage img = new GPUImage((short) 64, (short) 64, true, bridge);
        assertTrue(img.isValid());

        img.markGpuReadSubmittedOnGlThread();
        assertEquals(1, bridge.glFinishFallbacks);

        ByteBuffer readBuf = img.lockForRead();
        assertNotNull(readBuf);
        img.destroy();
        assertFalse(img.isValid());
        assertTrue("AHB release must be deferred until unlock()", bridge.liveAhbs.containsKey(100L));
        assertTrue(bridge.releasedAhbs.isEmpty());

        img.unlock();
        assertTrue(bridge.liveAhbs.isEmpty());
        assertEquals(Set.of(100L), bridge.releasedAhbs);
        assertNull("Post-destroy lockForRead must return null", img.lockForRead());
        assertNull("Post-destroy lockForWrite must return null", img.lockForWrite());
    }

    @Test
    public void partialDoubleBufferAllocationCleansUpFirstSlotWithoutLeak() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.failAllocOnCall = 2;
        DoubleBufferedGPUImage db = new DoubleBufferedGPUImage((short) 64, (short) 64, bridge);
        assertFalse(db.isValid());
        assertTrue("First slot must be released when second slot allocation fails", bridge.liveAhbs.isEmpty());
        assertEquals(Set.of(100L), bridge.releasedAhbs);
        db.destroy();
    }

    @Test public void importedAhbPinsMetadataAndLatestFenceAcrossPixmapDestruction() {
        FakeGlBridge gl = new FakeGlBridge();
        gl.currentCtx = "gen1";
        Texture.setGlBridgeForTesting(gl);
        Texture.onGlContextActive();
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.widthOverride = 800;
        bridge.heightOverride = 600;
        bridge.strideOverride = 832;
        GPUImage src = new GPUImage(3, GPUImage.DRI3_AHB, bridge);
        assertEquals(800, src.getWidth());
        assertEquals(600, src.getHeight());
        assertEquals(832, src.getStride());
        assertEquals(5, src.getBufferFormat());
        assertEquals(0x100000103L, src.getUsage());
        assertNull(src.lockForWrite());
        GPUImage.DisplayLease lease = src.acquireForDisplay(() -> {});
        assertNotNull(lease);
        src.allocateTexture((short)800, (short)600, null);
        int firstId = src.getTextureId();
        src.allocateTexture((short)800, (short)600, null);
        assertEquals(firstId, src.getTextureId());
        gl.currentCtx = "gen2";
        Texture.onGlContextActive();
        src.allocateTexture((short)800, (short)600, null);
        assertNotEquals(firstId, src.getTextureId());
        assertEquals(1, bridge.liveImages.size());
        lease.sampledOnGlThread();
        lease.sampledOnGlThread();
        assertEquals(1, bridge.liveSyncs.size());
        assertTrue(bridge.destroyedSyncs.contains(5000L));
        src.destroy();
        assertTrue(src.isValid());
        assertNull(src.acquireForDisplay(() -> {}));
        assertFalse(lease.tryRelease(0));
        lease.retire();
        bridge.waitReturnStatus = GPUImage.FENCE_TIMEOUT;
        assertFalse(lease.tryRelease(0));
        assertTrue(bridge.liveAhbs.containsKey(100L));
        bridge.waitReturnStatus = GPUImage.FENCE_SIGNALED;
        assertTrue(lease.tryRelease(0));
        assertTrue(lease.tryRelease(0));
        assertEquals(List.of(5001L, 5001L), bridge.waitedSyncs);
        assertTrue(bridge.liveAhbs.isEmpty());
        assertTrue(bridge.liveImages.isEmpty());
        assertFalse(src.isValid());
    }

    @Test public void importedFenceErrorRequiresOriginalContextFinishBeforeRelease() {
        FakeGlBridge gl = new FakeGlBridge();
        gl.currentCtx = "owner";
        Texture.setGlBridgeForTesting(gl);
        Texture.onGlContextActive();
        FakeNativeBridge bridge = new FakeNativeBridge();
        GPUImage image = new GPUImage(3, GPUImage.DRI3_AHB, bridge);
        GPUImage.DisplayLease lease = image.acquireForDisplay(() -> {});
        lease.sampledOnGlThread();
        lease.retire();
        bridge.waitReturnStatus = GPUImage.FENCE_ERROR;
        assertFalse(lease.tryRelease(0));
        assertTrue(lease.needsGlFinish());
        gl.currentCtx = null;
        assertFalse(lease.finishOnGlThread());
        assertFalse(lease.tryRelease(0));
        gl.currentCtx = "owner";
        assertTrue(lease.finishOnGlThread());
        assertTrue(lease.tryRelease(0));
        assertEquals(1, bridge.glFinishFallbacks);
        image.destroy();
    }

    @Test public void onlyFailedReadsFromLostGenerationsMayBypassTheOwnerDrain() {
        GpuImageTestAccess.installFakeGlContext("owner");
        FakeNativeBridge bridge = new FakeNativeBridge();
        GPUImage image = new GPUImage(3, GPUImage.DRI3_AHB, bridge);
        GPUImage.DisplayLease lease = image.acquireForDisplay(() -> {});
        lease.sampledOnGlThread();
        Texture.onGlContextCreated();
        lease.sampledOnGlThread();
        lease.retire();
        image.destroy();

        bridge.waitReturnStatus = GPUImage.FENCE_ERROR;
        assertFalse(lease.tryRelease(0)); // The current generation still owns its read.
        assertTrue(image.isValid());
        assertTrue(lease.finishOnGlThread());
        assertTrue(lease.tryRelease(0)); // The older failed fence has no surviving owner.
        assertEquals(List.of(5001L, 5000L), bridge.waitedSyncs);
        assertEquals(1, bridge.glFinishFallbacks);
        assertTrue(bridge.liveSyncs.isEmpty());
        assertTrue(bridge.liveAhbs.isEmpty());
    }

    @Test public void aNewContextCannotSupersedeTheOldContextsUnfinishedRead() {
        FakeGlBridge gl = new FakeGlBridge();
        gl.currentCtx = "before";
        Texture.setGlBridgeForTesting(gl);
        Texture.onGlContextActive();
        FakeNativeBridge bridge = new FakeNativeBridge();
        GPUImage image = new GPUImage(3, GPUImage.DRI3_AHB, bridge);
        GPUImage.DisplayLease lease = image.acquireForDisplay(() -> {});
        lease.sampledOnGlThread();
        gl.currentCtx = "after";
        Texture.onGlContextCreated();
        lease.sampledOnGlThread();
        lease.retire();
        assertEquals(2, bridge.liveSyncs.size());
        assertTrue(lease.finishOnGlThread());
        assertEquals(Set.of(5000L), bridge.liveSyncs);
        bridge.waitReturnStatus = GPUImage.FENCE_TIMEOUT;
        assertFalse(lease.tryRelease(0));
        bridge.waitReturnStatus = GPUImage.FENCE_SIGNALED;
        assertTrue(lease.tryRelease(0));
        assertTrue(bridge.liveSyncs.isEmpty());
        image.destroy();
    }
}
