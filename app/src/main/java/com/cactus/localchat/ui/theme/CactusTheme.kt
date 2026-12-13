package com.cactus.localchat.ui.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object CactusColors {
    val Background = Color(0xFF0A0A0A)
    val Surface = Color(0xFF141414)
    val SurfaceVariant = Color(0xFF1A1A1A)
    val SurfaceElevated = Color(0xFF202022)
    val Outline = Color(0xFF28282B)
    val SpecularBorder = Color.White.copy(alpha = 0.08f)
    val OnBackground = Color(0xFFF5F5F7)
    val OnSurfaceVariant = Color(0xFF9E9EA6)
    val Primary = Color(0xFFEDEDEF)
    val OnPrimary = Color(0xFF0A0A0A)
    val PrimaryContainer = Color(0xFF222225)
    val OnPrimaryContainer = Color(0xFFEDEDEF)

    val CodeBackground = Color(0xFF101012)
    val CodeHeaderBackground = Color(0xFF18181B)
    val SyntaxKeyword = Color(0xFF7DD3FC)
    val SyntaxString = Color(0xFF86EFAC)
    val SyntaxNumber = Color(0xFFFCD34D)
    val SyntaxComment = Color(0xFF6B7280)
    val SyntaxAnnotation = Color(0xFFFDBA74)

    val StatusInstalled = Color(0xFF34D399)
    val StatusInstalledContainer = Color(0xFF132620)
    val WarningAmber = Color(0xFFF59E0B)
    val WarningContainer = Color(0xFF2B2111)
    val SevereRed = Color(0xFFF87171)
    val SevereContainer = Color(0xFF2D1618)
}

private val CactusDarkColorScheme = darkColorScheme(
    primary = CactusColors.Primary,
    onPrimary = CactusColors.OnPrimary,
    primaryContainer = CactusColors.PrimaryContainer,
    onPrimaryContainer = CactusColors.OnPrimaryContainer,
    secondary = Color(0xFFD4D4D8),
    onSecondary = Color(0xFF0D0D0F),
    secondaryContainer = CactusColors.SurfaceElevated,
    onSecondaryContainer = CactusColors.OnBackground,
    tertiary = CactusColors.OnSurfaceVariant,
    onTertiary = CactusColors.Background,
    background = CactusColors.Background,
    onBackground = CactusColors.OnBackground,
    surface = CactusColors.Surface,
    onSurface = CactusColors.OnBackground,
    surfaceVariant = CactusColors.SurfaceVariant,
    onSurfaceVariant = CactusColors.OnSurfaceVariant,
    outline = CactusColors.Outline,
    outlineVariant = CactusColors.Outline,
    error = CactusColors.SevereRed,
    onError = Color(0xFF1F0A0A),
    errorContainer = CactusColors.SevereContainer,
    onErrorContainer = Color(0xFFFCA5A5),
)

private val CactusTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
        color = CactusColors.OnBackground,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        color = CactusColors.OnBackground,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = CactusColors.OnBackground,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        color = CactusColors.OnBackground,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp,
        color = CactusColors.OnBackground,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        color = CactusColors.OnSurfaceVariant,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = CactusColors.Primary,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = CactusColors.OnSurfaceVariant,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        color = CactusColors.OnSurfaceVariant,
    ),
)

@Composable
fun CactusTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = CactusDarkColorScheme,
        typography = CactusTypography,
        content = content,
    )
}

/**
 * Shared physics-based motion tokens for 60/120fps GPU-composited micro-interactions.
 */
object CactusMotion {
    const val SpringStiffness: Float = 350f
    const val SpringDampingRatio: Float = 0.75f
    const val PressedScale: Float = 0.96f
    const val TokenFadeMs: Int = 80
    const val MorphMs: Int = 180
    const val CopyMorphMs: Int = 150
    const val HapticTickThrottleMs: Long = 120L

    fun <T> uiSpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = SpringDampingRatio,
        stiffness = SpringStiffness,
    )
}
