package io.github.caqingtgas.shioribox.ui.library

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import io.github.caqingtgas.shioribox.update.UpdateDownloadProgress

enum class LibrarySortMode(val labelZh: String) {
    RECENT_PLAYED("最近游玩"),
    RECENT_ADDED("最近添加"),
    TITLE("标题"),
}

@Composable
fun LibraryScreen(
    workGroups: List<GameWorkGroup>,
    selectedGroupDirPath: String?,
    fastStorageStates: Map<String, FastGameStorageState> = emptyMap(),
    runtimeReady: Boolean,
    isMaintenanceBusy: Boolean = false,
    isExpandedWidth: Boolean,
    isMediumWidth: Boolean = false,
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
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortMode by rememberSaveable { mutableStateOf(LibrarySortMode.RECENT_PLAYED) }
    val horizontalPad = if (isExpandedWidth || isMediumWidth) 20.dp else 16.dp

    val visibleGroups = remember(workGroups, searchQuery, sortMode) {
        val q = searchQuery.trim()
        val filtered = if (q.isEmpty()) {
            workGroups
        } else {
            workGroups.filter { grp ->
                grp.title.contains(q, ignoreCase = true) ||
                    grp.activeEntry.engineDisplayName.contains(q, ignoreCase = true)
            }
        }
        when (sortMode) {
            LibrarySortMode.RECENT_PLAYED -> filtered.sortedWith(
                compareByDescending<GameWorkGroup> { it.latestPlayedEpochMs }
                    .thenByDescending { it.latestAddedEpochMs },
            )
            LibrarySortMode.RECENT_ADDED -> filtered.sortedWith(
                compareByDescending<GameWorkGroup> { it.latestAddedEpochMs }
                    .thenBy { it.title.lowercase() },
            )
            LibrarySortMode.TITLE -> filtered.sortedBy { it.title.lowercase() }
        }
    }

    val hasWindowsWork = remember(workGroups) {
        workGroups.any { !it.activeEntry.isWebEntry() }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = horizontalPad, end = horizontalPad, top = 14.dp, bottom = 8.dp),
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
                    Text(
                        text = "已收录 ${workGroups.size} 部作品",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Button(
                onClick = onImportDirectory,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                modifier = Modifier.heightIn(min = 48.dp),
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

        // 发现新版提醒条（窄屏纵向排布，绝不截断按钮文字）
        if (availableUpdate != null && (!updateBannerDismissed || updateDownloadProgress != null)) {
            UpdateNoticeBanner(
                manifest = availableUpdate,
                progress = updateDownloadProgress,
                downloadedReady = updateDownloadedReady,
                isWide = isExpandedWidth || isMediumWidth,
                onStartUpdate = onStartAppUpdate,
                onCancelUpdate = onCancelAppUpdate,
                onDismiss = onDismissUpdateBanner,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPad, vertical = 4.dp),
            )
        }

        // 运行环境引导条（无 Windows 作品且未维护时不打扰纯网页作品玩家）
        if (isMaintenanceBusy || (!runtimeReady && (hasWindowsWork || workGroups.isEmpty()))) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPad, vertical = 4.dp)
                    .clickable(onClick = onGoToRuntime),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isMaintenanceBusy) {
                            "正在配置运行环境，完成后即可启动作品"
                        } else {
                            "尚未配置运行环境，点此前去下载或导入离线包"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (isMaintenanceBusy) "查看进度" else "前往配置",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        // 有作品时显示紧凑搜索框 + 排序切换
        if (workGroups.isNotEmpty()) {
            LibrarySearchAndSortBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                sortMode = sortMode,
                onSortModeChange = { sortMode = it },
                isWide = isExpandedWidth || isMediumWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPad, vertical = 6.dp),
            )
        }

        if (workGroups.isEmpty()) {
            EmptyBookshelf(onImportDirectory = onImportDirectory, modifier = Modifier.weight(1f))
        } else if (visibleGroups.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "没有匹配的作品",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    TextButton(onClick = { searchQuery = "" }) {
                        Text("清空搜索条件")
                    }
                }
            }
        } else {
            val minCardWidth = when {
                isExpandedWidth -> 196.dp
                isMediumWidth -> 176.dp
                else -> 148.dp // 360dp 窄屏稳定双列：(360 - 32 - 12) / 2 = 158dp >= 148dp
            }
            val gridGap = if (isExpandedWidth || isMediumWidth) 14.dp else 12.dp
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = minCardWidth),
                contentPadding = PaddingValues(
                    start = horizontalPad,
                    end = horizontalPad,
                    top = 6.dp,
                    bottom = 16.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(gridGap),
                verticalArrangement = Arrangement.spacedBy(gridGap),
                modifier = Modifier.weight(1f),
            ) {
                items(visibleGroups, key = { it.gameDirPath }) { group ->
                    val fastState = fastStorageStates[FastGameStorageManager.normalizeExternalPath(group.gameDirPath)]
                    val canQuickLaunch = group.activeEntry.isWebEntry() || runtimeReady
                    WorkShelfCard(
                        group = group,
                        isSelected = group.gameDirPath == selectedGroupDirPath,
                        fastState = fastState,
                        onSelect = { onSelectGroup(group) },
                        onQuickLaunch = {
                            if (canQuickLaunch) onLaunchGame(group.activeEntry) else onGoToRuntime()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdateNoticeBanner(
    manifest: ReleaseManifest,
    progress: UpdateDownloadProgress?,
    downloadedReady: Boolean,
    isWide: Boolean,
    onStartUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.82f),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isWide) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UpdateBannerTitleBlock(
                        manifest = manifest,
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                    )
                    UpdateBannerActions(
                        progress = progress,
                        downloadedReady = downloadedReady,
                        onStartUpdate = onStartUpdate,
                        onCancelUpdate = onCancelUpdate,
                        onDismiss = onDismiss,
                    )
                }
            } else {
                // 360dp 窄屏纵向排布，保证标题、更新说明与按钮完整可读不截断
                UpdateBannerTitleBlock(manifest = manifest, modifier = Modifier.fillMaxWidth())
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UpdateBannerActions(
                        progress = progress,
                        downloadedReady = downloadedReady,
                        onStartUpdate = onStartUpdate,
                        onCancelUpdate = onCancelUpdate,
                        onDismiss = onDismiss,
                    )
                }
            }
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp)),
                )
            }
        }
    }
}

