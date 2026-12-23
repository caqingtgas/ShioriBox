package io.github.caqingtgas.shioribox.ui.settings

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
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStatus
import io.github.caqingtgas.shioribox.diag.validateBearerTokenError
import io.github.caqingtgas.shioribox.diag.validateEndpointUrlError
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode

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
    onExportDiagnosticBundle: () -> Unit,
    onClearDiagnosticLogs: () -> Unit,
    onResetWarmContainer: () -> Unit,
    isResettingWarm: Boolean = false,
    telemetryConfig: TelemetryConfig = TelemetryConfig(),
    telemetryQueueStatus: TelemetryQueueStatus = TelemetryQueueStatus(),
    hasBuildDefaultTelemetry: Boolean = false,
    isTestingTelemetry: Boolean = false,
    isFlushingTelemetry: Boolean = false,
    onTelemetryEnabledChange: (Boolean) -> Unit = {},
    onSaveTelemetryConfig: (endpointUrl: String, bearerToken: String, enabled: Boolean) -> Unit = { _, _, _ -> },
    onResetTelemetryToBuildDefault: () -> Unit = {},
    onTestTelemetryConnection: (String) -> Unit = {},
    onFlushTelemetryQueue: () -> Unit = {},
    onClearTelemetryQueue: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showLicensesDialog by remember { mutableStateOf(false) }
    var showTelemetryConfigDialog by remember { mutableStateOf(false) }
    val noticesText = remember(showLicensesDialog) {
        if (!showLicensesDialog) ""
        else runCatching {
            context.assets.open("THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() }
        }.getOrElse {
            "ShioriBox (MIT License). Full third-party notices are available in THIRD_PARTY_NOTICES.md."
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
                    text = "外观主题、触控习惯与全链路诊断",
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

        // 远程自动诊断（仅 Debug 构建可见）
        if (BuildConfig.TELEMETRY_CAPABLE) {
            item {
                RemoteTelemetryCard(
                    config = telemetryConfig,
                    queueStatus = telemetryQueueStatus,
                    isTesting = isTestingTelemetry,
                    isFlushing = isFlushingTelemetry,
                    onEnabledChange = onTelemetryEnabledChange,
                    onTestConnection = { onTestTelemetryConnection(telemetryConfig.endpointUrl) },
                    onFlushQueue = onFlushTelemetryQueue,
                    onOpenConfig = { showTelemetryConfigDialog = true },
                    onClearQueue = onClearTelemetryQueue,
                )
            }
        }

        // 诊断与开源许可
        item {
            ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("故障诊断与开源合规", style = MaterialTheme.typography.titleMedium)
                    SettingSwitchRow(
                        title = "完整调试诊断模式（推荐排障开启）",
                        subtitle = "开启后记录详细 Wine/Box64/Vulkan/X11/GL 轨迹与本进程 logcat，并保留完整路径与环境变量用于精准排错",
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
                            "当前历史日志区：$logFileCount 个文件 · $sizeLabel（滚动保留近 7 天 / 32 MB 上限）"
                        } else {
                            "当前历史日志区为空（新启动游戏后自动记录完整轨迹）"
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
                        text = "栞匣 ShioriBox v${BuildConfig.VERSION_NAME} · MIT License · 通用本地兼容层，不含任何游戏资产或专有二进制。",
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

    if (BuildConfig.TELEMETRY_CAPABLE && showTelemetryConfigDialog) {
        TelemetryConfigDialog(
            config = telemetryConfig,
            hasBuildDefault = hasBuildDefaultTelemetry,
            onSave = onSaveTelemetryConfig,
            onResetToBuildDefault = onResetTelemetryToBuildDefault,
            onDismiss = { showTelemetryConfigDialog = false },
        )
    }
}

@Composable
private fun RemoteTelemetryCard(
    config: TelemetryConfig,
    queueStatus: TelemetryQueueStatus,
    isTesting: Boolean,
    isFlushing: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onTestConnection: () -> Unit,
    onFlushQueue: () -> Unit,
    onOpenConfig: () -> Unit,
    onClearQueue: () -> Unit,
) {
    val statusLabel: String
    val statusContainerColor: Color
    val statusContentColor: Color
    when {
        !config.isConfigured -> {
            statusLabel = "未配置"
            statusContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest
            statusContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        config.enabled -> {
            statusLabel = "已开启"
            statusContainerColor = MaterialTheme.colorScheme.primaryContainer
            statusContentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        else -> {
            statusLabel = "已关闭"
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
    val tokenSummary = buildString {
        val masked = config.maskedToken()
        append(if (masked.isBlank()) "未配置" else masked)
        if (config.isUsingBuildDefault && config.isConfigured) {
            append(" · 默认")
        }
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
                    text = "远程自动诊断",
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
                    TelemetrySummaryRow(
                        label = "地址",
                        value = config.endpointUrl.ifBlank { "未配置" },
                        muted = config.endpointUrl.isBlank(),
                    )
                    TelemetrySummaryRow(
                        label = "凭据",
                        value = tokenSummary,
                        muted = config.bearerToken.isBlank(),
                    )
                    TelemetrySummaryRow(
                        label = "队列",
                        value = queueSummary,
                        muted = queueStatus.pendingCount == 0 && !uploadingNow,
                    )
                    val lastStatus = queueStatus.lastUploadStatus?.trim()
                    if (!lastStatus.isNullOrEmpty()) {
                        TelemetrySummaryRow(
                            label = "最近",
                            value = lastStatus,
                            muted = false,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onTestConnection,
                    enabled = !isTesting && config.endpointUrl.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NetworkCheck,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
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
                    enabled = !uploadingNow && (queueStatus.pendingCount > 0 || config.isConfigured),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudUpload,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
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
                    onClick = onOpenConfig,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "配置通道",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = onClearQueue,
                    enabled = queueStatus.pendingCount > 0 && !uploadingNow,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "清空队列",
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
private fun TelemetryConfigDialog(
    config: TelemetryConfig,
    hasBuildDefault: Boolean,
    onSave: (endpointUrl: String, bearerToken: String, enabled: Boolean) -> Unit,
    onResetToBuildDefault: () -> Unit,
    onDismiss: () -> Unit,
) {
    var endpointInput by remember(config.endpointUrl) { mutableStateOf(config.endpointUrl) }
    var tokenInput by remember(config.bearerToken) { mutableStateOf(config.bearerToken) }
    var tokenVisible by remember { mutableStateOf(false) }

    val trimmedEndpoint = endpointInput.trim()
    val endpointErrorMsg = validateEndpointUrlError(trimmedEndpoint)
    val endpointValid = endpointErrorMsg == null
    val endpointErrorText: (@Composable () -> Unit)? = endpointErrorMsg?.let { msg ->
        { Text(msg) }
    }
    val trimmedToken = tokenInput.trim()
    val tokenErrorMsg = validateBearerTokenError(trimmedToken)
    val tokenValid = tokenErrorMsg == null
    val tokenErrorText: (@Composable () -> Unit)? = tokenErrorMsg?.let { msg ->
        { Text(msg) }
    }
    val formValid = endpointValid && tokenValid

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置远程诊断通道") },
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
                    isError = !endpointValid,
                    supportingText = endpointErrorText,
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
                    isError = !tokenValid,
                    supportingText = tokenErrorText,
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
                                contentDescription = if (tokenVisible) "隐藏凭据" else "显示凭据",
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (hasBuildDefault) {
                    OutlinedButton(
                        onClick = {
                            onResetToBuildDefault()
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "恢复默认",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (formValid) {
                        onSave(trimmedEndpoint, trimmedToken, config.enabled)
                        onDismiss()
                    }
                },
                enabled = formValid,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text = "保存",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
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
