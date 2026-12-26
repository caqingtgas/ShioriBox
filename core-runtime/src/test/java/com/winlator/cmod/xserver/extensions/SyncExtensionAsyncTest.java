package com.winlator.cmod.xserver.extensions;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SyncExtensionAsyncTest {
    @Test public void awaitPausesOnlyItsClientAndTriggerThenResetStillResumes() throws Exception {
        SyncExtension sync = new SyncExtension();
        sync.createFence(10, false);
        sync.createFence(11, false);
        sync.createFence(12, false);

        ArrayDeque<Runnable> epollActions = new ArrayDeque<>();
        AtomicInteger resumed = new AtomicInteger();
        AtomicReference<Runnable> disconnectOther = new AtomicReference<>();
        sync.awaitFenceAsync(new int[]{10, 11}, cancel -> true,
            () -> epollActions.add(resumed::incrementAndGet), () -> { throw new AssertionError("timeout"); });
        sync.awaitFenceAsync(new int[]{12}, cancel -> {
            disconnectOther.set(cancel);
            return true;
        }, () -> { throw new AssertionError("resumed wrong client"); }, () -> { throw new AssertionError("timeout"); });

        assertTrue(epollActions.isEmpty());
        sync.setTriggered(11);
        sync.resetFence(11);
        sync.destroyFence(10);
        assertEquals(0, resumed.get());
        assertEquals(1, epollActions.size());
        epollActions.remove().run();
        assertEquals(1, resumed.get());
        disconnectOther.get().run();
        sync.triggerFence(12);
        assertTrue(epollActions.isEmpty());
    }

    @Test public void destroyReleasesAwaitAndAlreadyTriggeredDoesNotPause() throws Exception {
        SyncExtension sync = new SyncExtension();
        sync.createFence(20, true);
        sync.createFence(21, false);
        AtomicInteger resumed = new AtomicInteger();
        sync.awaitFenceAsync(new int[]{20, 21}, cancel -> {
            throw new AssertionError("already satisfied");
        }, resumed::incrementAndGet, () -> { throw new AssertionError("timeout"); });
        sync.awaitFenceAsync(new int[]{21}, cancel -> true,
            resumed::incrementAndGet, () -> { throw new AssertionError("timeout"); });
        sync.destroyFence(21);
        assertEquals(1, resumed.get());
    }

    @Test public void timeoutDisconnectsAndNeverResumesTheClient() throws Exception {
        SyncExtension sync = new SyncExtension();
        sync.createFence(30, false);
        CountDownLatch disconnected = new CountDownLatch(1);
        CountDownLatch resumed = new CountDownLatch(1);
        sync.awaitFenceAsync(new int[]{30}, cancel -> true, resumed::countDown, disconnected::countDown);
        assertFalse(disconnected.await(100, TimeUnit.MILLISECONDS));
        assertTrue(disconnected.await(3, TimeUnit.SECONDS));
        sync.setTriggered(30);
        assertEquals(1, resumed.getCount());
    }

    @Test public void presentWaitAndIdleAreBoundToOriginalFenceIdentity() throws Exception {
        SyncExtension sync = new SyncExtension();
        sync.createFence(42, false);
        Runnable delayed = sync.idleTrigger(42);
        AtomicInteger submitted = new AtomicInteger(), skipped = new AtomicInteger();
        sync.afterPresentFence(42, submitted::incrementAndGet, skipped::incrementAndGet);
        assertEquals(0, submitted.get());
        sync.destroyFence(42);
        assertEquals(1, skipped.get());
        sync.createFence(42, false);
        delayed.run();
        sync.afterPresentFence(42, submitted::incrementAndGet, skipped::incrementAndGet);
        assertEquals(0, submitted.get());
        sync.idleTrigger(42).run();
        assertEquals(1, submitted.get());
        sync.afterPresentFence(42, submitted::incrementAndGet, skipped::incrementAndGet);
        assertEquals(2, submitted.get());
    }
}
