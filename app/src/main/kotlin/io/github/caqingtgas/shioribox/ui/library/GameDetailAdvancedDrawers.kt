package io.github.caqingtgas.shioribox.ui.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus

/**
 * 折叠抽屉 1：排障与运行模式（双轨切换、视频安全模式、虚拟光驱、自动满屏、外挂补丁）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameTroubleshootingDrawer(
    game: GameEntryEntity,
    webProbe: WebGameProbeResult,
    hookDlls: List<HookDllCandidate>,
    disabledDlls: Set<String>,
    onLaunchTrackChange: (LaunchTrack) -> Unit,
    onVideoSafeModeChange: (Boolean) -> Unit,
    onMountVirtualCdRomChange: (Boolean) -> Unit,
    onAutoFitWindowChange: (Boolean) -> Unit,
    onDisabledHookDllsChange: (Set<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember(game.id) { mutableStateOf(false) }
    val hasWindowsExe = remember(game.executableName) {
        game.executableName.endsWith(".exe", ignoreCase = true)
    }
    val selectedTrack = if (game.parsedLaunchTrackSource() == ConfigValueSource.AUTO) {
        LaunchTrack.AUTO
    } else {
        game.parsedLaunchTrack()
    }

    ElevatedCard(shape = MaterialTheme.shapes.large, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Build,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text("排障与运行模式", style = MaterialTheme.typography.titleMedium)
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("运行模式", style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                LaunchTrack.AUTO to "自动选择",
                                LaunchTrack.WINDOWS_WINE to "Windows 兼容层",
                                LaunchTrack.NATIVE_WEBVIEW to "内置轻运行舱",
                            ).forEach { (track, label) ->
                                val enabled = when (track) {
                                    LaunchTrack.AUTO -> true
                                    LaunchTrack.WINDOWS_WINE -> hasWindowsExe || selectedTrack == track
                                    LaunchTrack.NATIVE_WEBVIEW -> webProbe.canRunInNativeWebView || selectedTrack == track
                                }
                                FilterChip(
                                    selected = selectedTrack == track,
                                    enabled = enabled,
                                    onClick = { onLaunchTrackChange(track) },
                                    label = { Text(label) },
                                )
                            }
                        }
                        if (!webProbe.canRunInNativeWebView && !webProbe.fallbackReasonZh.isNullOrBlank()) {
                            Text(
                                text = webProbe.fallbackReasonZh!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (hasWindowsExe) {
                        HorizontalDivider()

                        DetailToggleRow(
                            title = "片头视频安全模式",
                            subtitle = "片头动画黑屏或卡死时开启，安全跳过视频解码",
                            checked = game.videoSafeMode,
                            onCheckedChange = onVideoSafeModeChange,
                        )
                        DetailToggleRow(
                            title = "虚拟光驱映射",
                            subtitle = "早期光盘版提示找不到光驱时开启",
                            checked = game.mountVirtualCdRom,
                            onCheckedChange = onMountVirtualCdRomChange,
                        )
                        DetailToggleRow(
                            title = "小窗自动等比满屏",
                            subtitle = "按原比例居中放大经典小窗作品，游玩中可随时切换",
                            checked = game.autoFitWindow,
                            onCheckedChange = onAutoFitWindowChange,
                        )
                    }

                    if (hookDlls.isNotEmpty()) {
                        HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.AutoFixHigh,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text("同目录外挂补丁", style = MaterialTheme.typography.labelLarge)
                            }
                            hookDlls.forEach { dll ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(dll.fileName, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            text = dll.reasonZh,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (dll.blockedAsCoreSystem) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                    if (dll.blockedAsCoreSystem) {
                                        Icon(
                                            Icons.Rounded.Shield,
                                            contentDescription = "已受系统保护拦截",
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    } else {
                                        val enabled = dll.safeToAutoOverride && dll.dllBaseName !in disabledDlls
                                        Switch(
                                            checked = enabled,
                                            onCheckedChange = { checked ->
                                                val next = disabledDlls.toMutableSet()
                                                if (checked) next.remove(dll.dllBaseName) else next.add(dll.dllBaseName)
                                                onDisabledHookDllsChange(next)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 折叠抽屉 2：专业微调（图形渲染器、开源 Turnip 驱动、兼容引擎、转译预设、分辨率、虚拟桌面）。
 * 底层技术参数完全收拢于此抽屉内，按需展开调整。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameExpertTuningDrawer(
    game: GameEntryEntity,
    runtimeStatus: RuntimeInstallStatus,
    onRendererChange: (RendererBackend) -> Unit,
    onVulkanDriverChange: (VulkanDriverMode) -> Unit,
    onWineRuntimeChange: (WineRuntimeMode) -> Unit,
    onTranslatorPresetChange: (TranslatorPreset) -> Unit,
    onResolutionChange: (String) -> Unit,
    onVirtualDesktopChange: (Boolean) -> Unit,
    onGoToRuntime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember(game.id) { mutableStateOf(false) }

    ElevatedCard(shape = MaterialTheme.shapes.large, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text("专业微调", style = MaterialTheme.typography.titleMedium)
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider()

                    Text("图形渲染器", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        RendererBackend.entries.forEach { backend ->
                            val installed = when (backend) {
                                RendererBackend.WINED3D -> true
                                RendererBackend.CNC_DDRAW -> runtimeStatus.cncDdrawInstalled
                                RendererBackend.DXVK_SAREK -> runtimeStatus.dxvkSarekInstalled
                                RendererBackend.DXVK_MODERN -> runtimeStatus.dxvkModernInstalled
                            }
                            val label = if (installed) backend.displayNameZh else "${backend.displayNameZh}（未装）"
                            FilterChip(
                                selected = game.parsedRenderer() == backend,
                                enabled = installed || game.parsedRenderer() == backend,
                                onClick = { onRendererChange(backend) },
                                label = { Text(label) },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Vulkan 驱动", style = MaterialTheme.typography.labelLarge)
                        if (!runtimeStatus.turnipInstalled) {
                            TextButton(
                                onClick = onGoToRuntime,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text("安装开源 Turnip")
                            }
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        VulkanDriverMode.entries.forEach { drv ->
                            val ready = drv != VulkanDriverMode.TURNIP || runtimeStatus.turnipInstalled
                            val label = when {
                                drv == VulkanDriverMode.TURNIP && !runtimeStatus.turnipInstalled ->
                                    "${drv.displayNameZh}（未装）"
                                else -> drv.displayNameZh
                            }
                            FilterChip(
                                selected = game.parsedVulkanDriver() == drv,
                                enabled = ready || game.parsedVulkanDriver() == drv,
                                onClick = { onVulkanDriverChange(drv) },
                                label = { Text(label) },
                            )
                        }
                    }

                    Text("兼容引擎", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        WineRuntimeMode.entries.forEach { mode ->
                            val installed = when (mode) {
                                WineRuntimeMode.ARM64EC_FEX -> runtimeStatus.hasArm64EcStack
                                WineRuntimeMode.WOW64_BOX64 -> runtimeStatus.hasWow64Stack
                            }
                            val label = if (installed) mode.displayNameZh else "${mode.displayNameZh}（未装）"
                            FilterChip(
                                selected = game.parsedWineRuntime() == mode,
                                enabled = installed || game.parsedWineRuntime() == mode,
                                onClick = { onWineRuntimeChange(mode) },
                                label = { Text(label) },
                            )
                        }
                    }

                    Text("转译预设", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TranslatorPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = game.parsedTranslatorPreset() == preset,
                                onClick = { onTranslatorPresetChange(preset) },
                                label = { Text(preset.displayNameZh) },
                            )
                        }
                    }

                    Text("画布分辨率", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("800x600", "1280x720", "1280x800", "1600x900", "1920x1080").forEach { res ->
                            FilterChip(
                                selected = game.resolution == res,
                                onClick = { onResolutionChange(res) },
                                label = { Text(res) },
                            )
                        }
                    }

                    DetailToggleRow(
                        title = "虚拟桌面",
                        subtitle = "窗口错位或弹不出独立窗口时开启",
                        checked = game.virtualDesktop,
                        onCheckedChange = onVirtualDesktopChange,
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailToggleRow(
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
