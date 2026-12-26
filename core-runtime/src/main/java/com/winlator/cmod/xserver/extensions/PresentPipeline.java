package com.winlator.cmod.xserver.extensions;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.renderer.DoubleBufferedGPUImage;
import com.winlator.cmod.renderer.GPUImage;
import com.winlator.cmod.renderer.PresentationMetrics;
import com.winlator.cmod.renderer.Texture;
import com.winlator.cmod.xserver.Drawable;
import com.winlator.cmod.xserver.Pixmap;
import com.winlator.cmod.xserver.extensions.PresentExtension.Display;
import com.winlator.cmod.xserver.extensions.PresentExtension.Mode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A request pins both drawables under the manager locks. Only its submitting connection pauses.
 * The GL thread adopts or rejects; no GL callback waits on another thread's fence or a socket.
 * The copy worker never waits for GL while holding X11 manager locks. Retirement is independent
 * so a long copy or a slow GPU cannot hold up Complete for an unrelated pixmap.
 */
final class PresentPipeline {
    private static Thread thread(Runnable work, String name) {
        Thread t = new Thread(work, "shiori-present-" + name);
        t.setDaemon(true);
        return t;
    }

    static final Executor COPIES = Executors.newSingleThreadExecutor(r -> thread(r, "copy"));
    private static final Executor EVENTS = Executors.newSingleThreadExecutor(r -> thread(r, "events"));
    private static final ScheduledThreadPoolExecutor RETIRE =
        new ScheduledThreadPoolExecutor(1, r -> thread(r, "fence"));
    static { RETIRE.setRemoveOnCancelPolicy(true); }

    final PresentationMetrics metrics = new PresentationMetrics();
    private final Set<Frame> pending = new LinkedHashSet<>();
    private final Set<Frame> live = ConcurrentHashMap.newKeySet();

    int liveFrameCount() { return live.size(); }

    final class Frame {
        private final Drawable target;
        private final Pixmap pixmap;
        private final Display display;
        private final short x, y;
        private final long arrival;
        private final Consumer<Mode> complete;
        private final Runnable idle;
        private long revision;
        private boolean copied;
        private GPUImage.DisplayLease lease;
        private ScheduledFuture<?> timeout;

        Frame(Drawable target, Pixmap pixmap, Display display, short x, short y, long arrival,
              Consumer<Mode> complete, Runnable idle) {
            this.target = target;
            this.pixmap = pixmap;
            this.display = display;
            this.x = x;
            this.y = y;
            this.arrival = arrival;
            this.complete = complete;
            this.idle = idle;
            revision = target.getRevision();
            if (!target.retainPixels()) throw new IllegalStateException("Removed Present target");
            if (!pixmap.drawable.retainPixels()) {
                target.releasePixels();
                throw new IllegalStateException("Removed Present pixmap");
            }
            pixmap.beginPresent();
        }

        void submit(boolean whole) {
            if (whole && display != null && display.isSurfaceActive()
                    && target.canPresentDirect(pixmap.drawable, x, y)) {
                awaitAdoption();
            } else {
                COPIES.execute(this::copy);
            }
        }

        void skip() { decide(Mode.SKIP); }

        private void awaitAdoption() {
            synchronized (pending) {
                if (display != null && display.isSurfaceActive()) {
                    pending.add(this);
                    // A lost Surface may never service another requestRender().
                    timeout = RETIRE.schedule(() -> {
                        synchronized (pending) {
                            if (!pending.remove(this)) return;
                        }
                        skip();
                    }, 250, TimeUnit.MILLISECONDS);
                    display.requestPresentation();
                    return;
                }
            }
            if (copied) skip();
            else COPIES.execute(this::copy);
        }

        private void copy() {
            try {
                if (target.isRemoved() || revision != target.getRevision()) {
                    skip();
                    return;
                }
                metrics.fallback();
                ensureBacking(target);
                copied = target.presentFrom(pixmap.drawable, x, y, revision, metrics);
                if (copied) {
                    revision++;
                    awaitAdoption();
                } else skip();
            } catch (RuntimeException failure) {
                XServerTelemetry.logFirst("Present-copy", failure.toString(), 4);
                skip();
            }
        }

