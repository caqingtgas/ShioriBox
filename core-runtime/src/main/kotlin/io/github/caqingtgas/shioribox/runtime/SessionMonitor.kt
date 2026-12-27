package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.core.XServerTelemetry
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.doctor.CrashContext
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class LauncherHandoff(private val quietNanos: Long = TimeUnit.MILLISECONDS.toNanos(650)) {
    private var quietSince: Long? = null

    fun shouldWait(nowNanos: Long, launcherExitCode: Int, stopRequested: Boolean, hasGame: Boolean): Boolean {
        if (launcherExitCode != 0 || stopRequested) return false
        if (hasGame) {
            quietSince = null
            return true
        }
        val quietStart = quietSince ?: nowNanos.also { quietSince = it }
        return nowNanos - quietStart < quietNanos
    }
}

/** Wine's child exit status cannot be obtained from the launcher Process. Keep observations separate. */
internal class GameBodyObservation(private val expected: Boolean) {
    var seen = false
        private set
    var disappeared = false
        private set
    private var lastState = WineStopState.UNCONFIRMED
    private var fatal = false

    fun record(state: WineStopState) {
        lastState = state
        if (state == WineStopState.RUNNING) {
            seen = true
            disappeared = false
        } else if (seen && state == WineStopState.STOPPED) disappeared = true
    }

    fun output(line: String) {
        if (!fatal && (line.contains("Unhandled exception", true) || line.contains("Unhandled page fault", true) ||
                line.contains("segmentation fault", true) || line.contains("err:module:import_dll", true) ||
                line.contains("0x80000100", true))) fatal = true
    }

    fun sessionExit(launcher: Int?, stopped: Boolean, windowSeen: Boolean, durationMs: Long): Int {
        if (launcher == null) return -1
        if (stopped || launcher != 0 || (!expected && !seen)) return launcher
        // A successful launcher only attests to the handoff. -1 means no successful game run observed.
        if (fatal || !seen || !windowSeen || (disappeared && durationMs < 15_000L)) return -1
        return 0
    }

    fun summary() = "crossProcess=$expected gameBodySeen=$seen gameBodyDisappeared=$disappeared " +
        "gameBodyState=$lastState fatalOutput=$fatal"
}

