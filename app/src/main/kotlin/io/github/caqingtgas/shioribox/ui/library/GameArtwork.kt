package io.github.caqingtgas.shioribox.ui.library

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

private const val MAX_COVER_EDGE_PX = 640

data class GameArtwork(
    val bitmap: ImageBitmap,
    val isIconBadge: Boolean,
)

private data class BookCoverPalette(
    val baseStart: Color,
    val baseEnd: Color,
    val spineShade: Color,
    val accentLine: Color,
    val ribbonMain: Color,
    val ribbonEdge: Color,
    val inkColor: Color,
)

// 6 套程序化古纸装帧色调：按作品标题稳定哈希，兼顾藏书质感与高辨识度
private val AntiqueBookPalettes = listOf(
    BookCoverPalette(
        baseStart = Color(0xFF1D283A),
        baseEnd = Color(0xFF2D405B),
        spineShade = Color(0xFF131B28),
        accentLine = Color(0x55E6B87A),
        ribbonMain = Color(0xFFD9A05B),
        ribbonEdge = Color(0xFFF3D2A2),
        inkColor = Color(0xFFF4EBDC),
    ),
    BookCoverPalette(
        baseStart = Color(0xFF3E2127),
        baseEnd = Color(0xFF5D313B),
        spineShade = Color(0xFF2A1419),
        accentLine = Color(0x55F0C58E),
        ribbonMain = Color(0xFFE0A96D),
        ribbonEdge = Color(0xFFF7DCB4),
        inkColor = Color(0xFFF8ECE4),
    ),
    BookCoverPalette(
        baseStart = Color(0xFF1E3229),
        baseEnd = Color(0xFF2F4D3F),
        spineShade = Color(0xFF13221B),
        accentLine = Color(0x55DFC48C),
        ribbonMain = Color(0xFFD5B16D),
        ribbonEdge = Color(0xFFF0D9A8),
        inkColor = Color(0xFFECF3EC),
    ),
    BookCoverPalette(
        baseStart = Color(0xFF2E2340),
        baseEnd = Color(0xFF473761),
        spineShade = Color(0xFF1F172C),
        accentLine = Color(0x55E5C59A),
        ribbonMain = Color(0xFFD9A679),
        ribbonEdge = Color(0xFFF2D6B8),
        inkColor = Color(0xFFF2ECF8),
    ),
    BookCoverPalette(
        baseStart = Color(0xFF3E2C1D),
        baseEnd = Color(0xFF5B412C),
        spineShade = Color(0xFF291D12),
        accentLine = Color(0x55F0D2A2),
        ribbonMain = Color(0xFFCC7862),
        ribbonEdge = Color(0xFFF2B6A4),
        inkColor = Color(0xFFF7EEE0),
    ),
    BookCoverPalette(
        baseStart = Color(0xFF1E343B),
        baseEnd = Color(0xFF2F515C),
        spineShade = Color(0xFF132328),
        accentLine = Color(0x55E5CA9B),
        ribbonMain = Color(0xFFDFB06E),
        ribbonEdge = Color(0xFFF4D9AE),
        inkColor = Color(0xFFEAF4F6),
    ),
)

internal fun paletteIndexForTitle(title: String): Int {
    val hash = title.trim().hashCode()
    return (hash and Int.MAX_VALUE) % AntiqueBookPalettes.size
}

internal fun computeArtworkCacheKey(
    filesDir: File,
    group: GameWorkGroup,
    activeEntry: GameEntryEntity = group.activeEntry,
): String {
    val coverFile = group.coverFile(filesDir)
    val coverSig = if (coverFile != null) {
        "${coverFile.absolutePath}:${coverFile.lastModified()}:${coverFile.length()}"
    } else {
        "none"
    }
    val iconRel = activeEntry.extractedIconPath ?: group.extractedIconPath
    val iconFile = iconRel?.takeIf { it.isNotBlank() }?.let { rel ->
        runCatching {
            val base = filesDir.canonicalFile
            File(base, rel).canonicalFile.takeIf { it.toPath().startsWith(base.toPath()) && it.isFile }
        }.getOrNull()
    }
    val iconSig = if (iconFile != null) {
        "${iconFile.absolutePath}:${iconFile.lastModified()}:${iconFile.length()}"
    } else {
        "none"
    }
    return "${group.gameDirPath}|$coverSig|$iconSig"
}

