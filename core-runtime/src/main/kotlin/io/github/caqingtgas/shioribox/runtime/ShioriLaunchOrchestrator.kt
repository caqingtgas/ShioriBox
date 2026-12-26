package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import com.winlator.cmod.xserver.Window
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.rules.HotfixLaunchEnvPolicy
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.CLEANUP_NOT_CONFIRMED
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.MAINTENANCE_IN_PROGRESS
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.activeSessionHolder
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.maintenanceActive
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.releaseMaintenanceSlot
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.releaseSessionSlot
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.resetWarmOnExit
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.sessionActive
import io.github.caqingtgas.shioribox.runtime.WineSessionResources.Companion.sessionStateLock
import java.io.File
import java.util.UUID

sealed class WarmServerResetResult {
    data object ResetOk : WarmServerResetResult()
    data object DeferredSessionActive : WarmServerResetResult()
    data class CleanupFailed(val detail: String) : WarmServerResetResult()
}

class ShioriLaunchOrchestrator @JvmOverloads constructor(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val runtimeManager: ShioriRuntimeManager,
    private val onWindowsSessionStarted: (String, File, Boolean) -> Unit = { _, _, _ -> },
) {
    fun prepareEnvironment(
        request: VnLaunchRequest,
        onStage: (String) -> Unit = {},
        sessionId: String = UUID.randomUUID().toString(),
    ): PreparedLaunchPlan {
        val container = resolveWineContainer(request)
        val logsDir = runtimeManager.getLogsDir()
        synchronized(sessionStateLock) {
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
            check(!sessionActive) { "当前游戏会话仍在运行或清理" }
            sessionActive = true
        }
        var prepared = false
        try {
            return LaunchEnvironmentBuilder(runtimeManager, container, request, sessionId, onStage).build().plan.also { prepared = true }
        } finally {
            // Reserve the slot until any deferred reset has finished, but don't block a caller
            // from checking the slot while a wineserver command or process scan runs.
            val cleanup = synchronized(sessionStateLock) {
                (!prepared || resetWarmOnExit).also { if (!it) releaseSessionSlot() }
            }
            if (cleanup) {
                try {
                    WineSessionResources.requireDiscarded(container, runtimeManager.files)
                } finally {
                    releaseSessionSlot()
                }
            }
        }
    }

    internal fun resolveWineContainer(
        request: VnLaunchRequest,
        status: RuntimeInstallStatus = runtimeManager.getStatus(),
    ): WineContainer {
        val files = runtimeManager.files
        val arm = status.useArm64EcFor(request.wineRuntime)
        val home = runtimeManager.getPrefixDir(runtimeManager.resolveWorkKey(request), arm)
        return WineContainer(arm, files.getWineRoot(arm), files.getImageFsRoot(), home)
    }

    fun startSession(
        request: VnLaunchRequest,
        surfaceHost: VnDisplaySurfaceHost,
        onLogLine: (String) -> Unit,
        onFinished: (VnSessionOutcome) -> Unit,
        onStage: (String) -> Unit = {},
    ): ActiveVnSession {
        val logsDir = runtimeManager.getLogsDir()
        acquireSessionSlotOrThrow(logsDir, onStage)
        val resources = try {
            onStage("校验运行环境…")
            val status = runtimeManager.getStatus()
            require(status.isReadyToLaunch) { "运行环境尚未就绪（缺少：${status.missingRequiredIds.joinToString(", ")}）" }
            WineSessionResources(runtimeManager, request, resolveWineContainer(request, status), surfaceHost)
        } catch (error: Throwable) {
            releaseSessionSlot()
            throw error
        }
        try {
            val prepareStarted = System.nanoTime()
            val prepared = prepareSession(resources, onStage)
            val prepareMs = msSince(prepareStarted)
            resources.start(prepared, onStage)
            runCatching {
                onWindowsSessionStarted(request.gameId, resources.container.prefixRoot, resources.container.useArm64Ec)
            }.onFailure { LauncherLogger.error(logsDir, "Launch", "Cannot record the active Wine prefix", it) }
            val session = RunningVnSession(resources)
            val monitor = SessionMonitor(session, prepared, prepareMs, onLogLine, onFinished)
            activeSessionHolder.set(session)
            Thread(monitor, "shioribox-proc-${session.sessionId.take(6)}").apply { isDaemon = true }.start()
            return session
        } catch (error: Throwable) {
            LauncherLogger.error(logsDir, "Launch", "startSession failed for ${request.gameTitle}: ${error.message}", error)
            if (!resources.release(null)) error.addSuppressed(IllegalStateException(CLEANUP_NOT_CONFIRMED))
            throw error
        }
    }

    private fun prepareSession(resources: WineSessionResources, onStage: (String) -> Unit): PreparedRuntimeLaunch {
        val container = resources.container
        val builder = LaunchEnvironmentBuilder(runtimeManager, container, resources.request, resources.sessionId, onStage)
        val initial = builder.build()
        if (initial.reusedIdentity == null || WineSessionResources.currentWineScope(container).findServer() == initial.reusedIdentity) {
            return initial
        }
        LauncherLogger.info(resources.logsDir, "WarmServer", "Warm server exited before launch; rebuilding the cold plan")
        WineSessionResources.requireDiscarded(container, runtimeManager.files)
        return builder.build()
    }

    private fun acquireSessionSlotOrThrow(logsDir: File, onStage: (String) -> Unit) {
        val existingToStop: ActiveVnSession? = synchronized(sessionStateLock) {
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
            if (!sessionActive) {
                sessionActive = true
                return
            }
            activeSessionHolder.get()
        }

        if (existingToStop != null) {
            onStage("正在关闭上一场游戏会话…")
            LauncherLogger.info(logsDir, "Session", "Stopping previous session ${existingToStop.sessionId.take(8)} before new launch")
            Thread({ runCatching { existingToStop.stopGracefully("PRE_STOP_NEW_SESSION") } }, "shioribox-pre-stop").apply { isDaemon = true }.start()
        } else {
            onStage("等待上一场会话清理完成…")
        }

        val deadline = System.currentTimeMillis() + SESSION_ACQUIRE_TIMEOUT_MS
        synchronized(sessionStateLock) {
            while (sessionActive) {
                check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    LauncherLogger.error(logsDir, "Session", "Timed out waiting for previous session to exit")
                    error("上一场游戏会话仍在释放资源，请稍候 2 秒后再试")
                }
                sessionStateLock.wait(remaining)
            }
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
            sessionActive = true
        }
    }

    /** Returns whether a game session is currently running or winding down. */
    fun isSessionActive(): Boolean = synchronized(sessionStateLock) { sessionActive }

    /** Releases an idle warm container. An in-flight session performs the reset as it exits. */
    fun shutdownWarmWineServer(reason: String = "MANUAL_RESET"): WarmServerResetResult {
        var acquired = false
        return try {
            synchronized(sessionStateLock) {
                if (sessionActive) {
                    resetWarmOnExit = true
                    return WarmServerResetResult.DeferredSessionActive
                }
                if (maintenanceActive) return WarmServerResetResult.CleanupFailed(MAINTENANCE_IN_PROGRESS)
                maintenanceActive = true
                acquired = true
            }
            WineSessionResources.reclaimIdleWine(runtimeManager.files, reason)
            WarmServerResetResult.ResetOk
        } catch (failure: Throwable) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            WarmServerResetResult.CleanupFailed(failure.message ?: CLEANUP_NOT_CONFIRMED)
        } finally {
            if (acquired) releaseMaintenanceSlot()
        }
    }

    suspend fun <T> withMaintenanceLock(reason: String, block: suspend () -> T): T =
        WineSessionResources.maintain(runtimeManager.files, reason, block)

    companion object {
        private const val SESSION_ACQUIRE_TIMEOUT_MS = 4_000L
        fun currentPrefixGeneration(): Long = PrefixGeneration.current()
        internal fun recordPrefixMutation(): Long = PrefixGeneration.changed()

        fun toWindowsDosPath(file: File, externalStorageRoot: File?, fastGamesRoot: File? = null) =
            LaunchEnvironmentBuilder.toWindowsDosPath(file, externalStorageRoot, fastGamesRoot)

        // Source-compatible entry points for callers of the original launch helpers.
        internal const val MANAGED_DX9_OVERRIDES_MARKER = DirectX9Installer.MANAGED_DX9_OVERRIDES_MARKER
        internal val HEARTBEAT_MILESTONES_MS get() = SessionMonitor.HEARTBEAT_MILESTONES_MS

        internal fun ensureFastGamesDriveLink(
            prefixRoot: File,
            winePrefix: File,
            fastGamesDir: File,
            symlinkCreator: (File, String) -> Unit = ::ensureSymlink,
            onExternalMapping: () -> Unit = {},
        ) = WinePrefixManager.ensureFastGamesDriveLink(prefixRoot, winePrefix, fastGamesDir, symlinkCreator, onExternalMapping)

        internal fun readManagedDirectX9Overrides(prefixRoot: File, winePrefix: File) =
            DirectX9Installer.readManagedDirectX9Overrides(prefixRoot, winePrefix)

        internal fun writeManagedDirectX9Overrides(prefixRoot: File, winePrefix: File, activeBaseNames: Set<String>) =
            DirectX9Installer.writeManagedDirectX9Overrides(prefixRoot, winePrefix, activeBaseNames)

        internal fun storageModeLabelForDosPath(windowsDosPath: String) =
            LaunchEnvironmentBuilder.storageModeLabelForDosPath(windowsDosPath)

        internal fun applyProcessEnvironment(
            target: MutableMap<String, String>,
            planned: Map<String, String>,
            unsetEnv: Set<String> = emptySet(),
        ) = LaunchEnvironmentBuilder.applyProcessEnvironment(target, planned, unsetEnv)

        internal fun applyHotfixLaunchEnvPolicies(
            env: MutableMap<String, String>,
            renderer: RendererBackend,
            useArm64Ec: Boolean,
            engineId: String,
            gpuGeneration: AdrenoGeneration,
            policies: List<HotfixLaunchEnvPolicy>,
            peArchitecture: PeArchitecture = PeArchitecture.UNKNOWN,
            appVersionCode: Int? = null,
            unsetEnv: MutableSet<String> = linkedSetOf(),
        ) =
            LaunchEnvironmentBuilder.applyHotfixLaunchEnvPolicies(
                env, renderer, useArm64Ec, engineId, gpuGeneration,
                policies, peArchitecture, appVersionCode, unsetEnv,
            )

        internal fun buildWarmServerSignature(
            request: VnLaunchRequest,
            useArm64Ec: Boolean,
            effectiveLocale: GameLocale,
            effectiveRenderer: RendererBackend,
            safeResolution: String,
            cdRomDir: File?,
            rendererRegistryPatches: List<WineRegistryEntry>,
            runtimeRevision: List<String>,
            prefixPath: String = "",
            lavRevision: String = "",
            fontRevision: String = "",
        ) =
            LaunchEnvironmentBuilder.buildWarmServerSignature(
                request, useArm64Ec, effectiveLocale, effectiveRenderer, safeResolution,
                cdRomDir, rendererRegistryPatches, runtimeRevision, prefixPath, lavRevision, fontRevision,
            )

        internal fun wineServerPrestartEnvironment(
            gameEnvironment: Map<String, String>,
            useArm64Ec: Boolean = false,
        ) = LaunchEnvironmentBuilder.wineServerPrestartEnvironment(gameEnvironment, useArm64Ec)

        internal fun buildRendererDllOverrides(
            renderer: RendererBackend,
            stagedDxvk: DxvkStageSummary,
            candidates: List<HookDllCandidate>,
            disabledHookDlls: Set<String>,
            videoSafeMode: Boolean = false,
            nativeDirectX9BaseNames: Set<String> = emptySet(),
            previouslyManagedDirectX9BaseNames: Set<String> = emptySet(),
            importedDlls: Collection<String> = emptyList(),
        ) =
            RendererDeployment.buildRendererDllOverrides(
                renderer, stagedDxvk, candidates, disabledHookDlls, videoSafeMode,
                nativeDirectX9BaseNames, previouslyManagedDirectX9BaseNames, importedDlls,
            )

        internal fun buildShioriCncDdrawIni(
            upstreamIniText: String?,
            hotfixDefaults: Map<String, String> = emptyMap(),
            hotfixSectionOverrides: Map<String, Map<String, String>> = emptyMap(),
        ) = RendererDeployment.buildShioriCncDdrawIni(upstreamIniText, hotfixDefaults, hotfixSectionOverrides)

        internal fun stageManagedCncDdrawIni(
            componentIni: File?,
            prefixRoot: File,
            prefixIni: File,
            hotfixDefaults: Map<String, String> = emptyMap(),
            hotfixSectionOverrides: Map<String, Map<String, String>> = emptyMap(),
            baselineIni: File = File(prefixIni.parentFile, RendererDeployment.CNC_DDRAW_BASELINE_FILENAME),
        ) =
            RendererDeployment.stageManagedCncDdrawIni(
                componentIni, prefixRoot, prefixIni, hotfixDefaults, hotfixSectionOverrides,
                baselineIni,
            )

        internal fun detectUserNativeDirectX9Dlls(
            gameDir: File,
            workingDir: File,
            syswow64Dir: File,
            system32Dir: File,
        ) = RendererDeployment.detectUserNativeDirectX9Dlls(gameDir, workingDir, syswow64Dir, system32Dir)

        internal fun runBoundedCanvasCapture(
            totalTimeoutMs: Long,
            capture: () -> CanvasFrameSnapshot?,
        ) = RunningVnSession.runBoundedCanvasCapture(totalTimeoutMs, capture)

        internal fun shouldReuseRecentGlCanvas(
            snapshot: CanvasFrameSnapshot?,
            capturedAtNanos: Long,
            nowNanos: Long,
            maxAgeMs: Long = 3_000L,
        ) = RunningVnSession.shouldReuseRecentGlCanvas(snapshot, capturedAtNanos, nowNanos, maxAgeMs)

        internal fun isEligibleFirstWindow(
            window: Window,
            rootWindow: Window?,
            screenWidth: Int = Int.MAX_VALUE,
            screenHeight: Int = Int.MAX_VALUE,
        ) = SessionMonitor.isEligibleFirstWindow(window, rootWindow, screenWidth, screenHeight)
    }
}
