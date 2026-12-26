package io.github.caqingtgas.shioribox.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameDetailPanel(
    group: GameWorkGroup,
    runtimeStatus: RuntimeInstallStatus,
    fastStorageState: FastGameStorageState? = null,
    webProbe: WebGameProbeResult = WebGameProbeResult(),
    isMaintenanceBusy: Boolean = false,
    onSelectVariant: (GameEntryEntity) -> Unit,
    onScanMoreVariants: (File) -> Unit,
    onLaunch: (GameEntryEntity) -> Unit,
    onImportFastStorage: () -> Unit = {},
    onCancelFastStorageImport: () -> Unit = {},
    onReleaseFastStorage: () -> Unit = {},
    onRetrySyncFastStorage: (includeLargeFiles: Boolean) -> Unit = {},
    onResolveFastStorageConflict: (relPath: String, keepInternal: Boolean) -> Unit = { _, _ -> },
    onExportLargeAndRelease: () -> Unit = {},
    onRecoverCorruptSaves: () -> Unit = {},
    onDiscardCorruptCopy: () -> Unit = {},
    onLocaleChange: (GameLocale) -> Unit,
    onLaunchTrackChange: (LaunchTrack) -> Unit = {},
    onAutoFitWindowChange: (Boolean) -> Unit,
    onVideoSafeModeChange: (Boolean) -> Unit,
    onDisabledHookDllsChange: (Set<String>) -> Unit,
    onRendererChange: (RendererBackend) -> Unit,
    onVulkanDriverChange: (VulkanDriverMode) -> Unit,
    onWineRuntimeChange: (WineRuntimeMode) -> Unit,
    onTranslatorPresetChange: (TranslatorPreset) -> Unit,
    onResolutionChange: (String) -> Unit,
    onVirtualDesktopChange: (Boolean) -> Unit,
    onMountVirtualCdRomChange: (Boolean) -> Unit,
    onOpenSaves: (GameEntryEntity) -> Unit,
    onRescan: (GameEntryEntity) -> Unit,
    onDeleteVariant: (GameEntryEntity) -> Unit,
    onDeleteGroup: (GameWorkGroup, Boolean) -> Unit,
    onGoToRuntime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val game = group.activeEntry
    val artwork = rememberGameArtwork(group, game)
    val hookDlls = remember(game.detectedHookDllsJson) { game.parsedHookDlls() }
    val disabledDlls = remember(game.disabledHookDllsJson) { game.parsedDisabledHookDlls() }
    val hasWindowsExe = remember(game.executableName) {
        game.executableName.endsWith(".exe", ignoreCase = true)
    }
    val usesWebTrack = remember(
        game.launchTrack,
        game.launchTrackSource,
        game.executableName,
        webProbe.canRunInNativeWebView,
    ) {
        if (game.parsedLaunchTrackSource() == ConfigValueSource.AUTO || game.parsedLaunchTrack() == LaunchTrack.AUTO) {
            webProbe.canRunInNativeWebView || (!hasWindowsExe && game.isWebEntry() && webProbe.fallbackReasonZh == null)
        } else {
            when (game.parsedLaunchTrack()) {
                LaunchTrack.NATIVE_WEBVIEW -> webProbe.canRunInNativeWebView || (!hasWindowsExe && webProbe.fallbackReasonZh == null)
                LaunchTrack.WINDOWS_WINE -> false
                LaunchTrack.AUTO -> webProbe.canRunInNativeWebView
            }
        }
    }
    val canLaunchNow = usesWebTrack || runtimeStatus.isReadyToLaunch
    val isFastBusy = fastStorageState?.isBusy == true
    val isFastReady = fastStorageState?.isReady == true
    val isFastCorrupt = fastStorageState?.phase == FastGameCopyPhase.CORRUPT
    val semantic = ShioriTheme.semanticColors

    var showDeleteDialog by remember(group.gameDirPath) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 16:10 封面头图与标题
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 10f)
                .clip(MaterialTheme.shapes.large),
        ) {
            GameCoverFrame(
                title = group.title,
                artwork = artwork,
                modifier = Modifier.matchParentSize(),
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.Transparent,
                                semantic.coverScrimBottom,
                            ),
                        ),
                    ),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = Color(0xFFF6F2EA),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InfoBadge(
                        text = if (usesWebTrack) "轻运行舱" else friendlyEngineLabel(game),
                        containerColor = if (usesWebTrack) semantic.infoContainer else Color(0xCC232634),
                        contentColor = if (usesWebTrack) semantic.onInfoContainer else Color(0xFFF2EEE7),
                    )
                    Text(
                        text = formatPlayTime(group.totalPlayTimeSeconds),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFE0DAD0),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 主操作栏（触控热区均 >= 48dp）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    if (!usesWebTrack && (isMaintenanceBusy || !runtimeStatus.isReadyToLaunch)) {
                        onGoToRuntime()
                    } else {
                        onLaunch(game)
                    }
                },
                enabled = !isFastBusy && (usesWebTrack || !isMaintenanceBusy),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = when {
                        isFastBusy -> "空间处理中"
                        !usesWebTrack && isMaintenanceBusy -> "底座维护中"
                        canLaunchNow -> "开始游玩"
                        else -> "配置运行环境"
                    },
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = { onOpenSaves(game) },
                enabled = !isFastBusy,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Rounded.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text("存档", maxLines = 1, softWrap = false)
            }
            IconButton(
                onClick = { onRescan(game) },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = "重新扫描",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            IconButton(
                onClick = { showDeleteDialog = true },
                enabled = !isFastBusy,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    Icons.Rounded.DeleteOutline,
                    contentDescription = "从书架移除",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }

        // 上次异常退出柔和提示
        if (game.lastExitCode != null && game.lastExitCode != 0 && !game.lastDiagnosisTitle.isNullOrBlank()) {
            Surface(
                color = semantic.warningContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = semantic.onWarningContainer,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "上次异常退出：${game.lastDiagnosisTitle}",
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.onWarningContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 启动版本切换（多启动项或可追加启动项）
        if (group.variants.size > 1 || hasWindowsExe) {
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (group.variants.size > 1) "启动版本" else "启动程序",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        TextButton(
                            onClick = { onScanMoreVariants(File(group.gameDirPath)) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("添加程序", maxLines = 1, softWrap = false)
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        group.variants.forEach { variant ->
                            FilterChip(
                                selected = variant.id == game.id,
                                onClick = { onSelectVariant(variant) },
                                label = {
                                    Text(
                                        text = variant.displayVariantTitle(),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        // 语言与文字区域（首屏零黑话）
        if (hasWindowsExe) {
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("语言区域", style = MaterialTheme.typography.titleMedium)
                    val currentLocale = game.parsedLocale()
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            GameLocale.AUTO to "自动（${friendlyLocaleLabel(game.parsedRecommendedLocale())}）",
                            GameLocale.ZH_CN to "简体中文",
                            GameLocale.JA_JP to "日文",
                            GameLocale.ZH_TW to "繁体中文",
                            GameLocale.EN_US to "英文",
                        ).forEach { (locale, label) ->
                            FilterChip(
                                selected = currentLocale == locale,
                                onClick = { onLocaleChange(locale) },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        }

        // 高速空间卡片（含冲突二选一、大存档回写/导出、异常副本救援与丢弃）
        GameDetailFastStorageSection(
            workTitle = group.title,
            state = fastStorageState,
            isMaintenanceBusy = isMaintenanceBusy,
            onImport = onImportFastStorage,
            onCancelImport = onCancelFastStorageImport,
            onRelease = onReleaseFastStorage,
            onRetrySync = onRetrySyncFastStorage,
            onResolveConflict = onResolveFastStorageConflict,
            onExportLargeAndRelease = onExportLargeAndRelease,
            onRecoverCorruptSaves = onRecoverCorruptSaves,
            onDiscardCorruptCopy = onDiscardCorruptCopy,
        )

        // 折叠抽屉 1：排障与运行模式
        GameTroubleshootingDrawer(
            game = game,
            webProbe = webProbe,
            hookDlls = hookDlls,
            disabledDlls = disabledDlls,
            onLaunchTrackChange = onLaunchTrackChange,
            onVideoSafeModeChange = onVideoSafeModeChange,
            onMountVirtualCdRomChange = onMountVirtualCdRomChange,
            onAutoFitWindowChange = onAutoFitWindowChange,
            onDisabledHookDllsChange = onDisabledHookDllsChange,
        )

        // 折叠抽屉 2：专业微调（Windows 兼容层作品按需展开）
        if (hasWindowsExe) {
            GameExpertTuningDrawer(
                game = game,
                runtimeStatus = runtimeStatus,
                onRendererChange = onRendererChange,
                onVulkanDriverChange = onVulkanDriverChange,
                onWineRuntimeChange = onWineRuntimeChange,
                onTranslatorPresetChange = onTranslatorPresetChange,
                onResolutionChange = onResolutionChange,
                onVirtualDesktopChange = onVirtualDesktopChange,
                onGoToRuntime = onGoToRuntime,
            )
        }

        Spacer(Modifier.height(8.dp))
    }

    // 统一二次确认移除弹窗（无论单启动项还是多启动项均确认，彻底消灭零确认误删）
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("从书架移除《${group.title}》") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = buildString {
                            if (group.variants.size > 1) {
                                append("该作品包含 ${group.variants.size} 个启动项。")
                            }
                            when {
                                fastStorageState != null && fastStorageState.isReady -> append(
                                    "移除整部作品时会先回写变动存档并释放 ${
                                        FastGameStorageManager.formatByteSizeZh(fastStorageState.totalBytes)
                                    } 高速空间，原目录游戏文件不会删除。",
                                )
                                isFastCorrupt -> append(
                                    "检测到存在异常的高速副本，建议先导出救援存档后再移除；原目录游戏文件不会删除。",
                                )
                                else -> append("仅清除书架记录，不会删除本地游戏文件。")
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (group.variants.size > 1) {
                        Button(
                            onClick = {
                                showDeleteDialog = false
                                onDeleteVariant(game)
                            },
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = "仅移除当前项（${game.displayVariantTitle()}）",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            showDeleteDialog = false
                            onDeleteGroup(group, isFastReady)
                        },
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = when {
                                isFastReady && group.variants.size > 1 -> "移除整部作品并释放高速空间"
                                isFastReady -> "移除作品并释放高速空间"
                                group.variants.size > 1 -> "移除整部作品（共 ${group.variants.size} 项）"
                                else -> "确认移出书架"
                            },
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }
}
