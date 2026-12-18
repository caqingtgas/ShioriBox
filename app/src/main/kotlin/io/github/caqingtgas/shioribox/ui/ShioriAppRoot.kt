package io.github.caqingtgas.shioribox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.ui.library.GameDetailPanel
import io.github.caqingtgas.shioribox.ui.library.LibraryScreen
import io.github.caqingtgas.shioribox.ui.library.SaveManagerDialog
import io.github.caqingtgas.shioribox.ui.runtime.RuntimeScreen
import io.github.caqingtgas.shioribox.ui.settings.SettingsScreen
import java.io.File

private enum class TopDestination(val label: String, val icon: ImageVector) {
    LIBRARY("书架", Icons.Rounded.AutoStories),
    RUNTIME("底座", Icons.Rounded.Memory),
    SETTINGS("设置", Icons.Rounded.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShioriAppRoot(
    viewModel: MainViewModel,
    windowSizeClass: WindowSizeClass,
    onPickGameDirectory: () -> Unit,
    onImportLocalRuntimePack: () -> Unit,
    onPickSaveImportFile: () -> Unit,
    onLaunchGame: (GameEntryEntity) -> Unit,
    onOpenOfficialVcRedist: () -> Unit,
    onShareFile: (File, String) -> Unit,
) {
    val games by viewModel.games.collectAsState()
    val selectedId by viewModel.selectedGameId.collectAsState()
    val runtimeStatus by viewModel.runtimeStatus.collectAsState()
    val runtimeProgress by viewModel.runtimeProgress.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val pendingImport by viewModel.pendingImport.collectAsState()
    val saveDialog by viewModel.saveDialog.collectAsState()

    var currentTab by remember { mutableStateOf(TopDestination.LIBRARY) }
    val snackbarHostState = remember { SnackbarHostState() }

    val isTabletLayout = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
    val isExpandedLayout = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded
    val selectedGame = remember(games, selectedId) { games.find { it.id == selectedId } }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }
    LaunchedEffect(Unit) {
        viewModel.shareFileEvents.collect { (file, mime) ->
            onShareFile(file, mime)
        }
    }

    // 图底分离：温润暗色藏书阁氛围光晕背景
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.18f),
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.background,
                    ),
                ),
            ),
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!isTabletLayout) {
                    NavigationBar {
                        TopDestination.entries.forEach { dest ->
                            NavigationBarItem(
                                selected = currentTab == dest,
                                onClick = { currentTab = dest },
                                icon = { Icon(dest.icon, contentDescription = dest.label) },
                                label = { Text(dest.label) },
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (isTabletLayout) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.72f),
                    ) {
                        Spacer(Modifier.height(16.dp))
                        TopDestination.entries.forEach { dest ->
                            NavigationRailItem(
                                selected = currentTab == dest,
                                onClick = { currentTab = dest },
                                icon = { Icon(dest.icon, contentDescription = dest.label) },
                                label = { Text(dest.label) },
                            )
                        }
                    }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }

                when (currentTab) {
                    TopDestination.LIBRARY -> {
                        Row(modifier = Modifier.fillMaxSize()) {
                            LibraryScreen(
                                games = games,
                                selectedGameId = selectedId,
                                runtimeReady = runtimeStatus.isReadyToLaunch,
                                isExpandedWidth = isExpandedLayout,
                                onSelectGame = { viewModel.selectGame(it.id) },
                                onLaunchGame = onLaunchGame,
                                onImportDirectory = onPickGameDirectory,
                                onGoToRuntime = { currentTab = TopDestination.RUNTIME },
                                modifier = Modifier.weight(1f),
                            )

                            // 平板宽屏：右侧常驻详情与零术语快捷配置抽屉
                            if (isExpandedLayout && selectedGame != null) {
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                                    modifier = Modifier
                                        .width(380.dp)
                                        .fillMaxHeight(),
                                ) {
                                    GameDetailPanel(
                                        game = selectedGame,
                                        runtimeStatus = runtimeStatus,
                                        onLaunch = onLaunchGame,
                                        onLocaleChange = { viewModel.updateGameLocale(selectedGame.id, it) },
                                        onVideoSafeModeChange = { viewModel.updateGameVideoSafeMode(selectedGame.id, it) },
                                        onDisabledHookDllsChange = { viewModel.updateGameDisabledHookDlls(selectedGame.id, it) },
                                        onRendererChange = { viewModel.updateGameRenderer(selectedGame.id, it) },
                                        onVulkanDriverChange = { viewModel.updateGameVulkanDriver(selectedGame.id, it) },
                                        onWineRuntimeChange = { viewModel.updateGameWineRuntime(selectedGame.id, it) },
                                        onTranslatorPresetChange = { viewModel.updateGameTranslatorPreset(selectedGame.id, it) },
                                        onResolutionChange = { viewModel.updateGameResolution(selectedGame.id, it) },
                                        onVirtualDesktopChange = { viewModel.updateGameVirtualDesktop(selectedGame.id, it) },
                                        onOpenSaves = viewModel::openSaveManager,
                                        onRescan = viewModel::rescanGame,
                                        onDelete = viewModel::deleteGame,
                                        onGoToRuntime = { currentTab = TopDestination.RUNTIME },
                                    )
                                }
                            }
                        }
                    }

                    TopDestination.RUNTIME -> {
                        RuntimeScreen(
                            status = runtimeStatus,
                            progress = runtimeProgress,
                            catalog = viewModel.catalog,
                            gpuRenderer = remember { viewModel.runtimeManager.getGpuRendererString() },
                            onInstallRequiredOnline = viewModel::installRequiredComponentsOnline,
                            onInstallSingleOnline = viewModel::installSingleComponentOnline,
                            onReinitializePrefix = viewModel::reinitializePrefix,
                            onImportLocalPack = onImportLocalRuntimePack,
                            onOpenOfficialVcRedist = onOpenOfficialVcRedist,
                        )
                    }

                    TopDestination.SETTINGS -> {
                        SettingsScreen(
                            settings = settings,
                            onThemeModeChange = viewModel::setThemeMode,
                            onGestureConfigChange = viewModel::setGestureConfig,
                            onShowCapsuleChange = viewModel::setShowCapsuleOnLaunch,
                            onVerboseDiagnosticsChange = viewModel::setVerboseDiagnostics,
                            onExportDiagnosticBundle = { viewModel.exportDiagnosticBundle(selectedGame) },
                        )
                    }
                }
            }
        }

        // 手机端与中等屏：底部优雅弹层展示单游戏详情
        if (!isExpandedLayout && selectedGame != null && currentTab == TopDestination.LIBRARY) {
            ModalBottomSheet(
                onDismissRequest = { viewModel.selectGame(null) },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                GameDetailPanel(
                    game = selectedGame,
                    runtimeStatus = runtimeStatus,
                    onLaunch = {
                        viewModel.selectGame(null)
                        onLaunchGame(it)
                    },
                    onLocaleChange = { viewModel.updateGameLocale(selectedGame.id, it) },
                    onVideoSafeModeChange = { viewModel.updateGameVideoSafeMode(selectedGame.id, it) },
                    onDisabledHookDllsChange = { viewModel.updateGameDisabledHookDlls(selectedGame.id, it) },
                    onRendererChange = { viewModel.updateGameRenderer(selectedGame.id, it) },
                    onVulkanDriverChange = { viewModel.updateGameVulkanDriver(selectedGame.id, it) },
                    onWineRuntimeChange = { viewModel.updateGameWineRuntime(selectedGame.id, it) },
                    onTranslatorPresetChange = { viewModel.updateGameTranslatorPreset(selectedGame.id, it) },
                    onResolutionChange = { viewModel.updateGameResolution(selectedGame.id, it) },
                    onVirtualDesktopChange = { viewModel.updateGameVirtualDesktop(selectedGame.id, it) },
                    onOpenSaves = viewModel::openSaveManager,
                    onRescan = viewModel::rescanGame,
                    onDelete = viewModel::deleteGame,
                    onGoToRuntime = {
                        viewModel.selectGame(null)
                        currentTab = TopDestination.RUNTIME
                    },
                )
            }
        }

        // 多 .exe 目录选择弹窗
        val importChoice = pendingImport
        if (importChoice != null) {
            AlertDialog(
                onDismissRequest = viewModel::dismissPendingImport,
                title = { Text("选择主程序") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "在目录「${importChoice.gameDir.name}」中发现多个可执行文件，请选择游戏启动主程序（已将最可能的主程序排在前面）：",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(importChoice.executables) { exe ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { viewModel.finalizeImport(importChoice.gameDir, exe) },
                                ) {
                                    val relLabel = runCatching {
                                        exe.relativeTo(importChoice.gameDir).invariantSeparatorsPath
                                    }.getOrElse { exe.name }
                                    Text(
                                        text = relLabel,
                                        style = MaterialTheme.typography.bodyLarge,
                                        modifier = Modifier.padding(14.dp),
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissPendingImport) { Text("取消") }
                },
            )
        }

        // 跨设备存档管家弹窗
        val saveState = saveDialog
        if (saveState != null) {
            SaveManagerDialog(
                state = saveState,
                onDismiss = viewModel::closeSaveManager,
                onExport = viewModel::exportSavesForOpenGame,
                onImportPick = onPickSaveImportFile,
            )
        }
    }
}
