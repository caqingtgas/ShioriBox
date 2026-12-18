package io.github.caqingtgas.shioribox.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.RuntimeProgress
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class PendingImportChoice(
    val gameDir: File,
    val executables: List<File>,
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

    val games: StateFlow<List<GameEntryEntity>> = repository.observeGames()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<UserSettings> = preferences.settings

    private val _selectedGameId = MutableStateFlow<String?>(null)
    val selectedGameId: StateFlow<String?> = _selectedGameId.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(runtimeManager.getStatus())
    val runtimeStatus: StateFlow<RuntimeInstallStatus> = _runtimeStatus.asStateFlow()

    private val _runtimeProgress = MutableStateFlow<RuntimeProgress?>(null)
    val runtimeProgress: StateFlow<RuntimeProgress?> = _runtimeProgress.asStateFlow()

    private val _pendingImport = MutableStateFlow<PendingImportChoice?>(null)
    val pendingImport: StateFlow<PendingImportChoice?> = _pendingImport.asStateFlow()

    private val _saveDialog = MutableStateFlow<SaveDialogState?>(null)
    val saveDialog: StateFlow<SaveDialogState?> = _saveDialog.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _shareFileEvents = MutableSharedFlow<Pair<File, String>>(extraBufferCapacity = 4)
    val shareFileEvents: SharedFlow<Pair<File, String>> = _shareFileEvents.asSharedFlow()

    val catalog: List<RuntimeComponentSpec> = RuntimeCatalog.defaultComponents()

    fun refreshRuntimeStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            _runtimeStatus.value = runtimeManager.getStatus()
        }
    }

    fun selectGame(gameId: String?) {
        _selectedGameId.value = gameId
    }

    fun inspectDirectoryForImport(dir: File) {
        viewModelScope.launch {
            if (!dir.exists() || !dir.isDirectory) {
                _messages.tryEmit("目录不存在或无访问权限：${dir.absolutePath}")
                return@launch
            }
            val exes = repository.discoverExecutables(dir)
            when {
                exes.isEmpty() -> _messages.tryEmit("该目录内未找到 Windows 可执行文件（.exe）")
                exes.size == 1 -> finalizeImport(dir, exes.first())
                else -> _pendingImport.value = PendingImportChoice(dir, exes)
            }
        }
    }

    fun dismissPendingImport() {
        _pendingImport.value = null
    }

    fun finalizeImport(dir: File, exe: File) {
        _pendingImport.value = null
        viewModelScope.launch {
            runCatching { repository.importGame(dir, exe) }
                .onSuccess { imported ->
                    _selectedGameId.value = imported.id
                    val dllCount = imported.parsedHookDlls().count { it.safeToAutoOverride }
                    val extra = if (dllCount > 0) "，已自动挂载 $dllCount 个外挂补丁" else ""
                    _messages.tryEmit("已收录《${imported.title}》（${imported.engineDisplayName}$extra）")
                }
                .onFailure { err ->
                    _messages.tryEmit("导入失败：${err.message ?: "无法读取游戏目录"}")
                }
        }
    }

    fun updateGameLocale(gameId: String, locale: GameLocale) {
        viewModelScope.launch { repository.updateLocale(gameId, locale) }
    }

    fun updateGameVideoSafeMode(gameId: String, enabled: Boolean) {
        viewModelScope.launch { repository.updateVideoSafeMode(gameId, enabled) }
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

    fun rescanGame(entity: GameEntryEntity) {
        viewModelScope.launch {
            val updated = repository.rescanGame(entity)
            if (updated != null) {
                _messages.tryEmit("已完成重新体检：${updated.engineDisplayName}")
            } else {
                _messages.tryEmit("原目录或主程序不存在，无法重新扫描")
            }
        }
    }

    fun deleteGame(entity: GameEntryEntity) {
        viewModelScope.launch {
            repository.deleteGame(entity.id)
            if (_selectedGameId.value == entity.id) _selectedGameId.value = null
            _messages.tryEmit("已从书架移除《${entity.title}》（本地游戏文件未被删除）")
        }
    }

    fun installRequiredComponentsOnline() {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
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
                        return@launch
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
            } finally {
                _runtimeProgress.value = null
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun installSingleComponentOnline(spec: RuntimeComponentSpec) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val res = runtimeManager.installComponentOnline(spec) { p ->
                    _runtimeProgress.value = p
                }
                if (res.isFailure) {
                    _messages.tryEmit("安装失败：${res.exceptionOrNull()?.message ?: "未知错误"}")
                    return@launch
                }
                val afterInstall = withContext(Dispatchers.IO) { runtimeManager.getStatus() }
                if (afterInstall.missingRequiredIds.isEmpty() && !afterInstall.prefixInitialized) {
                    val prefixRes = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                    if (prefixRes.isFailure) {
                        _messages.tryEmit(
                            "已安装 ${spec.displayNameZh}，但容器初始化失败：${prefixRes.exceptionOrNull()?.message}",
                        )
                        return@launch
                    }
                }
                _messages.tryEmit("已完成安装/修复：${spec.displayNameZh}")
            } finally {
                _runtimeProgress.value = null
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun importLocalRuntimePackage(uri: Uri) {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val res = runtimeManager.importLocalPackage(uri) { p ->
                    _runtimeProgress.value = p
                }
                if (res.isFailure) {
                    _messages.tryEmit("离线包导入失败：${res.exceptionOrNull()?.message ?: "格式或校验异常"}")
                    return@launch
                }
                val prefixRes = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                if (prefixRes.isFailure) {
                    _messages.tryEmit(
                        "离线包已解包，但容器初始化失败：${prefixRes.exceptionOrNull()?.message ?: "未知错误"}",
                    )
                } else {
                    _messages.tryEmit("离线包导入成功：${res.getOrNull()}")
                }
            } finally {
                _runtimeProgress.value = null
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun reinitializePrefix() {
        if (!runtimeTaskBusy.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val res = runtimeManager.initializePrefixIfNeeded { p -> _runtimeProgress.value = p }
                if (res.isSuccess) {
                    _messages.tryEmit("Wine 容器与 CJK 字体映射已初始化")
                } else {
                    _messages.tryEmit("容器初始化失败：${res.exceptionOrNull()?.message ?: "未知错误"}")
                }
            } finally {
                _runtimeProgress.value = null
                refreshRuntimeStatus()
                runtimeTaskBusy.set(false)
            }
        }
    }

    fun openSaveManager(game: GameEntryEntity) {
        viewModelScope.launch {
            _saveDialog.value = SaveDialogState(game = game, locations = emptyList(), isBusy = true)
            val locs = repository.locateSaves(game)
            _saveDialog.value = SaveDialogState(game = game, locations = locs, isBusy = false)
        }
    }

    fun closeSaveManager() {
        _saveDialog.value = null
    }

    fun exportSavesForOpenGame() {
        val state = _saveDialog.value ?: return
        viewModelScope.launch {
            _saveDialog.value = state.copy(isBusy = true)
            val result = repository.exportSaves(state.game)
            _saveDialog.value = state.copy(isBusy = false)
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
            _saveDialog.value = state.copy(locations = refreshed, isBusy = false)
            result.onSuccess { manifest ->
                _messages.tryEmit("已安全导入 ${manifest.entries.size} 个存档文件（原进度已自动备份）")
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
}
