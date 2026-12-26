package io.github.caqingtgas.shioribox.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.ui.SaveDialogState
import io.github.caqingtgas.shioribox.ui.SaveSourceKind
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun saveRootLabel(type: SaveRootType): String = when (type) {
    SaveRootType.GAME_DIR -> "游戏目录内"
    SaveRootType.APPDATA_ROAMING -> "AppData / Roaming"
    SaveRootType.APPDATA_LOCAL -> "AppData / Local"
    SaveRootType.APPDATA_LOCALLOW -> "AppData / LocalLow"
    SaveRootType.DOCUMENTS -> "我的文档 (Documents)"
    SaveRootType.SAVED_GAMES -> "保存的游戏 (Saved Games)"
    SaveRootType.WEBVIEW_DATA -> "网页作品存档"
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1048576.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

private fun formatModifiedTime(epochMs: Long): String {
    if (epochMs <= 0L) return "时间未知"
    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    return fmt.format(Date(epochMs))
}

@Composable
fun SaveManagerDialog(
    state: SaveDialogState,
    onDismiss: () -> Unit,
    onExport: () -> Unit,
    onImportPick: () -> Unit,
) {
    val totalFiles = state.locations.sumOf { it.fileCount }
    val totalBytes = state.locations.sumOf { it.totalBytes }
    val latestModified = state.locations.maxOfOrNull { it.lastModifiedMs } ?: 0L
    val semantic = ShioriTheme.semanticColors
    val isCorrupt = state.sourceKind == SaveSourceKind.CORRUPT_FAST_COPY
    val isUnavailable = state.sourceKind == SaveSourceKind.UNAVAILABLE
    val isBlocked = isCorrupt || isUnavailable

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("跨设备存档管家 · ${state.game.title}") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "打包为标准 .vnsave.zip 即可在手机与安卓平板间无缝同步进度；同目录原版与汉化版共享此作品存档视图。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!state.isBusy && !isBlocked) {
                    val isFast = state.sourceKind == SaveSourceKind.FAST_INTERNAL
                    Surface(
                        color = if (isFast) semantic.infoContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (isFast) Icons.Rounded.Bolt else Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = if (isFast) semantic.onInfoContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = if (isFast) {
                                    "当前读取来源：高速空间最新进度"
                                } else {
                                    "当前读取来源：原外部目录"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isFast) semantic.onInfoContainer else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                if (state.isBusy) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("正在扫描与处理存档…")
                    }
                } else if (isBlocked) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(20.dp),
                            )
                            Column(
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = if (isCorrupt) "高速空间副本损坏，已暂停存档操作" else "暂无法读取存档来源",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Text(
                                    text = state.sourceErrorZh
                                        ?: "请返回作品详情页「高速空间」使用「导出救援存档」保留进度后再处理异常副本。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                } else if (state.locations.isEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "暂未发现已有存档文件；您仍可直接导入从另一台设备导出的 .vnsave.zip。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "已定位 ${state.locations.size} 处存档 · 共 $totalFiles 个文件 · ${formatBytes(totalBytes)} · 最近更新 ${formatModifiedTime(latestModified)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                    ) {
                        items(state.locations) { loc ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "${saveRootLabel(loc.rootType)} · ${loc.relativePath}",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                    Text(
                                        text = "${loc.fileCount} 个文件 · ${formatBytes(loc.totalBytes)} · 更新于 ${formatModifiedTime(loc.lastModifiedMs)}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "导入新存档包前，系统会自动备份将被覆盖的既有存档，并校验文件完整性与路径安全。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = onExport,
                        enabled = !state.isBusy && !isBlocked && state.locations.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("导出备份", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onImportPick,
                        enabled = !state.isBusy && !isBlocked,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("导入恢复", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}