        private void adopt() {
            if (target.isRemoved() || target.getRevision() != revision) {
                skip();
                return;
            }
            if (copied) {
                synchronized (target.renderLock) {
                    boolean current = !target.isRemoved() && target.getRevision() == revision
                        && display.isSurfaceActive();
                    Texture backing = target.getTexture();
                    if (current && backing instanceof GPUImage) {
                        GPUImage expected = ((GPUImage)backing).getFrontBuffer();
                        Texture resolved = target.resolveDisplayTextureOnGlThread();
                        current = resolved != null && (!(resolved instanceof GPUImage) || resolved == expected);
                    }
                    decide(current ? Mode.COPY : Mode.SKIP);
                }
                return;
            }
            GPUImage image = (GPUImage)pixmap.drawable.getTexture();
            image.setPresentationMetrics(metrics);
            try {
                synchronized (target.renderLock) {
                    if (display.isSurfaceActive()) {
                        lease = target.adoptDirect(image, revision, () -> RETIRE.execute(this::retire));
                        if (lease != null) {
                            live.add(this);
                            decide(Mode.FLIP);
                            // A UI detach can race this GL callback after the active check.
                            if (!display.isSurfaceActive()) detach();
                            return;
                        }
                    }
                }
            } catch (RuntimeException failure) {
                XServerTelemetry.logFirst("Present-bind", failure.toString(), 4);
            }
            COPIES.execute(this::copy);
        }

        private void decide(Mode mode) {
            long decided = System.nanoTime();
            EVENTS.execute(() -> {
                try {
                    complete.accept(mode);
                } finally {
                    target.releasePixels();
                    if (mode != Mode.FLIP) returnPixmap();
                    String summary = metrics.completed(mode != Mode.SKIP, mode == Mode.FLIP, decided - arrival);
                    if (summary != null) XServerTelemetry.log("Present", summary);
                }
            });
        }

        private void returnPixmap() {
            pixmap.drawable.releasePixels();
            pixmap.finishPresent(idle);
        }

        private void detach() {
            COPIES.execute(() -> {
                if (target.detachDisplay(lease) && display.isSurfaceActive()) display.requestPresentation();
            });
        }

        private void retire() {
            if (lease.tryRelease(1_000_000L)) {
                if (live.remove(this)) EVENTS.execute(this::returnPixmap);
            } else if (lease.needsGlFinish()) {
                // The original generation is still active. Never glFinish a replacement.
                display.queuePresentationEvent(() -> {
                    if (lease.finishOnGlThread()) RETIRE.execute(this::retire);
                    else XServerTelemetry.logFirst("Present-fence",
                        "Awaiting original GL context after wait error, pixmap=" + pixmap.id, 3);
                });
            } else {
                RETIRE.schedule(this::retire, 2, TimeUnit.MILLISECONDS);
            }
        }
    }

    private ArrayList<Frame> take(Display display) {
        synchronized (pending) {
            if (pending.isEmpty()) return null;
            ArrayList<Frame> batch = new ArrayList<>();
            for (Frame frame : pending) {
                if (frame.display == display) {
                    frame.timeout.cancel(false);
                    batch.add(frame);
                }
            }
            pending.removeAll(batch);
            return batch;
        }
    }

    void onGlFrame(Display display) {
        ArrayList<Frame> batch = take(display);
        if (batch != null) for (Frame frame : batch) frame.adopt();
    }

    void bindingFailed(Drawable target) {
        for (Frame frame : live) {
            if (frame.target == target && !frame.lease.isRetired()) {
                COPIES.execute(() -> {
                    if (frame.lease.isRetired()) return;
                    metrics.fallback();
                    ensureBacking(target);
                    if (target.detachDisplay(frame.lease)) frame.display.requestPresentation();
                });
            }
        }
    }

    // A queued GL recovery can be discarded with the old GL thread. The fence worker
    // owns retirement, including the final release when that context is gone.
    void retryFaultedRetirements() {
        if (live.isEmpty()) return;
        RETIRE.execute(() -> {
            for (Frame frame : live) {
                if (frame.lease.needsGlFinish()) frame.retire();
            }
        });
    }

    void onDetach(Display display) {
        ArrayList<Frame> batch = take(display);
        if (batch != null) for (Frame frame : batch) frame.skip();
        // Queue the drain before the copy worker retires the displayed frames, while the
        // original EGL context is still current. Never wait on GL from the UI thread.
        display.queuePresentationEvent(() -> {
            for (Frame frame : live) {
                if (frame.display != display) continue;
                frame.lease.finishOnGlThread();
                if (frame.lease.isRetired()) RETIRE.execute(frame::retire);
            }
        });
        for (Frame frame : live) {
            if (frame.display == display) frame.detach();
        }
    }

    void ensureBacking(Drawable content) {
        if (!GPUImage.isSupported() || content.isRemoved() || !content.canUpgradeToGpuTexture()) return;
        GPUImage upgraded = new DoubleBufferedGPUImage(content.width, content.height);
        if (!upgraded.isValid()) {
            upgraded.destroy();
            upgraded = new GPUImage(content.width, content.height);
        }
        upgraded.setPresentationMetrics(metrics);
        Texture old;
        synchronized (content.renderLock) {
            old = content.getTexture();
            if (content.isRemoved() || !content.canUpgradeToGpuTexture() || !upgraded.isValid()
                    || !content.upgradeToGpuTexture(upgraded)) {
                upgraded.destroy();
                return;
            }
        }
        if (old != null) old.destroy();
    }
}
