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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.data.UserSettings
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
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showLicensesDialog by remember { mutableStateOf(false) }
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
