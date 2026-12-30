package io.github.caqingtgas.shioribox.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.diag.TelemetryPairingPayload
import io.github.caqingtgas.shioribox.diag.endpointOrigin
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.ui.library.DeleteWorkGroupBlockedDialog
import io.github.caqingtgas.shioribox.ui.library.GameDetailPanel
import io.github.caqingtgas.shioribox.ui.library.InfoBadge
import io.github.caqingtgas.shioribox.ui.library.LibraryScreen
import io.github.caqingtgas.shioribox.ui.library.SaveManagerDialog
import io.github.caqingtgas.shioribox.ui.runtime.RuntimeScreen
import io.github.caqingtgas.shioribox.ui.settings.SettingsScreen
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import java.io.File

enum class TopDestination(val label: String, val icon: ImageVector) {
    LIBRARY("书架", Icons.Rounded.AutoStories),
    RUNTIME("底座", Icons.Rounded.Memory),
    SETTINGS("设置", Icons.Rounded.Settings),
}

/**
 * 作品移除受阻（异常高速副本或未回写存档）二次确认弹窗的声明式 UI 状态。
 * 供主干合流时直接与 MainViewModel.deleteBlockedState 对接。
 */
data class DeleteBlockedDialogState(
    val group: GameWorkGroup,
    val reasonZh: String,
    val isCorrupt: Boolean,
)

