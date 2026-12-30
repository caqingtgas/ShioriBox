package io.github.caqingtgas.shioribox.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesState
import io.github.caqingtgas.shioribox.core.saves.SaveLocationSummary
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.HealthCheckResult
import io.github.caqingtgas.shioribox.diag.PairingParseResult
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.TelemetryPairingParser
import io.github.caqingtgas.shioribox.diag.TelemetryPairingPayload
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStatus
import io.github.caqingtgas.shioribox.diag.normalizeHttpsEndpointUrl
import io.github.caqingtgas.shioribox.diag.validateBearerTokenError
import io.github.caqingtgas.shioribox.diag.validateEndpointUrlError
import io.github.caqingtgas.shioribox.rules.RulesSyncOutcome
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.FastSavePendingException
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.RuntimeProgress
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.runtime.WarmServerResetResult
import io.github.caqingtgas.shioribox.ui.game.findRunnableWindowsExecutable
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import io.github.caqingtgas.shioribox.update.UpdateCheckResult
import io.github.caqingtgas.shioribox.update.UpdateDownloadProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ExecutableCandidate(
    val file: File,
    val relativePath: String,
    val labelZh: String,
)

data class PendingImportChoice(
    val gameDir: File,
    val primaryCandidates: List<ExecutableCandidate>,
    val allCandidates: List<ExecutableCandidate>,
)

data class DeleteWorkGroupBlockedState(
    val group: GameWorkGroup,
    val reasonZh: String,
    val isCorrupt: Boolean,
)

enum class SaveSourceKind {
    FAST_INTERNAL,
    EXTERNAL_DIR,
    CORRUPT_FAST_COPY,
    UNAVAILABLE,
}

data class SaveDialogState(
    val game: GameEntryEntity,
    val locations: List<SaveLocationSummary>,
    val isBusy: Boolean = false,
    val sourceKind: SaveSourceKind = SaveSourceKind.EXTERNAL_DIR,
    val sourceErrorZh: String? = null,
)

data class RuntimeBatchProgress(
    val stageZh: String,
    val currentComponentName: String,
    val completedCount: Int,
    val totalCount: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val overallPercent: Int,
    val canCancel: Boolean = true,
)

data class DownloadedUpdateArtifact(
    val versionCode: Int,
    val tagName: String,
    val apkSha256: String,
    val apkFile: File,
)

data class PendingApkInstallRequest(
    val apkFile: File,
    val manifest: ReleaseManifest,
)

internal object UpdateTargetMatcher {
    fun isMatchingDownload(
        manifest: ReleaseManifest?,
        downloaded: DownloadedUpdateArtifact?,
    ): Boolean {
        if (manifest == null || downloaded == null) return false
        return downloaded.versionCode == manifest.versionCode &&
            downloaded.apkSha256.equals(manifest.apkSha256, ignoreCase = true) &&
            downloaded.apkFile.isFile
    }