@Composable
fun rememberGameArtwork(
    group: GameWorkGroup,
    activeEntry: GameEntryEntity = group.activeEntry,
): GameArtwork? {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val coverKey = group.customCoverPath ?: group.coverRelativePath
    val iconKey = activeEntry.extractedIconPath ?: group.extractedIconPath
    val artworkCacheKey = remember(group.gameDirPath, coverKey, iconKey, resumeTick) {
        computeArtworkCacheKey(context.filesDir, group, activeEntry)
    }
    var artwork by remember(group.gameDirPath) {
        mutableStateOf<GameArtwork?>(null)
    }
    LaunchedEffect(artworkCacheKey) {
        artwork = withContext(Dispatchers.IO) {
            val coverFile = group.coverFile(context.filesDir)
            val coverBmp = coverFile?.let { decodeBitmapFile(it) }
            if (coverBmp != null) {
                return@withContext GameArtwork(bitmap = coverBmp, isIconBadge = false)
            }
            val iconBmp = decodeSafeBitmap(context.filesDir, iconKey)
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
        if (!file.toPath().startsWith(canonBase.toPath()) || !file.isFile) {
            return@runCatching null
        }
        decodeBitmapFile(file)
    }.getOrNull()
}

private fun decodeBitmapFile(file: File): ImageBitmap? = runCatching {
    if (!file.isFile) return@runCatching null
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

@Composable
fun ProceduralBookCover(
    title: String,
    showMonogram: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val palette = AntiqueBookPalettes[paletteIndexForTitle(title)]
    val glyph = remember(title) {
        title.trim().firstOrNull { !it.isWhitespace() && it != '《' && it != '》' }?.toString() ?: "栞"
    }

    Box(modifier = modifier) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // 古纸装帧渐变底色
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(palette.baseStart, palette.baseEnd),
                    start = Offset.Zero,
                    end = Offset(w, h),
                ),
            )

            // 左侧书脊压痕
            val spineW = (w * 0.055f).coerceIn(6.dp.toPx(), 14.dp.toPx())
            drawRect(
                color = palette.spineShade.copy(alpha = 0.72f),
                topLeft = Offset.Zero,
                size = Size(spineW, h),
            )
            drawLine(
                color = palette.accentLine.copy(alpha = 0.36f),
                start = Offset(spineW, 0f),
                end = Offset(spineW, h),
                strokeWidth = 1.dp.toPx(),
            )

            // 左下角低对比纸纹装饰圆弧（书装水印层次）
            val motifRadius = minOf(w, h) * 0.42f
            val center = Offset(spineW + motifRadius * 0.28f, h * 0.92f)
            for (ring in 1..3) {
                drawCircle(
                    color = palette.accentLine.copy(alpha = 0.14f / ring),
                    radius = motifRadius * (0.48f + ring * 0.26f),
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }

            // 细金线内框
            val inset = 8.dp.toPx()
            val frameLeft = spineW + inset * 0.85f
            val frameW = (w - frameLeft - inset).coerceAtLeast(1f)
            val frameH = (h - inset * 2f).coerceAtLeast(1f)
            drawRoundRect(
                color = palette.accentLine,
                topLeft = Offset(frameLeft, inset),
                size = Size(frameW, frameH),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                style = Stroke(width = 1.dp.toPx()),
            )

            // 右上角「栞」书签丝带
            val ribbonW = (w * 0.085f).coerceIn(12.dp.toPx(), 20.dp.toPx())
            val ribbonH = (h * 0.34f).coerceIn(24.dp.toPx(), 44.dp.toPx())
            val ribbonLeft = w - inset - ribbonW - 6.dp.toPx()
            val ribbonPath = Path().apply {
                moveTo(ribbonLeft, 0f)
                lineTo(ribbonLeft + ribbonW, 0f)
                lineTo(ribbonLeft + ribbonW, ribbonH)
                lineTo(ribbonLeft + ribbonW * 0.5f, ribbonH - ribbonW * 0.36f)
                lineTo(ribbonLeft, ribbonH)
                close()
            }
            drawPath(path = ribbonPath, color = palette.ribbonMain.copy(alpha = 0.92f))
            drawLine(
                color = palette.ribbonEdge.copy(alpha = 0.7f),
                start = Offset(ribbonLeft + ribbonW * 0.5f, 0f),
                end = Offset(ribbonLeft + ribbonW * 0.5f, ribbonH - ribbonW * 0.42f),
                strokeWidth = 1.dp.toPx(),
            )
        }

        if (showMonogram) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = glyph,
                    style = MaterialTheme.typography.headlineMedium,
                    color = palette.inkColor.copy(alpha = 0.92f),
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .width(24.dp)
                        .height(1.5.dp)
                        .background(palette.ribbonMain.copy(alpha = 0.8f)),
                )
            }
        }
    }
}

