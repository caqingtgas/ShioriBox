package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.core.XServerTelemetry
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.XKeycode
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class RunningVnSession(val resources: WineSessionResources) : ActiveVnSession {
    override val sessionId get() = resources.sessionId
    private val shortId get() = resources.shortId
    private val request get() = resources.request
    private val xServer get() = resources.xServer
    private val surfaceHost get() = resources.surfaceHost
    private val wineScope get() = resources.wineScope
    private val launchStartNanos get() = resources.launchStartNanos
    private val logsDir get() = resources.logsDir
    val terminalReason = AtomicReference<String?>(null)
    val hangSnapshot = AtomicReference<String?>(null)
    val lastX11WindowTree = AtomicReference<String?>(null)
    val lastCanvasSnapshot = AtomicReference<CanvasFrameSnapshot?>(null)
    val cachedX11WindowTree = AtomicReference<String?>(null)
    val cachedCanvasSnapshot = AtomicReference<CanvasFrameSnapshot?>(null)
    val cachedCanvasCapturedAtNanos = AtomicLong(0L)
    val preExitCanvasSnapshot = AtomicReference<CanvasFrameSnapshot?>(null)
    val sessionClosed = AtomicBoolean(false)
    val stopClaimed = AtomicBoolean(false)
    val stopRequested = AtomicBoolean(false)
    private val mouseTap = SessionTap()
    private val keyTap = SessionTap()

    fun closeInput() {
        sessionClosed.set(true)
        runCatching { mouseTap.close() }
        runCatching { keyTap.close() }
    }

    fun updateCachedCanvasSnapshot(candidate: CanvasFrameSnapshot?) {
        if (candidate == null || candidate.jpegBytes?.isNotEmpty() != true) return
        val prev = cachedCanvasSnapshot.get()
        val prevIsValidGl = prev != null && prev.source == "gl" && prev.jpegBytes?.isNotEmpty() == true
        if (prevIsValidGl && candidate.source != "gl") return
        cachedCanvasSnapshot.set(candidate)
        cachedCanvasCapturedAtNanos.set(System.nanoTime())
    }

    fun captureExit(userStop: Boolean, exitCode: Int?, durationMs: Long) {
        if (!request.verboseDiagnostics) return
        // Snapshot before touching the client. Hang X-Ray has priority over GPU capture.
        if (userStop) {
            val captured = runCatching { wineScope.captureLiveThreadSnapshot() }.getOrNull()
            if (!captured.isNullOrBlank()) {
                hangSnapshot.set(captured)
                XServerTelemetry.logForSession(shortId, "HangXRay", "\n$captured")
            }
        }
        val tree = runCatching { xServer.dumpWindowTreeAndFocusBounded(150L) }.getOrNull()
            ?.takeIf { it.isNotBlank() && !it.startsWith("# x11_window_tree_timeout") }
            ?: cachedX11WindowTree.get()
        if (!tree.isNullOrBlank()) {
            lastX11WindowTree.compareAndSet(null, tree)
            XServerTelemetry.logForSession(shortId, "X11Tree", "\n$tree")
        }
        val preExit = preExitCanvasSnapshot.get()?.takeIf { it.jpegBytes?.isNotEmpty() == true }
        val chosenCanvas = if (preExit != null) {
            preExit
        } else {
            val liveCanvas = runBoundedCanvasCapture(260L) {
                surfaceHost.captureCanvasSnapshot(640, 240L)
            }
            val cached = cachedCanvasSnapshot.get()
            when {
                liveCanvas?.jpegBytes?.isNotEmpty() == true -> liveCanvas
                cached?.jpegBytes?.isNotEmpty() == true -> cached.copy(
                    error = listOfNotNull(liveCanvas?.error, "cached_at_heartbeat").joinToString("; "),
                )
                liveCanvas != null -> liveCanvas
                userStop -> null
                else -> CanvasFrameSnapshot(null, 0, 0, "none", -1f, -1f, 0L, "process_exited_before_capture")
            }
        }
        if (chosenCanvas != null) {
            lastCanvasSnapshot.compareAndSet(null, chosenCanvas)
            XServerTelemetry.logForSession(
                shortId,
                "CanvasSnap",
                "source=${chosenCanvas.source} size=${chosenCanvas.width}x${chosenCanvas.height} " +
                    "blackRatio=${"%.3f".format(Locale.ROOT, chosenCanvas.blackRatio)} " +
                    "meanLuma=${"%.1f".format(Locale.ROOT, chosenCanvas.meanLuma)} " +
                    "captureMs=${chosenCanvas.captureMs} err=${chosenCanvas.error ?: "none"}",
            )
        }
        if (hangSnapshot.get() == null) {
            val liveThreads = runCatching {
                wineScope.captureLiveThreadSnapshot(sampleDeltaMs = 0L)
            }.getOrNull().orEmpty()
            val recordedThreads = liveThreads.ifBlank {
                "# no live wine processes at natural exit (exitCode=$exitCode durationMs=$durationMs)"
            }
            hangSnapshot.compareAndSet(null, recordedThreads)
        }
    }

    override fun sendMouseClick(x: Int, y: Int, rightButton: Boolean) {
        val btn = if (rightButton) Pointer.Button.BUTTON_RIGHT else Pointer.Button.BUTTON_LEFT
        mouseTap.start(
            press = {
                xServer.injectPointerMove(x, y)
                xServer.injectPointerButtonPress(btn)
            },
            release = { xServer.injectPointerButtonRelease(btn) },
        )
    }

    override fun sendMouseScroll(up: Boolean) {
        if (sessionClosed.get()) return
        val btn = if (up) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
        xServer.injectPointerButtonPress(btn)
        xServer.injectPointerButtonRelease(btn)
    }

    override fun setCtrlHeld(held: Boolean) {
        if (sessionClosed.get()) return
        if (held) xServer.injectKeyPress(XKeycode.KEY_CTRL_L)
        else xServer.injectKeyRelease(XKeycode.KEY_CTRL_L)
    }

    override fun sendUnicodeText(text: String): Boolean =
        !sessionClosed.get() && !stopClaimed.get() && xServer.sendUnicodeText(text)

    override fun sendKeyTap(xKeySym: Int) {
        val keycode = when (xKeySym) {
            android.view.KeyEvent.KEYCODE_SPACE -> XKeycode.KEY_SPACE
            android.view.KeyEvent.KEYCODE_ENTER -> XKeycode.KEY_ENTER
            android.view.KeyEvent.KEYCODE_ESCAPE -> XKeycode.KEY_ESC
            else -> XKeycode.KEY_SPACE
        }
        keyTap.start(
            press = { xServer.injectKeyPress(keycode) },
            release = { xServer.injectKeyRelease(keycode) },
        )
    }

    override fun stopGracefully(reason: String) {
        if (terminalReason.get() != null || !stopClaimed.compareAndSet(false, true)) return
        try {
            captureExit(true, null, msSince(launchStartNanos.get()))
        } catch (error: Throwable) {
            LauncherLogger.error(logsDir, "HangXRay", "Pre-stop snapshot failed", error)
        } finally {
            terminalReason.compareAndSet(null, reason)
            closeInput()
            stopRequested.set(true)
        }
        // The monitor owns process teardown. A cold stop must reach wineserver before any client sweep.
        LauncherLogger.info(logsDir, "Session", "stopGracefully session=$shortId reason=$reason")
        XServerTelemetry.logForSession(shortId, "Session", "stopGracefully session=$shortId reason=$reason")
    }

    override fun prepareExitCanvasBeforeSurfaceDetach(timeoutMs: Long) {
        if (sessionClosed.get() || !request.verboseDiagnostics || preExitCanvasSnapshot.get() != null) return
        val cached = cachedCanvasSnapshot.get()
        if (shouldReuseRecentGlCanvas(cached, cachedCanvasCapturedAtNanos.get(), System.nanoTime())) {
            preExitCanvasSnapshot.compareAndSet(null, cached)
            return
        }
        val budgetMs = timeoutMs.coerceIn(30L, 150L)
        val innerBudgetMs = (budgetMs - 10L).coerceIn(30L, 140L)
        val snap = runBoundedCanvasCapture(budgetMs) {
            surfaceHost.captureCanvasSnapshot(640, innerBudgetMs)
        }
        if (snap?.jpegBytes?.isNotEmpty() == true) {
            preExitCanvasSnapshot.compareAndSet(null, snap)
        }
    }

    override fun captureLiveSnapshotReadOnly(includeCanvas: Boolean): LiveSessionSnapshot? {
        if (sessionClosed.get()) return null
        val started = launchStartNanos.get()
        val elapsedMs = if (started != 0L) msSince(started) else 0L
        val x11Tree = runCatching { xServer.dumpWindowTreeAndFocusBounded(200L) }.getOrDefault("")
        val threads = runCatching { wineScope.captureLiveThreadSnapshot(sampleDeltaMs = 80L) }.getOrDefault("")
        val canvas = if (includeCanvas) {
            runBoundedCanvasCapture(420L) {
                surfaceHost.captureCanvasSnapshot(640, 400L)
            }
        } else null
        return LiveSessionSnapshot(
            sessionId = sessionId,
            capturedAtEpochMs = System.currentTimeMillis(),
            durationMs = elapsedMs,
            x11WindowTree = x11Tree,
            threadSnapshot = threads,
            canvasSnapshot = canvas,
        )
    }

    companion object {
        private const val SESSION_TAP_HOLD_MS = 50L
        private val inFlightCanvasCaptures = AtomicInteger(0)
        private const val MAX_INFLIGHT_CANVAS_CAPTURES = 2
        private val sessionTapExecutor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "shioribox-input-release").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        /**
         * Hard caller-side deadline wrapper around [VnDisplaySurfaceHost.captureCanvasSnapshot] so
         * even an uninterruptible monitor lock (e.g. `Drawable.renderLock`) or slow JPEG compression
         * can NEVER delay session teardown, HangXRay, or starting the next game.
         */
        internal fun runBoundedCanvasCapture(
            totalTimeoutMs: Long,
            capture: () -> CanvasFrameSnapshot?,
        ): CanvasFrameSnapshot? {
            val budgetMs = totalTimeoutMs.coerceIn(30L, 500L)
            if (inFlightCanvasCaptures.incrementAndGet() > MAX_INFLIGHT_CANVAS_CAPTURES) {
                inFlightCanvasCaptures.decrementAndGet()
                return CanvasFrameSnapshot(
                    jpegBytes = null,
                    width = 0,
                    height = 0,
                    source = "timeout",
                    blackRatio = -1f,
                    meanLuma = -1f,
                    captureMs = 0L,
                    error = "capture_worker_busy",
                )
            }
            val startNs = System.nanoTime()
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<CanvasFrameSnapshot?>(null)
            val worker = Thread({
                try {
                    resultRef.set(runCatching(capture).getOrNull())
                } finally {
                    latch.countDown()
                    inFlightCanvasCaptures.decrementAndGet()
                }
            }, "shioribox-canvas-snap").apply { isDaemon = true }
            worker.start()
            val completed = try {
                latch.await(budgetMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!completed) {
                worker.interrupt()
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
                return CanvasFrameSnapshot(
                    jpegBytes = null,
                    width = 0,
                    height = 0,
                    source = "timeout",
                    blackRatio = -1f,
                    meanLuma = -1f,
                    captureMs = elapsed,
                    error = "capture_caller_timeout",
                )
            }
            return resultRef.get()
        }

        internal fun shouldReuseRecentGlCanvas(
            snapshot: CanvasFrameSnapshot?,
            capturedAtNanos: Long,
            nowNanos: Long,
            maxAgeMs: Long = 3_000L,
        ): Boolean {
            if (snapshot == null || snapshot.source != "gl" || snapshot.jpegBytes?.isNotEmpty() != true) return false
            if (capturedAtNanos <= 0L || maxAgeMs < 0L) return false
            val ageNanos = nowNanos - capturedAtNanos
            if (ageNanos < 0L) return false
            return TimeUnit.NANOSECONDS.toMillis(ageNanos) in 0L..maxAgeMs
        }

    }

    private class SessionTap {
        private var heldRelease: Runnable? = null
        private var future: ScheduledFuture<*>? = null
        private var closed = false

        @Synchronized
        fun start(press: () -> Unit, release: () -> Unit) {
            if (closed) return
            releaseHeld()
            press()
            val callback = Runnable { release() }
            heldRelease = callback
            future = sessionTapExecutor.schedule({
                synchronized(this) {
                    if (heldRelease === callback) releaseHeld()
                }
            }, SESSION_TAP_HOLD_MS, TimeUnit.MILLISECONDS)
        }

        @Synchronized
        fun close() {
            closed = true
            releaseHeld()
        }

        private fun releaseHeld() {
            future?.cancel(false)
            future = null
            val release = heldRelease
            heldRelease = null
            release?.run()
        }
    }
}
