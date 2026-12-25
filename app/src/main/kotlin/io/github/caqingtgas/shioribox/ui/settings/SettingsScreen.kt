package io.github.caqingtgas.shioribox.ui.settings

import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStatus
import io.github.caqingtgas.shioribox.diag.validateBearerTokenError
import io.github.caqingtgas.shioribox.diag.validateEndpointUrlError
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import io.github.caqingtgas.shioribox.update.UpdateDownloadProgress

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: UserSettings,
    logFileCount: Int,
    logTotalBytes: Long,
    onThemeModeChange: (ThemeMode) -> Unit,
    onGestureConfigChange: (TouchGestureConfig) -> Unit,
    onShowCapsuleChange: (Boolean) -> Unit,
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
    onTelemetryEnabledChange: (Boolean) -> Unit = {},
    onPastePairingString: (String?) -> Unit = {},
    onProposeManualPairing: (endpointUrl: String, bearerToken: String, enabled: Boolean) -> Unit = { _, _, _ -> },
    onUnpairTelemetry: () -> Unit = {},
    onTestTelemetryConnection: (String) -> Unit = {},
    onFlushTelemetryQueue: () -> Unit = {},
    onClearTelemetryQueue: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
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

    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "设置",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "外观主题、触控习惯、应用更新与故障诊断",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 外观主题
        item {
            ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("界面主题", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ThemeMode.DARK to "暗色藏书阁",
                            ThemeMode.LIGHT to "素笺浅色",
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

        // 视觉小说触控与手势
        item {
            val g = settings.gestureConfig
            ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("视觉小说触控与画面", style = MaterialTheme.typography.titleMedium)
                    SettingSwitchRow(
                        title = "新游戏默认小窗自动等比满屏",
                        subtitle = "按原始宽高比居中放大 640×480 等经典老游戏小窗，不拉伸变形，可在游玩悬浮胶囊随时切换原窗",
                        checked = g.autoFitActiveWindow,
                        onCheckedChange = { onGestureConfigChange(g.copy(autoFitActiveWindow = it)) },
                    )
                    SettingSwitchRow(
                        title = "直接触控（指哪点哪）",
                        subtitle = "单指点击画面内位置即触发左键推进（黑边区域自动忽略），平板外接键鼠与触控笔同步原生可用",
                        checked = g.directTouchEnabled,
                        onCheckedChange = {
                            onGestureConfigChange(g.copy(directTouchEnabled = it, precisionTrackpadMode = !it))
                        },
                    )
                    SettingSwitchRow(
                        title = "双指轻点呼出菜单（右键）",
                        subtitle = "快速呼出视觉小说系统菜单或隐藏文本框（三指系统手势不误触发）",
                        checked = g.twoFingerTapRightClick,
                        onCheckedChange = { onGestureConfigChange(g.copy(twoFingerTapRightClick = it)) },
                    )
                    SettingSwitchRow(
                        title = "双指上下滑动翻回想（滚轮）",
                        subtitle = "向上滑打开历史对话记录（Backlog），向下滑返回正文",
                        checked = g.twoFingerVerticalScroll,
                        onCheckedChange = { onGestureConfigChange(g.copy(twoFingerVerticalScroll = it)) },
                    )
                    SettingSwitchRow(
                        title = "长按画面快进（按住 Ctrl）",
                        subtitle = "长按 0.45 秒自动按住 Ctrl 快进，松手或切换应用自动释放",
                        checked = g.longPressCtrlSkip,
                        onCheckedChange = { onGestureConfigChange(g.copy(longPressCtrlSkip = it)) },
                    )
                    SettingSwitchRow(
                        title = "进入游戏显示低干扰侧边胶囊",
                        subtitle = "可随时折叠收起，不遮挡底部字幕框",
                        checked = settings.showCapsuleOnLaunch,
                        onCheckedChange = onShowCapsuleChange,
                    )
                }
            }
        }

        // 应用与规则更新（双轨：GitHub Releases APK + 云端 ECDSA 验签兼容规则）
        item {
            AppAndRulesUpdateCard(
                autoCheckUpdates = settings.autoCheckUpdates,
                hotfixRulesState = hotfixRulesState,
                availableUpdate = availableUpdate,
                isCheckingUpdates = isCheckingUpdates,
                updateDownloadProgress = updateDownloadProgress,
                updateDownloadedReady = updateDownloadedReady,
                onAutoCheckChange = onAutoCheckUpdatesChange,
                onCheckNow = onCheckUpdatesNow,
                onStartUpdate = onStartAppUpdate,
                onCancelUpdate = onCancelAppUpdate,
                onResetRules = onResetHotfixRules,
            )
        }

        // 高级 / 诊断 · 常驻显式远程诊断回传入口（未配对严格三零，配对一次永久保留）
        item {
            RemoteTelemetryCard(
                config = telemetryConfig,
                queueStatus = telemetryQueueStatus,
                isTesting = isTestingTelemetry,
                isFlushing = isFlushingTelemetry,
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
            )
        }

        // 本地故障诊断与开源许可
        item {
            ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("故障诊断与开源合规", style = MaterialTheme.typography.titleMedium)
                    SettingSwitchRow(
                        title = "完整调试诊断模式（推荐排障开启）",
                        subtitle = "记录详细 Wine/Box64/Vulkan/X11/GL 轨迹与本进程 logcat，保留完整路径与环境变量用于精准排错",
                        checked = settings.verboseDiagnostics,
                        onCheckedChange = onVerboseDiagnosticsChange,
                    )
                    Text(
                        text = if (logFileCount > 0) {
                            val sizeLabel = if (logTotalBytes >= 1024L * 1024L) {
                                "%.1f MB".format(logTotalBytes / 1048576.0)
                            } else {
                                "%.1f KB".format(logTotalBytes / 1024.0)
                            }
                            "历史日志区：$logFileCount 个文件 · $sizeLabel（滚动保留近 7 天 / 32 MB）"
                        } else {
                            "历史日志区为空"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = onExportDiagnosticBundle,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "导出诊断包",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = onClearDiagnosticLogs,
                            enabled = logFileCount > 0,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "清空日志",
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
                            onClick = onResetWarmContainer,
                            enabled = !isResettingWarm,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isResettingWarm) "正在释放…" else "重置温热容器",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { showLicensesDialog = true },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.Gavel, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "开源声明",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Text(
                        text = "栞匣 ShioriBox v${BuildConfig.VERSION_NAME} · MIT License",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
                Text("将清除本地保存的诊断接收地址、访问令牌及所有待传队列，恢复默认零联网状态。需要时可随时重新配对。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showUnpairConfirmDialog = false
                        onUnpairTelemetry()
                    },
                    shape = RoundedCornerShape(12.dp),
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
}

@Composable
private fun AppAndRulesUpdateCard(
    autoCheckUpdates: Boolean,
    hotfixRulesState: HotfixRulesState,
    availableUpdate: ReleaseManifest?,
    isCheckingUpdates: Boolean,
    updateDownloadProgress: UpdateDownloadProgress?,
    updateDownloadedReady: Boolean,
    onAutoCheckChange: (Boolean) -> Unit,
    onCheckNow: () -> Unit,
    onStartUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onResetRules: () -> Unit,
) {
    val activeRules = hotfixRulesState.activeBundle
    val rulesLabel = if (activeRules != null) "云端 #${activeRules.rulesVersion}" else "内置基线"

    ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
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
                    text = "应用与规则更新",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Surface(
                    color = if (availableUpdate != null) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(
                        text = availableUpdate?.tagName?.let { "有新版 $it" } ?: "v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (availableUpdate != null) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            SettingSwitchRow(
                title = "启动时静默检查更新",
                subtitle = "直连 GitHub 检查正式版 APK 与兼容规则更新（6 小时冷却）",
                checked = autoCheckUpdates,
                onCheckedChange = onAutoCheckChange,
            )

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TelemetrySummaryRow(
                        label = "应用版本",
                        value = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        muted = false,
                    )
                    TelemetrySummaryRow(
                        label = "兼容规则",
                        value = rulesLabel,
                        muted = activeRules == null,
                    )
                    if (hotfixRulesState.quarantinedVersion != null) {
                        TelemetrySummaryRow(
                            label = "熔断回滚",
                            value = "已隔离异常规则 #${hotfixRulesState.quarantinedVersion}",
                            muted = false,
                        )
                    }
                    if (!hotfixRulesState.lastErrorZh.isNullOrBlank()) {
                        TelemetrySummaryRow(
                            label = "最近提示",
                            value = hotfixRulesState.lastErrorZh!!,
                            muted = true,
                        )
                    }
                }
            }

            if (availableUpdate != null) {
                if (updateDownloadProgress != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { (updateDownloadProgress.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)),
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
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onCheckNow,
                    enabled = !isCheckingUpdates && updateDownloadProgress == null,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (isCheckingUpdates) "检查中…" else "检查更新",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = onResetRules,
                    enabled = activeRules != null && !isCheckingUpdates,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "恢复内置规则",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteTelemetryCard(
    config: TelemetryConfig,
    queueStatus: TelemetryQueueStatus,
    isTesting: Boolean,
    isFlushing: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onPastePairing: () -> Unit,
    onOpenManualConfig: () -> Unit,
    onRequestUnpair: () -> Unit,
    onTestConnection: () -> Unit,
    onFlushQueue: () -> Unit,
    onClearQueue: () -> Unit,
) {
    val statusLabel: String
    val statusContainerColor: Color
    val statusContentColor: Color
    when {
        !config.isConfigured -> {
            statusLabel = "未配对"
            statusContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest
            statusContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        config.enabled -> {
            statusLabel = "已开启"
            statusContainerColor = MaterialTheme.colorScheme.primaryContainer
            statusContentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        else -> {
            statusLabel = "已暂停"
            statusContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest
            statusContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    val uploadingNow = isFlushing || queueStatus.isUploading
    val queueSummary = when {
        uploadingNow -> "正在上传（待传 ${queueStatus.pendingCount} 份）"
        queueStatus.pendingCount > 0 ->
            "待补传 ${queueStatus.pendingCount} 份 · ${formatTelemetryBytes(queueStatus.pendingBytes)}"
        else -> "无待补传"
    }

    ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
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
                    text = "远程诊断回传",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Surface(
                    color = statusContainerColor,
                    shape = RoundedCornerShape(999.dp),
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = statusContentColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            if (!config.isConfigured) {
                Text(
                    text = "默认完全关闭且零后台联网。如需将排障日志回传至自建收件端，可从剪贴板粘贴配对串或手动配置，配对一次后覆盖更新永久保留。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = onPastePairing,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "粘贴配对串",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenManualConfig,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "手动配置",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "退出与闪退后自动上传增量诊断包",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                    )
                    Switch(
                        checked = config.enabled,
                        onCheckedChange = onEnabledChange,
                    )
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TelemetrySummaryRow(label = "地址", value = config.endpointUrl, muted = false)
                        TelemetrySummaryRow(label = "令牌", value = config.maskedToken(), muted = false)
                        TelemetrySummaryRow(
                            label = "队列",
                            value = queueSummary,
                            muted = queueStatus.pendingCount == 0 && !uploadingNow,
                        )
                        val lastStatus = queueStatus.lastUploadStatus?.trim()
                        if (!lastStatus.isNullOrEmpty()) {
                            TelemetrySummaryRow(label = "最近", value = lastStatus, muted = false)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = onTestConnection,
                        enabled = !isTesting,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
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
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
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
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "更换配对",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = onRequestUnpair,
                        enabled = !uploadingNow,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "解除配对",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (queueStatus.pendingCount > 0) {
                    OutlinedButton(
                        onClick = onClearQueue,
                        enabled = !uploadingNow,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "清空待补传队列（${queueStatus.pendingCount} 份）",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetrySummaryRow(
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
                    label = { Text("Bearer Token") },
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
                shape = RoundedCornerShape(12.dp),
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
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
