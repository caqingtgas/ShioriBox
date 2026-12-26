package io.github.caqingtgas.shioribox.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class ThemeMode { DARK, LIGHT, SYSTEM }

@Immutable
data class ShioriSemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val info: Color,
    val onInfo: Color,
    val infoContainer: Color,
    val onInfoContainer: Color,
    val badgeSurface: Color,
    val onBadgeSurface: Color,
    val cardBorder: Color,
    val shelfWarmGlow: Color,
    val coverScrimBottom: Color,
)

private val ShioriDarkSemanticColors = ShioriSemanticColors(
    success = Color(0xFF7CD4A0),
    onSuccess = Color(0xFF0A2817),
    successContainer = Color(0xFF173826),
    onSuccessContainer = Color(0xFFC8F5DA),
    warning = Color(0xFFF0C06A),
    onWarning = Color(0xFF2B1D04),
    warningContainer = Color(0xFF423010),
    onWarningContainer = Color(0xFFFFE6B8),
    info = Color(0xFF8EC5E0),
    onInfo = Color(0xFF0A2431),
    infoContainer = Color(0xFF1B3747),
    onInfoContainer = Color(0xFFD4EFFC),
    badgeSurface = Color(0xFF2B3040),
    onBadgeSurface = Color(0xFFECE7DE),
    cardBorder = Color(0xFF34394A),
    shelfWarmGlow = Color(0xFF473019),
    coverScrimBottom = Color(0xCC0D0E13),
)

private val ShioriLightSemanticColors = ShioriSemanticColors(
    success = Color(0xFF1F6A42),
    onSuccess = Color(0xFFFFFFFF),
    successContainer = Color(0xFFD7F1E2),
    onSuccessContainer = Color(0xFF0D3A22),
    warning = Color(0xFF8B5508),
    onWarning = Color(0xFFFFFFFF),
    warningContainer = Color(0xFFFBE7C2),
    onWarningContainer = Color(0xFF3E2402),
    info = Color(0xFF245D77),
    onInfo = Color(0xFFFFFFFF),
    infoContainer = Color(0xFFD6EDF9),
    onInfoContainer = Color(0xFF0B2C3C),
    badgeSurface = Color(0xFFE7DFD1),
    onBadgeSurface = Color(0xFF2B2721),
    cardBorder = Color(0xFFD7CEBF),
    shelfWarmGlow = Color(0xFFF2DFC7),
    coverScrimBottom = Color(0xC01A1713),
)

val LocalShioriSemanticColors = staticCompositionLocalOf { ShioriDarkSemanticColors }

object ShioriTheme {
    val semanticColors: ShioriSemanticColors
        @Composable
        get() = LocalShioriSemanticColors.current
}

// 典雅藏书阁（暗色，WCAG AA >= 4.5:1）
private val ShioriDarkColorScheme = darkColorScheme(
    primary = Color(0xFFE5A96D),
    onPrimary = Color(0xFF241507),
    primaryContainer = Color(0xFF473019),
    onPrimaryContainer = Color(0xFFFFDFC0),
    secondary = Color(0xFFDF8589),
    onSecondary = Color(0xFF331114),
    secondaryContainer = Color(0xFF4D2327),
    onSecondaryContainer = Color(0xFFFFDADA),
    tertiary = Color(0xFF8EC5E0),
    onTertiary = Color(0xFF0A2431),
    tertiaryContainer = Color(0xFF1E3947),
    onTertiaryContainer = Color(0xFFD4EFFC),
    background = Color(0xFF111217),
    onBackground = Color(0xFFF2EEE7),
    surface = Color(0xFF161820),
    onSurface = Color(0xFFF2EEE7),
    surfaceVariant = Color(0xFF222531),
    onSurfaceVariant = Color(0xFFB8B2A7),
    surfaceContainerLowest = Color(0xFF0D0E12),
    surfaceContainerLow = Color(0xFF181B23),
    surfaceContainer = Color(0xFF1E212B),
    surfaceContainerHigh = Color(0xFF262A36),
    surfaceContainerHighest = Color(0xFF303544),
    outline = Color(0xFF4B5062),
    outlineVariant = Color(0xFF2D3140),
    error = Color(0xFFF3938A),
    onError = Color(0xFF3C0B09),
    errorContainer = Color(0xFF5C1D1B),
    onErrorContainer = Color(0xFFFFDAD6),
)

// 素笺日间书房（浅色米白纸感，WCAG AA >= 4.5:1）
private val ShioriLightColorScheme = lightColorScheme(
    primary = Color(0xFF8F5120),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF6DFC7),
    onPrimaryContainer = Color(0xFF321904),
    secondary = Color(0xFF9B3E44),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFFD9DB),
    onSecondaryContainer = Color(0xFF3F0D12),
    tertiary = Color(0xFF2A5E75),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD2EAF7),
    onTertiaryContainer = Color(0xFF0A2532),
    background = Color(0xFFF6F2EA),
    onBackground = Color(0xFF1E1C19),
    surface = Color(0xFFFDFBF7),
    onSurface = Color(0xFF1E1C19),
    surfaceVariant = Color(0xFFEBE4D8),
    onSurfaceVariant = Color(0xFF564F46),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF9F5EE),
    surfaceContainer = Color(0xFFF2ECE1),
    surfaceContainerHigh = Color(0xFFEAE2D4),
    surfaceContainerHighest = Color(0xFFE1D7C7),
    outline = Color(0xFF9F9586),
    outlineVariant = Color(0xFFD8CFC1),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

// 完整 15 档字阶：展示/大标题用衬线体营造藏书质感，正文/标签用清晰无衬线体
val ShioriTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 40.sp,
        lineHeight = 48.sp,
        letterSpacing = (-0.2).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 34.sp,
        lineHeight = 42.sp,
    ),
    displaySmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
        letterSpacing = 0.1.sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
        letterSpacing = 0.2.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 28.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.1.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

// 4 档统一圆角体系：10 / 14 / 18 / 24dp
val ShioriShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun ShioriBoxTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    content: @Composable () -> Unit,
) {
    val useDark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colorScheme = if (useDark) ShioriDarkColorScheme else ShioriLightColorScheme
    val semanticColors = if (useDark) ShioriDarkSemanticColors else ShioriLightSemanticColors

    CompositionLocalProvider(LocalShioriSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ShioriTypography,
            shapes = ShioriShapes,
            content = content,
        )
    }
}
