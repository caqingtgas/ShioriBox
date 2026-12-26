package io.github.caqingtgas.shioribox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Button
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.diag.TelemetryPairingPayload
import io.github.caqingtgas.shioribox.diag.endpointOrigin
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.ui.library.GameDetailPanel
import io.github.caqingtgas.shioribox.ui.library.InfoBadge
import io.github.caqingtgas.shioribox.ui.library.LibraryScreen
import io.github.caqingtgas.shioribox.ui.library.SaveManagerDialog
import io.github.caqingtgas.shioribox.ui.runtime.RuntimeScreen
import io.github.caqingtgas.shioribox.ui.settings.SettingsScreen
import io.github.caqingtgas.shioribox.update.ReleaseManifest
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
    onInstallUpdateApk: (File, ReleaseManifest) -> Unit,
) {
    val workGroups by viewModel.workGroups.collectAsState()
    val selectedGroupDir by viewModel.selectedGroupDirPath.collectAsState()
    val fastStorageStates by viewModel.fastStorageStates.collectAsState()
    val runtimeStatus by viewModel.runtimeStatus.collectAsState()
    val runtimeProgress by viewModel.runtimeProgress.collectAsState()
    val catalog by viewModel.catalog.collectAsState()
    val isMaintenanceBusy by viewModel.isMaintenanceBusy.collectAsState()
    val isResettingWarm by viewModel.isResettingWarm.collectAsState()
    val logStats by viewModel.logStats.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val telemetryConfig by viewModel.telemetryConfig.collectAsState()
    val telemetryQueueStatus by viewModel.telemetryQueueStatus.collectAsState()
    val isTestingTelemetry by viewModel.isTestingTelemetry.collectAsState()
    val isFlushingTelemetry by viewModel.isFlushingTelemetry.collectAsState()
    val pendingPairing by viewModel.pendingPairing.collectAsState()
    val isVerifyingPairing by viewModel.isVerifyingPairing.collectAsState()
    val pairingError by viewModel.pairingError.collectAsState()
    val hotfixRulesState by viewModel.hotfixRulesState.collectAsState()
    val availableUpdate by viewModel.availableUpdate.collectAsState()
    val updateBannerDismissed by viewModel.updateBannerDismissed.collectAsState()
    val isCheckingUpdates by viewModel.isCheckingUpdates.collectAsState()
    val updateDownloadProgress by viewModel.updateDownloadProgress.collectAsState()
    val downloadedUpdate by viewModel.downloadedUpdate.collectAsState()
    val updateDownloadedReady = UpdateTargetMatcher.isMatchingDownload(availableUpdate, downloadedUpdate)
    val pendingImport by viewModel.pendingImport.collectAsState()
    val saveDialog by viewModel.saveDialog.collectAsState()

    var currentTab by remember { mutableStateOf(TopDestination.LIBRARY) }
    val snackbarHostState = remember { SnackbarHostState() }

    val isTabletLayout = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact
    val isExpandedLayout = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded
    val selectedGroup = remember(workGroups, selectedGroupDir) {
        workGroups.find { it.gameDirPath == selectedGroupDir }
    }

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
    LaunchedEffect(Unit) {
        viewModel.installApkEvents.collect { (apk, manifest) ->
            onInstallUpdateApk(apk, manifest)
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
            contentColor = MaterialTheme.colorScheme.onBackground,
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
                                workGroups = workGroups,
                                selectedGroupDirPath = selectedGroupDir,
                                fastStorageStates = fastStorageStates,
                                runtimeReady = runtimeStatus.isReadyToLaunch && !isMaintenanceBusy,
                                isMaintenanceBusy = isMaintenanceBusy,
                                isExpandedWidth = isExpandedLayout,
                                availableUpdate = availableUpdate,
                                updateBannerDismissed = updateBannerDismissed,
                                updateDownloadProgress = updateDownloadProgress,
                                updateDownloadedReady = updateDownloadedReady,
                                onStartAppUpdate = viewModel::startAppUpdateDownload,
                                onCancelAppUpdate = viewModel::cancelAppUpdateDownload,
                                onDismissUpdateBanner = viewModel::dismissUpdateBanner,
                                onSelectGroup = { viewModel.selectWorkGroup(it.gameDirPath) },
                                onLaunchGame = onLaunchGame,
                                onImportDirectory = onPickGameDirectory,
                                onGoToRuntime = { currentTab = TopDestination.RUNTIME },
                                modifier = Modifier.weight(1f),
                            )

                            // 平板宽屏：右侧常驻详情与快捷配置抽屉
                            if (isExpandedLayout && selectedGroup != null) {
                                val active = selectedGroup.activeEntry
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                                    modifier = Modifier
                                        .width(388.dp)
                                        .fillMaxHeight(),
                                ) {
                                    GameDetailPanel(
                                        group = selectedGroup,
                                        runtimeStatus = runtimeStatus,
                                        fastStorageState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(selectedGroup.gameDirPath)],
                                        isMaintenanceBusy = isMaintenanceBusy,
                                        onSelectVariant = { viewModel.switchActiveVariant(selectedGroup.gameDirPath, it.id) },
                                        onScanMoreVariants = viewModel::inspectDirectoryForImport,
                                        onLaunch = onLaunchGame,
                                        onImportFastStorage = { viewModel.importGameToFastStorage(selectedGroup) },
                                        onCancelFastStorageImport = { viewModel.cancelFastStorageImport(selectedGroup.gameDirPath) },
                                        onReleaseFastStorage = { viewModel.releaseFastStorage(selectedGroup) },
                                        onRetrySyncFastStorage = { viewModel.retrySyncFastStorageSaves(selectedGroup) },
                                        onLocaleChange = { viewModel.updateGameLocale(active.id, it) },
                                        onAutoFitWindowChange = { viewModel.updateGameAutoFitWindow(active.id, it) },
                                        onVideoSafeModeChange = { viewModel.updateGameVideoSafeMode(active.id, it) },
                                        onDisabledHookDllsChange = { viewModel.updateGameDisabledHookDlls(active.id, it) },
                                        onRendererChange = { viewModel.updateGameRenderer(active.id, it) },
                                        onVulkanDriverChange = { viewModel.updateGameVulkanDriver(active.id, it) },
                                        onWineRuntimeChange = { viewModel.updateGameWineRuntime(active.id, it) },
                                        onTranslatorPresetChange = { viewModel.updateGameTranslatorPreset(active.id, it) },
                                        onResolutionChange = { viewModel.updateGameResolution(active.id, it) },
                                        onVirtualDesktopChange = { viewModel.updateGameVirtualDesktop(active.id, it) },
                                        onMountVirtualCdRomChange = { viewModel.updateGameMountVirtualCdRom(active.id, it) },
                                        onOpenSaves = viewModel::openSaveManager,
                                        onRescan = viewModel::rescanGame,
                                        onDeleteVariant = viewModel::deleteVariant,
                                        onDeleteGroup = { grp, cleanFast -> viewModel.deleteWorkGroup(grp, cleanFast) },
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
                            catalog = catalog,
                            gpuRenderer = remember { viewModel.runtimeManager.getGpuRendererString() },
                            onInstallRequiredOnline = viewModel::installRequiredComponentsOnline,
                            onInstallSingleOnline = viewModel::installSingleComponentOnline,
                            onReinitializePrefix = viewModel::reinitializePrefix,
                            onImportLocalPack = onImportLocalRuntimePack,
                            onOpenOfficialVcRedist = onOpenOfficialVcRedist,
                            onClearUserDirectX9 = viewModel::clearUserDirectX9Dlls,
                            isBusy = isMaintenanceBusy || runtimeProgress != null,
                        )
                    }

                    TopDestination.SETTINGS -> {
                        SettingsScreen(
                            settings = settings,
                            logFileCount = logStats.first,
                            logTotalBytes = logStats.second,
                            onThemeModeChange = viewModel::setThemeMode,
                            onGestureConfigChange = viewModel::setGestureConfig,
                            onShowCapsuleChange = viewModel::setShowCapsuleOnLaunch,
                            onVerboseDiagnosticsChange = viewModel::setVerboseDiagnostics,
                            onAutoCheckUpdatesChange = viewModel::setAutoCheckUpdates,
                            onExportDiagnosticBundle = { viewModel.exportDiagnosticBundle(selectedGroup?.activeEntry) },
                            onClearDiagnosticLogs = viewModel::clearDiagnosticLogs,
                            onResetWarmContainer = viewModel::resetWarmContainer,
                            isResettingWarm = isResettingWarm,
                            hotfixRulesState = hotfixRulesState,
                            availableUpdate = availableUpdate,
                            isCheckingUpdates = isCheckingUpdates,
                            updateDownloadProgress = updateDownloadProgress,
                            updateDownloadedReady = updateDownloadedReady,
                            onCheckUpdatesNow = viewModel::checkUpdatesManually,
                            onStartAppUpdate = viewModel::startAppUpdateDownload,
                            onCancelAppUpdate = viewModel::cancelAppUpdateDownload,
                            onResetHotfixRules = viewModel::resetHotfixRulesToBuiltin,
                            telemetryConfig = telemetryConfig,
                            telemetryQueueStatus = telemetryQueueStatus,
                            isTestingTelemetry = isTestingTelemetry,
                            isFlushingTelemetry = isFlushingTelemetry,
                            onTelemetryEnabledChange = viewModel::setTelemetryEnabled,
                            onPastePairingString = viewModel::proposePairingFromClipboard,
                            onProposeManualPairing = viewModel::proposeManualPairing,
                            onUnpairTelemetry = viewModel::unpairTelemetryAndClear,
                            onTestTelemetryConnection = viewModel::testTelemetryConnection,
                            onFlushTelemetryQueue = viewModel::flushTelemetryQueueNow,
                            onClearTelemetryQueue = viewModel::clearTelemetryQueue,
                        )
                    }
                }
            }
        }

        // 手机端与中等屏：底部优雅弹层展示单作品详情
        if (!isExpandedLayout && selectedGroup != null && currentTab == TopDestination.LIBRARY) {
            val active = selectedGroup.activeEntry
            ModalBottomSheet(
                onDismissRequest = { viewModel.selectWorkGroup(null) },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                GameDetailPanel(
                    group = selectedGroup,
                    runtimeStatus = runtimeStatus,
                    fastStorageState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(selectedGroup.gameDirPath)],
                    isMaintenanceBusy = isMaintenanceBusy,
                    onSelectVariant = { viewModel.switchActiveVariant(selectedGroup.gameDirPath, it.id) },
                    onScanMoreVariants = viewModel::inspectDirectoryForImport,
                    onLaunch = {
                        viewModel.selectWorkGroup(null)
                        onLaunchGame(it)
                    },
                    onImportFastStorage = { viewModel.importGameToFastStorage(selectedGroup) },
                    onCancelFastStorageImport = { viewModel.cancelFastStorageImport(selectedGroup.gameDirPath) },
                    onReleaseFastStorage = { viewModel.releaseFastStorage(selectedGroup) },
                    onRetrySyncFastStorage = { viewModel.retrySyncFastStorageSaves(selectedGroup) },
                    onLocaleChange = { viewModel.updateGameLocale(active.id, it) },
                    onAutoFitWindowChange = { viewModel.updateGameAutoFitWindow(active.id, it) },
                    onVideoSafeModeChange = { viewModel.updateGameVideoSafeMode(active.id, it) },
                    onDisabledHookDllsChange = { viewModel.updateGameDisabledHookDlls(active.id, it) },
                    onRendererChange = { viewModel.updateGameRenderer(active.id, it) },
                    onVulkanDriverChange = { viewModel.updateGameVulkanDriver(active.id, it) },
                    onWineRuntimeChange = { viewModel.updateGameWineRuntime(active.id, it) },
                    onTranslatorPresetChange = { viewModel.updateGameTranslatorPreset(active.id, it) },
                    onResolutionChange = { viewModel.updateGameResolution(active.id, it) },
                    onVirtualDesktopChange = { viewModel.updateGameVirtualDesktop(active.id, it) },
                    onMountVirtualCdRomChange = { viewModel.updateGameMountVirtualCdRom(active.id, it) },
                    onOpenSaves = viewModel::openSaveManager,
                    onRescan = viewModel::rescanGame,
                    onDeleteVariant = viewModel::deleteVariant,
                    onDeleteGroup = { grp, cleanFast -> viewModel.deleteWorkGroup(grp, cleanFast) },
                    onGoToRuntime = {
                        viewModel.selectWorkGroup(null)
                        currentTab = TopDestination.RUNTIME
                    },
                )
            }
        }

        // 多 .exe 目录导入弹窗（支持一键合并收录全部启动项或点选单个）
        val importChoice = pendingImport
        if (importChoice != null) {
            AlertDialog(
                onDismissRequest = viewModel::dismissPendingImport,
                title = { Text("收录《${importChoice.gameDir.name}》启动程序") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "在目录中发现多个可执行文件。您可以一键将全部主程序合并收录为同一张作品卡片（点开卡片随时切换原版/汉化版），或只点选其中单个：",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (importChoice.primaryCandidates.size > 1) {
                            Button(
                                onClick = {
                                    viewModel.finalizeImportAll(
                                        importChoice.gameDir,
                                        importChoice.primaryCandidates.map { it.file },
                                    )
                                },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "一键收录全部 ${importChoice.primaryCandidates.size} 个启动项",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.heightIn(max = 260.dp),
                        ) {
                            items(importChoice.allCandidates, key = { it.relativePath }) { candidate ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            viewModel.finalizeImport(importChoice.gameDir, candidate.file)
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = candidate.relativePath,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                                        )
                                        InfoBadge(candidate.labelZh)
                                    }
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

        // 远程诊断配对校验确认弹窗（实调 /v1/healthz == 200 后方可落盘）
        val pairing = pendingPairing
        if (pairing != null) {
            TelemetryPairingVerifyDialog(
                payload = pairing,
                currentEndpointUrl = telemetryConfig.endpointUrl,
                pendingQueueCount = telemetryQueueStatus.pendingCount,
                isVerifying = isVerifyingPairing,
                errorText = pairingError,
                onConfirm = viewModel::verifyAndCommitPendingPairing,
                onDismiss = viewModel::dismissPendingPairing,
            )
        }
    }
}

@Composable
private fun TelemetryPairingVerifyDialog(
    payload: TelemetryPairingPayload,
    currentEndpointUrl: String,
    pendingQueueCount: Int,
    isVerifying: Boolean,
    errorText: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val currentOrigin = endpointOrigin(currentEndpointUrl)
    val targetOrigin = endpointOrigin(payload.endpointUrl)
    val isCrossOrigin = currentOrigin != null && targetOrigin != null && currentOrigin != targetOrigin
    AlertDialog(
        onDismissRequest = { if (!isVerifying) onDismiss() },
        title = { Text("确认并验证远程诊断配对") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "目标接收地址",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = payload.endpointUrl,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isCrossOrigin && pendingQueueCount > 0) {
                            Text(
                                text = "检测到跨源更换：现有 $pendingQueueCount 份历史待传包不会自动发往新地址。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "访问令牌",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = payload.maskedToken(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "配对后行为",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (payload.enableAfterApply) {
                                    "验证 /v1/healthz 通过后启用自动回传与完整调试诊断"
                                } else {
                                    "验证 /v1/healthz 通过后保存配置（暂不自动上传）"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !isVerifying,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text = if (isVerifying) "验证中…" else "验证并配对",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isVerifying) {
                Text(
                    text = "取消",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}
