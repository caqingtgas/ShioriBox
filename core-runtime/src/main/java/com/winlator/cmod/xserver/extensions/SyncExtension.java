package com.winlator.cmod.xserver.extensions;

import com.winlator.cmod.core.XServerTelemetry;

import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.XConnectorEpoll;
import com.winlator.cmod.xconnector.XInputStream;
import com.winlator.cmod.xconnector.XOutputStream;
import com.winlator.cmod.xserver.XClient;
import com.winlator.cmod.xserver.errors.BadFence;
import com.winlator.cmod.xserver.errors.BadIdChoice;
import com.winlator.cmod.xserver.errors.BadImplementation;
import com.winlator.cmod.xserver.errors.BadMatch;
import com.winlator.cmod.xserver.errors.XRequestError;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

public class SyncExtension implements Extension {
    public static final byte MAJOR_OPCODE = -104;
    private static final long MAX_AWAIT_MS = 2_000L;
    private final Map<Integer, Fence> fences = new HashMap<>();
    // Guarded by fences, including transitions and cancellation of the one-shot timer.
    private final Set<Waiter> waiters = new HashSet<>();
    private final AtomicInteger createCount = new AtomicInteger();
    private final AtomicInteger triggerCount = new AtomicInteger();

    private static final class Fence {
        boolean triggered;
        Fence(boolean triggered) { this.triggered = triggered; }
    }

    private static final class Waiter {
        final int[] ids;
        final Runnable onSatisfied;
        final Runnable onTimeout;
        final long startNs = System.nanoTime();
        boolean satisfied;
        ScheduledFuture<?> timeout;

        Waiter(int[] ids, Runnable onSatisfied, Runnable onTimeout) {
            this.ids = ids.clone();
            this.onSatisfied = onSatisfied;
            this.onTimeout = onTimeout;
        }

        boolean waitsFor(int id) {
            for (int candidate : ids) if (candidate == id) return true;
            return false;
        }
    }

    private static final class AwaitTimer {
        static final ScheduledThreadPoolExecutor INSTANCE = new ScheduledThreadPoolExecutor(1, work -> {
            Thread thread = new Thread(work, "shiori-x11-fence-timeout");
            thread.setDaemon(true);
            return thread;
        });

        static {
            INSTANCE.setRemoveOnCancelPolicy(true);
        }
    }

    private static abstract class ClientOpcodes {
        private static final byte CREATE_FENCE = 14;
        private static final byte TRIGGER_FENCE = 15;
        private static final byte RESET_FENCE = 16;
        private static final byte DESTROY_FENCE = 17;
        private static final byte AWAIT_FENCE = 19;
    }

    @Override
    public String getName() {
        return "SYNC";
    }

    @Override
    public byte getMajorOpcode() {
        return MAJOR_OPCODE;
    }

    @Override
    public byte getFirstErrorId() {
        return Byte.MIN_VALUE;
    }

    @Override
    public byte getFirstEventId() {
        return 0;
    }

    public void setTriggered(int id) {
        try {
            triggerFence(id);
        } catch (BadFence ignored) {
            // A Present completion may race destruction of its idle fence.
        }
    }

    /** Capture identity at request time. A delayed Idle must not signal a reused XID. */
    Runnable idleTrigger(int id) {
        final Fence expected;
        synchronized (fences) { expected = fences.get(id); }
        return () -> {
            synchronized (fences) {
                if (expected != null && fences.get(id) == expected) setTriggered(id);
            }
        };
    }

    void afterPresentFence(int id, Runnable ready, Runnable skip) throws BadFence {
        synchronized (fences) {
            Fence fence = fences.get(id);
            if (fence == null) throw new BadFence(id);
            if (!fence.triggered) {
                awaitFenceAsync(new int[]{id}, cancel -> true, () -> {
                    if (fences.get(id) == fence && fence.triggered) ready.run();
                    else skip.run();
                }, skip);
                return;
            }
        }
        ready.run();
    }

    void createFence(int id, boolean initiallyTriggered) throws BadIdChoice {
        synchronized (fences) {
            if (fences.containsKey(id)) throw new BadIdChoice(id);
            fences.put(id, new Fence(initiallyTriggered));
        }
        if (createCount.incrementAndGet() <= 20) {
            XServerTelemetry.log("SYNC", "createFence id=" + id + " triggered=" + initiallyTriggered);
        }
    }

    void triggerFence(int id) throws BadFence {
        synchronized (fences) {
            Fence fence = fences.get(id);
            if (fence == null) throw new BadFence(id);
            fence.triggered = true;
            satisfyWaiters(id);
            fences.notifyAll();
        }
        if (triggerCount.incrementAndGet() <= 20) {
            XServerTelemetry.log("SYNC", "triggerFence id=" + id);
        }
    }

    void resetFence(int id) throws XRequestError {
        synchronized (fences) {
            Fence fence = fences.get(id);
            if (fence == null) throw new BadFence(id);
            if (!fence.triggered) throw new BadMatch();
            fence.triggered = false;
        }
    }

