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
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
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
    fastStorageState: FastGameStorageState? = null,
    isMaintenanceBusy: Boolean = false,
    onSelectVariant: (GameEntryEntity) -> Unit,
    onScanMoreVariants: (File) -> Unit,
    onLaunch: (GameEntryEntity) -> Unit,
    onImportFastStorage: () -> Unit = {},
    onCancelFastStorageImport: () -> Unit = {},
    onReleaseFastStorage: () -> Unit = {},
    onRetrySyncFastStorage: () -> Unit = {},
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
    onDeleteGroup: (GameWorkGroup, Boolean) -> Unit,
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
    var showReleaseFastDialog by remember(group.gameDirPath) { mutableStateOf(false) }
    val isFastBusy = fastStorageState?.isBusy == true
    val isFastReady = fastStorageState?.isReady == true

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
                enabled = !isMaintenanceBusy && !isFastBusy,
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
                        isFastBusy -> "高速存储处理中"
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
                enabled = !isFastBusy,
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
                    if (group.variants.size > 1 || isFastReady) {
                        showDeleteDialog = true
                    } else {
                        onDeleteGroup(group, false)
                    }
                },
                enabled = !isFastBusy,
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

        // 高速存储卡（工作组级应用内部原生存储，消除 Android 16 外部存储 FUSE 卡顿）
        FastStorageCard(
            state = fastStorageState,
            isMaintenanceBusy = isMaintenanceBusy,
            onImport = onImportFastStorage,
            onCancelImport = onCancelFastStorageImport,
            onRequestRelease = { showReleaseFastDialog = true },
            onRetrySync = onRetrySyncFastStorage,
        )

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

    if (showReleaseFastDialog && fastStorageState != null && fastStorageState.isReady) {
        AlertDialog(
            onDismissRequest = { showReleaseFastDialog = false },
            title = { Text("释放《${group.title}》内部高速空间") },
            text = {
                Text(
                    text = "释放前会先将内部变动存档回写至原外部目录，确认成功后删除内部副本（可释放 ${
                        FastGameStorageManager.formatByteSizeZh(fastStorageState.totalBytes)
                    }），原外部游戏文件不受影响。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showReleaseFastDialog = false
                        onReleaseFastStorage()
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("回写并释放", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showReleaseFastDialog = false }) {
                    Text("取消", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("从书架移除《${group.title}》") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = buildString {
                            if (group.variants.size > 1) {
                                append("当前作品包含 ${group.variants.size} 个启动项。")
                            }
                            if (fastStorageState != null && fastStorageState.isReady) {
                                append(
                                    "该作品已占用 ${FastGameStorageManager.formatByteSizeZh(fastStorageState.totalBytes)} 内部高速空间，移除整部作品时会先回写变动存档并释放内部副本；原外部目录文件不会被删除。",
                                )
                            } else {
                                append("移除仅清除书架记录，不会删除手机上的本地游戏文件。")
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
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("仅移除当前启动项（${game.displayVariantTitle()}）", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            showDeleteDialog = false
                            onDeleteGroup(group, isFastReady)
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = when {
                                isFastReady && group.variants.size > 1 ->
                                    "移除整部作品并回写释放内部空间"
                                isFastReady ->
                                    "移除作品并回写释放内部空间"
                                else ->
                                    "移除整部作品（共 ${group.variants.size} 项）"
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

@Composable
private fun FastStorageCard(
    state: FastGameStorageState?,
    isMaintenanceBusy: Boolean,
    onImport: () -> Unit,
    onCancelImport: () -> Unit,
    onRequestRelease: () -> Unit,
    onRetrySync: () -> Unit,
) {
    val phase = state?.phase ?: FastGameCopyPhase.NOT_IMPORTED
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                ) {
                    Icon(
                        imageVector = if (phase == FastGameCopyPhase.READY) Icons.Rounded.Bolt else Icons.Rounded.Storage,
                        contentDescription = null,
                        tint = if (phase == FastGameCopyPhase.READY) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "高速存储",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val badgeText = when (phase) {
                    FastGameCopyPhase.NOT_IMPORTED -> "外部存储"
                    FastGameCopyPhase.COPYING -> "导入中 ${state?.progress?.percent ?: 0}%"
                    FastGameCopyPhase.READY -> "内部高速"
                    FastGameCopyPhase.SYNCING -> "同步存档"
                    FastGameCopyPhase.RELEASING -> "释放中"
                    FastGameCopyPhase.CORRUPT -> "清单异常"
                }
                if (phase == FastGameCopyPhase.READY) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else {
                    InfoBadge(badgeText)
                }
            }

            when (phase) {
                FastGameCopyPhase.NOT_IMPORTED -> {
                    Text(
                        text = "复制到应用内部高速存储以消除外部读取卡顿；原外部目录保留作底本，退出自动回写存档。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onImport,
                        enabled = !isMaintenanceBusy,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp),
                    ) {
                        Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入内部高速空间", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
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
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp),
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
                            "正在将变动存档回写至原外部目录…"
                        } else {
                            "正在回写存档并释放内部空间…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                FastGameCopyPhase.CORRUPT -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(12.dp),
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
                                text = state?.lastSyncErrorZh
                                    ?: "检测到残留或清单损坏的内部高速副本；已自动回退外部目录运行，并保留内部文件防丢档，请先检查或导出存档。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                FastGameCopyPhase.READY -> {
                    val occupied = FastGameStorageManager.formatByteSizeZh(state?.totalBytes ?: 0L)
                    val files = state?.fileCount ?: 0
                    Text(
                        text = "已占用 $occupied（$files 个文件），同目录多版本共享；退出时自动增量回写存档至原目录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val syncErr = state?.lastSyncErrorZh
                    if (!syncErr.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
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
                                        text = "上次存档回写失败：$syncErr",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                TextButton(
                                    onClick = onRetrySync,
                                    enabled = !isMaintenanceBusy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.align(Alignment.End),
                                ) {
                                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("重试回写存档", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = onRequestRelease,
                        enabled = !isMaintenanceBusy,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp),
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("释放内部空间", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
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
