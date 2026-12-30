package io.github.caqingtgas.shioribox.data

import android.content.Context
import android.util.Log
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.locale.CjkLocaleDetector
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.core.saves.SaveLocationSummary
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastSessionPhase
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnLaunchRequest
import io.github.caqingtgas.shioribox.runtime.web.WebVnLaunchConfig
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun resolveEffectiveLaunchEntry(
    entity: GameEntryEntity,
    siblings: List<GameEntryEntity>,
): GameEntryEntity {
    if (!entity.isAutoAuxiliary()) return entity
    val primary = findReferencePrimaryWindowsEntry(siblings.filter { it.gameDirPath == entity.gameDirPath })
        ?: return entity
    if (entity.wineRuntimeMode == primary.wineRuntimeMode) return entity
    return entity.copy(wineRuntimeMode = primary.wineRuntimeMode)
}

class GameLibraryRepository internal constructor(
    private val filesDir: File,
    nativeLibraryDir: String,
    private val gameDao: GameEntryDao,
    runtimeManager: ShioriRuntimeManager,
    hotfixRulesStore: HotfixRulesStore? = null,
    private val fastGameStorageManager: FastGameStorageManager? = null,
    private val onSaveLookupError: ((String) -> Unit)? = null,
) {
    constructor(
        context: Context,
        gameDao: GameEntryDao,
        runtimeManager: ShioriRuntimeManager,
        hotfixRulesStore: HotfixRulesStore? = null,
        fastGameStorageManager: FastGameStorageManager? = null,
        onSaveLookupError: ((String) -> Unit)? = null,
    ) : this(
        context.filesDir, context.applicationInfo.nativeLibraryDir, gameDao,
        runtimeManager, hotfixRulesStore, fastGameStorageManager, onSaveLookupError,
    )

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoFitMutexes = ConcurrentHashMap<String, Mutex>()
    private val pendingAutoFit = ConcurrentHashMap<String, Boolean>()
    private val fastForwardWrites = Mutex()
    private val pendingFastForward = ConcurrentHashMap<String, FastForwardMode>()
    private val inspector = GameInspector(
        filesDir, gameDao, runtimeManager::getGpuRendererString, runtimeManager::getLogsDir,
        preferArm64EcForNew32Bit = {
            val status = runtimeManager.getStatus()
            status.hasArm64EcStack || !status.hasWow64Stack
        },
    )
    private val saves = GameSaveRepository(filesDir, gameDao, runtimeManager, fastGameStorageManager, ::resolveSaveSourceDir)
    private val diagnostics = DiagnosticExporter(
        filesDir, nativeLibraryDir, gameDao, runtimeManager, hotfixRulesStore, fastGameStorageManager, ::resolveEffectiveGameDir,
    )
    private val coverMutex = Mutex()
    private val sessionOwners = ConcurrentHashMap<String, String>()

    // Compatibility for the old activity's no-argument captureRegistryBaseline() call.
    @Volatile
    internal var lastWindowsLaunch: GameEntryEntity? = null
        private set

    fun recordLastWindowsSession(gameId: String, prefixDir: File, useArm64Ec: Boolean) {
        diagnostics.recordLastWindowsSession(gameId, prefixDir, useArm64Ec)
        saves.recordSavePrefix(prefixDir)
    }

    fun observeGames(): Flow<List<GameEntryEntity>> = gameDao.observeAll()

    suspend fun getGame(id: String): GameEntryEntity? = withContext(Dispatchers.IO) {
        gameDao.getById(id)
    }

    suspend fun discoverExecutables(gameDir: File): List<File> = withContext(Dispatchers.IO) {
        GameDirectoryScanner.discoverExecutables(gameDir)
    }

    suspend fun discoverPrimaryExecutables(gameDir: File): List<File> = withContext(Dispatchers.IO) {
        GameDirectoryScanner.discoverPrimaryExecutables(gameDir)
    }

    suspend fun classifyExecutableLabel(exeFile: File, gameDir: File): String = withContext(Dispatchers.IO) {
        GameDirectoryScanner.classifyExecutableLabel(exeFile, gameDir)
    }

    suspend fun importGame(
        gameDir: File,
        executableFile: File? = null,
        makePrimary: Boolean = true,
        defaultAutoFit: Boolean = true,
    ): GameEntryEntity = withContext(Dispatchers.IO) {
        val entry = executableFile ?: GameDirectoryScanner.discoverPrimaryExecutables(gameDir).firstOrNull()
            ?: error("未找到可导入的游戏程序或网页入口")
        inspector.importEntries(gameDir, listOf(entry), makePrimary, defaultAutoFit).single()
    }

    suspend fun importAllExecutables(
        gameDir: File,
        executables: List<File> = emptyList(),
        defaultAutoFit: Boolean = true,
    ) = inspector.importEntries(gameDir, executables, makePrimary = false, defaultAutoFit = defaultAutoFit)

    suspend fun refreshLegacyEntriesOnStartup() = inspector.refreshOnStartup()

    suspend fun setPrimaryVariant(gameDirPath: String, entryId: String) = withContext(Dispatchers.IO) {
        gameDao.setPrimaryVariant(gameDirPath, entryId)
    }

    suspend fun rescanGame(entity: GameEntryEntity) = withContext(Dispatchers.IO) {
        inspector.rescan(entity)
    }

    suspend fun updateLocale(gameId: String, locale: GameLocale) = withContext(Dispatchers.IO) {
        gameDao.updateLocale(gameId, locale.name)
    }

    suspend fun updateVideoSafeMode(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateVideoSafeMode(gameId, enabled)
    }

    suspend fun updateAutoFitWindow(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateAutoFitWindow(gameId, enabled)
    }

    /**
     * Application-scoped, per-game serialized persistence so toggling 「满屏 / 原窗」
     * immediately before exiting VnGameActivity never loses the last user choice.
     */
    fun persistAutoFitWindowAsync(gameId: String, enabled: Boolean) {
        pendingAutoFit[gameId] = enabled
        val mutex = autoFitMutexes.computeIfAbsent(gameId) { Mutex() }
        persistScope.launch {
            mutex.withLock {
                while (true) {
                    val nextValue = pendingAutoFit.remove(gameId) ?: break
                    runCatching { gameDao.updateAutoFitWindow(gameId, nextValue) }
                }
            }
        }
    }

    suspend fun updateFastForwardMode(gameDirPath: String, mode: FastForwardMode) {
        pendingFastForward[gameDirPath] = mode
        savePendingFastForwardMode(gameDirPath)
    }

    /** Record the choice before launching so IO scheduling cannot reverse two rapid changes. */
    fun persistFastForwardModeAsync(gameDirPath: String, mode: FastForwardMode) {
        pendingFastForward[gameDirPath] = mode
        persistScope.launch {
            try {
                savePendingFastForwardMode(gameDirPath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("GameLibrary", "Failed to persist fast-forward mode", error)
            }
        }
    }

    private suspend fun savePendingFastForwardMode(gameDirPath: String) = withContext(Dispatchers.IO) {
        fastForwardWrites.withLock {
            val mode = pendingFastForward.remove(gameDirPath) ?: return@withLock
            gameDao.updateFastForwardModeByDir(gameDirPath, mode.name)
        }
    }

    suspend fun updateDisabledHookDlls(gameId: String, disabled: Set<String>) = withContext(Dispatchers.IO) {
        gameDao.updateDisabledHookDlls(gameId, json.encodeToString(disabled.sorted()))
    }

    suspend fun updateRenderer(gameId: String, renderer: RendererBackend) = withContext(Dispatchers.IO) {
        gameDao.updateRenderer(gameId, renderer.name)
    }

    suspend fun updateVulkanDriver(gameId: String, driver: VulkanDriverMode) = withContext(Dispatchers.IO) {
        gameDao.updateVulkanDriver(gameId, driver.name)
    }

    suspend fun updateWineRuntime(gameId: String, runtime: WineRuntimeMode) = withContext(Dispatchers.IO) {
        gameDao.updateWineRuntimeWithTools(gameId, runtime.name)
    }

    suspend fun updateTranslatorPreset(gameId: String, preset: TranslatorPreset) = withContext(Dispatchers.IO) {
        gameDao.updateTranslatorPreset(gameId, preset.name)
    }

    suspend fun updateResolution(gameId: String, resolution: String) = withContext(Dispatchers.IO) {
        gameDao.updateResolution(gameId, resolution)
    }

    suspend fun updateVirtualDesktop(gameId: String, virtualDesktop: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateVirtualDesktop(gameId, virtualDesktop)
    }

    suspend fun updateMountVirtualCdRom(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateMountVirtualCdRom(gameId, enabled)
    }

    suspend fun deleteGame(id: String) = withContext(Dispatchers.IO) {
        gameDao.deleteAndPromotePrimary(id)
    }

    suspend fun deleteWorkGroup(gameDirPath: String) = withContext(Dispatchers.IO) {
        gameDao.deleteByDirPath(gameDirPath)
    }

    suspend fun recordSession(
        gameId: String,
        durationMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
        playedAtMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        val deltaSec = (durationMs / 1000L).coerceAtLeast(0L)
        gameDao.recordSessionResult(
            id = gameId,
            deltaSeconds = deltaSec,
            playedAtMs = playedAtMs,
            exitCode = exitCode,
            diagnosisTitle = diagnosisTitle,
        )
    }

    /**
     * Application-scoped session result persistence so immediately finishing VnGameActivity
     * never cancels the Room DB write of lastExitCode and playTimeSeconds.
     */
    fun recordSessionAsync(
        gameId: String,
        durationMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
    ) {
        val playedAtMs = System.currentTimeMillis()
        persistScope.launch {
            runCatching { recordSession(gameId, durationMs, exitCode, diagnosisTitle, playedAtMs) }
        }
    }

    suspend fun applyRepairAction(gameId: String, action: RepairActionType): GameEntryEntity? =
        withContext(Dispatchers.IO) {
            when (action) {
                RepairActionType.SWITCH_LOCALE_JP -> gameDao.updateLocale(gameId, GameLocale.JA_JP.name)
                RepairActionType.SWITCH_LOCALE_ZH_CN -> gameDao.updateLocale(gameId, GameLocale.ZH_CN.name)
                RepairActionType.ENABLE_HOOK_DLLS -> gameDao.updateDisabledHookDlls(gameId, "[]")
                RepairActionType.ENABLE_VIDEO_SAFE_MODE -> gameDao.updateVideoSafeMode(gameId, true)
                RepairActionType.DISABLE_VIDEO_SAFE_MODE -> gameDao.updateVideoSafeMode(gameId, false)
                RepairActionType.ENABLE_VIRTUAL_CDROM -> gameDao.updateMountVirtualCdRom(gameId, true)
                RepairActionType.SWITCH_TRACK_WINDOWS -> gameDao.updateLaunchTrack(gameId, LaunchTrack.WINDOWS_WINE.name)
                RepairActionType.SWITCH_TRACK_WEBVIEW -> gameDao.updateLaunchTrack(gameId, LaunchTrack.NATIVE_WEBVIEW.name)
                RepairActionType.SWITCH_RENDERER_WINED3D -> gameDao.updateRenderer(gameId, RendererBackend.WINED3D.name)
                RepairActionType.SWITCH_DRIVER_SYSTEM -> gameDao.updateVulkanDriver(gameId, VulkanDriverMode.SYSTEM.name)
                RepairActionType.SWITCH_WINE_WOW64_BOX64 -> updateWineRuntime(gameId, WineRuntimeMode.WOW64_BOX64)
                RepairActionType.OPEN_RUNTIME_DX9,
                RepairActionType.OPEN_RUNTIME_PREFIX,
                RepairActionType.INSTALL_VC_REDIST,
                RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE -> Unit
            }
            gameDao.getById(gameId)
        }

    /**
     * Resolves the effective game directory for launching and engine log collection:
     * returns the ready internal fast copy (`filesDir/fast_games/<dirKey>/`) when intact and the
     * target executable passes non-empty + baseline size verification, otherwise safely falls back
     * to the original external directory without deleting the fast copy or its saves.
     */
    fun resolveEffectiveGameDir(entity: GameEntryEntity): File {
        val verified = fastGameStorageManager?.resolveReadyExecutable(entity.gameDirPath, entity.executableName)
        if (verified != null) {
            return verified.first
        }
        return File(entity.gameDirPath).canonicalFile
    }

    fun isUsingFastInternalStorage(entity: GameEntryEntity): Boolean =
        fastGameStorageManager?.resolveReadyExecutable(entity.gameDirPath, entity.executableName) != null

    fun resolveSaveSourceDir(entity: GameEntryEntity): File =
        fastGameStorageManager?.resolveSaveSourceDir(entity.gameDirPath) ?: File(entity.gameDirPath).canonicalFile

    suspend fun updateLaunchTrack(gameId: String, track: LaunchTrack) = withContext(Dispatchers.IO) {
        if (track == LaunchTrack.AUTO) {
            val game = gameDao.getById(gameId) ?: return@withContext
            val recommended = if (probeWebGame(game).canRunInNativeWebView) {
                LaunchTrack.NATIVE_WEBVIEW
            } else {
                LaunchTrack.WINDOWS_WINE
            }
            gameDao.resetLaunchTrack(gameId, recommended.name)
        } else {
            gameDao.updateLaunchTrack(gameId, track.name)
        }
    }

    /** The storage manager owns the lock. Remember its caller token to distinguish this launch
     * from an unrelated request that observes the same RUNNING phase. */
    suspend fun acquireSessionOccupancy(gameDirPath: String, sessionId: String): Boolean {
        require(sessionId.isNotBlank())
        val key = FastGameStorageManager.normalizeExternalPath(gameDirPath)
        val storage = fastGameStorageManager ?: return false
        if (!storage.acquireSessionOccupancy(key, sessionId)) return false
        sessionOwners[key] = sessionId
        return true
    }

    suspend fun releaseSessionOccupancy(gameDirPath: String, sessionId: String): Boolean {
        val key = FastGameStorageManager.normalizeExternalPath(gameDirPath)
        sessionOwners.remove(key, sessionId)
        return fastGameStorageManager?.releaseSessionOccupancy(key, sessionId) == true
    }

    suspend fun abortSessionOccupancy(externalDirPath: String, sessionId: String): Boolean {
        val key = FastGameStorageManager.normalizeExternalPath(externalDirPath)
        val storage = fastGameStorageManager ?: return false
        val aborted = storage.abortSessionOccupancy(key, sessionId)
        if (aborted || !storage.isBusyForDir(key)) sessionOwners.remove(key, sessionId)
        return aborted
    }

    private fun launchDir(entity: GameEntryEntity, activeSessionId: String?): File {
        val storage = fastGameStorageManager ?: return File(entity.gameDirPath).canonicalFile
        val key = FastGameStorageManager.normalizeExternalPath(entity.gameDirPath)
        val state = storage.getStateForDir(key)
        if (activeSessionId != null || storage.isBusyForDir(key)) {
            check(activeSessionId != null && sessionOwners[key] == activeSessionId &&
                state?.sessionPhase == FastSessionPhase.RUNNING
            ) { "该作品正在运行或执行存储操作，请稍后再试" }
        }
        val resolved = storage.resolveReadyExecutable(key, entity.executableName)
        check(activeSessionId == null || state?.isReady != true || resolved != null) {
            "无法读取高速副本的启动文件，请检查副本"
        }
        return resolved?.first ?: File(key)
    }

    fun probeWebGame(entity: GameEntryEntity): WebGameProbeResult =
        GameInspector.probeWebGame(resolveEffectiveGameDir(entity), entity)

    fun buildWebLaunchConfig(entity: GameEntryEntity, activeSessionId: String? = null): WebVnLaunchConfig {
        val gameDir = launchDir(entity, activeSessionId)
        val probe = GameInspector.probeWebGame(gameDir, entity)
        require(probe.canRunInNativeWebView) { probe.fallbackReasonZh ?: "未找到可用的网页入口" }
        return entity.webConfig(filesDir, gameDir, probe)
    }

    /** Resolve once before the telemetry anchor and launch request capture the same runtime. */
    suspend fun resolveLaunchEntry(entity: GameEntryEntity): GameEntryEntity {
        if (!entity.isAutoAuxiliary()) return entity
        return withContext(Dispatchers.IO) {
            val siblings = gameDao.findByDirPath(entity.gameDirPath)
            val current = siblings.firstOrNull { it.id == entity.id } ?: entity
            val resolved = resolveEffectiveLaunchEntry(current, siblings)
            if (current.wineRuntimeMode == resolved.wineRuntimeMode) return@withContext current
            gameDao.updateWineRuntimeIfAuto(current.id, resolved.wineRuntimeMode)
            gameDao.getById(current.id) ?: resolved
        }
    }

    @JvmOverloads
    fun buildLaunchRequest(
        entity: GameEntryEntity,
        verboseDiagnostics: Boolean = false,
        activeSessionId: String? = null,
        siblings: List<GameEntryEntity> = emptyList(),
    ): VnLaunchRequest {
        val effective = resolveEffectiveLaunchEntry(entity, siblings)
        val gameDir = launchDir(entity, activeSessionId)
        val exeFile = File(gameDir, entity.executableName).canonicalFile
        if (exeFile.path != gameDir.path && !exeFile.path.startsWith(gameDir.path + File.separator)) {
            throw SecurityException("游戏主程序路径越界：${entity.executableName}")
        }
        require(exeFile.extension.equals("exe", true)) { "此入口没有 Windows 启动程序，请使用内置轻运行舱" }
        val requested = entity.parsedLocale()
        val effectiveLocale = if (requested == GameLocale.AUTO) {
            CjkLocaleDetector.detectFromExecutableName(exeFile.name) ?: entity.parsedRecommendedLocale()
        } else {
            requested
        }
        return VnLaunchRequest(
            gameId = entity.id,
            gameTitle = entity.title,
            gameDir = gameDir,
            executableFile = exeFile,
            locale = effectiveLocale,
            wineRuntime = effective.parsedWineRuntime(),
            renderer = entity.parsedRenderer(),
            vulkanDriver = entity.parsedVulkanDriver(),
            translatorPreset = entity.parsedTranslatorPreset(),
            hookDllCandidates = entity.parsedHookDlls(),
            disabledHookDlls = entity.parsedDisabledHookDlls(),
            videoSafeMode = entity.videoSafeMode,
            resolution = entity.resolution,
            virtualDesktop = entity.virtualDesktop,
            verboseDiagnostics = verboseDiagnostics,
            engineId = entity.engineId,
            chromiumSoftwareMode = true,
            mountVirtualCdRom = entity.mountVirtualCdRom,
            peArchitecture = entity.parsedArchitecture(),
            workKey = entity.workKey(),
            launchTrack = LaunchTrack.WINDOWS_WINE,
        ).also { lastWindowsLaunch = effective }
    }

    suspend fun saveAutoExitCover(gameDirPath: String, jpegBytes: ByteArray): Boolean =
        writeCover(gameDirPath, jpegBytes, manual = false)

    suspend fun saveCustomCover(gameDirPath: String, jpegBytes: ByteArray): Boolean =
        writeCover(gameDirPath, jpegBytes, manual = true)

    private suspend fun writeCover(gameDirPath: String, jpegBytes: ByteArray, manual: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            coverMutex.withLock {
                require(jpegBytes.isNotEmpty()) { "封面图片为空" }
                val entries = gameDao.findByDirPath(gameDirPath)
                if (entries.isEmpty()) return@withLock false
                val key = ShioriRuntimeManager.workKeyForDirectory(File(gameDirPath))
                val autoPath = "covers/$key.jpg"
                if (!manual && entries.any { it.customCoverPath != null && it.customCoverPath != autoPath }) {
                    return@withLock false
                }
                // Distinct file names protect a manual choice even if an exit callback arrives late.
                val relative = if (manual) "covers/$key-manual.jpg" else autoPath
                val target = File(filesDir, relative)
                val dir = checkNotNull(target.parentFile)
                dir.mkdirs()
                val tmp = File.createTempFile("cover-", ".tmp", dir)
                try {
                    FileOutputStream(tmp).use { out ->
                        out.write(jpegBytes)
                        out.fd.sync()
                    }
                    check(tmp.renameTo(target)) { "封面写入失败" }
                } finally {
                    tmp.delete()
                }
                gameDao.updateCustomCoverPathByDir(gameDirPath, relative)
                true
            }
        }

    /** The existing dialog takes a list only. Surface errors via the storage notice channel. */
    suspend fun locateSaves(entity: GameEntryEntity): List<SaveLocationSummary> = try {
        saves.locateSaves(entity)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val notify = onSaveLookupError ?: throw error
        notify("存档定位失败：${error.message ?: "请检查存储权限"}")
        emptyList()
    }
    suspend fun exportSaves(entity: GameEntryEntity) = saves.exportSaves(entity)
    suspend fun importSaves(entity: GameEntryEntity, inputZip: File) = saves.importSaves(entity, inputZip)

    suspend fun getDiagnosticLogStats() = diagnostics.getDiagnosticLogStats()
    suspend fun clearDiagnosticLogs() = diagnostics.clearDiagnosticLogs()

    suspend fun exportDiagnosticBundle(
        sessionId: String,
        game: GameEntryEntity?,
        extraLogs: Map<String, String> = emptyMap(),
        rawDebugMode: Boolean = false,
    ) = diagnostics.exportDiagnosticBundle(sessionId, game, extraLogs, rawDebugMode)

    internal suspend fun buildEnvironmentSnapshotForTelemetry(
        statusOverride: RuntimeInstallStatus? = null,
        includeLivePrefixInspection: Boolean = true,
        prefixInspectionSkippedNote: String? = null,
        prefixDir: File? = null,
    ) = diagnostics.buildEnvironmentSnapshotForTelemetry(
        statusOverride, includeLivePrefixInspection, prefixInspectionSkippedNote, prefixDir,
    )

    internal fun captureProcessLogcatForTelemetry() = diagnostics.captureProcessLogcatForTelemetry()

    internal data class LogcatCaptureResult(
        val output: String,
        val exitCode: Int,
        val timedOut: Boolean,
    )

    companion object {
        internal fun extractThirdPartySoftwareSections(regFile: File, maxSections: Int = 80) =
            DiagnosticExporter.extractThirdPartySoftwareSections(regFile, maxSections)

        internal fun readBoundedTail(reader: BufferedReader, maxLines: Int = 1500, maxBytes: Int = 256 * 1024) =
            DiagnosticExporter.readBoundedTail(reader, maxLines, maxBytes)

        internal fun formatLogcatCapture(pid: String, main: LogcatCaptureResult, fallbackCrash: () -> LogcatCaptureResult) =
            DiagnosticExporter.formatLogcatCapture(pid, main, fallbackCrash)

        internal fun formatHotfixRulesStatusLine(
            activeVersion: Long?,
            builtinBaseline: Long = HotfixRulesConstants.BUILTIN_RULES_VERSION,
            quarantinedVersion: Long? = null,
        ) = DiagnosticExporter.formatHotfixRulesStatusLine(activeVersion, builtinBaseline, quarantinedVersion)

        internal fun shouldBackfillUnityVirtualDesktop(
            engineId: String,
            currentVirtualDesktop: Boolean,
            alreadyMigratedIds: Set<String>,
            entryId: String,
        ): Boolean = engineId.equals("unity", ignoreCase = true) &&
            !currentVirtualDesktop &&
            entryId !in alreadyMigratedIds

        internal fun resolveCrossProcessLauncherArm64EcBackfillTarget(
            currentWineRuntime: String,
            isCrossProcessLauncher: Boolean,
            isRegistryHelper: Boolean,
            arm64EcReady: Boolean,
            alreadyMigratedIds: Set<String>,
            entryId: String,
            // Only pre-v4 callers need the old one-off marker. An explicit source takes precedence.
            wineRuntimeSource: String? = if (entryId in alreadyMigratedIds) {
                ConfigValueSource.MANUAL.name
            } else ConfigValueSource.AUTO.name,
        ): WineRuntimeMode? {
            if (wineRuntimeSource != ConfigValueSource.AUTO.name) return null
            if (!arm64EcReady || isRegistryHelper || !isCrossProcessLauncher) return null
            if (!currentWineRuntime.equals(WineRuntimeMode.WOW64_BOX64.name, ignoreCase = true)) return null
            return WineRuntimeMode.ARM64EC_FEX
        }

        internal fun resolveD3d9DxvkBackfillTarget(
            engineId: String,
            currentRenderer: String,
            pe: PeInspectionResult,
            isRegistryHelper: Boolean,
            isChromium: Boolean = false,
            gpuRenderer: String?,
            alreadyMigratedIds: Set<String>,
            entryId: String,
        ): RendererBackend? {
            if (isRegistryHelper || isChromium) return null
            if (!currentRenderer.equals(RendererBackend.WINED3D.name, ignoreCase = true)) return null
            if (entryId in alreadyMigratedIds) return null
            // The old one-off DXVK migration was restricted to Adreno, even though the
            // current router can recommend Sarek for new D3D9 imports on other GPUs.
            if (AdrenoPresetRouter.detectAdrenoGeneration(gpuRenderer) == AdrenoGeneration.OTHER_GPU) return null
            // 64-bit Unity/Unreal already defaulted to DXVK prior to v0.2.13, so a WINED3D
            // value here reflects an explicit pre-upgrade user choice that must never be overwritten.
            val wasLegacyModern64 = pe.architecture in setOf(PeArchitecture.X86_64, PeArchitecture.ARM64) &&
                engineId.lowercase(Locale.ROOT) in setOf("unity", "unreal")
            if (wasLegacyModern64) return null
            val recommended = AdrenoPresetRouter.recommendPreset(
                engine = EngineMatch(engineId = engineId, displayName = engineId, confidence = 100, matchedSignals = emptyList()),
                pe = pe,
                gpuRenderer = gpuRenderer,
            ).renderer
            return recommended.takeIf {
                it == RendererBackend.DXVK_MODERN || it == RendererBackend.DXVK_SAREK
            }
        }

        internal fun resolveSystemNnnWineD3dBackfillTarget(
            engineId: String,
            currentRenderer: String,
            rendererSource: String?,
            pe: PeInspectionResult,
            isRegistryHelper: Boolean,
            isChromium: Boolean = false,
        ): RendererBackend? {
            if (rendererSource != ConfigValueSource.AUTO.name || isRegistryHelper || isChromium) return null
            if (!engineId.equals("systemnnn", ignoreCase = true)) return null
            if (!currentRenderer.equals(RendererBackend.CNC_DDRAW.name, ignoreCase = true)) return null
            if (pe.usesDirect3d9 || pe.usesDirect3d11 || pe.requiresD3dx9) return null
            return RendererBackend.WINED3D
        }

        internal fun resolveD3d9SarekBackfillTarget(
            engineId: String,
            currentRenderer: String,
            pe: PeInspectionResult,
            isRegistryHelper: Boolean,
            isChromium: Boolean = false,
            gpuRenderer: String?,
            alreadyMigratedIds: Set<String>,
            priorManualOrBackfilledIds: Set<String> = emptySet(),
            entryId: String,
        ): RendererBackend? {
            if (isRegistryHelper || isChromium) return null
            if (!currentRenderer.equals(RendererBackend.DXVK_MODERN.name, ignoreCase = true)) return null
            if (entryId in alreadyMigratedIds || entryId in priorManualOrBackfilledIds) return null
            if (pe.architecture != PeArchitecture.X86_32 || pe.usesDirect3d11) return null
            val recommended = AdrenoPresetRouter.recommendPreset(
                engine = EngineMatch(engineId = engineId, displayName = engineId, confidence = 100, matchedSignals = emptyList()),
                pe = pe,
                gpuRenderer = gpuRenderer,
            ).renderer
            return recommended.takeIf { it == RendererBackend.DXVK_SAREK }
        }
    }
}