internal class SessionMonitor(
    private val session: RunningVnSession,
    private val prepared: PreparedRuntimeLaunch,
    private val prepareMs: Long,
    private val onLogLine: (String) -> Unit,
    private val onFinished: (VnSessionOutcome) -> Unit,
) : Runnable {
    private val resources = session.resources
    private val request = resources.request
    private val sessionId = resources.sessionId
    private val shortId = resources.shortId
    private val logsDir = resources.logsDir
    private val logFile = resources.logFile
    private val plan = prepared.plan
    private val container = resources.container
    private val winePrefixDir = container.winePrefix
    private val imageFsRootFile = container.imageFsRoot
    private val process = resources.process
    private val wineScope = resources.wineScope
    private val xServer = resources.xServer
    private val firstStdoutMs = resources.firstStdoutMs
    private val firstWindowMapMs = resources.firstWindowMapMs
    private val launchStartNanos = resources.launchStartNanos
    private val registryToolLaunch = GameDirectoryScanner.isRegistryHelper(request.executableFile)
    private val crossProcess = GameDirectoryScanner.isCrossProcessLauncher(request.executableFile, request.gameDir)
    private val body = GameBodyObservation(crossProcess)
    private val handoff = LauncherHandoff()
    private val finished = AtomicBoolean()
    private var launcherExitCode: Int? = null
    private var nextGameProbe = Long.MIN_VALUE
    private var gameStillActive = false
    private var forceCold = false
    private var nextHeartbeatIdx = 0
    private var postFirstWindowSnapshotDone = false
    private var nextPeriodicMs = 120_000L
    private var heartbeats = 0
    private var visibleSamples = 0
    private var maxMappedWindows = 0
    private val logSnippet = StringBuilder()
    private data class CapturedLine(val atMillis: Long, val text: String)
    private val lines = LinkedBlockingQueue<CapturedLine>(4_096)
    private val inputDone = AtomicBoolean(false)
    private val captureClosed = AtomicBoolean(false)
    private val drainRequested = AtomicBoolean(false)
    private val captureError = AtomicReference<Throwable?>(null)
    private val readerThread = Thread(::readPipe, "shioribox-output-${sessionId.take(6)}").apply { isDaemon = true }

    override fun run() {
        try {
            readerThread.start()
            logFile.bufferedWriter(bufferSize = 65_536).use { writer ->
                writeHeader(writer)
                observe(writer)
            }
        } catch (error: Throwable) {
            forceCold = true
            addToSnippet("ShioriBox launcher error: ${error.message}")
            LauncherLogger.error(logsDir, "Monitor", "Session $shortId log capture failed: ${error.message}", error)
        } finally {
            finishOnce()
        }
    }

    private fun readPipe() {
        try {
            // A retained Windows service may keep the game's stdout write end open. Read only
            // available bytes so the reader can leave without waiting for that service's EOF.
            process.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                val partial = ByteArrayOutputStream()
                var previousCr = false
                var idleAfterExit = 0L
                fun emitLine() {
                    val record = CapturedLine(System.currentTimeMillis(), partial.toString("UTF-8"))
                    partial.reset()
                    while (!captureClosed.get() && !lines.offer(record, 100, TimeUnit.MILLISECONDS)) Unit
                }
                while (!captureClosed.get()) {
                    val available = input.available()
                    if (available <= 0) {
                        if (drainRequested.get()) {
                            if (idleAfterExit == 0L) idleAfterExit = System.nanoTime()
                            if (msSince(idleAfterExit) >= 200L) break
                        }
                        Thread.sleep(10)
                        continue
                    }
                    val n = input.read(buffer, 0, minOf(buffer.size, available))
                    if (n < 0) break
                    if (n == 0) continue
                    idleAfterExit = 0L
                    firstStdoutMs.compareAndSet(-1L, msSince(launchStartNanos.get()))
                    for (i in 0 until n) {
                        when (val byte = buffer[i].toInt()) {
                            '\r'.code -> {
                                emitLine()
                                previousCr = true
                            }
                            '\n'.code -> {
                                if (!previousCr) emitLine()
                                previousCr = false
                            }
                            else -> {
                                partial.write(byte)
                                    if (partial.size() >= 64 * 1024) emitLine()
                                previousCr = false
                            }
                        }
                    }
                }
                if (partial.size() > 0) emitLine()
            }
        } catch (t: Throwable) {
            if (!captureClosed.get()) captureError.set(t)
        } finally {
            inputDone.set(true)
        }
    }

    private fun writeHeader(writer: BufferedWriter) {
        val healthLine = "# Health: kernel32=${File(winePrefixDir, "drive_c/windows/system32/kernel32.dll").exists()} " +
            "fexArm64=${File(winePrefixDir, "drive_c/windows/system32/libarm64ecfex.dll").isFile} " +
            "fexWow=${File(winePrefixDir, "drive_c/windows/system32/libwow64fex.dll").isFile} " +
            "wow64=${File(winePrefixDir, "drive_c/windows/system32/wow64.dll").exists()} " +
            "syswow64K32=${File(winePrefixDir, "drive_c/windows/syswow64/kernel32.dll").exists()} " +
            "sys32Dxgi=${describeDll(File(winePrefixDir, "drive_c/windows/system32/dxgi.dll"))} " +
            "sys32D3d11=${describeDll(File(winePrefixDir, "drive_c/windows/system32/d3d11.dll"))} " +
            "sys32D3d9=${describeDll(File(winePrefixDir, "drive_c/windows/system32/d3d9.dll"))} " +
            "syswowDxgi=${describeDll(File(winePrefixDir, "drive_c/windows/syswow64/dxgi.dll"))} " +
            "syswowD3d11=${describeDll(File(winePrefixDir, "drive_c/windows/syswow64/d3d11.dll"))} " +
            "syswowD3d9=${describeDll(File(winePrefixDir, "drive_c/windows/syswow64/d3d9.dll"))} " +
            "libGL=${File(imageFsRootFile, "usr/lib/libGL.so.1.5.0").isFile} " +
            "vkWrapper=${File(imageFsRootFile, "usr/lib/libvulkan_wrapper.so").isFile}"
        writer.write("# ShioriBox Session $sessionId | ${request.gameTitle}\n")
        writer.write("# Command=${plan.command.joinToString(" ")}\n")
        writer.write("# WorkDir=${plan.workingDir.absolutePath}\n")
        writer.write("# StorageMode=${prepared.storageMode}\n")
        writer.write("# Locale=${plan.effectiveLocale.unixLocale} Overrides=${plan.wineDllOverrides}\n")
        writer.write("$healthLine\n")
        writer.write("# Runtime=${plan.effectiveWineRuntime} Driver=${plan.effectiveVulkanDriver} Prefix=${plan.effectivePrefixDir}\n")
        if (prepared.unsetEnv.isNotEmpty()) writer.write("# UnsetEnv=${prepared.unsetEnv.sorted()}\n")
        prepared.box64NoDynarecHeader?.let { writer.write("$it\n") }
        if (request.verboseDiagnostics) {
            writer.write("# --- Environment (${plan.environment.size} vars) ---\n")
            plan.environment.toSortedMap().forEach { (k, v) ->
                writer.write("# ENV $k=$v\n")
            }
            val dirListing = runCatching {
                plan.workingDir.listFiles()
                    ?.sortedBy { it.name.lowercase() }
                    ?.take(60)
                    ?.joinToString(", ") { f ->
                        if (f.isDirectory) "${f.name}/" else "${f.name}(${f.length()}B)"
                    }
                    .orEmpty()
            }.getOrDefault("")
            writer.write("# --- WorkDir Files ---\n# $dirListing\n")
            writer.write("# --- Process Output ---\n")
        }
        // Flush header immediately so diagnostic bundles NEVER miss a launched session
        writer.flush()
    }

    private fun observe(writer: BufferedWriter) {
        val lineTimeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        var lastFlushMs = System.currentTimeMillis()
        var linesSinceFlush = 0
        var callbackErrorLogged = false
        var finishedStreamWhileAliveAt = 0L
        var logDrainDeadline = Long.MAX_VALUE
        while (true) {
            val record = lines.poll(100, TimeUnit.MILLISECONDS)
            if (record != null) {
                writer.write("[${lineTimeFmt.format(Date(record.atMillis))}] ${record.text}")
                writer.newLine()
                linesSinceFlush++
                addToSnippet(record.text)
                body.output(record.text)
                runCatching { onLogLine(record.text) }.onFailure {
                    if (!callbackErrorLogged) {
                        callbackErrorLogged = true
                        LauncherLogger.error(logsDir, "Monitor", "Session $shortId log callback failed", it)
                    }
                }
            }
            val nowMs = System.currentTimeMillis()
            if (linesSinceFlush >= 128 || (linesSinceFlush > 0 && nowMs - lastFlushMs >= 250L)) {
                writer.flush()
                lastFlushMs = nowMs
                linesSinceFlush = 0
            }

            val now = System.nanoTime()
            if (drainRequested.get()) {
                if ((inputDone.get() && lines.isEmpty()) || now >= logDrainDeadline) break
                continue
            }
            if (session.stopClaimed.get() && !session.stopRequested.get()) continue
            val stopping = session.stopRequested.get()
            if (request.verboseDiagnostics && !stopping) heartbeatIfDue()
            val alive = process.isAlive
            if (!alive && launcherExitCode == null) {
                launcherExitCode = process.exitValue()
                nextGameProbe = Long.MIN_VALUE
            }
            if (crossProcess && alive && !stopping && now >= nextGameProbe) {
                body.record(wineScope.gameBodyState(request.executableFile))
                nextGameProbe = now + TimeUnit.MILLISECONDS.toNanos(350)
            }
            if (!stopping && alive) {
                if (!inputDone.get()) continue
                if (finishedStreamWhileAliveAt == 0L) finishedStreamWhileAliveAt = now
                if (msSince(finishedStreamWhileAliveAt) < 2_000L || probeGame(now)) continue
                LauncherLogger.info(logsDir, "Monitor", "Session $shortId still alive 2s after stdout closed")
                forceCold = true
            } else if (!stopping && launcherExitCode == 0 && handoff.shouldWait(now, 0, false, probeGame(now))) {
                continue
            }
            // Allow a short tail without waiting for an inherited pipe held by persistent services.
            drainRequested.set(true)
            logDrainDeadline = now + TimeUnit.SECONDS.toNanos(2)
        }
    }

    private fun probeGame(nowNanos: Long): Boolean {
        if (nowNanos >= nextGameProbe) {
            val clients = wineScope.observeClients(request.executableFile)
            body.record(clients.body)
            gameStillActive = clients.game == WineStopState.RUNNING || hasVisibleGameWindow(xServer)
            nextGameProbe = nowNanos + TimeUnit.MILLISECONDS.toNanos(150)
        }
        return gameStillActive
    }

    private fun heartbeatIfDue() {
        val elapsed = msSince(launchStartNanos.get())
        val window = resources.firstVisibleGameWindowNanos.get()
        if (!postFirstWindowSnapshotDone && window != 0L && msSince(window) >= 2_000L) {
            postFirstWindowSnapshotDone = true
            heartbeat("firstWin+2s", elapsed, true)
        }
        val milestone = HEARTBEAT_MILESTONES_MS.getOrNull(nextHeartbeatIdx)
        if (milestone != null && elapsed >= milestone) {
            nextHeartbeatIdx++
            heartbeat("${milestone / 1000}s", elapsed, milestone >= 15_000L)
        } else if (elapsed >= nextPeriodicMs) {
            nextPeriodicMs = elapsed + 60_000L
            heartbeat("${elapsed / 1000}s", elapsed, false)
        }
    }

    private fun heartbeat(label: String, elapsed: Long, capture: Boolean) {
        val (focus, mapped) = readX11HeartbeatSummary(xServer)
        val visible = runCatching { hasVisibleGameWindowBounded(xServer, 80L) }.getOrDefault(false)
        heartbeats++
        if (visible) visibleSamples++
        maxMappedWindows = maxOf(mapped, maxMappedWindows)
        val summary = "session=$shortId t=$label elapsedMs=$elapsed procAlive=${process.isAlive} " +
            "firstStdoutMs=${firstStdoutMs.get()} firstWindowMapMs=${firstWindowMapMs.get()} " +
            "hasVisibleGame=$visible focusWinId=$focus mappedWindows=$mapped ${wineScope.activitySummary()}"
        XServerTelemetry.logForSession(shortId, "Heartbeat", summary)
        LauncherLogger.info(logsDir, "Heartbeat", summary)
        if (capture && visible) {
            runCatching { xServer.dumpWindowTreeAndFocusBounded(80L) }.getOrNull()
                ?.takeIf { it.isNotBlank() && !it.startsWith("# x11_window_tree_timeout") }
                ?.let { session.cachedX11WindowTree.set(it) }
            session.updateCachedCanvasSnapshot(RunningVnSession.runBoundedCanvasCapture(220L) {
                resources.surfaceHost.captureCanvasSnapshot(640, 200L)
            })
        }
    }

    private fun addToSnippet(line: String) {
        if (logSnippet.length < 65_536) logSnippet.append(line.take(65_536 - logSnippet.length)).append('\n')
    }

    /** A small, non-inline finalization path shared by normal exit, user stop and monitor failure. */
    private fun finishOnce() {
        if (!finished.compareAndSet(false, true)) return
        captureClosed.set(true)
        readerThread.interrupt()
        session.terminalReason.compareAndSet(null, "PROCESS_EXITED")
        val reason = session.terminalReason.get() ?: "PROCESS_EXITED"
        val userStopped = session.stopRequested.get()
        val durationMs = msSince(launchStartNanos.get())
        if (!process.isAlive && launcherExitCode == null) launcherExitCode = process.exitValue()
        val exit = body.sessionExit(launcherExitCode, userStopped, firstWindowMapMs.get() >= 0, durationMs)
        if (!userStopped) runCatching { session.captureExit(false, exit, durationMs) }.onFailure {
            LauncherLogger.error(logsDir, "Monitor", "Exit snapshot failed", it)
        }
        session.closeInput()
        val status = runCatching { resources.runtimeManager.getStatus() }.getOrNull()
        val generation = PrefixGeneration.current()
        captureError.get()?.takeUnless { userStopped }?.let {
            forceCold = true
            addToSnippet("ShioriBox launcher error: ${it.message}")
            LauncherLogger.error(logsDir, "Monitor", "Session $shortId output read failed: ${it.message}", it)
        }
        val rendererPresentSummary = runCatching {
            resources.xServer.renderer?.getPresentationMetricsSummary()?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (rendererPresentSummary != null) {
            XServerTelemetry.logForSession(shortId, "PresentMetrics", rendererPresentSummary)
        }
        val keep = shouldRetainWarmServer(forceCold, registryToolLaunch, userStopped, exit)
        val clean = resources.release(prepared.signature.takeIf { keep })
        if (!process.isAlive && launcherExitCode == null) launcherExitCode = process.exitValue()
        val observedExit = if (userStopped) launcherExitCode ?: exit else exit
        val finalExit = if (clean || observedExit != 0) observedExit else -1
        if (!clean) addToSnippet("Wine shutdown not confirmed; registry flush unverified")
        val summary = "launcherExitCode=$launcherExitCode ${body.summary()} cleanupConfirmed=$clean"
        writeFooter(reason, finalExit, durationMs, userStopped, summary)
        val findings = runCatching { diagnose(finalExit, durationMs, userStopped) }.getOrElse {
            LauncherLogger.error(logsDir, "Monitor", "Crash diagnosis failed for $shortId", it)
            emptyList()
        }
        val metrics = sessionMetrics(rendererPresentSummary)
        val outcome = VnSessionOutcome(
            sessionId = sessionId,
            exitCode = sessionResultCode(finalExit, userStopped, clean, findings),
            userStopped = userStopped,
            launcherExitCode = launcherExitCode,
            durationMs = durationMs,
            logFile = logFile.takeIf { it.isFile },
            rawLogSnippet = logSnippet.toString(),
            findings = findings,
            stopReason = reason,
            lastCanvasSnapshot = session.lastCanvasSnapshot.get(),
            lastX11WindowTree = session.lastX11WindowTree.get(),
            lastThreadSnapshot = session.hangSnapshot.get(),
            runtimeStatusAtExit = status,
            prefixGenerationAtExit = generation,
            effectivePrefixDir = plan.effectivePrefixDir,
            presentationMetricsSummary = metrics.first,
            audioMetricsSummary = metrics.second,
        )
        runCatching { onFinished(outcome) }.onFailure {
            LauncherLogger.error(logsDir, "Monitor", "Session $shortId finish callback failed", it)
        }
    }

    private fun writeFooter(finalReason: String, finalExit: Int, durationMs: Long, userStopped: Boolean, summary: String) {
        XServerTelemetry.logForSession(shortId, "Session",
            "Ended session=$shortId exitCode=$finalExit durationMs=$durationMs stopReason=$finalReason userStopped=$userStopped $summary")
        val timing = "# Timing: prepareMs=$prepareMs warmHit=${plan.warmServerReused} " +
            "firstStdoutMs=${firstStdoutMs.get()} firstWindowMapMs=${firstWindowMapMs.get()} durationMs=$durationMs $summary"
        LauncherLogger.info(
            logsDir,
            "Monitor",
            "Session $shortId ended: $summary exitCode=$finalExit durationMs=$durationMs stopReason=$finalReason userStopped=$userStopped",
        )
        LauncherLogger.info(logsDir, "Timing", "$shortId $timing")
        runCatching {
            val snapshotBlock = session.hangSnapshot.get()?.takeIf { it.isNotBlank() }?.let {
                "# --- Live Process/Thread Snapshot Before Exit ---\n" +
                    it.lineSequence().joinToString("\n") { line -> "# $line" } + "\n"
            }.orEmpty()
            logFile.appendText("${snapshotBlock}# --- Session Ended: stopReason=$finalReason userStopped=$userStopped exitCode=$finalExit durationMs=$durationMs ---\n$timing\n")
        }
    }

    /** Read only this session's bounded telemetry. The Present counter is sampled, never a frame-rate estimate. */
    private fun sessionMetrics(rendererPresentSummary: String? = null): Pair<String, String?> {
        val file = File(logsDir, XServerTelemetry.fileNameForSession(shortId))
        val (presentation, audio) = readSessionMetrics(file, rendererPresentSummary)
        val base = "heartbeats=$heartbeats visibleSamples=$visibleSamples maxMappedWindows=$maxMappedWindows " +
            "firstWindowMapMs=${firstWindowMapMs.get()}"
        return "$base $presentation" to audio
    }

    private fun diagnose(finalExit: Int, durationMs: Long, userStopped: Boolean): List<DiagnosticFinding> {
        val registryHelper = if (registryToolLaunch) null else {
            GameDirectoryScanner.findRegistryHelperName(plan.workingDir, request.gameDir.canonicalFile)
                ?.takeUnless { it.equals(request.executableFile.name, ignoreCase = true) }
        }
        return diagnoseLaunch(
            request = request,
            logText = buildString {
                append(logSnippet)
                if (logFile.isFile) append('\n').append(readLogTail(logFile))
                val wrapperLog = File(logsDir, "vulkan_wrapper_$shortId.log")
                if (wrapperLog.isFile) append('\n').append(readLogTail(wrapperLog))
                if (firstWindowMapMs.get() < 0L) append("\nNo X11 window was mapped\n")
            },
            context = CrashContext(
                exitCode = finalExit,
                runDurationMs = durationMs,
                activeLocale = plan.effectiveLocale,
                wineRuntime = if (container.useArm64Ec) WineRuntimeMode.ARM64EC_FEX else WineRuntimeMode.WOW64_BOX64,
                renderer = prepared.signature.effectiveRenderer,
                videoSafeMode = request.videoSafeMode,
                detectedDisabledHookDlls = request.disabledHookDlls.toList(),
                terminatedByUser = userStopped,
                detectedRegistryTool = registryHelper,
                isRegistryHelper = registryToolLaunch,
                lastCanvasBlackRatio = session.lastCanvasSnapshot.get()?.blackRatio,
            ),
        )
    }

    private fun hasVisibleGameWindow(xServer: XServer): Boolean =
        hasVisibleGameWindowBounded(xServer, timeoutMs = 150L)

    private fun hasVisibleGameWindowBounded(xServer: XServer, timeoutMs: Long): Boolean {
        data class Bounds(val x1: Int, val y1: Int, val x2: Int, val y2: Int)
        data class Descendant(val window: Window, val parentX: Int, val parentY: Int, val clip: Bounds)

        val lock = xServer.tryLock(timeoutMs, XServer.Lockable.WINDOW_MANAGER) ?: return false
        lock.use {
            val screen = Bounds(0, 0, xServer.screenInfo.width.toInt(), xServer.screenInfo.height.toInt())
            val pending = ArrayDeque<Descendant>()
            xServer.windowManager.rootWindow.children.forEach { pending.addLast(Descendant(it, 0, 0, screen)) }
            while (pending.isNotEmpty()) {
                val (window, parentX, parentY, clip) = pending.removeLast()
                if (!window.attributes.isMapped) continue
                val x = parentX + window.x
                val y = parentY + window.y
                val bounds = Bounds(maxOf(clip.x1, x), maxOf(clip.y1, y),
                    minOf(clip.x2, x + window.width), minOf(clip.y2, y + window.height))
                if (bounds.x2 <= bounds.x1 || bounds.y2 <= bounds.y1) continue
                val title = window.netWmName.ifBlank { window.name }
                if (window.isInputOutput && isVisibleGameWindow(window.className, title,
                        bounds.x2 - bounds.x1, bounds.y2 - bounds.y1)) return true
                // Wine's desktop window isn't a game; its mapped children can be.
                window.children.forEach { pending.addLast(Descendant(it, x, y, bounds)) }
            }
        }
        return false
    }

    private fun readX11HeartbeatSummary(xServer: XServer): Pair<Int, Int> {
        var focusWinId = 0
        var mappedWindows = 0
        runCatching {
            val lock = xServer.tryLock(80L, XServer.Lockable.WINDOW_MANAGER) ?: return -1 to -1
            lock.use {
                focusWinId = xServer.windowManager.focusWindowId
                val root = xServer.windowManager.rootWindow
                val stack = ArrayDeque<Window>()
                root.children.forEach { stack.addLast(it) }
                var visited = 0
                while (stack.isNotEmpty() && visited < 256) {
                    val win = stack.removeLast()
                    visited++
                    if (win.attributes.isMapped) mappedWindows++
                    win.children.forEach { stack.addLast(it) }
                }
            }
        }
        return focusWinId to mappedWindows
    }

    private fun readLogTail(file: File, limit: Int = 65_536): String = runCatching {
        java.io.RandomAccessFile(file, "r").use { input ->
            val size = minOf(limit.toLong(), input.length()).toInt()
            input.seek(input.length() - size)
            ByteArray(size).also(input::readFully).toString(Charsets.UTF_8)
        }
    }.getOrDefault("")

    private fun describeDll(file: File): String =
        "(exists=${file.exists()},size=${file.length()},symlink=${Files.isSymbolicLink(file.toPath())})"

    companion object {
        // Stopping Wine can yield a signal exit. Keep the launcher code in logs and telemetry.
        internal fun sessionResultCode(
            observed: Int, userStopped: Boolean, cleanupConfirmed: Boolean, findings: List<DiagnosticFinding>,
        ): Int = if (userStopped && cleanupConfirmed && findings.isEmpty()) 0 else observed

        internal fun diagnoseLaunch(request: VnLaunchRequest, logText: String, context: CrashContext) =
            CrashDoctorEngine.diagnose(logText, context.copy(
                mountVirtualCdRom = request.mountVirtualCdRom,
                launchTrack = request.launchTrack,
                hasWindowsExecutable = request.executableFile.isFile,
                webProbe = runCatching { WebGameDetector.probe(request.gameDir) }.getOrDefault(WebGameProbeResult()),
            ))

        internal fun readSessionMetrics(file: File, rendererSummary: String?): Pair<String, String?> {
            var present = 0L
            var lastSummary: String? = null
            fun record(summary: String) {
                val count = summary.substringAfter("present=", "").substringBefore(' ').toLongOrNull() ?: return
                if (count >= present) {
                    present = count
                    lastSummary = summary
                }
            }
            var connections = 0
            var disconnections = 0
            val clients = mutableListOf<String>()
            runCatching {
                if (file.isRegular()) file.forEachLine { line ->
                    when {
                        "[Present] presentPixmap #" in line -> present = maxOf(present,
                            line.substringAfter("presentPixmap #").substringBefore(' ').toLongOrNull() ?: 0)
                        "[Present] present=" in line -> record(line.substringAfter("[Present] "))
                        "[PresentMetrics] present=" in line -> record(line.substringAfter("[PresentMetrics] "))
                        "[ALSA] Client connected" in line -> connections++
                        "[ALSA] Client disconnected" in line -> disconnections++
                        "[ALSA] rate=" in line -> clients += line.substringAfter("[ALSA] ").trim()
                    }
                }
            }
            rendererSummary?.let(::record)
            val summary = lastSummary ?: rendererSummary?.takeIf { it.isNotBlank() }
            val presentation = "lastLoggedPresent=$present" + (summary?.let { " | $it" } ?: "")
            val audio = buildList {
                if (connections + disconnections > 0) add("connections=$connections disconnections=$disconnections")
                clients.forEachIndexed { i, stats -> add("client${i + 1}: $stats") }
            }
            return presentation to audio.takeIf { it.isNotEmpty() }?.joinToString(" | ")
        }

        internal fun shouldRetainWarmServer(
            forceCold: Boolean,
            isRegistryHelper: Boolean,
            userStopped: Boolean,
            exitCode: Int,
        ): Boolean = !forceCold && !isRegistryHelper && (userStopped || exitCode == 0)

        internal val HEARTBEAT_MILESTONES_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)

        internal fun isVisibleGameWindow(className: String, title: String, width: Int, height: Int): Boolean {
            if (width < 48 || height < 32) return false
            val windowClasses = className.lowercase(Locale.ROOT).split('\u0000', ' ', '\t', '\r', '\n')
            val shellClasses = setOf(
                "explorer.exe", "desktop", "progman", "workerw", "shell_traywnd", "shell_secondarytraywnd",
                "tabtip.exe", "rundll32.exe", "control.exe", "wineboot.exe", "msiexec.exe",
            )
            return windowClasses.none { it in shellClasses } &&
                !title.trim().endsWith("Wine desktop", ignoreCase = true)
        }

        internal fun isEligibleFirstWindow(
            window: Window,
            rootWindow: Window?,
            screenWidth: Int = Int.MAX_VALUE,
            screenHeight: Int = Int.MAX_VALUE,
        ): Boolean {
            if (window === rootWindow || !window.isInputOutput) return false
            if (window.attributes?.isMapped != true) return false
            val chain = ArrayList<Window>(8)
            var cursor: Window? = window
            var depth = 0
            while (cursor != null && cursor !== rootWindow && depth < 64) {
                if (cursor.attributes?.isMapped != true) return false
                chain.add(cursor)
                cursor = cursor.parent
                depth++
            }
            if (rootWindow != null && cursor !== rootWindow) return false
            var parentX = 0
            var parentY = 0
            var clipX1 = 0
            var clipY1 = 0
            var clipX2 = screenWidth.coerceAtLeast(0)
            var clipY2 = screenHeight.coerceAtLeast(0)
            for (i in chain.size - 1 downTo 0) {
                val node = chain[i]
                val x = parentX + node.x.toInt()
                val y = parentY + node.y.toInt()
                val nx2 = (x.toLong() + node.width.toInt().toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val ny2 = (y.toLong() + node.height.toInt().toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                clipX1 = maxOf(clipX1, x)
                clipY1 = maxOf(clipY1, y)
                clipX2 = minOf(clipX2, nx2)
                clipY2 = minOf(clipY2, ny2)
                if (clipX2 <= clipX1 || clipY2 <= clipY1) return false
                parentX = x
                parentY = y
            }
            val title = window.netWmName.orEmpty().ifBlank { window.name.orEmpty() }
            return isVisibleGameWindow(window.className.orEmpty(), title, clipX2 - clipX1, clipY2 - clipY1)
        }

    }
}
