package io.github.caqingtgas.shioribox.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

enum class ThemeMode { DARK, LIGHT, SYSTEM }

// 典雅暗色藏书阁（夜间推图温润护眼）
private val ShioriDarkColorScheme = darkColorScheme(
    primary = Color(0xFFE5A96D),
    onPrimary = Color(0xFF28190A),
    primaryContainer = Color(0xFF473019),
    onPrimaryContainer = Color(0xFFFFDFC0),
    secondary = Color(0xFFD97A7E),
    onSecondary = Color(0xFF331114),
    secondaryContainer = Color(0xFF4B2326),
    onSecondaryContainer = Color(0xFFFFDADA),
    tertiary = Color(0xFF8AB4C9),
    onTertiary = Color(0xFF0E2530),
    tertiaryContainer = Color(0xFF213B48),
    onTertiaryContainer = Color(0xFFCEE8F5),
    background = Color(0xFF111217),
    onBackground = Color(0xFFF1EDE6),
    surface = Color(0xFF161820),
    onSurface = Color(0xFFF1EDE6),
    surfaceVariant = Color(0xFF212430),
    onSurfaceVariant = Color(0xFFA9A39A),
    surfaceContainerLowest = Color(0xFF0D0E12),
    surfaceContainerLow = Color(0xFF181A22),
    surfaceContainer = Color(0xFF1E212B),
    surfaceContainerHigh = Color(0xFF262A36),
    surfaceContainerHighest = Color(0xFF303544),
    outline = Color(0xFF3F4352),
    outlineVariant = Color(0xFF2A2E3B),
    error = Color(0xFFF28B82),
    onError = Color(0xFF3C0B09),
    errorContainer = Color(0xFF5A1D1B),
    onErrorContainer = Color(0xFFFFDAD6),
)

// 素笺日间书房（柔和米白纸感）
private val ShioriLightColorScheme = lightColorScheme(
    primary = Color(0xFF9A5A28),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF7E0CA),
    onPrimaryContainer = Color(0xFF351B05),
    secondary = Color(0xFFA4474C),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFFDADB),
    onSecondaryContainer = Color(0xFF400E13),
    tertiary = Color(0xFF3A677C),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD2EBF8),
    onTertiaryContainer = Color(0xFF0B2532),
    background = Color(0xFFF6F2EA),
    onBackground = Color(0xFF1E1C19),
    surface = Color(0xFFFDFBF7),
    onSurface = Color(0xFF1E1C19),
    surfaceVariant = Color(0xFFEBE4D8),
    onSurfaceVariant = Color(0xFF5D574F),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF9F5EE),
    surfaceContainer = Color(0xFFF2ECE2),
    surfaceContainerHigh = Color(0xFFEAE2D5),
    surfaceContainerHighest = Color(0xFFE2D8C8),
    outline = Color(0xFFB7AEA0),
    outlineVariant = Color(0xFFDBD2C4),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val ShioriTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        lineHeight = 34.sp,
        letterSpacing = 0.2.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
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
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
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
    MaterialTheme(
        colorScheme = if (useDark) ShioriDarkColorScheme else ShioriLightColorScheme,
        typography = ShioriTypography,
        content = content,
    )
}
