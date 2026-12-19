package io.github.caqingtgas.shioribox.ui.library

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val MAX_COVER_EDGE_PX = 512

data class GameArtwork(
    val bitmap: ImageBitmap,
    val isIconBadge: Boolean,
)

@Composable
fun rememberGameArtwork(
    gameDirPath: String,
    coverRelativePath: String?,
    extractedIconPath: String?,
): GameArtwork? {
    val context = LocalContext.current
    var artwork by remember(gameDirPath, coverRelativePath, extractedIconPath) {
        mutableStateOf<GameArtwork?>(null)
    }
    LaunchedEffect(gameDirPath, coverRelativePath, extractedIconPath) {
        artwork = withContext(Dispatchers.IO) {
            val coverBmp = decodeSafeBitmap(File(gameDirPath), coverRelativePath)
            if (coverBmp != null) {
                return@withContext GameArtwork(bitmap = coverBmp, isIconBadge = false)
            }
            val iconBmp = decodeSafeBitmap(context.filesDir, extractedIconPath)
            if (iconBmp != null) {
                return@withContext GameArtwork(bitmap = iconBmp, isIconBadge = true)
            }
            null
        }
    }
    return artwork
}

private fun decodeSafeBitmap(baseDir: File, relativePath: String?): ImageBitmap? {
    if (relativePath.isNullOrBlank()) return null
    return runCatching {
        val canonBase = baseDir.canonicalFile
        val file = File(canonBase, relativePath).canonicalFile
        if (!file.path.startsWith(canonBase.path + File.separator) || !file.isFile) {
            return@runCatching null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while ((bounds.outWidth / sample) > MAX_COVER_EDGE_PX ||
            (bounds.outHeight / sample) > MAX_COVER_EDGE_PX
        ) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(file.absolutePath, decodeOpts)?.asImageBitmap()
    }.getOrNull()
}

fun formatPlayTime(seconds: Long): String {
    if (seconds < 60L) return "尚未开始"
    val hours = seconds / 3600L
    val mins = (seconds % 3600L) / 60L
    return if (hours > 0) "${hours} 小时 ${mins} 分钟" else "${mins} 分钟"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameDetailPanel(
    group: GameWorkGroup,
    runtimeStatus: RuntimeInstallStatus,
    isMaintenanceBusy: Boolean = false,
    onSelectVariant: (GameEntryEntity) -> Unit,
    onScanMoreVariants: (File) -> Unit,
    onLaunch: (GameEntryEntity) -> Unit,
    onLocaleChange: (GameLocale) -> Unit,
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
    onDeleteGroup: (GameWorkGroup) -> Unit,
    onGoToRuntime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val game = group.activeEntry
    val artwork = rememberGameArtwork(
        gameDirPath = group.gameDirPath,
        coverRelativePath = group.coverRelativePath,
        extractedIconPath = game.extractedIconPath ?: group.extractedIconPath,
    )
    val hookDlls = remember(game.detectedHookDllsJson) { game.parsedHookDlls() }
    val disabledDlls = remember(game.disabledHookDllsJson) { game.parsedDisabledHookDlls() }
    var advancedExpanded by remember(game.id) { mutableStateOf(false) }
    var showDeleteDialog by remember(group.gameDirPath) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 封面与主信息头
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(176.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.52f),
                        ),
                    ),
                ),
        ) {
            if (artwork != null && !artwork.isIconBadge) {
                Image(
                    bitmap = artwork.bitmap,
                    contentDescription = group.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            }
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.12f),
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                            ),
                        ),
                    ),
            )
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (artwork != null && artwork.isIconBadge) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                        ),
                        shadowElevation = 4.dp,
                        modifier = Modifier.size(58.dp),
                    ) {
                        Image(
                            bitmap = artwork.bitmap,
                            contentDescription = group.title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(7.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = group.title,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        InfoBadge(game.engineDisplayName)
                        InfoBadge(
                            when (game.parsedArchitecture()) {
                                PeArchitecture.X86_32 -> "32 位"
                                PeArchitecture.X86_64 -> "64 位"
                                PeArchitecture.ARM64 -> "ARM64"
                                PeArchitecture.UNKNOWN -> "待识别"
                            },
                        )
                        Text(
                            text = formatPlayTime(group.totalPlayTimeSeconds),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // 主操作按钮组
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    if (isMaintenanceBusy || !runtimeStatus.isReadyToLaunch) onGoToRuntime()
                    else onLaunch(game)
                },
                enabled = !isMaintenanceBusy,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 46.dp),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = when {
                        isMaintenanceBusy -> "底座维护中"
                        runtimeStatus.isReadyToLaunch -> "开始阅读"
                        else -> "安装底座"
                    },
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = { onOpenSaves(game) },
                modifier = Modifier.heightIn(min = 46.dp),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(Icons.Rounded.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text("存档", maxLines = 1, softWrap = false)
            }
            IconButton(
                onClick = { onRescan(game) },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = "重新体检")
            }
            IconButton(
                onClick = {
                    if (group.variants.size > 1) {
                        showDeleteDialog = true
                    } else {
                        onDeleteGroup(group)
                    }
                },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Rounded.DeleteOutline,
                    contentDescription = "从书架移除",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }

        // 同目录多启动项切换卡（原版 / 汉化版独立记忆设置）
        ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (group.variants.size > 1) "启动版本（独立设置）" else "启动程序",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    TextButton(
                        onClick = { onScanMoreVariants(File(group.gameDirPath)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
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

        if (game.requiresVcRedist) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = "检测到依赖 VC++ 运行库；若启动报缺 MSVCP140，可在底座页打开微软官网链接下载安装包并在容器内运行。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }

        // 文字与区域编码
        ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("文字编码与区域", style = MaterialTheme.typography.titleMedium)
                val currentLocale = game.parsedLocale()
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        GameLocale.AUTO to "自动 (${game.parsedRecommendedLocale().displayNameZh.substringBefore(" ")})",
                        GameLocale.ZH_CN to "简体中文",
                        GameLocale.JA_JP to "日区",
                        GameLocale.ZH_TW to "繁体中文",
                        GameLocale.EN_US to "西文",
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

        // 小窗自动等比满屏
        ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("小窗自动等比满屏", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "自动按原始宽高比居中放大 640×480 等老游戏窗口，不拉伸变形；游玩中也可在悬浮胶囊一键切回原窗。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = game.autoFitWindow,
                    onCheckedChange = onAutoFitWindowChange,
                )
            }
        }

        // 片头视频保护
        ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("片头视频安全模式", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "遇片头 OP 黑屏或卡死时开启，临时停用 Wine 媒体解码后端以跳过播放崩溃，不改动游戏原文件。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = game.videoSafeMode,
                    onCheckedChange = onVideoSafeModeChange,
                )
            }
        }

        // 标准 Wine 虚拟光驱映射（兼容检测光驱盘符的早期本地光盘版视觉小说）
        ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("映射为虚拟光驱（E:）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "按标准 Wine 光驱盘符挂载当前游戏目录；遇到老游戏弹窗提示“没有光驱”时开启，不涉及任何破解逻辑。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = game.mountVirtualCdRom,
                    onCheckedChange = onMountVirtualCdRomChange,
                )
            }
        }

        // 自动识别的外挂补丁 DLL
        if (hookDlls.isNotEmpty()) {
            ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.AutoFixHigh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text("同目录外挂补丁（自动覆盖）", style = MaterialTheme.typography.titleMedium)
                    }
                    hookDlls.forEach { dll ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(dll.fileName, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = dll.reasonZh,
                                    style = MaterialTheme.typography.bodyMedium,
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
                                    contentDescription = "核心系统保护已拦截",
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

        // 折叠高级兼容选项
        ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { advancedExpanded = !advancedExpanded }
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("高级兼容选项", style = MaterialTheme.typography.titleMedium)
                    Icon(
                        imageVector = if (advancedExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                    )
                }
                AnimatedVisibility(visible = advancedExpanded) {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HorizontalDivider()
                        Text("图形渲染后端", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RendererBackend.entries.forEach { backend ->
                                val installed = when (backend) {
                                    RendererBackend.WINED3D -> true
                                    RendererBackend.CNC_DDRAW -> runtimeStatus.cncDdrawInstalled
                                    RendererBackend.DXVK_SAREK -> runtimeStatus.dxvkSarekInstalled
                                    RendererBackend.DXVK_MODERN -> runtimeStatus.dxvkModernInstalled
                                }
                                val label = if (installed) backend.displayNameZh else "${backend.displayNameZh} (未安装)"
                                FilterChip(
                                    selected = game.parsedRenderer() == backend,
                                    enabled = installed || game.parsedRenderer() == backend,
                                    onClick = { onRendererChange(backend) },
                                    label = { Text(label) },
                                )
                            }
                        }

                        Text("骁龙 Vulkan 驱动", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            VulkanDriverMode.entries.forEach { drv ->
                                val supportedNow = drv != VulkanDriverMode.TURNIP
                                val label = if (supportedNow) drv.displayNameZh else "${drv.displayNameZh} (后续版本)"
                                FilterChip(
                                    selected = game.parsedVulkanDriver() == drv,
                                    enabled = supportedNow,
                                    onClick = { onVulkanDriverChange(drv) },
                                    label = { Text(label) },
                                )
                            }
                        }

                        Text("兼容层运行时", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WineRuntimeMode.entries.forEach { mode ->
                                val installed = when (mode) {
                                    WineRuntimeMode.WOW64_BOX64 -> true
                                    WineRuntimeMode.ARM64EC_FEX -> runtimeStatus.arm64EcInstalled
                                }
                                val label = if (installed) mode.displayNameZh else "${mode.displayNameZh} (未安装)"
                                FilterChip(
                                    selected = game.parsedWineRuntime() == mode,
                                    enabled = installed || game.parsedWineRuntime() == mode,
                                    onClick = { onWineRuntimeChange(mode) },
                                    label = { Text(label) },
                                )
                            }
                        }

                        Text("转译稳定档位", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TranslatorPreset.entries.forEach { preset ->
                                FilterChip(
                                    selected = game.parsedTranslatorPreset() == preset,
                                    onClick = { onTranslatorPresetChange(preset) },
                                    label = { Text(preset.displayNameZh) },
                                )
                            }
                        }

                        Text("画布分辨率", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("800x600", "1280x720", "1280x800", "1600x900", "1920x1080").forEach { res ->
                                FilterChip(
                                    selected = game.resolution == res,
                                    onClick = { onResolutionChange(res) },
                                    label = { Text(res) },
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text("模拟虚拟桌面", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = "老游戏窗口错位或弹不出独立窗口时开启",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = game.virtualDesktop,
                                onCheckedChange = onVirtualDesktopChange,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("从书架移除《${group.title}》") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "当前作品包含 ${group.variants.size} 个启动项。移除仅清除书架记录，不会删除手机上的本地游戏文件。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(
                        onClick = {
                            showDeleteDialog = false
                            onDeleteVariant(game)
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("仅移除当前启动项（${game.displayVariantTitle()}）", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = {
                            showDeleteDialog = false
                            onDeleteGroup(group)
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "移除整部作品（共 ${group.variants.size} 项）",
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

@Composable
fun InfoBadge(text: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
