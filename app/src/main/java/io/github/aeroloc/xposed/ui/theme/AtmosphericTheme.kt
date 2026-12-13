package io.github.aeroloc.xposed.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.itos.coui.theme.LocalCouiDarkTheme

/**
 * ColorOS 17 (COUI-Kit 17.0.1) Pure White / OLED Dark + Signature COUI Blue Design Tokens
 */
object AtmosphericTokens {
    // Light Mode — ColorOS Native Crisp White + COUI Blue (#007AFF)
    val LightBackground = Color(0xFFFFFFFF)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceBright = Color(0xFFF7F8FA)
    val LightSurfaceContainerLow = Color(0xFFF8F9FB)
    val LightSurfaceContainer = Color(0xFFF5F6F8)
    val LightSurfaceContainerHigh = Color(0xFFEDEFF2)
    val LightSurfaceContainerHighest = Color(0xFFE4E7EC)
    val LightOnSurface = Color(0xFF111315)
    val LightOnSurfaceVariant = Color(0xFF666C73)
    val LightOutline = Color(0xFF9AA1A9)
    val LightOutlineVariant = Color(0xFFE6E8EC)
    val LightPrimary = Color(0xFF007AFF)
    val LightPrimaryContainer = Color(0xFFE5F1FF)
    val LightOnPrimaryContainer = Color(0xFF0051B3)
    val LightSecondary = Color(0xFF475569)
    val LightSecondaryContainer = Color(0xFFF1F3F5)
    val LightOnSecondaryContainer = Color(0xFF1E293B)
    val LightTertiary = Color(0xFFD97706)

    // Dark Mode — Pure OLED Black + Luminous COUI Blue (#2B8EFF)
    val DarkBackground = Color(0xFF000000)
    val DarkSurfaceContainerLow = Color(0xFF0D0E10)
    val DarkSurfaceContainer = Color(0xFF161618)
    val DarkSurfaceContainerHigh = Color(0xFF1F2023)
    val DarkSurfaceContainerHighest = Color(0xFF2A2B2F)
    val DarkOnSurface = Color(0xFFF2F4F7)
    val DarkOnSurfaceVariant = Color(0xFF949BA3)
    val DarkOutline = Color(0xFF5D646D)
    val DarkOutlineVariant = Color(0xFF26282C)
    val DarkPrimary = Color(0xFF2B8EFF)
    val DarkOnPrimary = Color.White
    val DarkPrimaryContainer = Color(0xFF0C2D57)
    val DarkOnPrimaryContainer = Color(0xFFB3D7FF)
    val DarkSecondary = Color(0xFF94A3B8)
    val DarkSecondaryContainer = Color(0xFF1E242C)
    val DarkOnSecondaryContainer = Color(0xFFDCE3EC)
    val DarkTertiary = Color(0xFFFBBF24)

    // Semantic Status Colors (WCAG AA >= 4.5:1 on Light & Dark cards)
    val StatusSuccessLight = Color(0xFF15803D)
    val StatusSuccessDark = Color(0xFF34D399)
    val StatusWarningLight = Color(0xFFB45309)
    val StatusWarningDark = Color(0xFFFBBF24)
    val StatusErrorLight = Color(0xFFB91C1C)
    val StatusErrorDark = Color(0xFFF87171)

    fun statusSuccess(isDark: Boolean): Color = if (isDark) StatusSuccessDark else StatusSuccessLight
    fun statusWarning(isDark: Boolean): Color = if (isDark) StatusWarningDark else StatusWarningLight
    fun statusError(isDark: Boolean): Color = if (isDark) StatusErrorDark else StatusErrorLight
    fun statusNeutral(isDark: Boolean): Color = if (isDark) DarkOnSurfaceVariant else LightOnSurfaceVariant
}

