package io.github.caqingtgas.shioribox.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.FastSaveConflict
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun GameDetailFastStorageSection(
    workTitle: String,
    state: FastGameStorageState?,
    isMaintenanceBusy: Boolean,
    onImport: () -> Unit,
    onCancelImport: () -> Unit,
    onRelease: () -> Unit,
    onRetrySync: (includeLargeFiles: Boolean) -> Unit,
    onResolveConflict: (relPath: String, keepInternal: Boolean) -> Unit,
    onExportLargeAndRelease: () -> Unit,
    onRecoverCorruptSaves: () -> Unit,
    onDiscardCorruptCopy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val phase = state?.phase ?: FastGameCopyPhase.NOT_IMPORTED
    val semantic = ShioriTheme.semanticColors
    var showReleaseDialog by remember(workTitle) { mutableStateOf(false) }
    var showConflictDialog by remember(workTitle) { mutableStateOf(false) }
    var showDiscardCorruptDialog by remember(workTitle) { mutableStateOf(false) }

    ElevatedCard(shape = MaterialTheme.shapes.large, modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                ) {
                    Icon(
                        imageVector = if (phase == FastGameCopyPhase.READY) Icons.Rounded.Bolt else Icons.Rounded.Storage,
                        contentDescription = null,
                        tint = when (phase) {
                            FastGameCopyPhase.READY -> semantic.success
                            FastGameCopyPhase.CORRUPT -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "高速空间",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                when (phase) {
                    FastGameCopyPhase.NOT_IMPORTED -> InfoBadge("原目录运行")
                    FastGameCopyPhase.COPYING -> InfoBadge(
                        text = "导入中 ${state?.progress?.percent ?: 0}%",
                        containerColor = semantic.infoContainer,
                        contentColor = semantic.onInfoContainer,
                    )
                    FastGameCopyPhase.READY -> InfoBadge(
                        text = if (state?.hasPendingIssues == true) "待处理存档" else "已开启加速",
                        containerColor = if (state?.hasPendingIssues == true) semantic.warningContainer else semantic.successContainer,
                        contentColor = if (state?.hasPendingIssues == true) semantic.onWarningContainer else semantic.onSuccessContainer,
                    )
                    FastGameCopyPhase.SYNCING -> InfoBadge(
                        text = "正在同步",
                        containerColor = semantic.infoContainer,
                        contentColor = semantic.onInfoContainer,
                    )
                    FastGameCopyPhase.RELEASING -> InfoBadge(
                        text = "正在释放",
                        containerColor = semantic.infoContainer,
                        contentColor = semantic.onInfoContainer,
                    )
                    FastGameCopyPhase.CORRUPT -> InfoBadge(
                        text = "副本异常",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }

            when (phase) {
                FastGameCopyPhase.NOT_IMPORTED -> {
                    Text(
                        text = "将作品复制到内部高速空间，可显著减少载入与切换画面卡顿；原目录保持不变，退出后自动回写变动存档。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onImport,
                        enabled = !isMaintenanceBusy,
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入高速空间", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }

                FastGameCopyPhase.COPYING -> {
                    val progress = state?.progress
                    if (progress != null && progress.totalBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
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
                                text = "${FastGameStorageManager.formatByteSizeZh(progress.copiedBytes)} / ${
                                    FastGameStorageManager.formatByteSizeZh(progress.totalBytes)
                                }",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Text(
                                text = "${progress.copiedFiles}/${progress.totalFiles} 文件",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        if (progress.currentFileName.isNotBlank()) {
                            Text(
                                text = progress.currentFileName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                        )
                    }
                    OutlinedButton(
                        onClick = onCancelImport,
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("取消导入", maxLines = 1, softWrap = false)
                    }
                }

                FastGameCopyPhase.SYNCING, FastGameCopyPhase.RELEASING -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(999.dp)),
                    )
                    Text(
                        text = if (phase == FastGameCopyPhase.SYNCING) {
                            "正在将变动存档回写到原目录…"
                        } else {
                            "正在回写存档并释放高速空间…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                FastGameCopyPhase.CORRUPT -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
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
                                text = state?.lastSyncErrorZh
                                    ?: "检测到高速副本异常，当前已自动切回原目录运行，内部文件已保留防丢档。建议先导出救援存档，再丢弃损坏副本。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = onRecoverCorruptSaves,
                            enabled = !isMaintenanceBusy,
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("导出救援存档", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { showDiscardCorruptDialog = true },
                            enabled = !isMaintenanceBusy,
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(
                                Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = "丢弃异常副本",
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                FastGameCopyPhase.READY -> {
                    val occupied = FastGameStorageManager.formatByteSizeZh(state?.totalBytes ?: 0L)
                    val files = state?.fileCount ?: 0
                    Text(
                        text = "已占用 $occupied（$files 个文件），退出后自动同步变动存档到原目录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    val conflicts = state?.conflicts.orEmpty()
                    if (conflicts.isNotEmpty()) {
                        Surface(
                            color = semantic.warningContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Icon(
                                        Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = semantic.onWarningContainer,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = "检测到 ${conflicts.size} 个存档在高速空间与原目录同时被改动，已保留双份，请选择保留哪一版。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = semantic.onWarningContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Button(
                                    onClick = { showConflictDialog = true },
                                    enabled = !isMaintenanceBusy,
                                    shape = MaterialTheme.shapes.small,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                ) {
                                    Text("处理存档冲突（${conflicts.size}）", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }

                    val skippedLarge = state?.skippedLargeFiles.orEmpty()
                    if (skippedLarge.isNotEmpty()) {
                        Surface(
                            color = semantic.infoContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "有 ${skippedLarge.size} 个超过 32 MB 的变动文件未自动回写：${skippedLarge.take(2).joinToString("、")}。「导出并释放」将先让您选定保存位置并回读校验，确认完整后才释放高速副本。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.onInfoContainer,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = { onRetrySync(true) },
                                        enabled = !isMaintenanceBusy,
                                        shape = MaterialTheme.shapes.small,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text("流式回写大档", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = onExportLargeAndRelease,
                                        enabled = !isMaintenanceBusy && conflicts.isEmpty(),
                                        shape = MaterialTheme.shapes.small,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text("导出并释放", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }

                    val syncErr = state?.lastSyncErrorZh
                    if (!syncErr.isNullOrBlank() && conflicts.isEmpty() && skippedLarge.isEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = syncErr,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onRetrySync(false) },
                            enabled = !isMaintenanceBusy,
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("立即同步", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { showReleaseDialog = true },
                            enabled = !isMaintenanceBusy,
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("释放空间", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }

    if (showReleaseDialog && state != null && state.isReady) {
        AlertDialog(
            onDismissRequest = { showReleaseDialog = false },
            title = { Text("释放《$workTitle》高速空间") },
            text = {
                Text(
                    text = "释放前会先将内部变动存档回写到原目录，确认完成后清除高速副本（可释放 ${
                        FastGameStorageManager.formatByteSizeZh(state.totalBytes)
                    }），原目录文件不会受影响。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showReleaseDialog = false
                        onRelease()
                    },
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("同步并释放", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showReleaseDialog = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    if (showConflictDialog && state != null && state.conflicts.isNotEmpty()) {
        FastSaveConflictDialog(
            workTitle = workTitle,
            conflicts = state.conflicts,
            onResolve = { relPath, keepInternal ->
                onResolveConflict(relPath, keepInternal)
                if (state.conflicts.size <= 1) {
                    showConflictDialog = false
                }
            },
            onDismiss = { showConflictDialog = false },
        )
    }

    if (showDiscardCorruptDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardCorruptDialog = false },
            title = { Text("确认丢弃异常副本") },
            text = {
                Text(
                    text = "将直接删除《$workTitle》已损坏的高速副本。如果其中仍有未回写的存档，请先点击「导出救援存档」妥善备份；原目录文件不受影响。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDiscardCorruptDialog = false
                        onDiscardCorruptCopy()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("确认丢弃", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardCorruptDialog = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }
}

@Composable
private fun FastSaveConflictDialog(
    workTitle: String,
    conflicts: List<FastSaveConflict>,
    onResolve: (relPath: String, keepInternal: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择保留的存档版本 · $workTitle") },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
            ) {
                items(conflicts, key = { it.relPath }) { conflict ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = conflict.relPath,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "高速空间版：${FastGameStorageManager.formatByteSizeZh(conflict.internalSizeBytes)} · ${formatConflictTime(conflict.internalMtimeMs)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "原目录版本：${FastGameStorageManager.formatByteSizeZh(conflict.externalSizeBytes)} · ${formatConflictTime(conflict.externalMtimeMs)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = { onResolve(conflict.relPath, true) },
                                    shape = MaterialTheme.shapes.small,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp),
                                ) {
                                    Text("保留高速版", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = { onResolve(conflict.relPath, false) },
                                    shape = MaterialTheme.shapes.small,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp),
                                ) {
                                    Text("保留原目录版", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("稍后处理", maxLines = 1, softWrap = false)
            }
        },
    )
}

private fun formatConflictTime(epochMs: Long): String {
    if (epochMs <= 0L) return "时间未知"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
}
