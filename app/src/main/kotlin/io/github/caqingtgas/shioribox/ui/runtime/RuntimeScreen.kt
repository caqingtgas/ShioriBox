package io.github.caqingtgas.shioribox.ui.runtime

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.RuntimeProgress
import io.github.caqingtgas.shioribox.ui.RuntimeBatchProgress
import io.github.caqingtgas.shioribox.ui.library.InfoBadge
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme

@Composable
fun RuntimeScreen(
    status: RuntimeInstallStatus,
    progress: RuntimeProgress?,
    batchProgress: RuntimeBatchProgress? = null,
    catalog: List<RuntimeComponentSpec>,
    gpuRenderer: String,
    onInstallPrimaryEngine: () -> Unit,
    onInstallBackupWow64: () -> Unit = {},
    onUpgradeOutdated: () -> Unit = onInstallPrimaryEngine,
    onCancelDownload: () -> Unit = {},
    onInstallSingleOnline: (RuntimeComponentSpec) -> Unit,
    onReinitializePrefix: () -> Unit,
    onImportLocalPack: () -> Unit,
    onOpenOfficialVcRedist: () -> Unit,
    onClearUserDirectX9: () -> Unit,
    hotfixRulesVersion: Long? = null,
    hotfixRulesBundle: HotfixRulesBundle? = null,
    isBusy: Boolean = progress != null || batchProgress != null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val semantic = ShioriTheme.semanticColors
    val needsInitOnly = status.missingRequiredIds.isEmpty() && !status.prefixInitialized
    val busy = isBusy || progress != null || batchProgress != null
    val turnipSpec = remember(catalog) { catalog.firstOrNull { it.type == RuntimeComponentType.TURNIP } }
    val dx9Spec = remember(catalog) { catalog.firstOrNull { it.type == RuntimeComponentType.DIRECTX9 } }
    val installedCount = remember(catalog, status.installedIds) {
        catalog.count { it.id in status.installedIds }
    }
    val outdatedSpecs = remember(catalog, status.outdatedIds) {
        catalog.filter { it.id in status.outdatedIds }
    }
    val hasOutdated = outdatedSpecs.isNotEmpty()

    var componentsExpanded by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }
    var showClearDx9Confirm by remember { mutableStateOf(false) }
    var pendingDx9DownloadSpec by remember { mutableStateOf<RuntimeComponentSpec?>(null) }

    val noticesText = remember(showLicensesDialog, hotfixRulesVersion) {
        if (!showLicensesDialog) ""
        else {
            val base = runCatching {
                context.assets.open("THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() }
            }.getOrElse {
                "ShioriBox (MIT License). Full third-party notices are available in THIRD_PARTY_NOTICES.md."
            }
            val appendix = RuntimeCatalog.buildHotfixNoticesAppendix(hotfixRulesBundle)
            if (appendix.isBlank()) base else "$base\n\n$appendix"
        }
    }

    val cardModifier = Modifier
        .widthIn(max = 760.dp)
        .fillMaxWidth()

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Column(
                modifier = cardModifier,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "运行底座",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = "管理本地作品的运行引擎、多语言字体与可选加速扩展",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 双引擎总览与一键配置卡片
        item {
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = when {
                                hasOutdated -> Icons.Rounded.SystemUpdateAlt
                                status.isReadyToLaunch -> Icons.Rounded.CheckCircle
                                else -> Icons.Rounded.CloudDownload
                            },
                            contentDescription = null,
                            tint = when {
                                hasOutdated -> semantic.warning
                                status.isReadyToLaunch -> semantic.success
                                else -> MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(24.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    status.isReadyToLaunch && hasOutdated -> "运行底座已就绪 · 有 ${outdatedSpecs.size} 项可升级"
                                    status.isReadyToLaunch -> "运行底座已就绪"
                                    hasOutdated -> "检测到 ${outdatedSpecs.size} 项旧版组件需升级"
                                    needsInitOnly -> "组件已就位，待初始化模板"
                                    else -> "尚未完成运行环境安装"
                                },
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "图形芯片：$gpuRenderer",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (hasOutdated) {
                        val preview = outdatedSpecs.take(2).joinToString("、") { friendlyOutdatedComponentName(it) }
                        val moreSuffix = if (outdatedSpecs.size > 2) " 等 ${outdatedSpecs.size} 项" else ""
                        Surface(
                            color = semantic.warningContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = semantic.onWarningContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "发现旧版运行组件（$preview$moreSuffix），点击下方按钮即可一键升级。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.onWarningContainer,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    // 双引擎状态行（主力引擎 + 按需备用引擎）
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            EngineStackStatusRow(
                                title = "主力现代引擎",
                                subtitle = "默认推荐，覆盖现代与绝大多数视觉小说",
                                ready = status.hasArm64EcStack && status.openSourceFontsReady,
                                busy = busy,
                                actionLabel = "安装主力",
                                onAction = onInstallPrimaryEngine,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            EngineStackStatusRow(
                                title = "备用兼容引擎",
                                subtitle = "面向早期经典 32 位作品，按需一键补装",
                                ready = status.hasWow64Stack,
                                busy = busy,
                                actionLabel = "一键补装",
                                onAction = onInstallBackupWow64,
                            )
                        }
                    }

                    // 总体下载进度卡（X / Y MB + 当前阶段 + 真实取消按钮）
                    if (batchProgress != null || progress != null) {
                        val stageText = batchProgress?.stageZh ?: progress?.stageZh.orEmpty()
                        val pct = batchProgress?.overallPercent ?: progress?.percent ?: 0
                        val hasByteTotals = (batchProgress?.totalBytes ?: 0L) > 0L
                        val canCancel = batchProgress?.canCancel == true

                        Surface(
                            color = semantic.infoContainer.copy(alpha = 0.72f),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stageText,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = semantic.onInfoContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    )
                                    Text(
                                        text = "$pct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = semantic.onInfoContainer,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { (pct / 100f).coerceIn(0f, 1f) },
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
                                    val detailText = buildString {
                                        if (hasByteTotals && batchProgress != null) {
                                            append(FastGameStorageManager.formatByteSizeZh(batchProgress.downloadedBytes))
                                            append(" / ")
                                            append(FastGameStorageManager.formatByteSizeZh(batchProgress.totalBytes))
                                        }
                                        if (batchProgress != null && batchProgress.totalCount > 1) {
                                            if (isNotEmpty()) append(" · ")
                                            append("第 ${(batchProgress.completedCount + 1).coerceAtMost(batchProgress.totalCount)}/${batchProgress.totalCount} 项")
                                        }
                                    }
                                    Text(
                                        text = detailText.ifEmpty { "正在准备中…" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = semantic.onInfoContainer.copy(alpha = 0.9f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (canCancel) {
                                        TextButton(
                                            onClick = onCancelDownload,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("取消下载", maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 主操作按钮组（在线安装/升级 + 离线 .shioripack 导入）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = when {
                                status.isReadyToLaunch && hasOutdated -> onUpgradeOutdated
                                needsInitOnly && !hasOutdated -> onReinitializePrefix
                                else -> onInstallPrimaryEngine
                            },
                            enabled = !busy && (!status.isReadyToLaunch || hasOutdated),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(
                                imageVector = if (hasOutdated) Icons.Rounded.SystemUpdateAlt else Icons.Rounded.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = when {
                                    status.isReadyToLaunch && hasOutdated -> "一键升级"
                                    hasOutdated -> "补齐升级"
                                    status.isReadyToLaunch -> "底座已就绪"
                                    needsInitOnly -> "初始化环境"
                                    else -> "一键在线安装"
                                },
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = onImportLocalPack,
                            enabled = !busy,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.medium,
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
                }
            }
        }

        // 开源 Turnip 扩展卡
        if (turnipSpec != null) {
            item {
                val installed = status.turnipInstalled
                val outdated = turnipSpec.id in status.outdatedIds
                val sizeMb = "%.1f MB".format(turnipSpec.approxSizeBytes / 1048576.0)
                ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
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
                                    imageVector = Icons.Rounded.Speed,
                                    contentDescription = null,
                                    tint = when {
                                        outdated -> semantic.warning
                                        installed -> semantic.success
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = "开源 Turnip 图形加速驱动",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            InfoBadge(
                                text = when {
                                    outdated -> "待升级 · $sizeMb"
                                    installed -> "已安装"
                                    else -> "可选 · $sizeMb"
                                },
                                containerColor = when {
                                    outdated -> semantic.warningContainer
                                    installed -> semantic.successContainer
                                    else -> semantic.badgeSurface
                                },
                                contentColor = when {
                                    outdated -> semantic.onWarningContainer
                                    installed -> semantic.onSuccessContainer
                                    else -> semantic.onBadgeSurface
                                },
                            )
                        }
                        Text(
                            text = "面向主流骁龙设备的开源图形驱动，可在作品详情「专业微调」中开启以进一步提升流畅度。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            if (installed && !outdated) {
                                OutlinedButton(
                                    onClick = { onInstallSingleOnline(turnipSpec) },
                                    enabled = !busy,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("重新安装", maxLines = 1, softWrap = false)
                                }
                            } else {
                                Button(
                                    onClick = { onInstallSingleOnline(turnipSpec) },
                                    enabled = !busy,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Icon(
                                        imageVector = if (outdated) Icons.Rounded.SystemUpdateAlt else Icons.Rounded.Bolt,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(if (outdated) "立即升级" else "下载安装", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
        }

        // DirectX 9.0c 扩展卡
        if (dx9Spec != null) {
            item {
                val installed = dx9Spec.id in status.installedIds
                val isCustomLocal = dx9Spec.id in status.unverifiedCustomIds
                val sizeMb = "%.1f MB".format(dx9Spec.approxSizeBytes / 1048576.0)
                ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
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
                                    imageVector = Icons.Rounded.Memory,
                                    contentDescription = null,
                                    tint = if (installed) semantic.success else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = "DirectX 9.0c 兼容扩展",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            InfoBadge(
                                text = if (installed) "已装 ${status.userDirectX9FileCount} 项" else "按需 · $sizeMb",
                                containerColor = if (installed) semantic.successContainer else semantic.badgeSurface,
                                contentColor = if (installed) semantic.onSuccessContainer else semantic.onBadgeSurface,
                            )
                        }
                        Text(
                            text = "部分早期 3D 或特效作品提示缺少 D3DX9 组件时按需安装，将直连微软官方地址获取并本地提取。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (installed) {
                                TextButton(
                                    onClick = { showClearDx9Confirm = true },
                                    enabled = !busy,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(
                                        text = "恢复内置",
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { pendingDx9DownloadSpec = dx9Spec },
                                    enabled = !busy,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(if (isCustomLocal) "换官方版" else "重新安装", maxLines = 1, softWrap = false)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { pendingDx9DownloadSpec = dx9Spec },
                                    enabled = !busy && status.isReadyToLaunch,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("直连官方下载", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 微软官方运行库向导
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large,
                modifier = cardModifier,
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("微软官方 VC++ 运行库（按需）", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "少数作品提示缺运行库时可前往官网获取安装包",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = onOpenOfficialVcRedist,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("官方链接", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 默认折叠的 19 项组件清单与开源归属
        item {
            ElevatedCard(shape = MaterialTheme.shapes.large, modifier = cardModifier) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 54.dp)
                            .clickable { componentsExpanded = !componentsExpanded }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "全部组件清单与开源归属",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = buildString {
                                    append("已安装 $installedCount / ${catalog.size} 项")
                                    if (hasOutdated) append(" · ${outdatedSpecs.size} 项待升级")
                                    append(" · 展开查看各组件版本、许可与单独重装")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = if (componentsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (componentsExpanded) "收起清单" else "展开清单",
                        )
                    }

                    AnimatedVisibility(visible = componentsExpanded) {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HorizontalDivider()
                            OutlinedButton(
                                onClick = { showLicensesDialog = true },
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Rounded.Gavel, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("查看开源归属与许可全文", maxLines = 1, softWrap = false)
                            }

                            catalog.forEach { spec ->
                                val isDirectX9 = spec.type == RuntimeComponentType.DIRECTX9
                                val installed = spec.id in status.installedIds
                                val isOutdated = spec.id in status.outdatedIds
                                val isCustomLocal = spec.id in status.unverifiedCustomIds
                                val sizeMb = "%.1f MB".format(spec.approxSizeBytes / 1048576.0)
                                val triggerOnlineInstall = {
                                    if (isDirectX9) pendingDx9DownloadSpec = spec
                                    else onInstallSingleOnline(spec)
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Row(
                                            modifier = Modifier.weight(1f),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                imageVector = when {
                                                    isOutdated -> Icons.Rounded.SystemUpdateAlt
                                                    installed -> Icons.Rounded.CheckCircle
                                                    else -> Icons.Rounded.RadioButtonUnchecked
                                                },
                                                contentDescription = null,
                                                tint = when {
                                                    isOutdated -> semantic.warning
                                                    installed -> semantic.success
                                                    else -> MaterialTheme.colorScheme.outline
                                                },
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(
                                                    text = spec.displayNameZh,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = buildString {
                                                        append("v${spec.version} · $sizeMb · ${spec.licenseSpdx}")
                                                        if (spec.requiredForMvp) append(" · 必装") else append(" · 可选")
                                                        if (isOutdated) append(" · 旧版待升级")
                                                        if (isCustomLocal) append(" · 本地自定义")
                                                    },
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = if (isOutdated) semantic.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        TextButton(
                                            onClick = triggerOnlineInstall,
                                            enabled = !busy,
                                            modifier = Modifier.heightIn(min = 44.dp),
                                        ) {
                                            Text(
                                                text = when {
                                                    isOutdated -> "升级"
                                                    installed -> "重装"
                                                    else -> "下载"
                                                },
                                                maxLines = 1,
                                                softWrap = false,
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

    val confirmDx9Spec = pendingDx9DownloadSpec
    if (confirmDx9Spec != null) {
        val sizeMb = "%.1f MB".format(confirmDx9Spec.approxSizeBytes / 1048576.0)
        AlertDialog(
            onDismissRequest = { pendingDx9DownloadSpec = null },
            title = { Text("下载安装 Microsoft DirectX 9.0c") },
            text = {
                Text(
                    text = "将由本机直连微软官方地址下载安装包（约 $sizeMb），完成完整性校验后被动提取所需图形组件并自动清理临时文件。使用须遵循微软软件许可条款。",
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
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("确认下载", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDx9DownloadSpec = null }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    if (showClearDx9Confirm) {
        AlertDialog(
            onDismissRequest = { showClearDx9Confirm = false },
            title = { Text("恢复内置图形兼容库") },
            text = {
                Text(
                    text = "将清除已安装的外部 DirectX 9.0c 组件文件，并恢复使用系统内置实现。需要时可随时重新下载。",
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
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("确认恢复", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDx9Confirm = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }
}

@Composable
private fun EngineStackStatusRow(
    title: String,
    subtitle: String,
    ready: Boolean,
    busy: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val semantic = ShioriTheme.semanticColors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (ready) {
            InfoBadge(
                text = "已就绪",
                containerColor = semantic.successContainer,
                contentColor = semantic.onSuccessContainer,
            )
        } else {
            OutlinedButton(
                onClick = onAction,
                enabled = !busy,
                shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(actionLabel, maxLines = 1, softWrap = false)
            }
        }
    }
}

private fun friendlyOutdatedComponentName(spec: RuntimeComponentSpec): String = when (spec.type) {
    RuntimeComponentType.GRAPHICS_WRAPPER -> "Vulkan 图形桥接层"
    RuntimeComponentType.TURNIP -> "开源 Turnip 图形驱动"
    RuntimeComponentType.DXVK -> "3D 图形加速组件"
    RuntimeComponentType.CNC_DDRAW -> "经典 2D 兼容组件"
    RuntimeComponentType.WINE_PROTON -> "核心运行引擎"
    RuntimeComponentType.FEXCORE, RuntimeComponentType.BOX64, RuntimeComponentType.WOWBOX64 -> "指令兼容转译库"
    RuntimeComponentType.FONT_CJK -> "多语言字体包"
    RuntimeComponentType.LAV_FILTERS -> "视频解码组件"
    RuntimeComponentType.IMAGEFS -> "基础运行底座"
    RuntimeComponentType.DIRECTX9 -> "DirectX 9.0c 兼容扩展"
}