@Composable
private fun UpdateBannerTitleBlock(
    manifest: ReleaseManifest,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        Icon(
            imageVector = Icons.Rounded.SystemUpdate,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(18.dp),
        )
        Column {
            Text(
                text = "发现新版本 ${manifest.tagName}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val notes = manifest.releaseNotesZh.trim()
            if (notes.isNotEmpty()) {
                Text(
                    text = notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.88f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun UpdateBannerActions(
    progress: UpdateDownloadProgress?,
    downloadedReady: Boolean,
    onStartUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (progress != null) {
        TextButton(
            onClick = onCancelUpdate,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Text("取消下载 ${progress.percent}%", maxLines = 1, softWrap = false)
        }
    } else {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text("稍后", maxLines = 1, softWrap = false)
            }
            Button(
                onClick = onStartUpdate,
                shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = if (downloadedReady) "立即安装" else "立即更新",
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun LibrarySearchAndSortBar(
    query: String,
    onQueryChange: (String) -> Unit,
    sortMode: LibrarySortMode,
    onSortModeChange: (LibrarySortMode) -> Unit,
    isWide: Boolean,
    modifier: Modifier = Modifier,
) {
    if (isWide) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompactSearchField(
                query = query,
                onQueryChange = onQueryChange,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LibrarySortMode.entries.forEach { mode ->
                    FilterChip(
                        selected = sortMode == mode,
                        onClick = { onSortModeChange(mode) },
                        label = { Text(mode.labelZh, maxLines = 1, softWrap = false) },
                    )
                }
            }
        }
    } else {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompactSearchField(
                query = query,
                onQueryChange = onQueryChange,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LibrarySortMode.entries.forEach { mode ->
                    FilterChip(
                        selected = sortMode == mode,
                        onClick = { onSortModeChange(mode) },
                        label = {
                            Text(
                                text = mode.labelZh,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = {
            Text(
                text = "搜索作品标题",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "清除搜索",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        } else {
            null
        },
        shape = MaterialTheme.shapes.medium,
        textStyle = MaterialTheme.typography.bodyMedium,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
        ),
        modifier = modifier.heightIn(min = 48.dp),
    )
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
                text = "将本地视觉小说或网页作品文件夹放入设备存储，添加后自动整理封面、语言区域与存档。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onImportDirectory,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("选择本地作品目录", maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun WorkShelfCard(
    group: GameWorkGroup,
    isSelected: Boolean,
    fastState: FastGameStorageState? = null,
    onSelect: () -> Unit,
    onQuickLaunch: () -> Unit,
) {
    val active = group.activeEntry
    val artwork = rememberGameArtwork(group, active)
    val semantic = ShioriTheme.semanticColors
    val isFastReady = fastState?.isReady == true
    val isFastCopying = fastState?.phase == FastGameCopyPhase.COPYING
    val isWebEntry = active.isWebEntry()
    val hasStorageIssue = fastState?.hasPendingIssues == true || fastState?.phase == FastGameCopyPhase.CORRUPT
    val hasAbnormalExit = active.lastExitCode != null && active.lastExitCode != 0

    OutlinedCard(
        onClick = onSelect,
        shape = MaterialTheme.shapes.large,
        border = if (isSelected) {
            BorderStroke(1.6.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, semantic.cardBorder.copy(alpha = 0.65f))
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
                    .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)),
            ) {
                GameCoverFrame(
                    title = group.title,
                    artwork = artwork,
                    modifier = Modifier.matchParentSize(),
                )

                // 左上角状态角标（高速 / 轻运行舱 / 多启动项）
                if (isFastReady || isWebEntry || group.variants.size > 1) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(7.dp),
                    ) {
                        if (isFastReady) {
                            Surface(
                                color = semantic.successContainer.copy(alpha = 0.94f),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = "高速",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.onSuccessContainer,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (isWebEntry) {
                            Surface(
                                color = semantic.infoContainer.copy(alpha = 0.94f),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = "轻运行舱",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.onInfoContainer,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (group.variants.size > 1) {
                            Surface(
                                color = Color(0xCC161820),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = "${group.variants.size}项",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFF2EEE7),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }

                // 左下角柔和提醒胶囊（错开右上角书签丝带，直观标示存档待处理 / 上次异常退出）
                if ((hasStorageIssue || hasAbnormalExit) && !isFastCopying) {
                    val dotColor = if (fastState?.phase == FastGameCopyPhase.CORRUPT) {
                        MaterialTheme.colorScheme.error
                    } else {
                        semantic.warning
                    }
                    val statusLabel = when {
                        fastState?.phase == FastGameCopyPhase.CORRUPT -> "副本异常"
                        fastState?.conflicts?.isNotEmpty() == true -> "存档冲突"
                        hasStorageIssue -> "待同步"
                        else -> "异常退出"
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xCC12141C),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 7.dp, bottom = 7.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFF2EEE7),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                // 实时高速空间导入进度条
                if (isFastCopying) {
                    val pct = fastState?.progress?.percent ?: 0
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(Color(0xCC111217))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "导入高速空间 $pct%",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFFDFC0),
                            maxLines = 1,
                            softWrap = false,
                        )
                        LinearProgressIndicator(
                            progress = { (pct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(999.dp)),
                        )
                    }
                } else {
                    FilledTonalIconButton(
                        onClick = onQuickLaunch,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                            contentColor = MaterialTheme.colorScheme.primary,
                        ),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(7.dp)
                            .size(36.dp),
                    ) {
                        Icon(
                            Icons.Rounded.PlayArrow,
                            contentDescription = "开始游玩",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InfoBadge(
                        text = friendlyEngineLabel(active),
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!isWebEntry) {
                        InfoBadge(friendlyLocaleLabel(active.effectiveLocale()))
                    }
                }
                val metaText = buildString {
                    if (group.variants.size > 1 && active.variantLabel.isNotBlank()) {
                        append(active.variantLabel)
                        append(" · ")
                    }
                    append(formatPlayTime(group.totalPlayTimeSeconds))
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
