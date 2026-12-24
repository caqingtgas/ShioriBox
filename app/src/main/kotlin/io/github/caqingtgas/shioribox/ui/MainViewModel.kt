package io.github.caqingtgas.shioribox.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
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
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.RuntimeProgress
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.runtime.WarmServerResetResult
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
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

    val telemetryConfig: StateFlow<TelemetryConfig> = preferences.telemetryConfig
    val telemetryQueueStatus: StateFlow<TelemetryQueueStatus> = app.telemetryCoordinator.queueStatus
    val hasBuildDefaultTelemetry: Boolean
        get() = preferences.hasBuildDefaultTelemetry()

    private val _isTestingTelemetry = MutableStateFlow(false)
    val isTestingTelemetry: StateFlow<Boolean> = _isTestingTelemetry.asStateFlow()

    private val _isFlushingTelemetry = MutableStateFlow(false)
    val isFlushingTelemetry: StateFlow<Boolean> = _isFlushingTelemetry.asStateFlow()

    private val _pendingTelemetryDeepLink = MutableStateFlow<PendingTelemetryDeepLink?>(null)
    val pendingTelemetryDeepLink: StateFlow<PendingTelemetryDeepLink?> = _pendingTelemetryDeepLink.asStateFlow()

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

    val catalog: List<RuntimeComponentSpec> = RuntimeCatalog.defaultComponents()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            repository.refreshLegacyEntriesOnStartup()
            _logStats.value = repository.getDiagnosticLogStats()
        }
        viewModelScope.launch {
            games.collect { entries ->
                val pending = _pendingPrimaryByDir.value
                if (pending.isEmpty()) return@collect
                val remaining = pending.filterNot { (dir, id) ->
                    entries.none { it.gameDirPath == dir && it.id == id } ||
                        entries.any { it.gameDirPath == dir && it.id == id && it.isPrimaryLaunch }
                }
                if (remaining.size != pending.size) {
                    _pendingPrimaryByDir.value = remaining
                }
            }
        }
    }

    fun refreshRuntimeStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            _runtimeStatus.value = runtimeManager.getStatus()
            _logStats.value = repository.getDiagnosticLogStats()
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

    fun deleteWorkGroup(group: GameWorkGroup) {
        viewModelScope.launch {
            _pendingPrimaryByDir.value = _pendingPrimaryByDir.value - group.gameDirPath
            repository.deleteWorkGroup(group.gameDirPath)
            if (_selectedGroupDirPath.value == group.gameDirPath) {
                _selectedGroupDirPath.value = null
            }
            _messages.tryEmit("已从书架移除《${group.title}》（本地游戏文件未被删除）")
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
                        val missing = catalog.filter { it.requiredForMvp && it.id !in currentStatus.installedIds }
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
                        _messages.tryEmit("已完成安装/修复：${spec.displayNameZh}")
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

    fun importUserDirectX9LocalFile(uri: Uri) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        _isMaintenanceBusy.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    app.launchOrchestrator.withMaintenanceLock("DIRECTX9_IMPORT") {
                        val res = runtimeManager.importUserDirectX9LocalFile(uri) { p ->
                            _runtimeProgress.value = p
                        }
                        res.onSuccess { summary ->
                            _messages.tryEmit(
                                "已导入 ${summary.importedDllNames.size} 项原生 DirectX 9.0c 组件（共 ${summary.installedFileCount} 个文件），启动相关游戏时将自动启用",
                            )
                        }.onFailure { err ->
                            _messages.tryEmit(
                                "DirectX 9.0c 导入失败：${err.message ?: "请确认所选文件为微软官方安装包或有效 d3dx9 / d3dcompiler 组件"}",
                            )
                        }
                    }
                }.onFailure { err ->
                    _messages.tryEmit("无法开始 DirectX 9.0c 导入：${err.message ?: "请先退出运行中的游戏"}")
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
                _messages.tryEmit("已安全导入 ${manifest.entries.size} 个存档文件（被覆盖的原进度已自动备份）")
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

    fun proposeTelemetryDeepLink(pending: PendingTelemetryDeepLink) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        _pendingTelemetryDeepLink.value = pending
    }

    fun confirmTelemetryDeepLink() {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val pending = _pendingTelemetryDeepLink.value ?: return
        _pendingTelemetryDeepLink.value = null

        val urlErr = validateEndpointUrlError(pending.endpointUrl)
        val normalizedUrl = normalizeHttpsEndpointUrl(pending.endpointUrl)
        if (urlErr != null || normalizedUrl.isEmpty()) {
            _messages.tryEmit(urlErr ?: "远程诊断地址必须以 https:// 开头")
            return
        }
        val currentCfg = telemetryConfig.value
        val currentOrigin = endpointOrigin(currentCfg.endpointUrl)
        val targetOrigin = endpointOrigin(normalizedUrl)
        val sameOrigin = currentOrigin != null && currentOrigin == targetOrigin
        val rawToken = pending.bearerToken?.trim()
        if (!rawToken.isNullOrEmpty()) {
            val tokenErr = validateBearerTokenError(rawToken)
            if (tokenErr != null) {
                _messages.tryEmit(tokenErr)
                return
            }
        }
        val resolvedToken = when {
            !rawToken.isNullOrEmpty() -> rawToken
            sameOrigin -> currentCfg.bearerToken
            else -> ""
        }
        if (!sameOrigin) {
            app.telemetryCoordinator.holdExistingQueueForManualOnly()
        }
        val effectiveEnable = pending.enableAfterApply && resolvedToken.isNotBlank()
        preferences.updateTelemetryConfig(
            enabled = effectiveEnable,
            endpointUrl = normalizedUrl,
            bearerToken = resolvedToken,
        )
        val hasQueuedHistory = telemetryQueueStatus.value.pendingCount > 0
        when {
            !sameOrigin && resolvedToken.isBlank() ->
                _messages.tryEmit("已切换跨源诊断地址；未复用旧凭据，请在设置中填写新访问令牌")
            !sameOrigin && hasQueuedHistory ->
                _messages.tryEmit("已切换跨源诊断通道（历史待传包不会自动发送，请按需在设置中手动补传或清空）")
            effectiveEnable -> {
                _messages.tryEmit("已切换远程诊断通道并开启自动上传")
                app.telemetryCoordinator.onAutoUploadPreferenceChanged()
            }
            else ->
                _messages.tryEmit("已更新远程诊断通道配置（当前保持关闭）")
        }
    }

    fun dismissTelemetryDeepLink() {
        _pendingTelemetryDeepLink.value = null
    }

    fun setTelemetryEnabled(enabled: Boolean) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        preferences.setTelemetryEnabled(enabled)
        app.telemetryCoordinator.onAutoUploadPreferenceChanged()
        if (enabled && !preferences.telemetryConfig.value.isConfigured) {
            _messages.tryEmit("已开启开关，请先配置 HTTPS 地址与凭据")
        }
    }

    fun saveTelemetryConfig(endpointUrl: String, bearerToken: String, enabled: Boolean) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val trimmedUrl = endpointUrl.trim()
        val urlErr = validateEndpointUrlError(trimmedUrl)
        if (urlErr != null) {
            _messages.tryEmit(urlErr)
            return
        }
        val trimmedToken = bearerToken.trim()
        val tokenErr = validateBearerTokenError(trimmedToken)
        if (tokenErr != null) {
            _messages.tryEmit(tokenErr)
            return
        }
        val normalizedUrl = if (trimmedUrl.isEmpty()) "" else normalizeHttpsEndpointUrl(trimmedUrl)
        val oldOrigin = endpointOrigin(telemetryConfig.value.endpointUrl)
        val newOrigin = endpointOrigin(normalizedUrl)
        if (oldOrigin != null && newOrigin != null && oldOrigin != newOrigin) {
            app.telemetryCoordinator.holdExistingQueueForManualOnly()
        }
        preferences.updateTelemetryConfig(
            enabled = enabled,
            endpointUrl = normalizedUrl,
            bearerToken = trimmedToken,
        )
        app.telemetryCoordinator.onAutoUploadPreferenceChanged()
        _messages.tryEmit("远程诊断配置已保存")
    }

    fun resetTelemetryToBuildDefault() {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        preferences.resetTelemetryToBuildDefault()
        app.telemetryCoordinator.onAutoUploadPreferenceChanged()
        _messages.tryEmit(
            if (preferences.hasBuildDefaultTelemetry()) "已恢复构建默认诊断通道" else "已重置远程诊断配置",
        )
    }

    fun testTelemetryConnection(endpointUrl: String) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val trimmedUrl = endpointUrl.trim()
        if (trimmedUrl.isEmpty()) {
            _messages.tryEmit("请先配置远程诊断 HTTPS 地址")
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
        if (!BuildConfig.TELEMETRY_CAPABLE) return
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
        if (!BuildConfig.TELEMETRY_CAPABLE) return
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
