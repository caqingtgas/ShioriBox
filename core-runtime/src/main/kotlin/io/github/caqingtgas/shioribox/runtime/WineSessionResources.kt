package io.github.caqingtgas.shioribox.runtime

import com.winlator.cmod.alsaserver.ALSAClientConnectionHandler
import com.winlator.cmod.alsaserver.ALSARequestHandler
import com.winlator.cmod.core.XServerTelemetry
import com.winlator.cmod.sysvshm.SysVSHMConnectionHandler
import com.winlator.cmod.sysvshm.SysVSHMRequestHandler
import com.winlator.cmod.sysvshm.SysVSharedMemory
import com.winlator.cmod.xconnector.UnixSocketConfig
import com.winlator.cmod.xconnector.XConnectorEpoll
import com.winlator.cmod.xserver.SHMSegmentManager
import com.winlator.cmod.xserver.ScreenInfo
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.WindowManager
import com.winlator.cmod.xserver.XClientConnectionHandler
import com.winlator.cmod.xserver.XClientRequestHandler
import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticBundleBuilder
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

internal data class WarmWineServer(
    val signature: WarmServerSignature,
    val container: WineContainer,
    val identity: WineProcessIdentity,
    val expiresAtNanos: Long,
)

private data class ActiveWineContainer(val container: WineContainer, val scope: WineProcessScope)

internal fun msSince(nanos: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos).coerceAtLeast(0L)