internal fun shouldRouteSnackbarToOverlayDetail(
    widthSizeClass: WindowWidthSizeClass,
    currentTab: TopDestination,
    hasExplicitSelectedGroup: Boolean,
): Boolean = currentTab == TopDestination.LIBRARY &&
    hasExplicitSelectedGroup &&
    (widthSizeClass == WindowWidthSizeClass.Compact || widthSizeClass == WindowWidthSizeClass.Medium)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShioriAppRoot(
    viewModel: MainViewModel,
    windowSizeClass: WindowSizeClass,
    requestedTab: TopDestination? = null,
    onConsumeRequestedTab: () -> Unit = {},
    onPickGameDirectory: () -> Unit,
    onImportLocalRuntimePack: () -> Unit,
    onPickSaveImportFile: () -> Unit,
    onRequestLargeSaveExport: (GameWorkGroup) -> Unit = {},
    onLaunchGame: (GameEntryEntity) -> Unit,
    onOpenOfficialVcRedist: () -> Unit,
    onShareFile: (File, String) -> Unit,
    onInstallUpdateApk: (File, ReleaseManifest) -> Unit,
    deleteBlockedDialogState: DeleteBlockedDialogState? = null,
    onHandleDeleteBlockedSaves: ((DeleteBlockedDialogState) -> Unit)? = null,
    onConfirmForceDeleteWorkGroup: ((GameWorkGroup) -> Unit)? = null,
    onDismissDeleteBlockedDialog: (() -> Unit)? = null,
    isSubmittingAppStatus: Boolean = false,
    onSubmitAppStatusReport: (() -> Unit)? = null,
) {
    val games by viewModel.games.collectAsState()
    val workGroups by viewModel.workGroups.collectAsState()
    val selectedGroupDir by viewModel.selectedGroupDirPath.collectAsState()
    val diagnosticTargetGameId by viewModel.diagnosticTargetGameId.collectAsState()
    val selectedWebProbe by viewModel.selectedGroupWebProbe.collectAsState()
    val fastStorageStates by viewModel.fastStorageStates.collectAsState()
    val runtimeStatus by viewModel.runtimeStatus.collectAsState()
    val runtimeProgress by viewModel.runtimeProgress.collectAsState()
    val runtimeBatchProgress by viewModel.runtimeBatchProgress.collectAsState()
    val catalog by viewModel.catalog.collectAsState()
    val isMaintenanceBusy by viewModel.isMaintenanceBusy.collectAsState()
    val isResettingWarm by viewModel.isResettingWarm.collectAsState()
    val logStats by viewModel.logStats.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val telemetryConfig by viewModel.telemetryConfig.collectAsState()
    val telemetryQueueStatus by viewModel.telemetryQueueStatus.collectAsState()
    val isTestingTelemetry by viewModel.isTestingTelemetry.collectAsState()
    val isFlushingTelemetry by viewModel.isFlushingTelemetry.collectAsState()
    val vmSubmittingAppStatus by viewModel.isSubmittingAppStatus.collectAsState()
    val vmDeleteBlocked by viewModel.deleteBlockedState.collectAsState()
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

    var currentTab by remember { mutableStateOf(requestedTab ?: TopDestination.LIBRARY) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(requestedTab) {
        if (requestedTab != null) {
            currentTab = requestedTab
            onConsumeRequestedTab()
        }
    }

    val isCompact = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Compact
    val isMedium = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Medium
    val isExpanded = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded

    val explicitSelectedGroup = remember(workGroups, selectedGroupDir) {
        workGroups.find { it.gameDirPath == selectedGroupDir }
    }
    // 当手机竖屏 ModalBottomSheet 或平板竖屏抽屉处于前景打开状态时，将唯一 SnackbarHost 路由至前景详情层
    val hasOverlayDetail = shouldRouteSnackbarToOverlayDetail(
        widthSizeClass = windowSizeClass.widthSizeClass,
        currentTab = currentTab,
        hasExplicitSelectedGroup = explicitSelectedGroup != null,
    )
    // 平板横屏（Expanded）未显式选中时自动聚焦首作，确保主从分栏丰盈充实
    val expandedDetailGroup = explicitSelectedGroup ?: if (isExpanded) workGroups.firstOrNull() else null

    LaunchedEffect(expandedDetailGroup?.activeEntry?.id) {
        viewModel.refreshWebProbeFor(expandedDetailGroup?.activeEntry ?: explicitSelectedGroup?.activeEntry)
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

    val semantic = ShioriTheme.semanticColors

    // 图底分离：先铺不透明主题底色，再叠顶部温润书房柔光（杜绝浅色窗底透色降低暗色对比度）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .background(
                Brush.verticalGradient(
                    0f to semantic.shelfWarmGlow.copy(alpha = 0.34f),
                    0.26f to Color.Transparent,
                ),
            ),
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            snackbarHost = {
                if (!hasOverlayDetail) {
                    SnackbarHost(snackbarHostState)
                }
            },
            bottomBar = {
                if (isCompact) {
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
                if (!isCompact) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.78f),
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
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                }

                when (currentTab) {
                    TopDestination.LIBRARY -> {
                        Row(modifier = Modifier.fillMaxSize()) {
                            LibraryScreen(
                                workGroups = workGroups,
                                selectedGroupDirPath = if (isExpanded) expandedDetailGroup?.gameDirPath else selectedGroupDir,
                                fastStorageStates = fastStorageStates,
                                runtimeReady = runtimeStatus.isReadyToLaunch && !isMaintenanceBusy,
                                isMaintenanceBusy = isMaintenanceBusy,
                                isExpandedWidth = isExpanded,
                                isMediumWidth = isMedium,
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

                            // 平板横屏（Expanded）：常驻 392dp 右侧主从详情栏
                            if (isExpanded) {
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                                Surface(
                                    color = MaterialTheme.colorScheme.surface,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier
                                        .width(392.dp)
                                        .fillMaxHeight(),
                                ) {
                                    if (expandedDetailGroup != null) {
                                        WiredGameDetailPanel(
                                            group = expandedDetailGroup,
                                            viewModel = viewModel,
                                            runtimeStatus = runtimeStatus,
                                            fastStorageState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(expandedDetailGroup.gameDirPath)],
                                            webProbe = selectedWebProbe,
                                            isMaintenanceBusy = isMaintenanceBusy,
                                            onRequestLargeSaveExport = onRequestLargeSaveExport,
                                            onLaunch = onLaunchGame,
                                            onGoToRuntime = { currentTab = TopDestination.RUNTIME },
                                        )
                                    } else {
                                        EmptyDetailPlaceholder()
                                    }
                                }
                            }
                        }
                    }

                    TopDestination.RUNTIME -> {
                        RuntimeScreen(
                            status = runtimeStatus,
                            progress = runtimeProgress,
                            batchProgress = runtimeBatchProgress,
                            catalog = catalog,
                            gpuRenderer = remember { viewModel.runtimeManager.getGpuRendererString() },
                            onInstallPrimaryEngine = viewModel::installRequiredComponentsOnline,
                            onInstallBackupWow64 = viewModel::installBackupWow64StackOnline,
                            onUpgradeOutdated = viewModel::upgradeOutdatedComponentsOnline,
                            onCancelDownload = viewModel::cancelRuntimeTask,
                            onInstallSingleOnline = viewModel::installSingleComponentOnline,
                            onReinitializePrefix = viewModel::reinitializePrefix,
                            onImportLocalPack = onImportLocalRuntimePack,
                            onOpenOfficialVcRedist = onOpenOfficialVcRedist,
                            onClearUserDirectX9 = viewModel::clearUserDirectX9Dlls,
                            hotfixRulesVersion = hotfixRulesState.activeBundle?.rulesVersion,
                            hotfixRulesBundle = hotfixRulesState.activeBundle,
                            isBusy = isMaintenanceBusy || runtimeProgress != null || runtimeBatchProgress != null,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    TopDestination.SETTINGS -> {
                        val effectiveDiagnosticTarget = remember(
                            diagnosticTargetGameId,
                            explicitSelectedGroup?.activeEntry?.id,
                            games,
                        ) {
                            resolveDiagnosticExportTarget(
                                explicitSettingsGameId = diagnosticTargetGameId,
                                explicitlySelectedLibraryGame = explicitSelectedGroup?.activeEntry,
                                allGames = games,
                            )
                        }
                        SettingsScreen(
                            settings = settings,
                            logFileCount = logStats.first,
                            logTotalBytes = logStats.second,
                            diagnosticWorkGroups = workGroups,
                            selectedDiagnosticGameId = diagnosticTargetGameId,
                            linkedSelectedWorkTitle = explicitSelectedGroup?.title,
                            onSelectDiagnosticGameId = viewModel::selectDiagnosticTargetGame,
                            onThemeModeChange = viewModel::setThemeMode,
                            onGestureConfigChange = viewModel::setGestureConfig,
                            onShowCapsuleChange = viewModel::setShowCapsuleOnLaunch,
                            onShowSideQuickBarsChange = viewModel::setShowSideQuickBars,
                            onVerboseDiagnosticsChange = viewModel::setVerboseDiagnostics,
                            onAutoCheckUpdatesChange = viewModel::setAutoCheckUpdates,
                            onExportDiagnosticBundle = { viewModel.exportDiagnosticBundle(effectiveDiagnosticTarget) },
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
                            isSubmittingAppStatus = isSubmittingAppStatus || vmSubmittingAppStatus,
                            onTelemetryEnabledChange = viewModel::setTelemetryEnabled,
                            onPastePairingString = viewModel::proposePairingFromClipboard,
                            onProposeManualPairing = viewModel::proposeManualPairing,
                            onUnpairTelemetry = viewModel::unpairTelemetryAndClear,
                            onTestTelemetryConnection = viewModel::testTelemetryConnection,
                            onFlushTelemetryQueue = viewModel::flushTelemetryQueueNow,
                            onClearTelemetryQueue = viewModel::clearTelemetryQueue,
                            onSubmitAppStatusReport = onSubmitAppStatusReport
                                ?: { viewModel.submitAppStatusReport(effectiveDiagnosticTarget) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // 手机竖屏（Compact）：底部 ModalBottomSheet 详情（前景托管唯一 SnackbarHost 防底层遮挡）
        if (isCompact && explicitSelectedGroup != null && currentTab == TopDestination.LIBRARY) {
            ModalBottomSheet(
                onDismissRequest = { viewModel.selectWorkGroup(null) },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                DetailSheetOverlayHost(snackbarHostState = snackbarHostState) {
                    WiredGameDetailPanel(
                        group = explicitSelectedGroup,
                        viewModel = viewModel,
                        runtimeStatus = runtimeStatus,
                        fastStorageState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(explicitSelectedGroup.gameDirPath)],
                        webProbe = selectedWebProbe,
                        isMaintenanceBusy = isMaintenanceBusy,
                        onRequestLargeSaveExport = onRequestLargeSaveExport,
                        onLaunch = {
                            viewModel.selectWorkGroup(null)
                            onLaunchGame(it)
                        },
                        onGoToRuntime = {
                            viewModel.selectWorkGroup(null)
                            currentTab = TopDestination.RUNTIME
                        },
                    )
                }
            }
        }

        // 平板竖屏（Medium 800×1280）：右侧滑入详情抽屉（前景托管唯一 SnackbarHost）
        if (isMedium && currentTab == TopDestination.LIBRARY) {
            val drawerVisible = explicitSelectedGroup != null
            BackHandler(enabled = drawerVisible) {
                viewModel.selectWorkGroup(null)
            }
            TabletPortraitDetailDrawer(
                visible = drawerVisible,
                onDismiss = { viewModel.selectWorkGroup(null) },
                snackbarHostState = snackbarHostState,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (explicitSelectedGroup != null) {
                    WiredGameDetailPanel(
                        group = explicitSelectedGroup,
                        viewModel = viewModel,
                        runtimeStatus = runtimeStatus,
                        fastStorageState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(explicitSelectedGroup.gameDirPath)],
                        webProbe = selectedWebProbe,
                        isMaintenanceBusy = isMaintenanceBusy,
                        onRequestLargeSaveExport = onRequestLargeSaveExport,
                        onLaunch = {
                            viewModel.selectWorkGroup(null)
                            onLaunchGame(it)
                        },
                        onGoToRuntime = {
                            viewModel.selectWorkGroup(null)
                            currentTab = TopDestination.RUNTIME
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 多启动项目录导入弹窗
        val importChoice = pendingImport
        if (importChoice != null) {
            AlertDialog(
                onDismissRequest = viewModel::dismissPendingImport,
                title = { Text("收录《${importChoice.gameDir.name}》启动项") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "在目录中发现多个启动入口。可以一键合并收录为同一张作品卡片（点开详情随时切换版本），或只选择单个：",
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
                                shape = MaterialTheme.shapes.medium,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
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
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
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

        // 移除作品受阻（异常高速副本或待处理存档）二次确认双出口弹窗
        val blockedDelete = deleteBlockedDialogState ?: vmDeleteBlocked?.let {
            DeleteBlockedDialogState(
                group = it.group,
                reasonZh = it.reasonZh,
                isCorrupt = it.isCorrupt,
            )
        }
        if (blockedDelete != null) {
            DeleteWorkGroupBlockedDialog(
                workTitle = blockedDelete.group.title,
                reasonZh = blockedDelete.reasonZh,
                isCorrupt = blockedDelete.isCorrupt,
                onRescueOrHandleSaves = {
                    if (onHandleDeleteBlockedSaves != null) {
                        onHandleDeleteBlockedSaves(blockedDelete)
                    } else {
                        viewModel.dismissDeleteBlocked()
                        if (blockedDelete.isCorrupt) {
                            viewModel.recoverCorruptFastSaves(blockedDelete.group)
                        } else {
                            viewModel.openSaveManager(blockedDelete.group.activeEntry)
                        }
                    }
                },
                onConfirmForceDiscardAndDelete = {
                    if (onConfirmForceDeleteWorkGroup != null) {
                        onConfirmForceDeleteWorkGroup(blockedDelete.group)
                    } else {
                        viewModel.confirmForceDeleteWorkGroup(blockedDelete.group)
                    }
                },
                onDismiss = onDismissDeleteBlockedDialog ?: viewModel::dismissDeleteBlocked,
            )
        }
    }
}

@Composable
internal fun DetailSheetOverlayHost(
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier.fillMaxWidth()) {
        content()
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .zIndex(2f)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
internal fun TabletPortraitDetailDrawer(
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState? = null,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Box(modifier = modifier) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.42f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
        }
        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 6.dp,
                shadowElevation = 12.dp,
                shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
                modifier = Modifier
                    .width(420.dp)
                    .fillMaxHeight(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "作品详情",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭详情")
                        }
                    }
                    content()
                }
            }
        }
        if (visible && snackbarHostState != null) {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .zIndex(2f)
                    .widthIn(max = 420.dp)
                    .navigationBarsPadding()
                    .padding(16.dp),
            )
        }
    }
}

@Composable
private fun WiredGameDetailPanel(
    group: GameWorkGroup,
    viewModel: MainViewModel,
    runtimeStatus: io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus,
    fastStorageState: io.github.caqingtgas.shioribox.runtime.FastGameStorageState?,
    webProbe: io.github.caqingtgas.shioribox.core.model.WebGameProbeResult,
    isMaintenanceBusy: Boolean,
    onRequestLargeSaveExport: (GameWorkGroup) -> Unit,
    onLaunch: (GameEntryEntity) -> Unit,
    onGoToRuntime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = group.activeEntry
    GameDetailPanel(
        group = group,
        runtimeStatus = runtimeStatus,
        fastStorageState = fastStorageState,
        webProbe = webProbe,
        isMaintenanceBusy = isMaintenanceBusy,
        onSelectVariant = { viewModel.switchActiveVariant(group.gameDirPath, it.id) },
        onScanMoreVariants = viewModel::inspectDirectoryForImport,
        onLaunch = onLaunch,
        onImportFastStorage = { viewModel.importGameToFastStorage(group) },
        onCancelFastStorageImport = { viewModel.cancelFastStorageImport(group.gameDirPath) },
        onReleaseFastStorage = { viewModel.releaseFastStorage(group) },
        onRetrySyncFastStorage = { includeLarge -> viewModel.retrySyncFastStorageSaves(group, includeLarge) },
        onResolveFastStorageConflict = { relPath, keepInternal ->
            viewModel.resolveFastStorageConflict(group, relPath, keepInternal)
        },
        onExportLargeAndRelease = { onRequestLargeSaveExport(group) },
        onRecoverCorruptSaves = { viewModel.recoverCorruptFastSaves(group) },
        onDiscardCorruptCopy = { viewModel.discardCorruptFastCopy(group) },
        onLocaleChange = { viewModel.updateGameLocale(active.id, it) },
        onLaunchTrackChange = { viewModel.updateGameLaunchTrack(active.id, it) },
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
        onGoToRuntime = onGoToRuntime,
        modifier = modifier,
    )
}

@Composable
fun EmptyDetailPlaceholder(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(64.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.AutoStories,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }
            Text(
                text = "典雅藏书阁",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "添加或点选一部作品后，可在此查看封面、管理存档与调整语言区域。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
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
                    shape = MaterialTheme.shapes.medium,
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
                shape = MaterialTheme.shapes.small,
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
