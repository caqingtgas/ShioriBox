package io.github.caqingtgas.shioribox.ui.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import io.github.caqingtgas.shioribox.update.UpdateDownloadProgress

@Composable
fun LibraryScreen(
    workGroups: List<GameWorkGroup>,
    selectedGroupDirPath: String?,
    fastStorageStates: Map<String, FastGameStorageState> = emptyMap(),
    runtimeReady: Boolean,
    isMaintenanceBusy: Boolean = false,
    isExpandedWidth: Boolean,
    availableUpdate: ReleaseManifest? = null,
    updateBannerDismissed: Boolean = false,
    updateDownloadProgress: UpdateDownloadProgress? = null,
    updateDownloadedReady: Boolean = false,
    onStartAppUpdate: () -> Unit = {},
    onCancelAppUpdate: () -> Unit = {},
    onDismissUpdateBanner: () -> Unit = {},
    onSelectGroup: (GameWorkGroup) -> Unit,
    onLaunchGame: (GameEntryEntity) -> Unit,
    onImportDirectory: () -> Unit,
    onGoToRuntime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        // 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "栞匣",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                if (workGroups.isNotEmpty()) {
                    val totalVariants = workGroups.sumOf { it.variants.size }
                    val subtitle = if (totalVariants > workGroups.size) {
                        "已收录 ${workGroups.size} 部作品 · $totalVariants 个启动项"
                    } else {
                        "已收录 ${workGroups.size} 部作品"
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Button(
                onClick = onImportDirectory,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "添加目录",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 发现新版非侵入式轻提醒条
        if (availableUpdate != null && (!updateBannerDismissed || updateDownloadProgress != null)) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Column {
                                Text(
                                    text = "发现新版本 ${availableUpdate.tagName}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val notes = availableUpdate.releaseNotesZh.trim()
                                if (notes.isNotEmpty()) {
                                    Text(
                                        text = notes,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (updateDownloadProgress != null) {
                            TextButton(
                                onClick = onCancelAppUpdate,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("取消 ${updateDownloadProgress.percent}%", maxLines = 1, softWrap = false)
                            }
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = onDismissUpdateBanner,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text("稍后", maxLines = 1, softWrap = false)
                                }
                                Button(
                                    onClick = onStartAppUpdate,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = if (updateDownloadedReady) "立即安装" else "一键更新",
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                    if (updateDownloadProgress != null) {
                        LinearProgressIndicator(
                            progress = { (updateDownloadProgress.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                        )
                    }
                }
            }
        }

        // 底座维护中或未装底座时的真实引导条
        if (isMaintenanceBusy || !runtimeReady) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp)
                    .clickable(onClick = onGoToRuntime),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isMaintenanceBusy) {
                            "正在安装或更新运行底座，完成后即可启动游戏"
                        } else {
                            "尚未安装 AVG 黄金运行底座，点此在线拉取或导入本地离线包"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = if (isMaintenanceBusy) "查看进度" else "前往配置",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        if (workGroups.isEmpty()) {
            EmptyBookshelf(onImportDirectory = onImportDirectory, modifier = Modifier.weight(1f))
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (isExpandedWidth) 212.dp else 164.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(workGroups, key = { it.gameDirPath }) { group ->
                    val fastState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(group.gameDirPath)]
                    WorkShelfCard(
                        group = group,
                        isSelected = group.gameDirPath == selectedGroupDirPath,
                        isFastInternalReady = fastState?.isReady == true,
                        onSelect = { onSelectGroup(group) },
                        onQuickLaunch = {
                            if (runtimeReady) onLaunchGame(group.activeEntry) else onGoToRuntime()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyBookshelf(
    onImportDirectory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(72.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.AutoStories,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }
            Text(
                text = "书架还是空的",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = "将本地 PC 视觉小说文件夹放入手机或平板存储，添加后自动识别引擎、字体区域、图标与外挂补丁。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onImportDirectory,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 11.dp),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("选择本地游戏目录", maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun WorkShelfCard(
    group: GameWorkGroup,
    isSelected: Boolean,
    isFastInternalReady: Boolean = false,
    onSelect: () -> Unit,
    onQuickLaunch: () -> Unit,
) {
    val active = group.activeEntry
    val artwork = rememberGameArtwork(
        gameDirPath = group.gameDirPath,
        coverRelativePath = group.coverRelativePath,
        extractedIconPath = group.extractedIconPath,
    )
    val enabledHookCount = remember(active.detectedHookDllsJson, active.disabledHookDllsJson) {
        val disabled = active.parsedDisabledHookDlls()
        active.parsedHookDlls().count { it.safeToAutoOverride && it.dllBaseName !in disabled }
    }
    val localeLabel = active.effectiveLocale().displayNameZh.substringBefore(" ")

    OutlinedCard(
        onClick = onSelect,
        shape = RoundedCornerShape(18.dp),
        border = if (isSelected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        },
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f),
                                MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f),
                            ),
                        ),
                    ),
            ) {
                when {
                    artwork != null && !artwork.isIconBadge -> {
                        Image(
                            bitmap = artwork.bitmap,
                            contentDescription = group.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                        )
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .background(
                                    Brush.verticalGradient(
                                        listOf(
                                            Color.Transparent,
                                            Color.Transparent,
                                            Color.Black.copy(alpha = 0.36f),
                                        ),
                                    ),
                                ),
                        )
                    }

                    artwork != null && artwork.isIconBadge -> {
                        Box(
                            modifier = Modifier.matchParentSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                ),
                                shadowElevation = 4.dp,
                                modifier = Modifier.size(64.dp),
                            ) {
                                Image(
                                    bitmap = artwork.bitmap,
                                    contentDescription = group.title,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(8.dp),
                                )
                            }
                        }
                    }

                    else -> {
                        Box(
                            modifier = Modifier.matchParentSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = group.title.take(1),
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                            )
                        }
                    }
                }

                if (group.variants.size > 1 || isFastInternalReady) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp),
                    ) {
                        if (isFastInternalReady) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = "高速",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                        if (group.variants.size > 1) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = "${group.variants.size} 个启动项",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                FilledTonalIconButton(
                    onClick = onQuickLaunch,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(36.dp),
                ) {
                    Icon(
                        Icons.Rounded.PlayArrow,
                        contentDescription = "启动",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InfoBadge(
                        text = active.engineDisplayName,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    InfoBadge(localeLabel)
                }
                val metaText = buildString {
                    if (group.variants.size > 1 && active.variantLabel.isNotBlank()) {
                        append(active.variantLabel)
                        append(" · ")
                    }
                    append(formatPlayTime(group.totalPlayTimeSeconds))
                    if (enabledHookCount > 0) append(" · 补丁 $enabledHookCount")
                }
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