/** Owns everything acquired between reserving the session slot and transferring it to the monitor. */
internal class WineSessionResources(
    val runtimeManager: ShioriRuntimeManager,
    val request: VnLaunchRequest,
    val container: WineContainer,
    val surfaceHost: VnDisplaySurfaceHost,
) {
    val sessionId = UUID.randomUUID().toString()
    val shortId = sessionId.take(8)
    private val files = runtimeManager.files
    val logsDir = runtimeManager.getLogsDir()
    val logFile = File(logsDir, "session_$shortId.log")
    private val released = AtomicBoolean()
    private var xServerRef: XServer? = null
    private var xConnector: XConnectorEpoll? = null
    private var shmConnector: XConnectorEpoll? = null
    private var alsaConnector: XConnectorEpoll? = null
    private var sysVSharedMemory: SysVSharedMemory? = null
    private var surfaceAttached = false
    private var startedProcess: Process? = null
    private var launchedWineScope: WineProcessScope? = null
    val xServer get() = checkNotNull(xServerRef)
    val process get() = checkNotNull(startedProcess)
    val wineScope get() = checkNotNull(launchedWineScope)
    val firstStdoutMs = AtomicLong(-1)
    val firstWindowMapMs = AtomicLong(-1)
    val firstVisibleGameWindowNanos = AtomicLong(0L)
    val launchStartNanos = AtomicLong(0)

    fun start(prepared: PreparedRuntimeLaunch, onStage: (String) -> Unit) {
        val plan = prepared.plan
        synchronized(sessionStateLock) {
            check(!resetWarmOnExit) { "Wine 容器在准备期间请求重置，请重新启动游戏" }
            // The session takes ownership of the recorded PID; idle expiry cannot act during play.
            if (plan.warmServerReused) forgetWarmServerLocked()
        }
        startConnectors(prepared, onStage)
        DiagnosticBundleBuilder.enforceLogQuota(logsDir)
        val isEvb = PeInspector.isEnigmaVirtualBox(request.executableFile.canonicalFile)
        if (isEvb) {
            LauncherLogger.info(
                logsDir,
                "Launch",
                "Detected Enigma Virtual Box section in ${request.executableFile.name}; may hang under Wine WoW64",
            )
            onStage("检测到 Enigma 单文件封包（WoW64 下可能黑屏，建议用原版主程序或 evbunpack 解包）…")
        } else {
            onStage("正在拉起 Wine 与《${request.gameTitle}》…")
        }
        val scope = if (plan.warmServerReused) currentWineScope(container)
            else WineProcessScope(container, sessionStartTicks = WineProcessScope.sessionStartTicks())
        files.noteWineStarted(container)
        launchedWineScope = scope
        synchronized(sessionStateLock) { lastActiveContainer = ActiveWineContainer(container, scope) }
        if (!plan.warmServerReused) prestartWineServer(container, prepared, logsDir, shortId)
        val pb = ProcessBuilder(plan.command)
            .directory(plan.workingDir)
            .redirectErrorStream(true)
        LaunchEnvironmentBuilder.applyProcessEnvironment(pb.environment(), plan.environment, prepared.unsetEnv)

        launchStartNanos.set(System.nanoTime())
        startedProcess = pb.start()
        LauncherLogger.info(
            logsDir,
            "Launch",
            "Started session ${sessionId.take(8)} (${request.gameTitle}) cmd=${plan.command.firstOrNull()} -> ${prepared.windowsExePath}",
        )
    }

    private fun startConnectors(prepared: PreparedRuntimeLaunch, onStage: (String) -> Unit) {
        val imageFsRoot = container.imageFsRoot.absolutePath
        onStage("启动 X11 显示与音频服务…")
        val shortSessionId = sessionId.take(8)
        XServerTelemetry.startSession(
            File(logsDir, XServerTelemetry.fileNameForSession(shortSessionId)),
            shortSessionId,
            request.gameTitle,
        )
        val screenInfo = runCatching { ScreenInfo(prepared.safeResolution) }.getOrDefault(ScreenInfo(1280, 720))
        val xServer = XServer(screenInfo)
        xServerRef = xServer
        fun maybeRecordFirstVisibleWindow(window: Window) {
            val started = launchStartNanos.get()
            if (started == 0L || firstWindowMapMs.get() >= 0L) return
            val root = xServer.windowManager.rootWindow
            val screenW = screenInfo.width.toInt()
            val screenH = screenInfo.height.toInt()
            val queue = ArrayDeque<Window>()
            queue.addLast(window)
            var visited = 0
            while (queue.isNotEmpty() && visited < 64 && firstWindowMapMs.get() < 0L) {
                val candidate = queue.removeFirst()
                visited++
                if (candidate.attributes?.isMapped != true) continue
                if (SessionMonitor.isEligibleFirstWindow(candidate, root, screenW, screenH)) {
                    if (firstWindowMapMs.compareAndSet(-1L, msSince(started))) {
                        firstVisibleGameWindowNanos.compareAndSet(0L, System.nanoTime())
                    }
                    return
                }
                candidate.children.forEach { queue.addLast(it) }
            }
        }
        xServer.windowManager.addOnWindowModificationListener(object : WindowManager.OnWindowModificationListener {
            override fun onMapWindow(window: Window) {
                maybeRecordFirstVisibleWindow(window)
            }

            override fun onUpdateWindowGeometry(window: Window, resized: Boolean) {
                if (firstWindowMapMs.get() < 0L) {
                    maybeRecordFirstVisibleWindow(window)
                }
            }
        })
        XServerTelemetry.log("Init", "ScreenInfo=${screenInfo.width}x${screenInfo.height} vd=${request.virtualDesktop}")

        xConnector = XConnectorEpoll(
            UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.XSERVER_PATH),
            XClientConnectionHandler(xServer),
            XClientRequestHandler(),
        ).apply {
            initialInputBufferCapacity = 262_144
            isCanReceiveAncillaryMessages = true
        }
        checkNotNull(xConnector).start()

        sysVSharedMemory = SysVSharedMemory()
        shmConnector = XConnectorEpoll(
            UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.SYSVSHM_SERVER_PATH),
            SysVSHMConnectionHandler(sysVSharedMemory),
            SysVSHMRequestHandler(),
        )
        checkNotNull(shmConnector).start()
        xServer.setSHMSegmentManager(SHMSegmentManager(sysVSharedMemory))

        alsaConnector = XConnectorEpoll(
            UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.ALSA_SERVER_PATH),
            ALSAClientConnectionHandler(),
            ALSARequestHandler(),
        ).apply {
            isMultithreadedClients = true
        }
        checkNotNull(alsaConnector).start()

        surfaceAttached = true
        surfaceHost.attachXServer(xServer)
    }

    /** A failure is propagated to the launch rollback / outcome, even if the X11 side shut down cleanly. */
    fun release(keepSignature: WarmServerSignature?): Boolean {
        if (!released.compareAndSet(false, true)) return false
        val mayKeep = keepSignature != null && synchronized(sessionStateLock) { !resetWarmOnExit } &&
            runCatching {
                wineScope.findServer() != null && wineScope.stopClients(request.executableFile, logsDir) && !process.isAlive
            }.getOrDefault(false)
        var clean = mayKeep || discardWarmServer(container, files)
        if (clean && !mayKeep) startedProcess?.let { terminateProcessBounded(it, logsDir) }

        if (surfaceAttached) {
            runCatching { surfaceHost.attachXServer(null) }
            surfaceAttached = false
        }
        runCatching { xServerRef?.shutdownInputDispatcher() }
        // Stop both X11 and SHM before unmapping memory shared by the two connectors.
        val alsaStopped = runCatching { alsaConnector?.stop() ?: true }.getOrDefault(false)
        val xStopped = runCatching { xConnector?.stop() ?: true }.getOrDefault(false)
        val shmStopped = runCatching { shmConnector?.stop() ?: true }.getOrDefault(false)
        if (alsaStopped && xStopped && shmStopped) {
            val shmClean = runCatching { sysVSharedMemory?.deleteAllAfterConsumersStopped() }.isSuccess
            val identity = if (mayKeep && shmClean) {
                runCatching { launchedWineScope?.findServer() }.getOrNull()
            } else null
            val kept = synchronized(sessionStateLock) {
                if (identity == null || keepSignature == null || resetWarmOnExit) false
                else try {
                    rememberWarmServer(container, keepSignature, identity, files)
                    releaseSessionSlot()
                    true
                } catch (failure: Exception) {
                    LauncherLogger.error(logsDir, "WarmServer", "Could not retain warm server, shutting down", failure)
                    false
                }
            }
            if (!kept) {
                if (mayKeep) clean = discardWarmServer(container, files)
                releaseSessionSlot()
            }
            return clean && shmClean
        }

        if (mayKeep && !discardWarmServer(container, files)) {
            LauncherLogger.error(logsDir, "Cleanup", "Could not confirm Wine shutdown after connector timeout")
        }
        LauncherLogger.error(logsDir, "Cleanup",
            "Connector stop timed out (X11=$xStopped SHM=$shmStopped ALSA=$alsaStopped); warm state invalidated")
        val xc = xConnector
        val sc = shmConnector
        val ac = alsaConnector
        val shm = sysVSharedMemory
        Thread({
            var xDone = xStopped
            var shmDone = shmStopped
            var alsaDone = alsaStopped
            // Don't let a later launch reuse sockets or unmap the old SHM while a connector is alive.
            while (!(xDone && shmDone && alsaDone)) {
                xDone = xDone || runCatching { xc?.awaitStop(1_500L) ?: true }.getOrDefault(false)
                shmDone = shmDone || runCatching { sc?.awaitStop(1_500L) ?: true }.getOrDefault(false)
                alsaDone = alsaDone || runCatching { ac?.awaitStop(1_500L) ?: true }.getOrDefault(false)
                if (!(xDone && shmDone && alsaDone)) Thread.sleep(250L)
            }
            runCatching { shm?.deleteAllAfterConsumersStopped() }
            releaseSessionSlot()
        }, "shioribox-deferred-reap").apply { isDaemon = true }.start()
        return false
    }

    private fun terminateProcessBounded(
        process: Process,
        logsDir: File? = null,
        caller: String = "rollback",
    ) {
        runCatching {
            if (process.isAlive) {
                logsDir?.let { LauncherLogger.info(it, "Terminate", "Sending SIGTERM ($caller)") }
                process.destroy()
                if (!process.waitFor(1000, TimeUnit.MILLISECONDS)) {
                    logsDir?.let { LauncherLogger.info(it, "Terminate", "SIGTERM timed out after 1000ms; escalating to SIGKILL ($caller)") }
                    process.destroyForcibly()
                    process.waitFor(600, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun prestartWineServer(container: WineContainer, prepared: PreparedRuntimeLaunch, logsDir: File, shortId: String) {
        val plan = prepared.plan
        val output = File(logsDir, "session_${shortId}_wineserver.log")
        runCatching {
            // The long form sets a finite timeout; Wine parses a numeric short option without "=".
            val process = ProcessBuilder(container.serverCommand("--persistent=$WARM_IDLE_SECONDS"))
                .directory(plan.workingDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(output))
                .apply {
                    LaunchEnvironmentBuilder.applyProcessEnvironment(
                        environment(),
                        LaunchEnvironmentBuilder.wineServerPrestartEnvironment(plan.environment, container.useArm64Ec),
                        prepared.unsetEnv,
                    )
                }
                .start()
            if (process.waitFor(WARM_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS) && process.exitValue() == 0) {
                LauncherLogger.info(logsDir, "WarmServer", "Prestarted wineserver (persistence ${WARM_IDLE_SECONDS}s)")
            } else {
                LauncherLogger.info(logsDir, "WarmServer", "Prestart not confirmed within ${WARM_READY_TIMEOUT_MS}ms; launching game normally")
            }
        }.onFailure {
            LauncherLogger.info(logsDir, "WarmServer", "Prestart unavailable; launching game normally: ${it.message}")
        }
    }

    companion object {
        // A single X11/ALSA socket set is shared across otherwise independent prefixes.
        val sessionStateLock = Object()
        var sessionActive = false
        var maintenanceActive = false
        private var lastActiveContainer: ActiveWineContainer? = null
        const val MAINTENANCE_IN_PROGRESS = "底座正在维护，请稍候完成后再启动"
        const val MAINTENANCE_SESSION_ACTIVE = "当前有游戏正在运行，请先退出后再维护底座"
        const val CLEANUP_NOT_CONFIRMED = "无法确认旧 Wine 进程和服务端锁已释放，未清理套接字或离线修改注册表"
        var resetWarmOnExit = false
        private var warmServer: WarmWineServer? = null
        private var warmExpiry: ScheduledFuture<*>? = null
        private const val WARM_IDLE_SECONDS = 180L
        private const val WARM_READY_TIMEOUT_MS = 1_200L
        private val warmExpiryExecutor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "shioribox-wine-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        val activeSessionHolder = AtomicReference<ActiveVnSession?>(null)
        // Warm-state transitions and expiry use the same lock as session-slot transitions.
        private fun forgetWarmServerLocked() {
            warmExpiry?.cancel(false)
            warmExpiry = null
            warmServer = null
        }

        fun releaseMaintenanceSlot() {
            synchronized(sessionStateLock) {
                maintenanceActive = false
                sessionStateLock.notifyAll()
            }
        }

        fun releaseSessionSlot() {
            synchronized(sessionStateLock) {
                sessionActive = false
                resetWarmOnExit = false
                activeSessionHolder.set(null)
                sessionStateLock.notifyAll()
            }
        }

        private val maintenanceOwner = ThreadLocal<Boolean>()

        suspend fun <T> maintain(files: RuntimeInstallState, reason: String, block: suspend () -> T): T {
            if (maintenanceOwner.get() == true) return block()
            acquireMaintenance()
            try {
                withContext(Dispatchers.IO) { reclaimIdleWine(files, reason) }
                PrefixGeneration.changed()
                return withContext(maintenanceOwner.asContextElement(true)) { block() }
            } finally {
                releaseMaintenanceSlot()
            }
        }

        fun <T> maintainBlocking(files: RuntimeInstallState, block: () -> T): T {
            if (maintenanceOwner.get() == true) return block()
            acquireMaintenance()
            try {
                reclaimIdleWine(files, "PREFIX_INIT")
                PrefixGeneration.changed()
                return block()
            } finally {
                releaseMaintenanceSlot()
            }
        }

        private fun acquireMaintenance() {
            synchronized(sessionStateLock) {
                check(!sessionActive) { MAINTENANCE_SESSION_ACTIVE }
                check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
                maintenanceActive = true
            }
        }

        fun savedServer(): WarmWineServer? = synchronized(sessionStateLock) { warmServer.takeUnless { resetWarmOnExit } }

        fun reclaimIdleWine(files: RuntimeInstallState, reason: String) {
            val logsDir = files.getLogsDir()
            LauncherLogger.info(logsDir, "WarmServer", "Full shutdown: $reason")
            requireDiscarded(null, files)
        }

        fun requireDiscarded(preferred: WineContainer?, files: RuntimeInstallState, initialScope: WineProcessScope? = null) {
            check(discardWarmServer(preferred, files, initialScope)) { CLEANUP_NOT_CONFIRMED }
        }

        fun currentWineScope(container: WineContainer): WineProcessScope =
            synchronized(sessionStateLock) { lastActiveContainer?.takeIf { it.container == container }?.scope } ?: WineProcessScope(container)

        private fun discardWarmServer(
            preferred: WineContainer?,
            files: RuntimeInstallState,
            initialScope: WineProcessScope? = null,
        ): Boolean {
            val logsDir = files.getLogsDir()
            val (active, warm) = synchronized(sessionStateLock) {
                (lastActiveContainer to warmServer).also { forgetWarmServerLocked() }
            }
            return try {
                val known = active?.container ?: warm?.container ?: files.pendingContainer()
                val primary = known ?: preferred ?: return true
                val candidates = listOfNotNull(primary, preferred).distinct()
                val byPrefix = candidates.groupBy { it.winePrefix.canonicalPath }
                for (group in byPrefix.values) {
                    val container = group.first()
                    val scope = active?.takeIf { it.container == container }?.scope
                        ?: initialScope?.takeIf { it.container == container } ?: WineProcessScope(container)
                    val result = scope.stopAll(logsDir, group.drop(1))
                    if (result != WineStopState.STOPPED) {
                        LauncherLogger.error(logsDir, "WarmServer", "Wine shutdown $result; leaving sockets and registry untouched")
                        return false
                    }
                }
                val cleared = candidates.map(WineContainer::tmpDir).distinct().all(::clearStaleWineTmpSockets)
                if (!cleared) LauncherLogger.error(logsDir, "WarmServer", "Could not clear stale Wine sockets")
                if (cleared) files.noteWineStopped()
                if (cleared) synchronized(sessionStateLock) {
                    if (lastActiveContainer === active) lastActiveContainer = null
                }
                cleared
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (failure: Exception) {
                LauncherLogger.error(logsDir, "WarmServer", "Could not prove Wine cleanup: ${failure.message}", failure)
                false
            }
        }

        private fun rememberWarmServer(container: WineContainer, signature: WarmServerSignature, identity: WineProcessIdentity, files: RuntimeInstallState) {
            val logsDir = files.getLogsDir()
            // Called with the session state lock held, immediately before releasing the session slot.
            forgetWarmServerLocked()
            val warm = WarmWineServer(signature, container, identity,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(WARM_IDLE_SECONDS))
            warmServer = warm
            warmExpiry = warmExpiryExecutor.schedule({
                val shouldReset = synchronized(sessionStateLock) {
                    (warmServer === warm && !sessionActive && !maintenanceActive).also {
                        if (it) maintenanceActive = true
                    }
                }
                if (shouldReset) {
                    try {
                        LauncherLogger.info(logsDir, "WarmServer", "Warm wineserver expired after ${WARM_IDLE_SECONDS}s idle")
                        if (!discardWarmServer(container, files)) {
                            LauncherLogger.error(logsDir, "WarmServer", "Idle expiry could not confirm shutdown; retaining scope for retry")
                        }
                    } finally {
                        releaseMaintenanceSlot()
                    }
                }
            }, WARM_IDLE_SECONDS, TimeUnit.SECONDS)
            LauncherLogger.info(logsDir, "WarmServer", "Keeping warm wineserver pid=${identity.pid}")
        }

        private fun clearStaleWineTmpSockets(tmpDir: File): Boolean = runCatching {
            val path = tmpDir.toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
            Files.newDirectoryStream(path) { child ->
                val name = child.fileName.toString()
                name.startsWith(".wine-") || name.startsWith("wine-")
            }.use { paths ->
                paths.forEach { pathToRemove ->
                    ArchiveExtractor.deleteRecursivelyNoFollow(pathToRemove.toFile())
                    check(!Files.exists(pathToRemove, LinkOption.NOFOLLOW_LINKS))
                }
            }
            true
        }.getOrDefault(false)
    }
}