@Composable
fun GameCoverFrame(
    title: String,
    artwork: GameArtwork?,
    modifier: Modifier = Modifier,
) {
    val semantic = ShioriTheme.semanticColors
    Box(modifier = modifier) {
        when {
            artwork != null && !artwork.isIconBadge -> {
                Image(
                    bitmap = artwork.bitmap,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.Transparent,
                                    semantic.coverScrimBottom.copy(alpha = 0.55f),
                                ),
                            ),
                        ),
                )
            }

            artwork != null && artwork.isIconBadge -> {
                ProceduralBookCover(
                    title = title,
                    showMonogram = false,
                    modifier = Modifier.fillMaxSize(),
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    border = BorderStroke(1.dp, semantic.cardBorder.copy(alpha = 0.65f)),
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(56.dp),
                ) {
                    Image(
                        bitmap = artwork.bitmap,
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(7.dp),
                    )
                }
            }

            else -> {
                ProceduralBookCover(
                    title = title,
                    showMonogram = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
fun InfoBadge(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = ShioriTheme.semanticColors.badgeSurface,
    contentColor: Color = ShioriTheme.semanticColors.onBadgeSurface,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

fun formatPlayTime(seconds: Long): String {
    if (seconds < 60L) return "尚未游玩"
    val hours = seconds / 3600L
    val mins = (seconds % 3600L) / 60L
    return if (hours > 0) "${hours} 小时 ${mins} 分钟" else "${mins} 分钟"
}

fun friendlyLocaleLabel(locale: GameLocale): String = when (locale) {
    GameLocale.AUTO -> "自动"
    GameLocale.ZH_CN -> "简体中文"
    GameLocale.JA_JP -> "日文"
    GameLocale.ZH_TW -> "繁体中文"
    GameLocale.EN_US -> "英文"
}

fun friendlyEngineLabel(entity: GameEntryEntity): String {
    if (entity.isWebEntry()) {
        return when (entity.engineId.lowercase()) {
            "tyrano" -> "Tyrano"
            "rpg-maker-mv", "rpgmaker-mv" -> "RPG Maker MV"
            "rpg-maker-mz", "rpgmaker-mz" -> "RPG Maker MZ"
            "electron-asar" -> "网页应用"
            else -> "网页作品"
        }
    }
    val raw = entity.engineDisplayName.trim()
    if (raw.isEmpty() || raw.contains("Generic", ignoreCase = true) || raw.contains("Win32", ignoreCase = true)) {
        return "视觉小说"
    }
    return raw
}
