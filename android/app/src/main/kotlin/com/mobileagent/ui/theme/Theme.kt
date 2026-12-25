// Kotlin - ui/theme/Theme.kt - Spectrum Sections palette (dark) + Material3
// Ported from lib/ui/theme.dart. Accent is runtime-mutable through
// agent-config.json ("accent": "#RRGGBB").
package com.mobileagent.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Spectrum Sections palette. Surface ladder: ink < panel < panelHi. */
object AppPalette {
    val ink = Color(0xFF15171B)
    val panel = Color(0xFF1E2127)
    val panelHi = Color(0xFF2A2F38)
    val field = Color(0xFF242932)
    val line = Color(0xFF404857)

    /** Accent is runtime-mutable: the agent restyles itself via agent-config. */
    var accent by mutableStateOf(Color(0xFF2DD4BF))
        private set
    val accentSoft: Color get() = accent.copy(alpha = 0.18f)

    val text = Color(0xFFEDEFF3)
    val dim = Color(0xFFAFB7C3)
    val faint = Color(0xFF8B94A3)
    val danger = Color(0xFFF87171)
    val dangerSoft = Color(0x22F87171)
    val ok = Color(0xFF4ADE80)
    val warn = Color(0xFFFBBF24)
    val info = Color(0xFF7DD3FC)

    val onAccent = Color(0xFF170C03)
    val sendFill = Color(0xFFE7E9EF)
    val onPrimary = Color(0xFF022C2A)

    fun setAccentColor(color: Color) {
        accent = color
    }

    fun setAccentColor(argb: Int) {
        accent = Color(argb)
    }

    fun resetAccent() {
        accent = Color(0xFF2DD4BF)
    }

    val monoFamily: FontFamily = FontFamily.Monospace

    /** Monospace style helper (kMono in Dart). */
    fun mono(
        size: Float = 12.5f,
        color: Color = dim,
        lineHeight: Float = 1.4f,
        letterSpacing: Float? = null,
        fontWeight: FontWeight? = null,
    ): TextStyle {
        val style = TextStyle(
            fontFamily = monoFamily,
            fontSize = size.sp,
            lineHeight = (size * lineHeight).sp,
            color = color,
        )
        return style.copy(
            letterSpacing = if (letterSpacing != null) letterSpacing.sp else style.letterSpacing,
            fontWeight = fontWeight ?: style.fontWeight,
        )
    }
}

/** Color scheme from the palette; matches ThemeData(colorScheme: ColorScheme.dark(...)). */
fun appColorScheme(): ColorScheme = darkColorScheme(
    primary = AppPalette.accent,
    onPrimary = AppPalette.onPrimary,
    secondary = AppPalette.accent,
    onSecondary = AppPalette.onPrimary,
    background = AppPalette.ink,
    onBackground = AppPalette.text,
    surface = AppPalette.panel,
    onSurface = AppPalette.text,
    surfaceVariant = AppPalette.panelHi,
    onSurfaceVariant = AppPalette.dim,
    error = AppPalette.danger,
    onError = Color.Black,
    outline = AppPalette.line,
    surfaceContainerHighest = AppPalette.panelHi,
    surfaceContainer = AppPalette.panel,
    surfaceContainerHigh = AppPalette.panelHi,
)

private const val kInterAsset = "fonts/Inter.ttf"

/** Bundled Inter, falling back to the platform sans face when the asset
 * cannot be read (pure JVM tests without merged assets). */
@Composable
fun rememberInterFontFamily(): FontFamily {
    val context = LocalContext.current
    return remember(context) {
        try {
            context.assets.open(kInterAsset).use { it.read() }
            val assets = context.assets
            FontFamily(
                Font(path = kInterAsset, assetManager = assets, weight = FontWeight.Normal),
                Font(path = kInterAsset, assetManager = assets, weight = FontWeight.Medium),
                Font(path = kInterAsset, assetManager = assets, weight = FontWeight.SemiBold),
                Font(path = kInterAsset, assetManager = assets, weight = FontWeight.Bold),
            )
        } catch (_: Throwable) {
            FontFamily.SansSerif
        }
    }
}

fun appTypography(fontFamily: FontFamily): Typography {
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.copy(fontFamily = fontFamily),
        displayMedium = base.displayMedium.copy(fontFamily = fontFamily),
        displaySmall = base.displaySmall.copy(fontFamily = fontFamily),
        headlineLarge = base.headlineLarge.copy(fontFamily = fontFamily),
        headlineMedium = base.headlineMedium.copy(fontFamily = fontFamily),
        headlineSmall = base.headlineSmall.copy(fontFamily = fontFamily),
        titleLarge = base.titleLarge.copy(fontFamily = fontFamily),
        titleMedium = base.titleMedium.copy(fontFamily = fontFamily),
        titleSmall = base.titleSmall.copy(fontFamily = fontFamily),
        bodyLarge = base.bodyLarge.copy(fontFamily = fontFamily),
        bodyMedium = base.bodyMedium.copy(fontFamily = fontFamily),
        bodySmall = base.bodySmall.copy(fontFamily = fontFamily),
        labelLarge = base.labelLarge.copy(fontFamily = fontFamily),
        labelMedium = base.labelMedium.copy(fontFamily = fontFamily),
        labelSmall = base.labelSmall.copy(fontFamily = fontFamily),
    )
}

/** App theme wrapper: Material3 dark scheme, Inter typography, ink background.
 * The app is LTR-only like the original build, regardless of system locale. */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val inter = rememberInterFontFamily()
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        MaterialTheme(
            colorScheme = appColorScheme(),
            typography = appTypography(inter),
            content = content,
        )
    }
}
