package io.github.caqingtgas.shioribox.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesState
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.saves.SaveLocationSummary
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.*
import io.github.caqingtgas.shioribox.rules.RulesSyncOutcome
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.RuntimeProgress
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.runtime.WarmServerResetResult
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import io.github.caqingtgas.shioribox.update.AppUpdateDownloader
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

data class SaveDialogState(
    val game: GameEntryEntity,
    val locations: List<SaveLocationSummary>,
    val isBusy: Boolean = false,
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
    private val telemetryTestBusy = AtomicBoolean(false)
    private val telemetryFlushBusy = AtomicBoolean(false)
    private val saveDialogTokenCounter = AtomicLong(0L)
    private val _pendingPrimaryByDir = MutableStateFlow<Map<String, String>>(emptyMap())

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
    private val updateCheckBusy = AtomicBoolean(false)

    private val _selectedGroupDirPath = MutableStateFlow<String?>(null)
    val selectedGroupDirPath: StateFlow<String?> = _selectedGroupDirPath.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(runtimeManager.getStatus())
    val runtimeStatus: StateFlow<RuntimeInstallStatus> = _runtimeStatus.asStateFlow()

    private val _runtimeProgress = MutableStateFlow<RuntimeProgress?>(null)
    val runtimeProgress: StateFlow<RuntimeProgress?> = _runtimeProgress.asStateFlow()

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

    fun importGameToFastStorage(group: GameWorkGroup) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有游戏正在运行，请先退出后再导入内部高速空间")
            return
        }
        val normDir = FastGameStorageManager.normalizeExternalPath(group.gameDirPath)
        if (fastImportJobs[normDir]?.isActive == true || app.fastGameStorageManager.isBusyForDir(normDir)) {
            _messages.tryEmit("《${group.title}》正在处理高速存储，请稍候")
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
                        "《${group.title}》已导入内部高速空间（${FastGameStorageManager.formatByteSizeZh(st.totalBytes)}），下次启动自动加速",
                    )
                }.onFailure { err ->
                    _messages.tryEmit("导入失败：${err.message ?: "请检查可用空间与目录权限"}")
                }
            } catch (_: CancellationException) {
                _messages.tryEmit("已取消导入《${group.title}》内部高速空间")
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
            _messages.tryEmit("当前有游戏正在运行，请先退出后再释放内部空间")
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
                    "已回写 ${sync.syncedFileCount} 个变动文件并释放内部高速空间"
                } else {
                    "已释放《${group.title}》内部高速空间，原外部目录完好保留"
                }
                _messages.tryEmit(detail)
            }.onFailure { err ->
                _messages.tryEmit(err.message ?: "释放内部空间失败，已保留内部副本")
            }
        }
    }

    fun retrySyncFastStorageSaves(group: GameWorkGroup) {
        if (app.launchOrchestrator.isSessionActive()) {
            _messages.tryEmit("当前有游戏正在运行，请先退出后再同步存档")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val res = app.fastGameStorageManager.syncModifiedFilesBackToExternal(group.gameDirPath)
            res.onSuccess { sync ->
                if (sync.skippedLargeFiles.isNotEmpty()) {
                    val preview = sync.skippedLargeFiles.take(3).joinToString("、")
                    _messages.tryEmit("仍有超过 32 MiB 的变动文件未自动回写（$preview），请先手动导出或备份")
                } else if (sync.syncedFileCount > 0) {
                    _messages.tryEmit("已回写 ${sync.syncedFileCount} 个变动文件至原外部目录")
                } else {
                    _messages.tryEmit("内部存档与原外部目录已是同步状态")
                }
            }.onFailure { err ->
                _messages.tryEmit("存档同步失败：${err.message ?: "请检查外部目录权限或手动导出存档"}")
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
                        _messages.tryEmit("已释放温热 Wine 后台进程，下次启动将全新冷启容器")
                    WarmServerResetResult.DeferredSessionActive ->
                        _messages.tryEmit("当前有游戏会话正在收尾，已标记在退出后自动释放温热容器")
                    is WarmServerResetResult.CleanupFailed ->
                        _messages.tryEmit("温热容器释放未完全确认：${result.detail}")
                }
            } finally {
                _isResettingWarm.value = false
            }
        }
    }

    fun selectWorkGroup(gameDirPath: String?) {
        _selectedGroupDirPath.value = gameDirPath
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
            val allExes = repository.discoverExecutables(canonDir)
            if (allExes.isEmpty()) {
                _messages.tryEmit("该目录内未找到 Windows 可执行文件（.exe）")
                return@launch
            }
            val primaryExes = repository.discoverPrimaryExecutables(canonDir)
            if (allExes.size == 1) {
                finalizeImport(canonDir, allExes.first())
                return@launch
            }
            val primaryCandidates = primaryExes.map { exe ->
                ExecutableCandidate(
                    file = exe,
                    relativePath = runCatching { exe.relativeTo(canonDir).invariantSeparatorsPath }.getOrElse { exe.name },
                    labelZh = repository.classifyExecutableLabel(exe, canonDir),
                )
            }
            val allCandidates = allExes.map { exe ->
                ExecutableCandidate(
                    file = exe,
                    relativePath = runCatching { exe.relativeTo(canonDir).invariantSeparatorsPath }.getOrElse { exe.name },
                    labelZh = repository.classifyExecutableLabel(exe, canonDir),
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
                    val dllCount = imported.parsedHookDlls().count { it.safeToAutoOverride }
                    val extra = if (dllCount > 0) "，已自动挂载 $dllCount 个外挂补丁" else ""
                    _messages.tryEmit("已收录《${imported.title}》（${imported.displayVariantTitle()}$extra）")
                }
                .onFailure { err ->
                    _messages.tryEmit("导入失败：${err.message ?: "无法读取游戏目录"}")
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
                    _messages.tryEmit("已收录《${first.title}》共 ${list.size} 个启动项并合并为同一张卡片")
                }
                .onFailure { err ->
                    _messages.tryEmit("批量导入失败：${err.message ?: "无法读取游戏目录"}")
                }
        }
    }

    fun updateGameLocale(gameId: String, locale: GameLocale) {
        viewModelScope.launch { repository.updateLocale(gameId, locale) }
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
            val updated = repository.rescanGame(entity)
            if (updated != null) {
                _messages.tryEmit("已完成重新体检：${updated.engineDisplayName}（${updated.displayVariantTitle()}）")
            } else {
                _messages.tryEmit("原目录或主程序不存在，无法重新扫描")
            }
        }
    }

    fun deleteVariant(entity: GameEntryEntity) {
        viewModelScope.launch {
            _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - entity.gameDirPath
            val siblingCount = workGroups.value
                .firstOrNull { it.gameDirPath == entity.gameDirPath }
                ?.variants?.size ?: 1
            repository.deleteGame(entity.id)
            if (siblingCount <= 1 && _selectedGroupDirPath.value == entity.gameDirPath) {
                _selectedGroupDirPath.value = null
            }
            _messages.tryEmit("已移除启动项「${entity.displayVariantTitle()}」（本地文件未被删除）")
        }
    }

    fun deleteWorkGroup(group: GameWorkGroup, alsoReleaseFastCopy: Boolean = false) {
        viewModelScope.launch {
            if (app.fastGameStorageManager.isBusyForDir(group.gameDirPath)) {
                _messages.tryEmit("该作品正在处理高速存储，请先等待或取消后再移除")
                return@launch
            }
            val hasFastDirOnDisk = withContext(Dispatchers.IO) {
                val fastDir = File(
                    app.fastGameStorageManager.getFastGamesRoot(),
                    FastGameStorageManager.computeDirKey(File(group.gameDirPath)),
                )
                fastDir.exists()
            }
            if (alsoReleaseFastCopy || hasFastDirOnDisk) {
                if (app.launchOrchestrator.isSessionActive()) {
                    _messages.tryEmit("当前有游戏正在运行，请先退出后再移除并释放内部高速空间")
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
                if (releaseRes.isFailure) {
                    _messages.tryEmit(
                        "未能安全回写并清理内部高速副本，已保留作品记录：${releaseRes.exceptionOrNull()?.message ?: "请先导出存档"}",
                    )
                    return@launch
                }
            }
            _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - group.gameDirPath
            repository.deleteWorkGroup(group.gameDirPath)
            if (_selectedGroupDirPath.value == group.gameDirPath) {
                _selectedGroupDirPath.value = null
            }
            val msg = if (alsoReleaseFastCopy || hasFastDirOnDisk) {
                "已移除《${group.title}》并回写释放内部高速空间（原外部文件未删除）"
            } else {
                "已从书架移除《${group.title}》（本地游戏文件未被删除）"
            }
            _messages.tryEmit(msg)
        }
    }

    fun installRequiredComponentsOnline() {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("COMPONENT_INSTALL") {
                        val currentStatus = withContext(Dispatchers.IO) { runtimeManager.getStatus() }
                        val missing = catalog.value.filter { it.requiredForMvp && it.id !in currentStatus.installedIds }
                        for (spec in missing) {
                            val res = runtimeManager.installComponentOnline(spec) { p ->
                                _runtimeProgress.value = p
                            }
                            if (res.isFailure) {
                                _messages.tryEmit(
                                    "${spec.displayNameZh} 安装失败：${res.exceptionOrNull()?.message ?: "网络或校验错误"}",
                                )
                                return@withMaintenanceLock
                            }
                        }
                        val prefixRes = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                        val updated = withContext(Dispatchers.IO) { runtimeManager.getStatus() }
                        _runtimeStatus.value = updated
                        if (prefixRes.isFailure) {
                            _messages.tryEmit("容器初始化失败：${prefixRes.exceptionOrNull()?.message ?: "未知错误"}")
                        } else if (updated.isReadyToLaunch) {
                            _messages.tryEmit("AVG 黄金底座已全部就绪")
                        } else {
                            _messages.tryEmit("安装已完成，但仍缺少：${updated.missingRequiredIds.joinToString(", ")}")
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法开始底座维护：${err.message ?: "请先退出运行中的游戏"}")
                }
            } finally {
                _runtimeProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun installSingleComponentOnline(spec: RuntimeComponentSpec) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("COMPONENT_INSTALL") {
                        val res = runtimeManager.installComponentOnline(spec) { p ->
                            _runtimeProgress.value = p
                        }
                        if (res.isFailure) {
                            _messages.tryEmit("安装失败：${res.exceptionOrNull()?.message ?: "未知错误"}")
                            return@withMaintenanceLock
                        }
                        val afterInstall = withContext(Dispatchers.IO) { runtimeManager.getStatus() }
                        if (afterInstall.missingRequiredIds.isEmpty() && !afterInstall.prefixInitialized) {
                            val prefixRes = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                            if (prefixRes.isFailure) {
                                _messages.tryEmit(
                                    "已安装 ${spec.displayNameZh}，但容器初始化失败：${prefixRes.exceptionOrNull()?.message}",
                                )
                                return@withMaintenanceLock
                            }
                        }
                        if (spec.type == RuntimeComponentType.DIRECTX9) {
                            _messages.tryEmit(
                                "已完成安装：${spec.displayNameZh}（${afterInstall.userDirectX9Dlls.size} 种组件 / ${afterInstall.userDirectX9FileCount} 个文件）",
                            )
                        } else {
                            _messages.tryEmit("已完成安装/修复：${spec.displayNameZh}")
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法开始组件安装：${err.message ?: "请先退出运行中的游戏"}")
                }
            } finally {
                _runtimeProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun importLocalRuntimePackage(uri: Uri) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("COMPONENT_IMPORT") {
                        val res = runtimeManager.importLocalPackage(uri) { p ->
                            _runtimeProgress.value = p
                        }
                        if (res.isFailure) {
                            _messages.tryEmit("离线包导入失败：${res.exceptionOrNull()?.message ?: "格式或校验异常"}")
                            return@withMaintenanceLock
                        }
                        val prefixRes = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                        if (prefixRes.isFailure) {
                            _messages.tryEmit(
                                "离线包已解包，但容器初始化失败：${prefixRes.exceptionOrNull()?.message ?: "未知错误"}",
                            )
                        } else {
                            _messages.tryEmit("离线包导入成功：${res.getOrNull()}")
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法开始离线包导入：${err.message ?: "请先退出运行中的游戏"}")
                }
            } finally {
                _runtimeProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun reinitializePrefix() {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("PREFIX_REINIT") {
                        val res = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                        if (res.isSuccess) {
                            _messages.tryEmit("Wine 容器与 CJK 字体映射已初始化")
                        } else {
                            _messages.tryEmit("容器初始化失败：${res.exceptionOrNull()?.message ?: "未知错误"}")
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法开始容器初始化：${err.message ?: "请先退出运行中的游戏"}")
                }
            } finally {
                _runtimeProgress.value = null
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
                                _messages.tryEmit("已清除 $removed 个用户导入的 DirectX 9.0c 文件，已恢复 Wine 内置库")
                            } else {
                                _messages.tryEmit("当前未导入自定义 DirectX 9.0c 组件")
                            }
                        }.onFailure { err ->
                            _messages.tryEmit("恢复 Wine 内置库失败：${err.message ?: "未知错误"}")
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法开始 DirectX 9.0c 清理：${err.message ?: "请先退出运行中的游戏"}")
                }
            } finally {
                _runtimeProgress.value = null
                _isMaintenanceBusy.value = false
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun openSaveManager(game: GameEntryEntity) {
        val token = saveDialogTokenCounter.incrementAndGet()
        _saveDialog.value = SaveDialogState(game = game, locations = emptyList(), isBusy = true)
        viewModelScope.launch {
            val locs = repository.locateSaves(game)
            if (saveDialogTokenCounter.get() == token && _saveDialog.value != null) {
                _saveDialog.value = SaveDialogState(game = game, locations = locs, isBusy = false)
            }
        }
    }

    fun closeSaveManager() {
        saveDialogTokenCounter.incrementAndGet()
        _saveDialog.value = null
    }

    fun exportSavesForOpenGame() {
        val state = _saveDialog.value ?: return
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
            val refreshed = repository.locateSaves(state.game)
            if (saveDialogTokenCounter.get() == token && _saveDialog.value != null) {
                _saveDialog.value = state.copy(locations = refreshed, isBusy = false)
            }
            result.onSuccess { manifest ->
                val syncErr = app.fastGameStorageManager.getStateForDir(state.game.gameDirPath)?.lastSyncErrorZh
                if (syncErr != null) {
                    _messages.tryEmit(
                        "已导入 ${manifest.entries.size} 个存档至内部高速副本，但回写外部目录失败：$syncErr",
                    )
                } else {
                    _messages.tryEmit("已安全导入 ${manifest.entries.size} 个存档文件（被覆盖的原进度已自动备份）")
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
        val currentTarget = activeDownloadTarget
        if (updateDownloadJob?.isActive == true) {
            if (currentTarget != null && UpdateTargetMatcher.isSameTarget(manifest, currentTarget.first, currentTarget.second)) {
                return
            }
            updateDownloadJob?.cancel()
            updateDownloadJob = null
        }
        val targetPair = manifest.versionCode to manifest.apkSha256
        activeDownloadTarget = targetPair
        updateDownloadJob = viewModelScope.launch(Dispatchers.IO) {
            _updateDownloadProgress.value = UpdateDownloadProgress(0L, manifest.apkSizeBytes, 0)
            try {
                val result = app.appUpdateDownloader.downloadVerifiedApk(
                    cacheDir = app.cacheDir,
                    manifest = manifest,
                    onProgress = { progress ->
                        if (activeDownloadTarget == targetPair) {
                            _updateDownloadProgress.value = progress
                        }
                    },
                )
                result.onSuccess { apkFile ->
                    val accepted = synchronized(updateTargetLock) {
                        val currentAvailable = _availableUpdate.value
                        if (!UpdateTargetMatcher.isSameTarget(currentAvailable, manifest.versionCode, manifest.apkSha256)) {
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
                    _messages.tryEmit("更新包下载失败：${err.message ?: "请检查网络"}")
                }
            } catch (_: CancellationException) {
                _messages.tryEmit("已取消下载更新包")
            } finally {
                if (activeDownloadTarget == targetPair) {
                    activeDownloadTarget = null
                    _updateDownloadProgress.value = null
                }
            }
        }
    }

    fun cancelAppUpdateDownload() {
        activeDownloadTarget = null
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        _updateDownloadProgress.value = null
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

    /**
     * Atomically consumes any pending install request waiting on the Unknown Sources permission
     * screen (surviving Activity rotation/recreation) so installation triggers at most once.
     */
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
            _messages.tryEmit("已恢复 APK 内置兼容规则")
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
        preferences.setTelemetryEnabled(enabled)
        app.telemetryCoordinator.onAutoUploadPreferenceChanged()
    }

    fun unpairTelemetryAndClear() {
        viewModelScope.launch {
            val removed = runCatching { app.telemetryCoordinator.unpairAndClearAll() }.getOrDefault(0)
            _messages.tryEmit(
                if (removed > 0) "已解除远程诊断配对并清空 $removed 份待传包" else "已解除远程诊断配对并清除本地凭据",
            )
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