    void destroyFence(int id) throws BadFence {
        synchronized (fences) {
            if (fences.remove(id) == null) throw new BadFence(id);
            satisfyWaiters(id);
            fences.notifyAll();
        }
    }

    // The connector invokes the cancellation callback on disconnect, including server shutdown.
    // pause runs while holding fences so a trigger cannot slip between registration and suspension.
    void awaitFenceAsync(int[] ids, Predicate<Runnable> pause, Runnable resume, Runnable timeout) throws BadFence {
        if (ids.length == 0) return;
        synchronized (fences) {
            boolean anyTriggered = false;
            for (int id : ids) {
                Fence fence = fences.get(id);
                if (fence == null) throw new BadFence(id);
                anyTriggered |= fence.triggered;
            }
            if (anyTriggered) return;
            Waiter waiter = new Waiter(ids, resume, timeout);
            waiters.add(waiter);
            if (!pause.test(() -> cancelWaiter(waiter))) {
                waiters.remove(waiter);
                return;
            }
            waiter.timeout = AwaitTimer.INSTANCE.schedule(() -> timeOutWaiter(waiter), MAX_AWAIT_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void satisfyWaiters(int id) {
        for (Iterator<Waiter> it = waiters.iterator(); it.hasNext();) {
            Waiter waiter = it.next();
            if (!waiter.waitsFor(id)) continue;
            // ResetFence can run before the epoll thread processes the resume queue.
            waiter.satisfied = true;
            it.remove();
            waiter.timeout.cancel(false);
            waiter.onSatisfied.run();
        }
    }

    private void cancelWaiter(Waiter waiter) {
        synchronized (fences) {
            if (waiters.remove(waiter)) waiter.timeout.cancel(false);
        }
    }

    private void timeOutWaiter(Waiter waiter) {
        synchronized (fences) {
            if (waiter.satisfied || !waiters.remove(waiter)) return;
        }
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waiter.startNs);
        try {
            XServerTelemetry.log("SYNC", "awaitFence count=" + waiter.ids.length + " firstId=" + waiter.ids[0] +
                " waitedMs=" + waitedMs + " result=timeout (disconnect)");
        } finally {
            waiter.onTimeout.run();
        }
    }

    void awaitFence(int[] ids) throws BadFence {
        if (ids.length == 0) return;
        final long startNs = System.nanoTime();
        final long maxAwaitNs = TimeUnit.MILLISECONDS.toNanos(MAX_AWAIT_MS);
        final Fence[] expected = new Fence[ids.length];
        boolean blocked = false;
        String result = "triggered";
        try {
            synchronized (fences) {
                for (int i = 0; i < ids.length; i++) {
                    expected[i] = fences.get(ids[i]);
                    if (expected[i] == null) throw new BadFence(ids[i]);
                }
                for (;;) {
                    boolean anyTriggered = false;
                    for (int i = 0; i < ids.length; i++) {
                        // Identity matters if a destroyed XID has already been reused.
                        if (fences.get(ids[i]) != expected[i]) {
                            result = "destroyed";
                            return;
                        }
                        anyTriggered |= expected[i].triggered;
                    }
                    if (anyTriggered) return;

                    long remainingNs = maxAwaitNs - (System.nanoTime() - startNs);
                    if (remainingNs <= 0) {
                        result = "timeout";
                        return;
                    }
                    blocked = true;
                    long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs));
                    try {
                        fences.wait(remainingMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        result = "interrupted";
                        return;
                    }
                }
            }
        } finally {
            if (blocked || "timeout".equals(result)) {
                long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                XServerTelemetry.log("SYNC", "awaitFence count=" + ids.length + " firstId=" + ids[0] +
                    " waitedMs=" + waitedMs + " result=" + result);
            }
        }
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();
        switch (opcode) {
            case ClientOpcodes.CREATE_FENCE :
                inputStream.skip(4); // Drawable
                int id = inputStream.readInt();
                boolean initiallyTriggered = inputStream.readByte() == 1;
                inputStream.skip(3);
                createFence(id, initiallyTriggered);
                break;
            case ClientOpcodes.TRIGGER_FENCE:
                triggerFence(inputStream.readInt());
                break;
            case ClientOpcodes.RESET_FENCE:
                resetFence(inputStream.readInt());
                break;
            case ClientOpcodes.DESTROY_FENCE:
                destroyFence(inputStream.readInt());
                break;
            case ClientOpcodes.AWAIT_FENCE:
                int length = client.getRemainingRequestLength();
                int[] ids = new int[length / 4];
                for (int i = 0; i < ids.length; i++) ids[i] = inputStream.readInt();
                inputStream.skip(length % 4);
                Client connection = client.getConnectionClient();
                XConnectorEpoll connector = connection == null ? null : connection.getEpollConnector();
                if (connector != null && !connector.isMultithreadedClients()) {
                    awaitFenceAsync(ids, onDisconnect -> connector.pauseClient(connection, onDisconnect),
                        () -> connector.resumeClient(connection), () -> connector.killConnection(connection));
                } else {
                    awaitFence(ids);
                }
                break;
            default:
                throw new BadImplementation();
        }
    }
}
