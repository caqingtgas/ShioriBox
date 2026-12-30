package io.github.caqingtgas.shioribox.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesState
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStatus
import io.github.caqingtgas.shioribox.diag.validateBearerTokenError
import io.github.caqingtgas.shioribox.diag.validateEndpointUrlError
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.library.InfoBadge
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import io.github.caqingtgas.shioribox.update.UpdateDownloadProgress
import kotlin.math.roundToLong

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: UserSettings,
    logFileCount: Int,
    logTotalBytes: Long,
    diagnosticWorkGroups: List<GameWorkGroup> = emptyList(),
    selectedDiagnosticGameId: String? = null,
    linkedSelectedWorkTitle: String? = null,
    onSelectDiagnosticGameId: (String?) -> Unit = {},
    onThemeModeChange: (ThemeMode) -> Unit,
    onGestureConfigChange: (TouchGestureConfig) -> Unit,
    onShowCapsuleChange: (Boolean) -> Unit,
    onShowSideQuickBarsChange: (Boolean) -> Unit = {},
    onVerboseDiagnosticsChange: (Boolean) -> Unit,
    onAutoCheckUpdatesChange: (Boolean) -> Unit = {},
    onExportDiagnosticBundle: () -> Unit,
    onClearDiagnosticLogs: () -> Unit,
    onResetWarmContainer: () -> Unit,
    isResettingWarm: Boolean = false,
    hotfixRulesState: HotfixRulesState = HotfixRulesState(),
    availableUpdate: ReleaseManifest? = null,
    isCheckingUpdates: Boolean = false,
    updateDownloadProgress: UpdateDownloadProgress? = null,
    updateDownloadedReady: Boolean = false,
    onCheckUpdatesNow: () -> Unit = {},
    onStartAppUpdate: () -> Unit = {},
    onCancelAppUpdate: () -> Unit = {},
    onResetHotfixRules: () -> Unit = {},
    telemetryConfig: TelemetryConfig = TelemetryConfig(),
    telemetryQueueStatus: TelemetryQueueStatus = TelemetryQueueStatus(),
    isTestingTelemetry: Boolean = false,
    isFlushingTelemetry: Boolean = false,
    isSubmittingAppStatus: Boolean = false,
    onTelemetryEnabledChange: (Boolean) -> Unit = {},
    onPastePairingString: (String?) -> Unit = {},
    onProposeManualPairing: (endpointUrl: String, bearerToken: String, enabled: Boolean) -> Unit = { _, _, _ -> },
    onUnpairTelemetry: () -> Unit = {},
    onTestTelemetryConnection: (String) -> Unit = {},
    onFlushTelemetryQueue: () -> Unit = {},
    onClearTelemetryQueue: () -> Unit = {},
    onSubmitAppStatusReport: () -> Unit = {},
    initialDiagnosticsExpanded: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val semantic = ShioriTheme.semanticColors
    var diagnosticsExpanded by remember { mutableStateOf(initialDiagnosticsExpanded) }
    var showDiagnosticWorkPicker by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }
    var showManualPairingDialog by remember { mutableStateOf(false) }
    var showUnpairConfirmDialog by remember { mutableStateOf(false) }

    val noticesText = remember(showLicensesDialog, hotfixRulesState.activeBundle?.rulesVersion) {
        if (!showLicensesDialog) ""
        else {
            val base = runCatching {
                context.assets.open("THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() }
            }.getOrElse {
                "ShioriBox (MIT License). Full third-party notices are available in THIRD_PARTY_NOTICES.md."
            }
            val hotfixAppendix = RuntimeCatalog.buildHotfixNoticesAppendix(hotfixRulesState.activeBundle)
            if (hotfixAppendix.isBlank()) base else "$base\n\n$hotfixAppendix"
        }
    }

    val cardModifier = Modifier
        .widthIn(max = 760.dp)
        .fillMaxWidth()

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Column(
                modifier = cardModifier,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "外观主题、阅读触控手感与应用更新",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 1. 外观主题
        item {
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("外观主题", style = MaterialTheme.typography.titleMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            ThemeMode.DARK to "暗色藏书阁",
                            ThemeMode.LIGHT to "素笺书房",
                            ThemeMode.SYSTEM to "跟随系统",
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = settings.themeMode == mode,
                                onClick = { onThemeModeChange(mode) },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        }

        // 2. 阅读与触控手感（同步 v0.4 默认值与精细滑块）
        item {
            val g = settings.gestureConfig
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("阅读与触控手感", style = MaterialTheme.typography.titleMedium)

                    SettingSwitchRow(
                        title = "新作品默认小窗自动满屏",
                        subtitle = "按原始比例居中放大经典小窗作品，游玩中可随时切换",
                        checked = g.autoFitActiveWindow,
                        onCheckedChange = { onGestureConfigChange(g.copy(autoFitActiveWindow = it)) },
                    )
                    SettingSwitchRow(
                        title = "触控板指针模式",
                        subtitle = "关闭时指哪点哪；开启后单指滑动移动光标、轻点左键",
                        checked = g.precisionTrackpadMode,
                        onCheckedChange = {
                            onGestureConfigChange(g.copy(directTouchEnabled = !it, precisionTrackpadMode = it))
                        },
                    )
                    SettingSwitchRow(
                        title = "滑块直拖调节",
                        subtitle = "单指按住音量或透明度滑块可直接拖动调节",
                        checked = g.enableSliderDrag,
                        onCheckedChange = { onGestureConfigChange(g.copy(enableSliderDrag = it)) },
                    )
                    SettingSwitchRow(
                        title = "双指轻点呼出菜单",
                        subtitle = "快速打开作品系统菜单或隐藏对话框",
                        checked = g.twoFingerTapRightClick,
                        onCheckedChange = { onGestureConfigChange(g.copy(twoFingerTapRightClick = it)) },
                    )
                    SettingSwitchRow(
                        title = "双指上下滑动翻回想",
                        subtitle = "向上滑翻看历史对话，向下滑回到正文",
                        checked = g.twoFingerVerticalScroll,
                        onCheckedChange = { onGestureConfigChange(g.copy(twoFingerVerticalScroll = it)) },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    // 防连跳点击间隔滑块（默认 140ms）
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("防连跳点击间隔", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = if (g.tapDebounceMs <= 0L) "已关闭" else "${g.tapDebounceMs} ms",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = "避免低帧场景下连点跳过多句对话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            value = g.tapDebounceMs.coerceIn(0L, 300L).toFloat(),
                            onValueChange = { raw ->
                                val snapped = ((raw / 10f).roundToLong() * 10L).coerceIn(0L, 300L)
                                onGestureConfigChange(g.copy(tapDebounceMs = snapped))
                            },
                            valueRange = 0f..300f,
                        )
                    }

                    // 长按快进开关（v0.4 默认关闭）与触发时长滑块（默认 600ms）
                    SettingSwitchRow(
                        title = "长按画面快进",
                        subtitle = "默认关闭以防误触，推荐使用悬浮控制条的快进按钮",
                        checked = g.longPressCtrlSkip,
                        onCheckedChange = { onGestureConfigChange(g.copy(longPressCtrlSkip = it)) },
                    )
                    AnimatedVisibility(visible = g.longPressCtrlSkip) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("长按快进触发时长", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "${g.longPressThresholdMs} ms",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Slider(
                                value = g.longPressThresholdMs.coerceIn(300L, 1200L).toFloat(),
                                onValueChange = { raw ->
                                    val snapped = ((raw / 50f).roundToLong() * 50L).coerceIn(300L, 1200L)
                                    onGestureConfigChange(g.copy(longPressThresholdMs = snapped))
                                },
                                valueRange = 300f..1200f,
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    SettingSwitchRow(
                        title = "进入作品显示悬浮控制条",
                        subtitle = "默认贴边显示，可随时收起为「栞」书签按钮",
                        checked = settings.showCapsuleOnLaunch,
                        onCheckedChange = onShowCapsuleChange,
                    )
                    SettingSwitchRow(
                        title = "游玩左右快捷栏",
                        subtitle = "4:3 黑边内零遮挡排布高频键，16:9 满屏时可随时隐藏",
                        checked = settings.showSideQuickBars,
                        onCheckedChange = onShowSideQuickBarsChange,
                    )
                }
            }
        }

        // 3. 应用更新（简洁前台）
        item {
            AppUpdateCard(
                autoCheckUpdates = settings.autoCheckUpdates,
                availableUpdate = availableUpdate,
                isCheckingUpdates = isCheckingUpdates,
                updateDownloadProgress = updateDownloadProgress,
                updateDownloadedReady = updateDownloadedReady,
                onAutoCheckChange = onAutoCheckUpdatesChange,
                onCheckNow = onCheckUpdatesNow,
                onStartUpdate = onStartAppUpdate,
                onCancelUpdate = onCancelAppUpdate,
                modifier = cardModifier,
            )
        }

        // 4. 折叠「排障与远程诊断」区（100% 保留 D7 全部能力）
        item {
            val hasAuthError = telemetryQueueStatus.authenticationErrorCode != null
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 54.dp)
                            .clickable { diagnosticsExpanded = !diagnosticsExpanded }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("排障与远程诊断", style = MaterialTheme.typography.titleMedium)
                                if (hasAuthError) {
                                    InfoBadge(
                                        text = "认证失效",
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                } else if (telemetryConfig.isActive) {
                                    InfoBadge(
                                        text = "回传已开",
                                        containerColor = semantic.successContainer,
                                        contentColor = semantic.onSuccessContainer,
                                    )
                                }
                            }
                            Text(
                                text = "远程诊断通道配对、日志导出、温热容器与云端规则",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = if (diagnosticsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (diagnosticsExpanded) "收起" else "展开",
                        )
                    }

                    AnimatedVisibility(visible = diagnosticsExpanded) {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            HorizontalDivider()

                            // D7 远程诊断回传完整模块
                            RemoteTelemetrySection(
                                config = telemetryConfig,
                                queueStatus = telemetryQueueStatus,
                                isTesting = isTestingTelemetry,
                                isFlushing = isFlushingTelemetry,
                                isSubmittingAppStatus = isSubmittingAppStatus,
                                onEnabledChange = onTelemetryEnabledChange,
                                onPastePairing = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                                    onPastePairingString(text)
                                },
                                onOpenManualConfig = { showManualPairingDialog = true },
                                onRequestUnpair = { showUnpairConfirmDialog = true },
                                onTestConnection = { onTestTelemetryConnection(telemetryConfig.endpointUrl) },
                                onFlushQueue = onFlushTelemetryQueue,
                                onClearQueue = onClearTelemetryQueue,
                                onSubmitAppStatusReport = onSubmitAppStatusReport,
                            )

                            HorizontalDivider()

                            // 本地排障工具与调试日志
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("本地诊断与容器维护", style = MaterialTheme.typography.titleSmall)
                                DiagnosticTargetWorkCard(
                                    workGroups = diagnosticWorkGroups,
                                    selectedGameId = selectedDiagnosticGameId,
                                    linkedSelectedWorkTitle = linkedSelectedWorkTitle,
                                    onSelectGameId = onSelectDiagnosticGameId,
                                    onOpenMorePicker = { showDiagnosticWorkPicker = true },
                                )
                                SettingSwitchRow(
                                    title = "完整调试日志",
                                    subtitle = "记录详细运行轨迹与本进程日志用于精准排错",
                                    checked = settings.verboseDiagnostics,
                                    onCheckedChange = onVerboseDiagnosticsChange,
                                )
                                Text(
                                    text = if (logFileCount > 0) {
                                        "历史日志：$logFileCount 个文件 · ${formatTelemetryBytes(logTotalBytes)}"
                                    } else {
                                        "历史日志区为空"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Button(
                                        onClick = onExportDiagnosticBundle,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                        shape = MaterialTheme.shapes.medium,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("导出诊断包", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = onClearDiagnosticLogs,
                                        enabled = logFileCount > 0,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                        shape = MaterialTheme.shapes.medium,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("清理日志", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                OutlinedButton(
                                    onClick = onResetWarmContainer,
                                    enabled = !isResettingWarm,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                    shape = MaterialTheme.shapes.medium,
                                ) {
                                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (isResettingWarm) "正在释放温热容器…" else "释放温热容器",
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }

                            HorizontalDivider()

                            // 云端热更规则状态与重置
                            val activeRules = hotfixRulesState.activeBundle
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("云端热更规则", style = MaterialTheme.typography.titleSmall)
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        SummaryKeyValueRow(
                                            label = "当前规则",
                                            value = if (activeRules != null) "云端 #${activeRules.rulesVersion}" else "内置基线",
                                            muted = activeRules == null,
                                        )
                                        if (hotfixRulesState.quarantinedVersion != null) {
                                            SummaryKeyValueRow(
                                                label = "熔断隔离",
                                                value = "已回滚规则 #${hotfixRulesState.quarantinedVersion}",
                                                muted = false,
                                            )
                                        }
                                        if (!hotfixRulesState.lastErrorZh.isNullOrBlank()) {
                                            SummaryKeyValueRow(
                                                label = "最近状态",
                                                value = hotfixRulesState.lastErrorZh!!,
                                                muted = true,
                                            )
                                        }
                                    }
                                }
                                OutlinedButton(
                                    onClick = onResetHotfixRules,
                                    enabled = activeRules != null && !isCheckingUpdates,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                    shape = MaterialTheme.shapes.medium,
                                ) {
                                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("恢复内置规则", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. 关于与开源许可
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.large,
                modifier = cardModifier,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "栞匣 ShioriBox v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { showLicensesDialog = true },
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Icon(Icons.Rounded.Gavel, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("开源声明", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }

    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            title = { Text("开源归属与许可全文") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = noticesText,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showLicensesDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    if (showManualPairingDialog) {
        ManualTelemetryPairingDialog(
            initialUrl = telemetryConfig.endpointUrl,
            initialToken = telemetryConfig.bearerToken,
            onProceed = { url, token ->
                showManualPairingDialog = false
                onProposeManualPairing(url, token, true)
            },
            onDismiss = { showManualPairingDialog = false },
        )
    }

    if (showUnpairConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showUnpairConfirmDialog = false },
            title = { Text("解除远程诊断配对") },
            text = {
                Text("将清除本地保存的诊断接收地址、访问令牌及所有待传队列，恢复默认关闭状态。需要时可随时重新配对。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showUnpairConfirmDialog = false
                        onUnpairTelemetry()
                    },
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("确认解除", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairConfirmDialog = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    if (showDiagnosticWorkPicker) {
        AlertDialog(
            onDismissRequest = { showDiagnosticWorkPicker = false },
            title = { Text("选择目标诊断作品") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        color = if (selectedDiagnosticGameId == null) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable {
                                onSelectDiagnosticGameId(null)
                                showDiagnosticWorkPicker = false
                            },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("自动（联动当前选中 / 最近 Windows 会话）", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "退游后未选中作品时自动采集最近一次实际运行的 Windows 会话环境与日志",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    diagnosticWorkGroups.forEach { group ->
                        val entry = group.variants.firstOrNull { it.executableName.endsWith(".exe", ignoreCase = true) }
                            ?: group.activeEntry
                        val selected = selectedDiagnosticGameId == entry.id
                        Surface(
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable {
                                    onSelectDiagnosticGameId(entry.id)
                                    showDiagnosticWorkPicker = false
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = group.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                InfoBadge(if (entry.isWebEntry()) "轻运行舱" else "Windows")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiagnosticWorkPicker = false }) {
                    Text("关闭", maxLines = 1, softWrap = false)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticTargetWorkCard(
    workGroups: List<GameWorkGroup>,
    selectedGameId: String?,
    linkedSelectedWorkTitle: String?,
    onSelectGameId: (String?) -> Unit,
    onOpenMorePicker: () -> Unit,
) {
    val selectedWorkTitle = remember(workGroups, selectedGameId) {
        if (selectedGameId.isNullOrBlank()) null
        else workGroups.firstOrNull { grp -> grp.variants.any { it.id == selectedGameId } }?.title
    }
    val statusBadge = when {
        selectedWorkTitle != null -> "指定：$selectedWorkTitle"
        !linkedSelectedWorkTitle.isNullOrBlank() -> "联动：$linkedSelectedWorkTitle"
        else -> "自动（最近会话）"
    }
    val explanation = when {
        selectedWorkTitle != null -> "导出完整调试包时将采集《$selectedWorkTitle》的隔离运行环境、引擎日志与配置证据。"
        !linkedSelectedWorkTitle.isNullOrBlank() -> "默认联动书架当前选中作品《$linkedSelectedWorkTitle》；未选中时自动回退至最近运行的 Windows 会话作品。"
        else -> "未手动指定作品，导出完整调试包时将自动回退至最近一次实际运行的 Windows 会话作品，保留完整隔离环境、Player.log 与配置证据。"
    }
    val quickGroups = remember(workGroups) { workGroups.take(4) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "目标诊断作品",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                )
                Spacer(Modifier.width(8.dp))
                InfoBadge(text = statusBadge)
            }
            Text(
                text = explanation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (workGroups.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = selectedGameId == null,
                        onClick = { onSelectGameId(null) },
                        label = { Text("自动（最近会话）", maxLines = 1, softWrap = false) },
                    )
                    quickGroups.forEach { group ->
                        val preferredEntry = group.variants.firstOrNull {
                            it.executableName.endsWith(".exe", ignoreCase = true)
                        } ?: group.activeEntry
                        FilterChip(
                            selected = selectedGameId == preferredEntry.id,
                            onClick = { onSelectGameId(preferredEntry.id) },
                            label = {
                                Text(
                                    text = group.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                    if (workGroups.size > quickGroups.size) {
                        FilterChip(
                            selected = selectedGameId != null && quickGroups.none { grp ->
                                grp.variants.any { it.id == selectedGameId }
                            },
                            onClick = onOpenMorePicker,
                            label = { Text("全部 ${workGroups.size} 部…", maxLines = 1, softWrap = false) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppUpdateCard(
    autoCheckUpdates: Boolean,
    availableUpdate: ReleaseManifest?,
    isCheckingUpdates: Boolean,
    updateDownloadProgress: UpdateDownloadProgress?,
    updateDownloadedReady: Boolean,
    onAutoCheckChange: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onStartUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(shape = MaterialTheme.shapes.large, modifier = modifier) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "应用更新",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                InfoBadge(
                    text = availableUpdate?.tagName?.let { "新版 $it" } ?: "v${BuildConfig.VERSION_NAME}",
                    containerColor = if (availableUpdate != null) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        ShioriTheme.semanticColors.badgeSurface
                    },
                    contentColor = if (availableUpdate != null) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        ShioriTheme.semanticColors.onBadgeSurface
                    },
                )
            }

            SettingSwitchRow(
                title = "启动时自动检查更新",
                subtitle = "检查新版本与兼容规则更新",
                checked = autoCheckUpdates,
                onCheckedChange = onAutoCheckChange,
            )

            if (availableUpdate != null) {
                if (updateDownloadProgress != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { (updateDownloadProgress.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "正在下载 ${availableUpdate.tagName}（${updateDownloadProgress.percent}%）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = onCancelUpdate) {
                                Text("取消下载", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                } else {
                    Button(
                        onClick = onStartUpdate,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(Icons.Rounded.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (updateDownloadedReady) {
                                "立即安装 ${availableUpdate.tagName}"
                            } else {
                                "下载并更新至 ${availableUpdate.tagName}"
                            },
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onCheckNow,
                enabled = !isCheckingUpdates && updateDownloadProgress == null,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (isCheckingUpdates) "正在检查更新…" else "立即检查更新",
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun RemoteTelemetrySection(
    config: TelemetryConfig,
    queueStatus: TelemetryQueueStatus,
    isTesting: Boolean,
    isFlushing: Boolean,
    isSubmittingAppStatus: Boolean = false,
    onEnabledChange: (Boolean) -> Unit,
    onPastePairing: () -> Unit,
    onOpenManualConfig: () -> Unit,
    onRequestUnpair: () -> Unit,
    onTestConnection: () -> Unit,
    onFlushQueue: () -> Unit,
    onClearQueue: () -> Unit,
    onSubmitAppStatusReport: () -> Unit = {},
) {
    val semantic = ShioriTheme.semanticColors
    val authErrCode = queueStatus.authenticationErrorCode
    val statusLabel: String
    val statusContainerColor: Color
    val statusContentColor: Color
    when {
        !config.isConfigured -> {
            statusLabel = "未配对"
            statusContainerColor = semantic.badgeSurface
            statusContentColor = semantic.onBadgeSurface
        }
        authErrCode != null -> {
            statusLabel = "认证失效 ($authErrCode)"
            statusContainerColor = MaterialTheme.colorScheme.errorContainer
            statusContentColor = MaterialTheme.colorScheme.onErrorContainer
        }
        config.enabled -> {
            statusLabel = "已开启"
            statusContainerColor = semantic.successContainer
            statusContentColor = semantic.onSuccessContainer
        }
        else -> {
            statusLabel = "已暂停"
            statusContainerColor = semantic.badgeSurface
            statusContentColor = semantic.onBadgeSurface
        }
    }

    val uploadingNow = isFlushing || queueStatus.isUploading
    val queueSummary = when {
        uploadingNow -> "正在上传（待传 ${queueStatus.pendingCount} 份）"
        queueStatus.pendingCount > 0 ->
            "待补传 ${queueStatus.pendingCount} 份 · ${formatTelemetryBytes(queueStatus.pendingBytes)}"
        else -> "无待补传"
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "远程诊断回传",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            InfoBadge(
                text = statusLabel,
                containerColor = statusContainerColor,
                contentColor = statusContentColor,
            )
        }

        if (!config.isConfigured) {
            Text(
                text = "默认关闭。如需将排障诊断包自动发往自建收件端，可从剪贴板粘贴配对串或手动填写地址与令牌，验证连通后保存。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onPastePairing,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("粘贴配对串", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onOpenManualConfig,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("手动配置", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            SettingSwitchRow(
                title = "退出与闪退后自动回传",
                subtitle = "仅向当前已配对地址发送增量诊断包",
                checked = config.enabled,
                onCheckedChange = onEnabledChange,
            )

            if (authErrCode != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "收件端返回 HTTP $authErrCode 认证失败，自动上传已暂停。请点击「更换配对」或手动更新访问令牌。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SummaryKeyValueRow(label = "地址", value = config.endpointUrl, muted = false)
                    SummaryKeyValueRow(label = "令牌", value = config.maskedToken(), muted = false)
                    SummaryKeyValueRow(
                        label = "队列",
                        value = queueSummary,
                        muted = queueStatus.pendingCount == 0 && !uploadingNow,
                    )
                    val lastStatus = queueStatus.lastUploadStatus?.trim()
                    if (!lastStatus.isNullOrEmpty()) {
                        SummaryKeyValueRow(label = "最近", value = lastStatus, muted = false)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FilledTonalButton(
                    onClick = onSubmitAppStatusReport,
                    enabled = !isSubmittingAppStatus,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    if (isSubmittingAppStatus) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.UploadFile,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (isSubmittingAppStatus) "正在上报状态…" else "上报当前应用状态",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "无需进入游戏，即可上报当前书架与运行环境状态",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onTestConnection,
                    enabled = !isTesting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (isTesting) "测试中…" else "测试连接",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onFlushQueue,
                    enabled = !uploadingNow,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (uploadingNow) "补传中…" else "立即补传",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onPastePairing,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("更换配对", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onRequestUnpair,
                    enabled = !uploadingNow,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("解除配对", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }

            if (queueStatus.pendingCount > 0) {
                OutlinedButton(
                    onClick = onClearQueue,
                    enabled = !uploadingNow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("清空待补传队列（${queueStatus.pendingCount} 份）", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun SummaryKeyValueRow(
    label: String,
    value: String,
    muted: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ManualTelemetryPairingDialog(
    initialUrl: String,
    initialToken: String,
    onProceed: (endpointUrl: String, bearerToken: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var endpointInput by remember(initialUrl) { mutableStateOf(initialUrl) }
    var tokenInput by remember(initialToken) { mutableStateOf(initialToken) }
    var tokenVisible by remember { mutableStateOf(false) }

    val trimmedEndpoint = endpointInput.trim()
    val endpointErrorMsg = validateEndpointUrlError(trimmedEndpoint)
    val endpointValid = trimmedEndpoint.isNotEmpty() && endpointErrorMsg == null
    val trimmedToken = tokenInput.trim()
    val tokenErrorMsg = validateBearerTokenError(trimmedToken)
    val tokenValid = trimmedToken.isNotEmpty() && tokenErrorMsg == null
    val formValid = endpointValid && tokenValid

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动配置远程诊断") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = endpointInput,
                    onValueChange = { endpointInput = it },
                    label = { Text("HTTPS 地址") },
                    placeholder = { Text("https://...") },
                    singleLine = true,
                    isError = trimmedEndpoint.isNotEmpty() && endpointErrorMsg != null,
                    supportingText = endpointErrorMsg?.let { msg -> { Text(msg) } },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text("访问令牌") },
                    singleLine = true,
                    isError = trimmedToken.isNotEmpty() && tokenErrorMsg != null,
                    supportingText = tokenErrorMsg?.let { msg -> { Text(msg) } },
                    visualTransformation = if (tokenVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { tokenVisible = !tokenVisible }) {
                            Icon(
                                imageVector = if (tokenVisible) {
                                    Icons.Rounded.VisibilityOff
                                } else {
                                    Icons.Rounded.Visibility
                                },
                                contentDescription = if (tokenVisible) "隐藏令牌" else "显示令牌",
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (formValid) {
                        onProceed(trimmedEndpoint, trimmedToken)
                    }
                },
                enabled = formValid,
                shape = MaterialTheme.shapes.small,
            ) {
                Text("下一步验证", maxLines = 1, softWrap = false)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", maxLines = 1, softWrap = false)
            }
        },
    )
}

private fun formatTelemetryBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1048576.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