    fun isSameTarget(
        manifest: ReleaseManifest?,
        versionCode: Int,
        apkSha256: String,
    ): Boolean {
        if (manifest == null) return false
        return manifest.versionCode == versionCode &&
            manifest.apkSha256.equals(apkSha256, ignoreCase = true)
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ShioriBoxApplication
    val repository = app.repository
    val runtimeManager = app.runtimeManager
    val preferences = app.preferences

    private val runtimeTaskBusy = AtomicBoolean(false)
    private var runtimeTaskJob: Job? = null
    private val telemetryTestBusy = AtomicBoolean(false)
    private val telemetryFlushBusy = AtomicBoolean(false)
    private val appStatusBusy = AtomicBoolean(false)
    private val saveDialogTokenCounter = AtomicLong(0L)
    private val webProbeTokenCounter = AtomicLong(0L)
    private val _pendingPrimaryByDir = MutableStateFlow<Map<String, String>>(emptyMap())
    private val _deleteBlockedState = MutableStateFlow<DeleteWorkGroupBlockedState?>(null)
    val deleteBlockedState: StateFlow<DeleteWorkGroupBlockedState?> = _deleteBlockedState.asStateFlow()

    val games: StateFlow<List<GameEntryEntity>> = repository.observeGames()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val workGroups: StateFlow<List<GameWorkGroup>> = combine(games, _pendingPrimaryByDir) { entries, pending ->
        GameWorkGroup.groupEntries(entries).map { group ->
            val preferredId = pending[group.gameDirPath]
            val preferred = preferredId?.let { id -> group.variants.firstOrNull { it.id == id } }
            if (preferred != null && preferred.id != group.activeEntry.id) {
                group.copy(activeEntry = preferred)
            } else {
                group
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<UserSettings> = preferences.settings

    val fastStorageStates: StateFlow<Map<String, FastGameStorageState>> = app.fastGameStorageManager.states

    private val fastImportJobs = ConcurrentHashMap<String, Job>()
    private val pendingLargeSaveExportGroup = AtomicReference<GameWorkGroup?>(null)

    val telemetryConfig: StateFlow<TelemetryConfig> = preferences.telemetryConfig
    val telemetryQueueStatus: StateFlow<TelemetryQueueStatus> = app.telemetryCoordinator.queueStatus
    val hotfixRulesState: StateFlow<HotfixRulesState> = app.hotfixRulesSyncer.state

    val catalog: StateFlow<List<RuntimeComponentSpec>> = hotfixRulesState
        .map { state -> RuntimeCatalog.effectiveComponents(state.activeBundle) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, RuntimeCatalog.effectiveComponents())

    private val _isTestingTelemetry = MutableStateFlow(false)
    val isTestingTelemetry: StateFlow<Boolean> = _isTestingTelemetry.asStateFlow()

    private val _isFlushingTelemetry = MutableStateFlow(false)
    val isFlushingTelemetry: StateFlow<Boolean> = _isFlushingTelemetry.asStateFlow()

    private val _isSubmittingAppStatus = MutableStateFlow(false)
    val isSubmittingAppStatus: StateFlow<Boolean> = _isSubmittingAppStatus.asStateFlow()

    private val _isVerifyingPairing = MutableStateFlow(false)
    val isVerifyingPairing: StateFlow<Boolean> = _isVerifyingPairing.asStateFlow()

    private val _pairingError = MutableStateFlow<String?>(null)
    val pairingError: StateFlow<String?> = _pairingError.asStateFlow()

    private val _pendingPairing = MutableStateFlow<TelemetryPairingPayload?>(null)
    val pendingPairing: StateFlow<TelemetryPairingPayload?> = _pendingPairing.asStateFlow()

    private val _availableUpdate = MutableStateFlow<ReleaseManifest?>(null)
    val availableUpdate: StateFlow<ReleaseManifest?> = _availableUpdate.asStateFlow()

    private val _updateBannerDismissed = MutableStateFlow(false)
    val updateBannerDismissed: StateFlow<Boolean> = _updateBannerDismissed.asStateFlow()

    private val _isCheckingUpdates = MutableStateFlow(false)
    val isCheckingUpdates: StateFlow<Boolean> = _isCheckingUpdates.asStateFlow()

    private val _updateDownloadProgress = MutableStateFlow<UpdateDownloadProgress?>(null)
    val updateDownloadProgress: StateFlow<UpdateDownloadProgress?> = _updateDownloadProgress.asStateFlow()

    private val _downloadedUpdate = MutableStateFlow<DownloadedUpdateArtifact?>(null)
    val downloadedUpdate: StateFlow<DownloadedUpdateArtifact?> = _downloadedUpdate.asStateFlow()

    private val _installApkEvents = MutableSharedFlow<Pair<File, ReleaseManifest>>(extraBufferCapacity = 2)
    val installApkEvents: SharedFlow<Pair<File, ReleaseManifest>> = _installApkEvents.asSharedFlow()

    private val updateTargetLock = Any()
    private val pendingInstallLock = Any()
    private var pendingInstallAfterPermission: PendingApkInstallRequest? = null

    private var updateDownloadJob: Job? = null
    @Volatile
    private var activeDownloadTarget: Pair<Int, String>? = null
    private val updateDownloadGen = MonotonicDownloadGeneration()
    private val updateCheckBusy = AtomicBoolean(false)

    private val _selectedGroupDirPath = MutableStateFlow<String?>(null)
    val selectedGroupDirPath: StateFlow<String?> = _selectedGroupDirPath.asStateFlow()

    private val _diagnosticTargetGameId = MutableStateFlow<String?>(null)
    val diagnosticTargetGameId: StateFlow<String?> = _diagnosticTargetGameId.asStateFlow()

    private val _selectedGroupWebProbe = MutableStateFlow(WebGameProbeResult())
    val selectedGroupWebProbe: StateFlow<WebGameProbeResult> = _selectedGroupWebProbe.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(runtimeManager.getStatus())
    val runtimeStatus: StateFlow<RuntimeInstallStatus> = _runtimeStatus.asStateFlow()

    private val _runtimeProgress = MutableStateFlow<RuntimeProgress?>(null)
    val runtimeProgress: StateFlow<RuntimeProgress?> = _runtimeProgress.asStateFlow()

    private val _runtimeBatchProgress = MutableStateFlow<RuntimeBatchProgress?>(null)
    val runtimeBatchProgress: StateFlow<RuntimeBatchProgress?> = _runtimeBatchProgress.asStateFlow()

    private val _isMaintenanceBusy = MutableStateFlow(false)
    val isMaintenanceBusy: StateFlow<Boolean> = _isMaintenanceBusy.asStateFlow()

    private val _isResettingWarm = MutableStateFlow(false)
    val isResettingWarm: StateFlow<Boolean> = _isResettingWarm.asStateFlow()

    private val _logStats = MutableStateFlow(0 to 0L)
    val logStats: StateFlow<Pair<Int, Long>> = _logStats.asStateFlow()

    private val _pendingImport = MutableStateFlow<PendingImportChoice?>(null)
    val pendingImport: StateFlow<PendingImportChoice?> = _pendingImport.asStateFlow()

    private val _saveDialog = MutableStateFlow<SaveDialogState?>(null)
    val saveDialog: StateFlow<SaveDialogState?> = _saveDialog.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _shareFileEvents = MutableSharedFlow<Pair<File, String>>(extraBufferCapacity = 4)
    val shareFileEvents: SharedFlow<Pair<File, String>> = _shareFileEvents.asSharedFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            repository.refreshLegacyEntriesOnStartup()
            _logStats.value = repository.getDiagnosticLogStats()
            if (preferences.settings.value.autoCheckUpdates) {
                checkAllUpdatesInternal(force = false, silent = true)
            }
        }
        viewModelScope.launch {
            app.fastStorageNotices.collect { notice ->
                _messages.tryEmit(notice)
            }
        }
        viewModelScope.launch {
            games.collect { entries ->
                val pending = _pendingPrimaryByDir.value
                if (pending.isNotEmpty()) {
                    val remaining = pending.filterNot { (dir, id) ->
                        entries.none { it.gameDirPath == dir && it.id == id } ||
                            entries.any { it.gameDirPath == dir && it.id == id && it.isPrimaryLaunch }
                    }
                    if (remaining.size != pending.size) {
                        _pendingPrimaryByDir.value = remaining
                    }
                }
                val distinctDirs = entries.mapTo(linkedSetOf()) { it.gameDirPath }
                if (distinctDirs.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        runCatching { app.fastGameStorageManager.refreshKnownExternalDirs(distinctDirs) }
                    }
                }
            }
        }
    }

    fun refreshWebProbeFor(entity: GameEntryEntity?) {
        val token = webProbeTokenCounter.incrementAndGet()
        if (entity == null) {
            _selectedGroupWebProbe.value = WebGameProbeResult()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { repository.probeWebGame(entity) }.getOrDefault(WebGameProbeResult())
            if (webProbeTokenCounter.get() == token) {
                _selectedGroupWebProbe.value = result
            }
        }
    }

    fun refreshRuntimeStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            _runtimeStatus.value = runtimeManager.getStatus()
            _logStats.value = repository.getDiagnosticLogStats()
            runCatching {
                app.fastGameStorageManager.cleanupOrphanStagingAndRefresh()
                val dirs = games.value.mapTo(linkedSetOf()) { it.gameDirPath }
                if (dirs.isNotEmpty()) {
                    app.fastGameStorageManager.refreshKnownExternalDirs(dirs)
                }
            }
        }
    }

    fun isFastStorageBusy(gameDirPath: String): Boolean =
        app.fastGameStorageManager.isBusyForDir(gameDirPath)

    // Exceptions from file providers and HTTP clients can include full paths, URLs or credentials.
    private fun logFailure(
        tag: String,
        action: String,
        error: Throwable? = null,
        gameDirPath: String? = null,
        componentId: String? = null,
    ) {
        val event = buildString {
            append(action)
            gameDirPath?.let { append(" dirKey=${FastGameStorageManager.computeDirKey(File(it))}") }
            componentId?.let { append(" componentId=$it") }
            error?.let { append(" error=${it.javaClass.simpleName}") }
            error?.cause?.let { append(" cause=${it.javaClass.simpleName}") }
            if (error is FastSavePendingException) append(" outcome=${error.syncResult.outcome}")
        }
        LauncherLogger.error(runtimeManager.getLogsDir(), tag, event)
    }

    fun importGameToFastStorage(group: GameWorkGroup) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再导入高速空间")
            return
        }
        val normDir = FastGameStorageManager.normalizeExternalPath(group.gameDirPath)
        if (fastImportJobs[normDir]?.isActive == true || app.fastGameStorageManager.isBusyForDir(normDir)) {
            _messages.tryEmit("《${group.title}》正在处理高速空间，请稍候")
            return
        }
        val job = viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = app.fastGameStorageManager.importToFastStorage(
                    externalDirPath = group.gameDirPath,
                    sessionActiveCheck = { app.launchOrchestrator.isSessionActive() },
                )
                res.onSuccess { st ->
                    _messages.tryEmit(
                        "《${group.title}》已导入高速空间（${FastGameStorageManager.formatByteSizeZh(st.totalBytes)}），下次启动自动加速",
                    )
                }.onFailure { err ->
                    val detail = err.message?.let { CrashDoctorEngine.scrubSensitivePaths(it, group.gameDirPath) }
                        ?.lineSequence()?.firstOrNull()?.take(240)
                    logFailure("FastStorage", "Import failed" + (detail?.let { " message=$it" } ?: ""), err, group.gameDirPath)
                    _messages.tryEmit("导入失败：${err.message ?: "请检查可用空间与目录权限"}")
                }
            } catch (_: CancellationException) {
                _messages.tryEmit("已取消导入《${group.title}》高速空间")
            } finally {
                fastImportJobs.remove(normDir)
            }
        }
        fastImportJobs[normDir] = job
    }

    fun cancelFastStorageImport(gameDirPath: String) {
        val normDir = FastGameStorageManager.normalizeExternalPath(gameDirPath)
        fastImportJobs.remove(normDir)?.cancel()
    }

    fun releaseFastStorage(group: GameWorkGroup) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再释放空间")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val res = app.fastGameStorageManager.releaseFastCopy(
                externalDirPath = group.gameDirPath,
                sessionActiveCheck = { app.launchOrchestrator.isSessionActive() },
                deleteRunner = { deleteAction ->
                    app.launchOrchestrator.withMaintenanceLock("FAST_STORAGE_RELEASE") {
                        deleteAction()
                    }
                },
            )
            res.onSuccess { sync ->
                val detail = if (sync.syncedFileCount > 0) {
                    "已回写 ${sync.syncedFileCount} 个变动文件并释放高速空间"
                } else {
                    "已释放《${group.title}》高速空间，原目录文件完好保留"
                }
                _messages.tryEmit(detail)
            }.onFailure { err ->
                logFailure("FastStorage", "Release failed", err, group.gameDirPath)
                _messages.tryEmit(err.message ?: "释放空间失败，已保留高速副本")
            }
        }
    }

    fun retrySyncFastStorageSaves(group: GameWorkGroup, includeLargeFiles: Boolean = false) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再同步存档")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val res = app.fastGameStorageManager.syncModifiedFilesBackToExternal(
                externalDirPath = group.gameDirPath,
                includeLargeFiles = includeLargeFiles,
            )
            res.onSuccess { sync ->
                if (sync.hasPendingIssues) {
                    logFailure("FastStorage", "Sync incomplete outcome=${sync.outcome}", gameDirPath = group.gameDirPath)
                }
                when {
                    sync.errorZh != null -> _messages.tryEmit("存档同步失败：${sync.errorZh}")
                    sync.conflicts.isNotEmpty() ->
                        _messages.tryEmit("检测到 ${sync.conflicts.size} 个双端存档冲突，请在详情页选择保留版本")
                    sync.skippedLargeFiles.isNotEmpty() -> {
                        val preview = sync.skippedLargeFiles.take(3).joinToString("、")
                        _messages.tryEmit("有超过 32 MB 的变动文件未自动回写（$preview），可选择流式回写或导出释放")
                    }
                    sync.syncedFileCount > 0 ->
                        _messages.tryEmit("已回写 ${sync.syncedFileCount} 个变动文件至原目录")
                    else ->
                        _messages.tryEmit("高速空间与原目录存档已保持一致")
                }
            }.onFailure { err ->
                logFailure("FastStorage", "Sync failed", err, group.gameDirPath)
                _messages.tryEmit("存档同步失败：${err.message ?: "请检查目录权限或手动导出存档"}")
            }
        }
    }

    fun resolveFastStorageConflict(group: GameWorkGroup, relPath: String, keepInternal: Boolean) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再处理冲突")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val res = app.fastGameStorageManager.resolveConflict(
                externalDirPath = group.gameDirPath,
                relPath = relPath,
                keepInternal = keepInternal,
            )
            res.onSuccess { sync ->
                val chosen = if (keepInternal) "高速空间版本" else "原目录版本"
                val extra = if (sync.conflicts.isNotEmpty()) "，还剩 ${sync.conflicts.size} 处冲突待确认" else ""
                _messages.tryEmit("已保留「$relPath」的$chosen$extra")
            }.onFailure { err ->
                logFailure("FastStorage", "Resolve conflict failed", err, group.gameDirPath)
                _messages.tryEmit("冲突处理失败：${err.message ?: "请重新同步后确认"}")
            }
        }
    }

    fun prepareLargeSaveExport(group: GameWorkGroup): String? {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再导出释放")
            return null
        }
        if (app.fastGameStorageManager.isBusyForDir(group.gameDirPath)) {
            _messages.tryEmit("《${group.title}》正在处理高速空间，请稍候")
            return null
        }
        pendingLargeSaveExportGroup.set(group)
        val safeName = group.title.replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]"), "_").take(32).ifBlank { "shioribox" }
        return "${safeName}_large_saves_${System.currentTimeMillis()}.zip"
    }

    fun cancelPendingLargeSaveExport(emitNotice: Boolean = true) {
        val cancelled = pendingLargeSaveExportGroup.getAndSet(null)
        if (cancelled != null && emitNotice) {
            _messages.tryEmit("已取消导出《${cancelled.title}》大存档，高速副本已原样保留")
        }
    }

    fun completeLargeSaveExportAndRelease(destinationUri: Uri) {
        val group = pendingLargeSaveExportGroup.getAndSet(null) ?: return
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再导出释放")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = executeLargeSaveExportAndRelease(
                exportLargeSaves = {
                    app.fastGameStorageManager.exportLargeSavesToStream(
                        externalDirPath = group.gameDirPath,
                        outputStreamProvider = {
                            runCatching { app.contentResolver.openOutputStream(destinationUri, "wt") }.getOrNull()
                                ?: app.contentResolver.openOutputStream(destinationUri)
                                ?: error("无法写入所选导出位置")
                        },
                        verifyStreamProvider = {
                            app.contentResolver.openInputStream(destinationUri)
                                ?: error("无法回读校验已导出的 ZIP 文件")
                        },
                        sessionActiveCheck = { app.launchOrchestrator.isSessionActive() },
                    )
                },
                releaseFastCopy = { verifiedExport ->
                    app.fastGameStorageManager.releaseFastCopy(
                        externalDirPath = group.gameDirPath,
                        verifiedExport = verifiedExport,
                        sessionActiveCheck = { app.launchOrchestrator.isSessionActive() },
                        deleteRunner = { deleteAction ->
                            app.launchOrchestrator.withMaintenanceLock("FAST_STORAGE_EXPORT_RELEASE") {
                                deleteAction()
                            }
                        },
                    )
                },
            )
            if (!outcome.releasedFastCopy) {
                val action = if (outcome.exportedAndVerified) "Release after export failed" else "Large save export failed"
                logFailure("FastStorage", action, gameDirPath = group.gameDirPath)
            }
            _messages.tryEmit(outcome.userMessageZh)
        }
    }

    fun recoverCorruptFastSaves(group: GameWorkGroup) {
        viewModelScope.launch(Dispatchers.IO) {
            val exportsDir = File(app.filesDir, "exports").apply { mkdirs() }
            val safeName = group.title.replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]"), "_").take(32)
            val exportZip = File(exportsDir, "${safeName}_rescue_${System.currentTimeMillis()}.zip")
            val res = app.fastGameStorageManager.recoverFastSaves(group.gameDirPath, exportZip)
            res.onSuccess { count ->
                _messages.tryEmit("已打包救援副本共 $count 个文件")
                _shareFileEvents.tryEmit(exportZip to "application/zip")
            }.onFailure { err ->
                logFailure("FastStorage", "Rescue failed", err, group.gameDirPath)
                runCatching { exportZip.delete() }
                _messages.tryEmit("救援导出失败：${err.message ?: "未找到可救援文件"}")
            }
        }
    }

    fun discardCorruptFastCopy(group: GameWorkGroup) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有作品正在运行，请先退出后再清理异常副本")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val res = app.fastGameStorageManager.discardCorruptCopy(group.gameDirPath)
            res.onSuccess {
                _messages.tryEmit("已清理《${group.title}》损坏的高速副本，原目录文件不受影响")
            }.onFailure { err ->
                logFailure("FastStorage", "Discard failed", err, group.gameDirPath)
                _messages.tryEmit("清理失败：${err.message ?: "请稍后重试"}")
            }
        }
    }

    fun refreshLogStats() {
        viewModelScope.launch(Dispatchers.IO) {
            _logStats.value = repository.getDiagnosticLogStats()
        }
    }

    fun clearDiagnosticLogs() {
        viewModelScope.launch {
            val removed = repository.clearDiagnosticLogs()
            _logStats.value = repository.getDiagnosticLogStats()
            _messages.tryEmit(if (removed > 0) "已清空 $removed 个历史诊断日志文件" else "当前没有可清理的历史诊断日志")
        }
    }

    fun resetWarmContainer() {
        if (_isResettingWarm.value) return
        _isResettingWarm.value = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    app.launchOrchestrator.shutdownWarmWineServer("SETTINGS_MANUAL_RESET")
                }
                when (result) {
                    WarmServerResetResult.ResetOk ->
                        _messages.tryEmit("已释放温热后台容器，下次启动将全新初始化")
                    WarmServerResetResult.DeferredSessionActive ->
                        _messages.tryEmit("当前有作品正在退出收尾，将在结束后自动释放")
                    is WarmServerResetResult.CleanupFailed ->
                        _messages.tryEmit("释放未完全确认：${result.detail}")
                }
            } finally {
                _isResettingWarm.value = false
            }
        }
    }

    fun selectWorkGroup(gameDirPath: String?) {
        _selectedGroupDirPath.value = gameDirPath
    }

    fun selectDiagnosticTargetGame(gameId: String?) {
        _diagnosticTargetGameId.value = gameId
    }

    fun switchActiveVariant(gameDirPath: String, entryId: String) {
        _pendingPrimaryByDir.value = _pendingPrimaryByDir.value + (gameDirPath to entryId)
        viewModelScope.launch {
            runCatching { repository.setPrimaryVariant(gameDirPath, entryId) }
                .onFailure {
                    if (_pendingPrimaryByDir.value[gameDirPath] == entryId) {
                        _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - gameDirPath
                    }
                }
        }
    }

    fun inspectDirectoryForImport(dir: File) {
        viewModelScope.launch {
            if (!dir.exists() || !dir.isDirectory) {
                _messages.tryEmit("目录不存在或无访问权限：${dir.absolutePath}")
                return@launch
            }
            val canonDir = withContext(Dispatchers.IO) { dir.canonicalFile }
            val allEntries = repository.discoverExecutables(canonDir)
            if (allEntries.isEmpty()) {
                // 二次兜底探测纯网页目录（明文 HTML5 / Tyrano / RPG Maker / Electron app.asar）
                val webProbe = withContext(Dispatchers.IO) { WebGameDetector.probe(canonDir) }
                val webRel = webProbe.asarRelativePath ?: webProbe.entryRelativePath
                if (webProbe.canRunInNativeWebView && !webRel.isNullOrBlank()) {
                    finalizeImport(canonDir, File(canonDir, webRel))
                    return@launch
                }
                _messages.tryEmit("该目录内未找到可运行的游戏程序或网页入口")
                return@launch
            }
            val primaryEntries = repository.discoverPrimaryExecutables(canonDir)
            if (allEntries.size == 1) {
                finalizeImport(canonDir, allEntries.first())
                return@launch
            }
            val primaryCandidates = primaryEntries.map { entry ->
                ExecutableCandidate(
                    file = entry,
                    relativePath = runCatching { entry.relativeTo(canonDir).invariantSeparatorsPath }.getOrElse { entry.name },
                    labelZh = repository.classifyExecutableLabel(entry, canonDir),
                )
            }
            val allCandidates = allEntries.map { entry ->
                ExecutableCandidate(
                    file = entry,
                    relativePath = runCatching { entry.relativeTo(canonDir).invariantSeparatorsPath }.getOrElse { entry.name },
                    labelZh = repository.classifyExecutableLabel(entry, canonDir),
                )
            }
            _pendingImport.value = PendingImportChoice(
                gameDir = canonDir,
                primaryCandidates = primaryCandidates,
                allCandidates = allCandidates,
            )
        }
    }

    fun dismissPendingImport() {
        _pendingImport.value = null
    }

    fun finalizeImport(dir: File, exe: File) {
        _pendingImport.value = null
        viewModelScope.launch {
            val defaultAutoFit = settings.value.gestureConfig.autoFitActiveWindow
            runCatching { repository.importGame(dir, exe, makePrimary = true, defaultAutoFit = defaultAutoFit) }
                .onSuccess { imported ->
                    _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - imported.gameDirPath
                    _selectedGroupDirPath.value = imported.gameDirPath
                    refreshWebProbeFor(imported)
                    val extra = when {
                        imported.isWebEntry() -> "，将使用内置轻运行舱启动"
                        else -> {
                            val dllCount = imported.parsedHookDlls().count { it.safeToAutoOverride }
                            if (dllCount > 0) "，已自动启用 $dllCount 个外挂补丁" else ""
                        }
                    }
                    _messages.tryEmit("已收录《${imported.title}》$extra")
                }
                .onFailure { err ->
                    _messages.tryEmit("导入失败：${err.message ?: "无法读取作品目录"}")
                }
        }
    }

    fun finalizeImportAll(dir: File, executables: List<File>) {
        _pendingImport.value = null
        viewModelScope.launch {
            val defaultAutoFit = settings.value.gestureConfig.autoFitActiveWindow
            runCatching { repository.importAllExecutables(dir, executables, defaultAutoFit = defaultAutoFit) }
                .onSuccess { list ->
                    val first = list.firstOrNull() ?: return@onSuccess
                    _selectedGroupDirPath.value = first.gameDirPath
                    refreshWebProbeFor(first)
                    _messages.tryEmit("已收录《${first.title}》共 ${list.size} 个启动项")
                }
                .onFailure { err ->
                    _messages.tryEmit("批量导入失败：${err.message ?: "无法读取作品目录"}")
                }
        }
    }

    fun updateGameLocale(gameId: String, locale: GameLocale) {
        viewModelScope.launch { repository.updateLocale(gameId, locale) }
    }

    fun updateGameLaunchTrack(gameId: String, track: LaunchTrack) {
        viewModelScope.launch { repository.updateLaunchTrack(gameId, track) }
    }

    fun updateGameVideoSafeMode(gameId: String, enabled: Boolean) {
        viewModelScope.launch { repository.updateVideoSafeMode(gameId, enabled) }
    }

    fun updateGameAutoFitWindow(gameId: String, enabled: Boolean) {
        viewModelScope.launch { repository.updateAutoFitWindow(gameId, enabled) }
    }

    fun updateGameDisabledHookDlls(gameId: String, disabled: Set<String>) {
        viewModelScope.launch { repository.updateDisabledHookDlls(gameId, disabled) }
    }

    fun updateGameRenderer(gameId: String, renderer: RendererBackend) {
        viewModelScope.launch { repository.updateRenderer(gameId, renderer) }
    }

    fun updateGameVulkanDriver(gameId: String, driver: VulkanDriverMode) {
        viewModelScope.launch { repository.updateVulkanDriver(gameId, driver) }
    }

    fun updateGameWineRuntime(gameId: String, runtime: WineRuntimeMode) {
        viewModelScope.launch { repository.updateWineRuntime(gameId, runtime) }
    }

    fun updateGameTranslatorPreset(gameId: String, preset: TranslatorPreset) {
        viewModelScope.launch { repository.updateTranslatorPreset(gameId, preset) }
    }

    fun updateGameResolution(gameId: String, resolution: String) {
        viewModelScope.launch { repository.updateResolution(gameId, resolution) }
    }

    fun updateGameVirtualDesktop(gameId: String, enabled: Boolean) {
        viewModelScope.launch { repository.updateVirtualDesktop(gameId, enabled) }
    }

    fun updateGameMountVirtualCdRom(gameId: String, enabled: Boolean) {
        viewModelScope.launch { repository.updateMountVirtualCdRom(gameId, enabled) }
    }

    fun rescanGame(entity: GameEntryEntity) {
        viewModelScope.launch {
            val rescanResult = runCatching { repository.rescanGame(entity) }
            val err = rescanResult.exceptionOrNull()
            if (err is CancellationException) throw err
            if (err != null) {
                refreshWebProbeFor(entity)
                val runnableExe = withContext(Dispatchers.IO) {
                    findRunnableWindowsExecutable(File(entity.gameDirPath))
                }
                val reason = err.message?.takeIf { it.isNotBlank() } ?: "目录入口或运行环境发生变化"
                if (runnableExe != null) {
                    _messages.tryEmit("重新扫描提示：$reason；目录内存在「${runnableExe.name}」，可点击「添加程序」切回 Windows 兼容层")
                } else {
                    _messages.tryEmit("重新扫描失败：$reason")
                }
                return@launch
            }
            val updated = rescanResult.getOrNull()
            if (updated != null) {
                refreshWebProbeFor(updated)
                _messages.tryEmit("已重新识别《${updated.title}》")
            } else {
                val runnableExe = withContext(Dispatchers.IO) {
                    findRunnableWindowsExecutable(File(entity.gameDirPath))
                }
                if (runnableExe != null) {
                    _messages.tryEmit("原启动文件已变化；目录内存在「${runnableExe.name}」，可点击「添加程序」导入并切回 Windows 兼容层")
                } else {
                    _messages.tryEmit("原目录或启动文件不存在，无法重新扫描")
                }
            }
        }
    }

    fun deleteVariant(entity: GameEntryEntity) {
        viewModelScope.launch {
            _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - entity.gameDirPath
            val siblingCount = workGroups.value
                .firstOrNull { it.gameDirPath == entity.gameDirPath }
                ?.variants?.size ?: 1
            try {
                repository.deleteGame(entity.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("Library", "Delete variant failed", e, entity.gameDirPath)
                _messages.tryEmit("启动项移除失败：${e.message ?: "请稍后重试"}")
                return@launch
            }
            if (siblingCount <= 1 && _selectedGroupDirPath.value == entity.gameDirPath) {
                _selectedGroupDirPath.value = null
            }
            _messages.tryEmit("已移除启动项「${entity.displayVariantTitle()}」（本地文件未删除）")
        }
    }

    fun dismissDeleteBlocked() {
        _deleteBlockedState.value = null
    }

    private fun blockDelete(group: GameWorkGroup, reasonZh: String, error: Throwable? = null) {
        val state = app.fastGameStorageManager.getStateForDir(group.gameDirPath)
        val corrupt = state?.phase == FastGameCopyPhase.CORRUPT
        logFailure("Library", "Delete blocked phase=${state?.phase} outcome=${state?.syncOutcome}", error, group.gameDirPath)
        _deleteBlockedState.value = DeleteWorkGroupBlockedState(group, reasonZh, isCorrupt = corrupt)
    }

    private suspend fun removeWorkGroupRecord(group: GameWorkGroup, message: String) {
        _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - group.gameDirPath
        try {
            repository.deleteWorkGroup(group.gameDirPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logFailure("Library", "Delete work group failed", e, group.gameDirPath)
            _messages.tryEmit("书架记录移除失败：${e.message ?: "请稍后重试"}")
            return
        }
        if (_selectedGroupDirPath.value == group.gameDirPath) _selectedGroupDirPath.value = null
        if (_deleteBlockedState.value?.group?.gameDirPath == group.gameDirPath) dismissDeleteBlocked()
        val key = FastGameStorageManager.computeDirKey(File(group.gameDirPath))
        LauncherLogger.info(runtimeManager.getLogsDir(), "Library", "Deleted work group dirKey=$key")
        _messages.tryEmit(message)
    }

    fun confirmForceDeleteWorkGroup(group: GameWorkGroup) {
        if (app.launchOrchestrator.isSessionActive()) {
            logFailure("Library", "Force delete blocked by active session", gameDirPath = group.gameDirPath)
            _messages.tryEmit("当前有作品正在运行，请先退出后再丢弃高速副本")
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                app.fastGameStorageManager.forceDiscardFastCopy(
                    group.gameDirPath,
                    sessionActiveCheck = { app.launchOrchestrator.isSessionActive() },
                    deleteRunner = { action ->
                        app.launchOrchestrator.withMaintenanceLock("FAST_STORAGE_FORCE_DISCARD") { action() }
                    },
                )
            }
            result.onFailure { err ->
                logFailure("Library", "Force discard failed", err, group.gameDirPath)
                _messages.tryEmit("高速副本丢弃失败，已保留作品记录：${err.message ?: "请稍后重试"}")
                return@launch
            }
            removeWorkGroupRecord(group, "已移除《${group.title}》并丢弃高速副本（原目录文件未删除）")
        }
    }

    fun deleteWorkGroup(group: GameWorkGroup, alsoReleaseFastCopy: Boolean = false) {
        viewModelScope.launch {
            val storage = app.fastGameStorageManager
            if (storage.isBusyForDir(group.gameDirPath)) {
                logFailure("Library", "Delete blocked by storage operation", gameDirPath = group.gameDirPath)
                _messages.tryEmit("该作品正在处理高速空间，请先等待或取消后再移除")
                return@launch
            }
            val fastState = storage.getStateForDir(group.gameDirPath) ?: withContext(Dispatchers.IO) {
                storage.refreshKnownExternalDirs(listOf(group.gameDirPath))
                storage.getStateForDir(group.gameDirPath)
            }
            if (fastState?.phase == FastGameCopyPhase.CORRUPT) {
                blockDelete(group, fastState.lastSyncErrorZh ?: "高速副本异常，请先导出救援存档或丢弃副本")
                return@launch
            }
            if (fastState != null && (fastState.sessionDirty || fastState.hasPendingIssues)) {
                val reason = when {
                    fastState.conflicts.isNotEmpty() -> "有 ${fastState.conflicts.size} 个存档冲突，请先选择要保留的版本"
                    fastState.skippedLargeFiles.isNotEmpty() -> "仍有大存档未回写，请先同步或导出存档"
                    else -> fastState.lastSyncErrorZh ?: "高速副本有未同步的存档，请先重试同步或导出存档"
                }
                blockDelete(group, reason)
                return@launch
            }
            val release = alsoReleaseFastCopy || (fastState != null && fastState.phase != FastGameCopyPhase.NOT_IMPORTED)
            if (release) {
                if (app.launchOrchestrator.isSessionActive()) {
                    logFailure("Library", "Delete blocked by active session", gameDirPath = group.gameDirPath)
                    _messages.tryEmit("当前有作品正在运行，请先退出后再移除并释放高速空间")
                    return@launch
                }
                val releaseRes = withContext(Dispatchers.IO) {
                    app.fastGameStorageManager.releaseFastCopy(
                        externalDirPath = group.gameDirPath,
                        sessionActiveCheck = { app.launchOrchestrator.isSessionActive() },
                        deleteRunner = { deleteAction ->
                            app.launchOrchestrator.withMaintenanceLock("FAST_STORAGE_DELETE_GROUP") {
                                deleteAction()
                            }
                        },
                    )
                }
                releaseRes.onFailure { err ->
                    blockDelete(group, "高速副本未能安全释放，已保留作品记录：${err.message ?: "请先处理存档"}", err)
                    return@launch
                }
            }
            val msg = if (release) {
                "已移除《${group.title}》并释放高速空间（原目录文件未删除）"
            } else {
                "已从书架移除《${group.title}》（本地文件未删除）"
            }
            removeWorkGroupRecord(group, msg)
        }
    }

    fun installRequiredComponentsOnline() {
        installEngineStackOnline(WineRuntimeMode.ARM64EC_FEX)
    }

    fun installBackupWow64StackOnline() {
        installEngineStackOnline(WineRuntimeMode.WOW64_BOX64)
    }

    fun upgradeOutdatedComponentsOnline() {
        installBatchOnline(labelZh = "运行组件升级") {
            val status = runtimeManager.getStatus()
            val effectiveCatalog = RuntimeCatalog.effectiveComponents(hotfixRulesState.value.activeBundle)
            computeOutdatedUpgradeSpecs(effectiveCatalog, status.outdatedIds)
        }
    }

    private fun installEngineStackOnline(targetEngine: WineRuntimeMode) {
        val label = if (targetEngine == WineRuntimeMode.ARM64EC_FEX) "主力运行环境" else "备用兼容引擎"
        installBatchOnline(labelZh = label) {
            val status = runtimeManager.getStatus()
            val missing = runtimeManager.missingComponentsFor(targetEngine)
            val effectiveCatalog = RuntimeCatalog.effectiveComponents(hotfixRulesState.value.activeBundle)
            computeInstallAndUpgradeSpecs(effectiveCatalog, missing, status.outdatedIds)
        }
    }

    private fun installBatchOnline(
        labelZh: String,
        resolveSpecs: () -> List<RuntimeComponentSpec>,
    ) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        runtimeTaskJob = viewModelScope.launch {
            try {
                runCatching {
                    val specs = withContext(Dispatchers.IO) { resolveSpecs() }
                    val totalBytes = specs.sumOf { it.approxSizeBytes.coerceAtLeast(1L) }.coerceAtLeast(1L)
                    var completedBytes = 0L
                    app.launchOrchestrator.withMaintenanceLock("COMPONENT_INSTALL") {
                        specs.forEachIndexed { idx, spec ->
                            val specBytes = spec.approxSizeBytes.coerceAtLeast(1L)
                            val res = runtimeManager.installComponentOnline(spec) { p ->
                                _runtimeProgress.value = p
                                val dlFrac = (p.percent.coerceIn(0, 70) / 70.0)
                                val currentDone = (completedBytes + (specBytes * dlFrac).toLong()).coerceAtMost(totalBytes)
                                val overallPct = (((idx + (p.percent.coerceIn(0, 100) / 100.0)) / specs.size.coerceAtLeast(1)) * 92.0)
                                    .toInt().coerceIn(0, 95)
                                _runtimeBatchProgress.value = RuntimeBatchProgress(
                                    stageZh = p.stageZh,
                                    currentComponentName = spec.displayNameZh,
                                    completedCount = idx,
                                    totalCount = specs.size,
                                    downloadedBytes = currentDone,
                                    totalBytes = totalBytes,
                                    overallPercent = overallPct,
                                    canCancel = p.percent < 75,
                                )
                            }
                            if (res.isFailure) {
                                val err = res.exceptionOrNull()
                                if (err is CancellationException) throw err
                                logFailure("Runtime", "Install failed", err, componentId = spec.id)
                                _messages.tryEmit(
                                    "${spec.displayNameZh} 安装失败：${err?.message ?: "网络或校验错误"}",
                                )
                                return@withMaintenanceLock
                            }
                            completedBytes += specBytes
                        }

                        _runtimeBatchProgress.value = RuntimeBatchProgress(
                            stageZh = "正在初始化运行模板与解码环境…",
                            currentComponentName = "环境初始化",
                            completedCount = specs.size,
                            totalCount = specs.size.coerceAtLeast(1),
                            downloadedBytes = totalBytes,
                            totalBytes = totalBytes,
                            overallPercent = 96,
                            canCancel = false,
                        )
                        val prefixRes = runtimeManager.initializePrefixIfNeeded { p ->
                            _runtimeProgress.value = p
                            _runtimeBatchProgress.value = RuntimeBatchProgress(
                                stageZh = p.stageZh,
                                currentComponentName = "环境初始化",
                                completedCount = specs.size,
                                totalCount = specs.size.coerceAtLeast(1),
                                downloadedBytes = totalBytes,
                                totalBytes = totalBytes,
                                overallPercent = (95 + (p.percent / 20)).coerceIn(95, 100),
                                canCancel = false,
                            )
                        }
                        val updated = withContext(Dispatchers.IO) { runtimeManager.getStatus() }
                        _runtimeStatus.value = updated
                        if (prefixRes.isFailure) {
                            logFailure("Runtime", "Batch prefix initialization failed", prefixRes.exceptionOrNull())
                            _messages.tryEmit("环境初始化失败：${prefixRes.exceptionOrNull()?.message ?: "未知错误"}")
                        } else if (updated.isReadyToLaunch && updated.outdatedIds.isEmpty()) {
                            _messages.tryEmit("${labelZh}已全部就绪")
                        } else if (updated.outdatedIds.isNotEmpty()) {
                            _messages.tryEmit("仍有 ${updated.outdatedIds.size} 项旧版组件待升级")
                        } else {
                            _messages.tryEmit("安装已完成，但仍有组件未就位")
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) {
                        _messages.tryEmit("已取消运行环境下载")
                    } else {
                        logFailure("Runtime", "Batch install failed", err)
                        _messages.tryEmit("无法开始底座维护：${err.message ?: "请先退出运行中的作品"}")
                    }
                }
            } finally {
                runtimeTaskJob = null
                _runtimeProgress.value = null
                _runtimeBatchProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun cancelRuntimeTask() {
        runtimeTaskJob?.cancel()
    }

    fun installSingleComponentOnline(spec: RuntimeComponentSpec) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        runtimeTaskJob = viewModelScope.launch {
            val totalBytes = spec.approxSizeBytes.coerceAtLeast(1L)
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("COMPONENT_INSTALL") {
                        val res = runtimeManager.installComponentOnline(spec) { p ->
                            _runtimeProgress.value = p
                            val dlBytes = (totalBytes * (p.percent.coerceIn(0, 70) / 70.0)).toLong().coerceAtMost(totalBytes)
                            _runtimeBatchProgress.value = RuntimeBatchProgress(
                                stageZh = p.stageZh,
                                currentComponentName = spec.displayNameZh,
                                completedCount = 0,
                                totalCount = 1,
                                downloadedBytes = dlBytes,
                                totalBytes = totalBytes,
                                overallPercent = p.percent.coerceIn(0, 100),
                                canCancel = p.percent < 75,
                            )
                        }
                        if (res.isFailure) {
                            val err = res.exceptionOrNull()
                            if (err is CancellationException) throw err
                            logFailure("Runtime", "Install failed", err, componentId = spec.id)
                            _messages.tryEmit("安装失败：${err?.message ?: "未知错误"}")
                            return@withMaintenanceLock
                        }
                        val afterInstall = withContext(Dispatchers.IO) { runtimeManager.getStatus() }
                        if (afterInstall.missingRequiredIds.isEmpty() && !afterInstall.prefixInitialized) {
                            val prefixRes = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                            if (prefixRes.isFailure) {
                                logFailure("Runtime", "Prefix initialization failed", prefixRes.exceptionOrNull(), componentId = spec.id)
                                _messages.tryEmit(
                                    "已安装 ${spec.displayNameZh}，但环境初始化失败：${prefixRes.exceptionOrNull()?.message}",
                                )
                                return@withMaintenanceLock
                            }
                        }
                        if (spec.type == RuntimeComponentType.DIRECTX9) {
                            _messages.tryEmit(
                                "已完成安装：${spec.displayNameZh}（${afterInstall.userDirectX9Dlls.size} 种组件 / ${afterInstall.userDirectX9FileCount} 个文件）",
                            )
                        } else {
                            _messages.tryEmit("已完成安装：${spec.displayNameZh}")
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) {
                        _messages.tryEmit("已取消下载 ${spec.displayNameZh}")
                    } else {
                        logFailure("Runtime", "Component install failed", err, componentId = spec.id)
                        _messages.tryEmit("无法开始组件安装：${err.message ?: "请先退出运行中的作品"}")
                    }
                }
            } finally {
                runtimeTaskJob = null
                _runtimeProgress.value = null
                _runtimeBatchProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun importLocalRuntimePackage(uri: Uri) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        runtimeTaskJob = viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("COMPONENT_IMPORT") {
                        val res = runtimeManager.importLocalPackage(uri) { p ->
                            _runtimeProgress.value = p
                            _runtimeBatchProgress.value = RuntimeBatchProgress(
                                stageZh = p.stageZh,
                                currentComponentName = "本地离线包",
                                completedCount = 0,
                                totalCount = 1,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                overallPercent = p.percent.coerceIn(0, 100),
                                canCancel = false,
                            )
                        }
                        if (res.isFailure) {
                            logFailure("Runtime", "Offline import failed", res.exceptionOrNull())
                            _messages.tryEmit("离线包导入失败：${res.exceptionOrNull()?.message ?: "格式或校验异常"}")
                            return@withMaintenanceLock
                        }
                        val prefixRes = runtimeManager.initializePrefixIfNeeded(forceRetryLav = true) { p -> _runtimeProgress.value = p }
                        if (prefixRes.isFailure) {
                            logFailure("Runtime", "Offline prefix initialization failed", prefixRes.exceptionOrNull())
                            _messages.tryEmit(
                                "离线包已解包，但环境初始化失败：${prefixRes.exceptionOrNull()?.message ?: "未知错误"}",
                            )
                        } else {
                            _messages.tryEmit("离线包导入成功：${res.getOrNull()}")
                        }
                    }
                }.onFailure { err ->
                    logFailure("Runtime", "Offline import failed", err)
                    _messages.tryEmit("无法开始离线包导入：${err.message ?: "请先退出运行中的作品"}")
                }
            } finally {
                runtimeTaskJob = null
                _runtimeProgress.value = null
                _runtimeBatchProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun reinitializePrefix() {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        runtimeTaskJob = viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("PREFIX_REINIT") {
                        val res = runtimeManager.initializePrefixIfNeeded(forceRetryLav = true) { p ->
                            _runtimeProgress.value = p
                            _runtimeBatchProgress.value = RuntimeBatchProgress(
                                stageZh = p.stageZh,
                                currentComponentName = "初始化运行环境",
                                completedCount = 0,
                                totalCount = 1,
                                downloadedBytes = 0L,
                                totalBytes = 0L,
                                overallPercent = p.percent.coerceIn(0, 100),
                                canCancel = false,
                            )
                        }
                        if (res.isSuccess) {
                            _messages.tryEmit("运行环境与多字体映射已初始化")
                        } else {
                            logFailure("Runtime", "Prefix reinitialization failed", res.exceptionOrNull())
                            _messages.tryEmit("环境初始化失败：${res.exceptionOrNull()?.message ?: "未知错误"}")
                        }
                    }
                }.onFailure { err ->
                    logFailure("Runtime", "Prefix reinitialization failed", err)
                    _messages.tryEmit("无法开始环境初始化：${err.message ?: "请先退出运行中的作品"}")
                }
            } finally {
                runtimeTaskJob = null
                _runtimeProgress.value = null
                _runtimeBatchProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun clearUserDirectX9Dlls() {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("DIRECTX9_CLEAR") {
                        val res = runtimeManager.clearUserDirectX9Dlls { p ->
                            _runtimeProgress.value = p
                        }
                        res.onSuccess { removed ->
                            if (removed > 0) {
                                _messages.tryEmit("已清除 $removed 个外部 DirectX 9.0c 文件，已恢复内置库")
                            } else {
                                _messages.tryEmit("当前未安装外部 DirectX 9.0c 组件")
                            }
                        }.onFailure { err ->
                            _messages.tryEmit("恢复内置库失败：${err.message ?: "未知错误"}")
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法清理 DirectX 9.0c：${err.message ?: "请先退出运行中的作品"}")
                }
            } finally {
                _runtimeProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    private suspend fun inspectSaveDialogState(game: GameEntryEntity): SaveDialogState = withContext(Dispatchers.IO) {
        val fastState = app.fastGameStorageManager.getStateForDir(game.gameDirPath)
        if (fastState?.phase == FastGameCopyPhase.CORRUPT) {
            return@withContext SaveDialogState(
                game = game,
                locations = emptyList(),
                isBusy = false,
                sourceKind = SaveSourceKind.CORRUPT_FAST_COPY,
                sourceErrorZh = "检测到高速空间副本损坏，已暂停存档读取与写入。请关闭此弹窗，在作品详情页「高速空间」使用「导出救援存档」妥善保留进度。",
            )
        }
        val sourceDirResult = runCatching { repository.resolveSaveSourceDir(game) }
        val sourceErr = sourceDirResult.exceptionOrNull()
        if (sourceErr is CancellationException) throw sourceErr
        if (sourceErr != null) {
            val latestPhase = app.fastGameStorageManager.getStateForDir(game.gameDirPath)?.phase
            val isCorrupt = latestPhase == FastGameCopyPhase.CORRUPT ||
                sourceErr.message?.contains("损坏") == true
            return@withContext SaveDialogState(
                game = game,
                locations = emptyList(),
                isBusy = false,
                sourceKind = if (isCorrupt) SaveSourceKind.CORRUPT_FAST_COPY else SaveSourceKind.UNAVAILABLE,
                sourceErrorZh = if (isCorrupt) {
                    "检测到高速空间副本损坏，已暂停存档读取与写入。请关闭此弹窗，在作品详情页「高速空间」使用「导出救援存档」妥善保留进度。"
                } else {
                    sourceErr.message ?: "当前无法读取存档目录，请稍后重试"
                },
            )
        }
        val resolvedDir = sourceDirResult.getOrThrow().canonicalFile
        val externalDir = File(game.gameDirPath).canonicalFile
        val sourceKind = if (resolvedDir == externalDir) SaveSourceKind.EXTERNAL_DIR else SaveSourceKind.FAST_INTERNAL
        val locs = repository.locateSaves(game)
        val afterPhase = app.fastGameStorageManager.getStateForDir(game.gameDirPath)?.phase
        if (afterPhase == FastGameCopyPhase.CORRUPT) {
            return@withContext SaveDialogState(
                game = game,
                locations = emptyList(),
                isBusy = false,
                sourceKind = SaveSourceKind.CORRUPT_FAST_COPY,
                sourceErrorZh = "检测到高速空间副本损坏，已暂停存档读取与写入。请关闭此弹窗，在作品详情页「高速空间」使用「导出救援存档」妥善保留进度。",
            )
        }
        SaveDialogState(
            game = game,
            locations = locs,
            isBusy = false,
            sourceKind = sourceKind,
            sourceErrorZh = null,
        )
    }

    fun openSaveManager(game: GameEntryEntity) {
        val token = saveDialogTokenCounter.incrementAndGet()
        _saveDialog.value = SaveDialogState(game = game, locations = emptyList(), isBusy = true)
        viewModelScope.launch {
            val inspected = inspectSaveDialogState(game)
            if (saveDialogTokenCounter.get() == token && _saveDialog.value != null) {
                _saveDialog.value = inspected
            }
        }
    }

    fun closeSaveManager() {
        saveDialogTokenCounter.incrementAndGet()
        _saveDialog.value = null
    }

    fun exportSavesForOpenGame() {
        val state = _saveDialog.value ?: return
        if (state.sourceKind == SaveSourceKind.CORRUPT_FAST_COPY || state.sourceKind == SaveSourceKind.UNAVAILABLE) {
            _messages.tryEmit(state.sourceErrorZh ?: "高速副本异常，请先走详情页高速空间救援导出")
            return
        }
        val token = saveDialogTokenCounter.get()
        viewModelScope.launch {
            _saveDialog.value = state.copy(isBusy = true)
            val result = repository.exportSaves(state.game)
            if (saveDialogTokenCounter.get() == token && _saveDialog.value != null) {
                _saveDialog.value = _saveDialog.value?.copy(isBusy = false)
            }
            result.onSuccess { (zipFile, manifest) ->
                _messages.tryEmit("已打包 ${manifest.entries.size} 个存档文件")
                _shareFileEvents.tryEmit(zipFile to "application/zip")
            }.onFailure { err ->
                _messages.tryEmit("存档导出失败：${err.message}")
            }
        }
    }

    fun importSavesFromUri(uri: Uri) {
        val state = _saveDialog.value ?: return
        if (state.sourceKind == SaveSourceKind.CORRUPT_FAST_COPY || state.sourceKind == SaveSourceKind.UNAVAILABLE) {
            _messages.tryEmit(state.sourceErrorZh ?: "高速副本异常，请先走详情页高速空间救援导出")
            return
        }
        val token = saveDialogTokenCounter.get()
        viewModelScope.launch {
            _saveDialog.value = state.copy(isBusy = true)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val tmpZip = File.createTempFile("import_save_", ".vnsave.zip", app.cacheDir)
                    try {
                        app.contentResolver.openInputStream(uri)?.use { input ->
                            tmpZip.outputStream().use { output -> input.copyTo(output) }
                        } ?: error("无法读取所选存档文件")
                        repository.importSaves(state.game, tmpZip).getOrThrow()
                    } finally {
                        tmpZip.delete()
                    }
                }
            }
            val refreshed = inspectSaveDialogState(state.game)
            if (saveDialogTokenCounter.get() == token && _saveDialog.value != null) {
                _saveDialog.value = refreshed
            }
            result.onSuccess { manifest ->
                val syncErr = app.fastGameStorageManager.getStateForDir(state.game.gameDirPath)?.lastSyncErrorZh
                if (syncErr != null) {
                    _messages.tryEmit(
                        "已导入 ${manifest.entries.size} 个存档至高速副本，但回写原目录失败：$syncErr",
                    )
                } else {
                    _messages.tryEmit("已安全导入 ${manifest.entries.size} 个存档文件（原进度已自动备份）")
                }
            }.onFailure { err ->
                _messages.tryEmit("存档导入失败：${err.message}")
            }
        }
    }

    fun exportDiagnosticBundle(game: GameEntryEntity? = null) {
        viewModelScope.launch {
            val rawDebug = settings.value.verboseDiagnostics
            val res = repository.exportDiagnosticBundle(
                sessionId = "manual-${System.currentTimeMillis()}",
                game = game,
                rawDebugMode = rawDebug,
            )
            res.onSuccess { zip ->
                _messages.tryEmit(if (rawDebug) "完整调试诊断包已生成" else "脱敏诊断包已生成")
                _shareFileEvents.tryEmit(zip to "application/zip")
            }.onFailure { err ->
                _messages.tryEmit("诊断包生成失败：${err.message}")
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) = preferences.updateThemeMode(mode)
    fun setGestureConfig(config: TouchGestureConfig) = preferences.updateGestureConfig(config)
    fun setShowCapsuleOnLaunch(show: Boolean) = preferences.updateShowCapsuleOnLaunch(show)
    fun setShowSideQuickBars(show: Boolean) = preferences.updateShowSideQuickBars(show)
    fun setVerboseDiagnostics(enabled: Boolean) = preferences.updateVerboseDiagnostics(enabled)
    fun setAutoCheckUpdates(enabled: Boolean) = preferences.updateAutoCheckUpdates(enabled)

    fun dismissUpdateBanner() {
        _updateBannerDismissed.value = true
    }

    fun checkUpdatesManually() {
        viewModelScope.launch(Dispatchers.IO) {
            checkAllUpdatesInternal(force = true, silent = false)
        }
    }

    private suspend fun checkAllUpdatesInternal(force: Boolean, silent: Boolean) {
        if (!updateCheckBusy.compareAndSet(false, true)) return
        _isCheckingUpdates.value = true
        try {
            val rulesOutcome = runCatching {
                app.hotfixRulesSyncer.syncIfDue(force = force)
            }.getOrElse { RulesSyncOutcome.Failed(it.message ?: "规则检查异常") }

            val apkOutcome = runCatching {
                app.appUpdateChecker.checkForUpdate(force = force)
            }.getOrElse { UpdateCheckResult.Failed(it.message ?: "版本检查异常") }

            if (apkOutcome is UpdateCheckResult.UpdateAvailable) {
                val nextManifest = apkOutcome.manifest
                var staleDownloadedFile: File? = null
                var staleJob: Job? = null
                val shouldResetDismiss = synchronized(updateTargetLock) {
                    val prevTag = _availableUpdate.value?.tagName
                    _availableUpdate.value = nextManifest

                    val existingDownloaded = _downloadedUpdate.value
                    if (existingDownloaded != null &&
                        !UpdateTargetMatcher.isSameTarget(nextManifest, existingDownloaded.versionCode, existingDownloaded.apkSha256)
                    ) {
                        _downloadedUpdate.value = null
                        staleDownloadedFile = existingDownloaded.apkFile
                    }

                    val activeTarget = activeDownloadTarget
                    if (activeTarget != null &&
                        !UpdateTargetMatcher.isSameTarget(nextManifest, activeTarget.first, activeTarget.second)
                    ) {
                        staleJob = updateDownloadJob
                        updateDownloadJob = null
                        updateDownloadGen.cancelCurrent()
                        activeDownloadTarget = null
                        _updateDownloadProgress.value = null
                    }
                    force || prevTag != nextManifest.tagName
                }
                staleDownloadedFile?.let { runCatching { it.delete() } }
                staleJob?.cancel()

                synchronized(pendingInstallLock) {
                    val pending = pendingInstallAfterPermission
                    if (pending != null &&
                        !UpdateTargetMatcher.isSameTarget(
                            nextManifest,
                            pending.manifest.versionCode,
                            pending.manifest.apkSha256,
                        )
                    ) {
                        pendingInstallAfterPermission = null
                    }
                }

                if (shouldResetDismiss) {
                    _updateBannerDismissed.value = false
                }
            } else if (apkOutcome is UpdateCheckResult.UpToDate) {
                synchronized(updateTargetLock) {
                    _availableUpdate.value = null
                    _downloadedUpdate.value = null
                }
                synchronized(pendingInstallLock) {
                    pendingInstallAfterPermission = null
                }
            }

            if (rulesOutcome is RulesSyncOutcome.Updated) {
                _runtimeStatus.value = runtimeManager.getStatus()
            }

            if (!silent) {
                val summary = buildList {
                    when (apkOutcome) {
                        is UpdateCheckResult.UpdateAvailable -> add("发现新版本 ${apkOutcome.manifest.tagName}")
                        UpdateCheckResult.UpToDate -> add("应用已是最新版")
                        is UpdateCheckResult.Failed -> add("应用更新检查失败：${apkOutcome.messageZh}")
                    }
                    when (rulesOutcome) {
                        is RulesSyncOutcome.Updated -> add("兼容规则已热更新至 #${rulesOutcome.rulesVersion}")
                        RulesSyncOutcome.UpToDate -> add("兼容规则已是最新")
                        is RulesSyncOutcome.Failed -> add("规则检查失败：${rulesOutcome.reasonZh}")
                    }
                }.joinToString("；")
                _messages.tryEmit(summary)
            } else if (rulesOutcome is RulesSyncOutcome.Updated) {
                _messages.tryEmit("兼容规则已静默更新至 #${rulesOutcome.rulesVersion}")
            }
        } finally {
            _isCheckingUpdates.value = false
            updateCheckBusy.set(false)
        }
    }

    fun startAppUpdateDownload() {
        val manifest = _availableUpdate.value ?: return
        val existing = _downloadedUpdate.value
        if (UpdateTargetMatcher.isMatchingDownload(manifest, existing)) {
            _installApkEvents.tryEmit(existing!!.apkFile to manifest)
            return
        }
        if (existing != null) {
            _downloadedUpdate.value = null
        }
        val targetPair = manifest.versionCode to manifest.apkSha256
        val generation: Long
        synchronized(updateTargetLock) {
            val currentTarget = activeDownloadTarget
            if (updateDownloadJob?.isActive == true &&
                currentTarget != null &&
                UpdateTargetMatcher.isSameTarget(manifest, currentTarget.first, currentTarget.second)
            ) {
                return
            }
            updateDownloadJob?.cancel()
            updateDownloadJob = null
            generation = updateDownloadGen.startNew()
            activeDownloadTarget = targetPair
            _updateDownloadProgress.value = UpdateDownloadProgress(0L, manifest.apkSizeBytes, 0)
        }
        updateDownloadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = app.appUpdateDownloader.downloadVerifiedApk(
                    cacheDir = app.cacheDir,
                    manifest = manifest,
                    onProgress = { progress ->
                        if (updateDownloadGen.isCurrent(generation)) {
                            _updateDownloadProgress.value = progress
                        }
                    },
                )
                result.onSuccess { apkFile ->
                    val accepted = synchronized(updateTargetLock) {
                        val currentAvailable = _availableUpdate.value
                        if (!updateDownloadGen.isCurrent(generation) ||
                            !UpdateTargetMatcher.isSameTarget(currentAvailable, manifest.versionCode, manifest.apkSha256)
                        ) {
                            false
                        } else {
                            _downloadedUpdate.value = DownloadedUpdateArtifact(
                                versionCode = manifest.versionCode,
                                tagName = manifest.tagName,
                                apkSha256 = manifest.apkSha256,
                                apkFile = apkFile,
                            )
                            _installApkEvents.tryEmit(apkFile to manifest)
                            true
                        }
                    }
                    if (!accepted) {
                        runCatching { apkFile.delete() }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (updateDownloadGen.isCurrent(generation)) {
                        _messages.tryEmit("更新包下载失败：${err.message ?: "请检查网络"}")
                    }
                }
            } catch (_: CancellationException) {
                if (!updateDownloadGen.isCurrent(generation)) {
                    // Only notify on explicit user cancellation (not silent replacement by a fresh download).
                    if (activeDownloadTarget == null) {
                        _messages.tryEmit("已取消下载更新包")
                    }
                }
            } finally {
                if (updateDownloadGen.finishIfCurrent(generation)) {
                    synchronized(updateTargetLock) {
                        if (!updateDownloadGen.isCurrent(generation) && activeDownloadTarget == targetPair) {
                            activeDownloadTarget = null
                            _updateDownloadProgress.value = null
                        }
                    }
                }
            }
        }
    }

    fun cancelAppUpdateDownload() {
        val jobToCancel = synchronized(updateTargetLock) {
            updateDownloadGen.cancelCurrent()
            activeDownloadTarget = null
            val job = updateDownloadJob
            updateDownloadJob = null
            _updateDownloadProgress.value = null
            job
        }
        jobToCancel?.cancel()
    }

    fun isCurrentUpdateTarget(manifest: ReleaseManifest): Boolean = synchronized(updateTargetLock) {
        val current = _availableUpdate.value ?: return@synchronized false
        UpdateTargetMatcher.isSameTarget(current, manifest.versionCode, manifest.apkSha256)
    }

    fun markPendingInstallAfterPermission(apkFile: File, manifest: ReleaseManifest) {
        synchronized(pendingInstallLock) {
            pendingInstallAfterPermission = PendingApkInstallRequest(apkFile, manifest)
        }
    }

    fun hasPendingInstallAfterPermission(): Boolean = synchronized(pendingInstallLock) {
        pendingInstallAfterPermission != null
    }

    fun consumePendingInstallAfterPermission(permissionGranted: Boolean): PendingApkInstallRequest? {
        val pending = synchronized(pendingInstallLock) {
            val current = pendingInstallAfterPermission
            pendingInstallAfterPermission = null
            current
        } ?: return null
        if (!permissionGranted) return null
        val currentAvailable = _availableUpdate.value
        if (currentAvailable != null &&
            !UpdateTargetMatcher.isSameTarget(
                currentAvailable,
                pending.manifest.versionCode,
                pending.manifest.apkSha256,
            )
        ) {
            return null
        }
        return pending.takeIf { it.apkFile.isFile }
    }

    fun resetHotfixRulesToBuiltin() {
        viewModelScope.launch(Dispatchers.IO) {
            app.hotfixRulesSyncer.resetToBuiltin(clearBlockedVersions = false)
            _runtimeStatus.value = runtimeManager.getStatus()
            _messages.tryEmit("已恢复内置兼容规则")
        }
    }

    fun proposePairingFromClipboard(rawText: String?) {
        when (val parsed = TelemetryPairingParser.parse(rawText)) {
            is PairingParseResult.Valid -> {
                _pairingError.value = null
                _pendingPairing.value = parsed.payload
            }
            is PairingParseResult.Invalid -> {
                _messages.tryEmit(parsed.reasonZh)
            }
        }
    }

    fun proposeManualPairing(endpointUrl: String, bearerToken: String, enabled: Boolean = true) {
        val trimmedUrl = endpointUrl.trim()
        val urlErr = validateEndpointUrlError(trimmedUrl)
        if (trimmedUrl.isEmpty() || urlErr != null) {
            _messages.tryEmit(urlErr ?: "请填写有效的 https:// 诊断接收地址")
            return
        }
        val trimmedToken = bearerToken.trim()
        val tokenErr = validateBearerTokenError(trimmedToken)
        if (trimmedToken.isEmpty() || tokenErr != null) {
            _messages.tryEmit(tokenErr ?: "请填写有效的访问令牌")
            return
        }
        _pairingError.value = null
        _pendingPairing.value = TelemetryPairingPayload(
            endpointUrl = normalizeHttpsEndpointUrl(trimmedUrl),
            bearerToken = trimmedToken,
            enableAfterApply = enabled,
        )
    }

    fun dismissPendingPairing() {
        if (_isVerifyingPairing.value) return
        _pairingError.value = null
        _pendingPairing.value = null
    }

    fun verifyAndCommitPendingPairing() {
        val pending = _pendingPairing.value ?: return
        if (_isVerifyingPairing.value) return
        _isVerifyingPairing.value = true
        _pairingError.value = null
        viewModelScope.launch {
            try {
                val health = withContext(Dispatchers.IO) {
                    app.telemetryCoordinator.testConnection(pending.endpointUrl)
                }
                if (!health.reachable || health.httpCode != 200) {
                    val codeLabel = health.httpCode?.let { "HTTP $it" } ?: "连接失败"
                    _pairingError.value = "连通性验真未通过（$codeLabel）：${health.messageZh}"
                    return@launch
                }
                app.telemetryCoordinator.applyVerifiedPairing(
                    endpointUrl = pending.endpointUrl,
                    bearerToken = pending.bearerToken,
                    enableAfterApply = pending.enableAfterApply,
                )
                _pendingPairing.value = null
                _pairingError.value = null
                _messages.tryEmit(
                    if (pending.enableAfterApply) {
                        "配对成功（HTTP 200），已开启自动诊断回传与完整调试模式"
                    } else {
                        "配对成功（HTTP 200），当前保持暂停状态"
                    },
                )
            } catch (t: Throwable) {
                _pairingError.value = "验证连接失败：${t.message ?: "网络异常"}"
            } finally {
                _isVerifyingPairing.value = false
            }
        }
    }

    fun setTelemetryEnabled(enabled: Boolean) {
        if (enabled && !preferences.telemetryConfig.value.isConfigured) {
            _messages.tryEmit("请先完成远程诊断通道配对")
            return
        }
        runCatching {
            app.telemetryCoordinator.setTelemetryEnabled(enabled)
        }.onFailure { err ->
            _messages.tryEmit(err.message ?: "无法保存诊断回传状态")
        }
    }

    fun unpairTelemetryAndClear() {
        viewModelScope.launch {
            val feedback = executeTelemetryUnpair {
                app.telemetryCoordinator.unpairAndClearAll()
            }
            _messages.tryEmit(feedback.messageZh)
        }
    }

    fun testTelemetryConnection(endpointUrl: String) {
        val trimmedUrl = endpointUrl.trim()
        if (trimmedUrl.isEmpty()) {
            _messages.tryEmit("请先完成远程诊断配对")
            return
        }
        val urlErr = validateEndpointUrlError(trimmedUrl)
        if (urlErr != null) {
            _messages.tryEmit(urlErr)
            return
        }
        val normalizedUrl = normalizeHttpsEndpointUrl(trimmedUrl)
        if (!telemetryTestBusy.compareAndSet(false, true)) return
        _isTestingTelemetry.value = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    app.telemetryCoordinator.testConnection(normalizedUrl)
                }
                _messages.tryEmit(formatHealthCheckMessage(result))
            } catch (t: Throwable) {
                _messages.tryEmit("连接测试失败：${t.message ?: "网络异常"}")
            } finally {
                _isTestingTelemetry.value = false
                telemetryTestBusy.set(false)
            }
        }
    }

    fun submitAppStatusReport(targetGame: GameEntryEntity? = null) {
        if (!appStatusBusy.compareAndSet(false, true)) return
        _isSubmittingAppStatus.value = true
        viewModelScope.launch {
            try {
                val message = app.telemetryCoordinator.submitAppStatusReport(targetGame).getOrThrow()
                LauncherLogger.info(runtimeManager.getLogsDir(), "Telemetry", "App status submitted")
                _messages.tryEmit(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("Telemetry", "App status submission failed", e, targetGame?.gameDirPath)
                _messages.tryEmit("当前应用状态上报失败：${e.message ?: "请稍后重试"}")
            } finally {
                _isSubmittingAppStatus.value = false
                appStatusBusy.set(false)
            }
        }
    }

    fun flushTelemetryQueueNow() {
        launchFlushTelemetryQueue(emitWhenEmpty = true)
    }

    private fun launchFlushTelemetryQueue(emitWhenEmpty: Boolean) {
        if (!telemetryFlushBusy.compareAndSet(false, true)) return
        _isFlushingTelemetry.value = true
        val pendingBefore = telemetryQueueStatus.value.pendingCount
        viewModelScope.launch {
            try {
                val resultMsg = withContext(Dispatchers.IO) {
                    app.telemetryCoordinator.flushQueueNow()
                }
                val pendingAfter = telemetryQueueStatus.value.pendingCount
                if (emitWhenEmpty || pendingBefore > 0 || pendingAfter != pendingBefore) {
                    _messages.tryEmit(resultMsg.ifBlank { "补传完成" })
                }
            } catch (t: Throwable) {
                _messages.tryEmit("补传失败：${t.message ?: "网络异常"}")
            } finally {
                _isFlushingTelemetry.value = false
                telemetryFlushBusy.set(false)
            }
        }
    }

    fun clearTelemetryQueue() {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    app.telemetryCoordinator.clearQueue()
                }
            }.onSuccess { removed ->
                _messages.tryEmit(
                    if (removed > 0) "已清空 $removed 份待补传诊断包" else "当前没有待补传诊断包",
                )
            }.onFailure { err ->
                _messages.tryEmit("清空队列失败：${err.message ?: "未知错误"}")
            }
        }
    }

    private fun formatHealthCheckMessage(result: HealthCheckResult): String {
        val metaParts = buildList {
            result.httpCode?.let { add("HTTP $it") }
            if (result.latencyMs >= 0L) add("${result.latencyMs}ms")
        }
        val meta = if (metaParts.isNotEmpty()) "（${metaParts.joinToString(" · ")}）" else ""
        val detail = result.messageZh.trim().takeIf { it.isNotEmpty() }
        return if (result.reachable) {
            if (detail != null) "通道可达$meta：$detail" else "通道可达$meta"
        } else {
            if (detail != null) "通道不可达$meta：$detail" else "通道不可达$meta"
        }
    }
}