private val CouiObsidianDarkScheme = darkColorScheme(
    primary = AtmosphericTokens.DarkPrimary,
    onPrimary = AtmosphericTokens.DarkOnPrimary,
    primaryContainer = AtmosphericTokens.DarkPrimaryContainer,
    onPrimaryContainer = AtmosphericTokens.DarkOnPrimaryContainer,
    secondary = AtmosphericTokens.DarkSecondary,
    onSecondary = Color(0xFF0F172A),
    secondaryContainer = AtmosphericTokens.DarkSecondaryContainer,
    onSecondaryContainer = AtmosphericTokens.DarkOnSecondaryContainer,
    tertiary = AtmosphericTokens.DarkTertiary,
    onTertiary = Color(0xFF2D1900),
    tertiaryContainer = Color(0xFF452800),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = AtmosphericTokens.DarkBackground,
    onBackground = AtmosphericTokens.DarkOnSurface,
    surface = AtmosphericTokens.DarkBackground,
    onSurface = AtmosphericTokens.DarkOnSurface,
    surfaceBright = AtmosphericTokens.DarkSurfaceContainer,
    surfaceVariant = AtmosphericTokens.DarkSurfaceContainerHigh,
    onSurfaceVariant = AtmosphericTokens.DarkOnSurfaceVariant,
    surfaceContainerLowest = AtmosphericTokens.DarkBackground,
    surfaceContainerLow = AtmosphericTokens.DarkSurfaceContainerLow,
    surfaceContainer = AtmosphericTokens.DarkSurfaceContainer,
    surfaceContainerHigh = AtmosphericTokens.DarkSurfaceContainerHigh,
    surfaceContainerHighest = AtmosphericTokens.DarkSurfaceContainerHighest,
    outline = AtmosphericTokens.DarkOutline,
    outlineVariant = AtmosphericTokens.DarkOutlineVariant,
    error = AtmosphericTokens.StatusErrorDark,
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF5C1515),
    onErrorContainer = Color(0xFFFECACA)
)

private val CouiWhiteLightScheme = lightColorScheme(
    primary = AtmosphericTokens.LightPrimary,
    onPrimary = Color.White,
    primaryContainer = AtmosphericTokens.LightPrimaryContainer,
    onPrimaryContainer = AtmosphericTokens.LightOnPrimaryContainer,
    secondary = AtmosphericTokens.LightSecondary,
    onSecondary = Color.White,
    secondaryContainer = AtmosphericTokens.LightSecondaryContainer,
    onSecondaryContainer = AtmosphericTokens.LightOnSecondaryContainer,
    tertiary = AtmosphericTokens.LightTertiary,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    background = AtmosphericTokens.LightBackground,
    onBackground = AtmosphericTokens.LightOnSurface,
    surface = AtmosphericTokens.LightSurface,
    onSurface = AtmosphericTokens.LightOnSurface,
    surfaceBright = AtmosphericTokens.LightSurfaceBright,
    surfaceVariant = AtmosphericTokens.LightSurfaceContainer,
    onSurfaceVariant = AtmosphericTokens.LightOnSurfaceVariant,
    surfaceContainerLowest = AtmosphericTokens.LightSurface,
    surfaceContainerLow = AtmosphericTokens.LightSurfaceContainerLow,
    surfaceContainer = AtmosphericTokens.LightSurfaceContainer,
    surfaceContainerHigh = AtmosphericTokens.LightSurfaceContainerHigh,
    surfaceContainerHighest = AtmosphericTokens.LightSurfaceContainerHighest,
    outline = AtmosphericTokens.LightOutline,
    outlineVariant = AtmosphericTokens.LightOutlineVariant,
    error = AtmosphericTokens.StatusErrorLight,
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D)
)

// Tabular numeric styles using unified body SansSerif + tnum (no separate monospace font)
val TabularDisplayStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.SemiBold,
    fontFeatureSettings = "tnum",
    fontSize = 20.sp,
    lineHeight = 26.sp,
    letterSpacing = (-0.4).sp
)

val TabularMonoStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontFeatureSettings = "tnum",
    fontSize = 14.sp,
    lineHeight = 20.sp
)

val TabularCompactStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontFeatureSettings = "tnum",
    fontSize = 12.sp,
    lineHeight = 16.sp
)

// Strict 3-step body typography scale: Heading (16sp) / Body (14sp) / Compact Label (12sp)
private val AeroLocTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 24.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 20.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 26.sp,
        letterSpacing = (-0.3).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 20.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 16.sp
    )
)

@Composable
fun AeroLocTheme(
    darkModeOverride: Int = -1,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val isDark = when (darkModeOverride) {
        0 -> false
        1 -> true
        else -> systemDark
    }
    val scheme = if (isDark) CouiObsidianDarkScheme else CouiWhiteLightScheme

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    MaterialTheme(
        colorScheme = scheme,
        typography = AeroLocTypography
    ) {
        CompositionLocalProvider(LocalCouiDarkTheme provides isDark) {
            content()
        }
    }
}
