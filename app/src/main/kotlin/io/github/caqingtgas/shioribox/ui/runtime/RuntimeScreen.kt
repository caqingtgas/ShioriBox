package io.github.caqingtgas.shioribox.ui.runtime

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.RuntimeProgress

@Composable
fun RuntimeScreen(
    status: RuntimeInstallStatus,
    progress: RuntimeProgress?,
    catalog: List<RuntimeComponentSpec>,
    gpuRenderer: String,
    onInstallRequiredOnline: () -> Unit,
    onInstallSingleOnline: (RuntimeComponentSpec) -> Unit,
    onReinitializePrefix: () -> Unit,
    onImportLocalPack: () -> Unit,
    onOpenOfficialVcRedist: () -> Unit,
    onClearUserDirectX9: () -> Unit,
    isBusy: Boolean = progress != null,
    modifier: Modifier = Modifier,
) {
    val needsPrefixOnly = status.missingRequiredIds.isEmpty() && !status.prefixInitialized
    val busy = isBusy || progress != null
    var showClearDx9Confirm by remember { mutableStateOf(false) }
    var pendingDx9DownloadSpec by remember { mutableStateOf<RuntimeComponentSpec?>(null) }

    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "AVG 黄金底座",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "管理 Wine、Box64、CJK 字体与图形渲染组件",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 总览卡片
        item {
            ElevatedCard(shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (status.isReadyToLaunch) {
                                Icons.Rounded.CheckCircle
                            } else {
                                Icons.Rounded.CloudDownload
                            },
                            contentDescription = null,
                            tint = if (status.isReadyToLaunch) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            },
                        )
                        Column {
                            Text(
                                text = when {
                                    status.isReadyToLaunch -> "核心运行底座已就绪"
                                    needsPrefixOnly -> "组件已就位，待初始化 Wine 容器"
                                    else -> "尚缺 ${status.missingRequiredIds.size} 项必需核心组件"
                                },
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = buildString {
                                    append("当前设备图形硬件：$gpuRenderer")
                                    if (status.unverifiedCustomIds.isNotEmpty()) {
                                        append(" · 含 ${status.unverifiedCustomIds.size} 项本地自定义包")
                                    }
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (progress != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "${progress.stageZh} (${progress.percent}%)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            LinearProgressIndicator(
                                progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = if (needsPrefixOnly) onReinitializePrefix else onInstallRequiredOnline,
                            enabled = !busy && !status.isReadyToLaunch,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = when {
                                    status.isReadyToLaunch -> "底座已就绪"
                                    needsPrefixOnly -> "初始化容器"
                                    else -> "在线拉取"
                                },
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = onImportLocalPack,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "导入离线包",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Text(
                        text = "在线拉取与合并离线包 (.shioripack) 均强制校验固定 SHA-256 摘要；单个本地组件包与 DirectX 9.0c (.exe / .cab / .zip / .dll) 均可通过「导入离线包」导入；升级本体 APK 不丢底座与存档。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 合规官方 VC++ 运行库向导
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("微软官方 VC++ 运行库（按需）", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "绝大多数作品可直接使用开源 Wine 内置库；若少数作品提示缺 MSVCP140，可前往微软官网下载安装包并在容器内运行。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = onOpenOfficialVcRedist,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("官方直链", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 组件清单
        items(catalog, key = { it.id }) { spec ->
            val isDirectX9 = spec.type == RuntimeComponentType.DIRECTX9
            val installed = spec.id in status.installedIds
            val isCustomLocal = spec.id in status.unverifiedCustomIds
            val sizeMb = "%.1f MB".format(spec.approxSizeBytes / 1048576.0)
            val triggerOnlineInstall = {
                if (isDirectX9) {
                    pendingDx9DownloadSpec = spec
                } else {
                    onInstallSingleOnline(spec)
                }
            }
            ElevatedCard(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (installed) {
                                    Icons.Rounded.CheckCircle
                                } else {
                                    Icons.Rounded.RadioButtonUnchecked
                                },
                                contentDescription = null,
                                tint = if (installed) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = spec.displayNameZh,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        append("v${spec.version} · 约 $sizeMb · ${spec.licenseSpdx}")
                                        if (spec.requiredForMvp) append(" · 必需") else append(" · 可选")
                                        if (isCustomLocal) append(" · 本地自定义")
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (isDirectX9 && installed && status.userDirectX9FileCount > 0) {
                                    val detailText = if (status.userDirectX9Dlls.isNotEmpty()) {
                                        "已装 ${status.userDirectX9Dlls.size} 种组件（${status.userDirectX9FileCount} 文件）：${formatDirectX9PreviewNames(status.userDirectX9Dlls, maxItems = 3)}"
                                    } else {
                                        "已装 ${status.userDirectX9FileCount} 个原生文件"
                                    }
                                    Text(
                                        text = detailText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (!installed) {
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = triggerOnlineInstall,
                                enabled = !busy,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("下载", maxLines = 1, softWrap = false)
                            }
                        } else if (!isDirectX9) {
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = triggerOnlineInstall,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = if (isCustomLocal) "换官方版" else "重装",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }

                    if (isDirectX9 && installed) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { showClearDx9Confirm = true },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "恢复内置",
                                    color = if (!busy) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                onClick = triggerOnlineInstall,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = if (isCustomLocal) "换官方版" else "重装",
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

        item { Spacer(Modifier.height(12.dp)) }
    }

    val confirmDx9Spec = pendingDx9DownloadSpec
    if (confirmDx9Spec != null) {
        val sizeMb = "%.1f MB".format(confirmDx9Spec.approxSizeBytes / 1048576.0)
        AlertDialog(
            onDismissRequest = { pendingDx9DownloadSpec = null },
            title = { Text("下载安装 Microsoft DirectX 9.0c") },
            text = {
                Text(
                    text = "将由本机直连微软官方地址下载 directx_Jun2010_redist.exe（约 $sizeMb），强制校验固定 SHA-256 后被动提取 d3dx9 / d3dcompiler 组件，安装完成后自动清理临时安装包。使用须遵循微软软件许可条款。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDx9DownloadSpec = null
                        onInstallSingleOnline(confirmDx9Spec)
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = "确认下载",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDx9DownloadSpec = null }) {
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

    if (showClearDx9Confirm) {
        val fileCountLabel = if (status.userDirectX9FileCount > 0) {
            "${status.userDirectX9FileCount} 个"
        } else {
            "所有"
        }
        AlertDialog(
            onDismissRequest = { showClearDx9Confirm = false },
            title = { Text("恢复 Wine 内置 DirectX 库") },
            text = {
                Text(
                    text = "将清除已安装的 $fileCountLabel DirectX 9.0c 原生文件，并恢复使用 Wine 内置实现。需要时可随时在组件清单重新下载。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearDx9Confirm = false
                        onClearUserDirectX9()
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = "确认恢复",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDx9Confirm = false }) {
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
}

private fun formatDirectX9PreviewNames(dllNames: List<String>, maxItems: Int = 4): String {
    if (dllNames.isEmpty()) return ""
    val shown = dllNames.take(maxItems).joinToString("、")
    return if (dllNames.size > maxItems) "$shown…" else shown
}
