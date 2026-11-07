package com.enpo.connect.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.botglobal.mobile.platform.appearance.ResolvedAppearance

val EnpoBrandGreen = Color(0xFF008B52)
val EnpoBrandGreenStrong = Color(0xFF006D40)
val EnpoBrandGreenLight = Color(0xFF59D29A)
val EnpoInstitutionalNavy = Color(0xFF0B213D)
val EnpoInstitutionalNavyLight = Color(0xFFDCE8F5)
val EnpoAttentionAmber = Color(0xFFE99A00)
val EnpoDanger = Color(0xFFBA1A1A)

@Immutable
data class EnpoSemanticColors(
    val verifiedContainer: Color,
    val onVerifiedContainer: Color,
    val attentionContainer: Color,
    val onAttentionContainer: Color,
    val institutionalContainer: Color,
    val onInstitutionalContainer: Color,
    val quietSurface: Color,
    val border: Color,
    val textMuted: Color,
    val unreadDot: Color,
)

private val LightSemanticColors = EnpoSemanticColors(
    verifiedContainer = Color(0xFFE3F4EA),
    onVerifiedContainer = Color(0xFF005331),
    attentionContainer = Color(0xFFFFF1D2),
    onAttentionContainer = Color(0xFF6A4200),
    institutionalContainer = Color(0xFFE8EEF5),
    onInstitutionalContainer = EnpoInstitutionalNavy,
    quietSurface = Color(0xFFF1F5F3),
    border = Color(0xFFDDE5E1),
    textMuted = Color(0xFF5F6F67),
    unreadDot = EnpoBrandGreen,
)

private val DarkSemanticColors = EnpoSemanticColors(
    verifiedContainer = Color(0xFF0C3A28),
    onVerifiedContainer = Color(0xFF8AE8B8),
    attentionContainer = Color(0xFF4A3308),
    onAttentionContainer = Color(0xFFFFD894),
    institutionalContainer = Color(0xFF172F4E),
    onInstitutionalContainer = Color(0xFFDCE8F5),
    quietSurface = Color(0xFF162C22),
    border = Color(0xFF2A4437),
    textMuted = Color(0xFFA7B9B0),
    unreadDot = EnpoBrandGreenLight,
)

private val LocalEnpoSemanticColors = staticCompositionLocalOf { LightSemanticColors }

object EnpoDesign {
    val colors: EnpoSemanticColors
        @Composable get() = LocalEnpoSemanticColors.current
}

object EnpoSpacing {
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Base = 16.dp
    val Lg = 20.dp
    val Xl = 24.dp
    val Xxl = 32.dp
}

object EnpoDimensions {
    val MinimumTouchTarget = 48.dp
    val ControlRadius = 12.dp
    val CardRadius = 16.dp
    val HeroRadius = 24.dp
    val ScreenHorizontalPadding = 20.dp
    val ContentMaxWidth = 600.dp
}

private val LightColors = lightColorScheme(
    primary = EnpoBrandGreen,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3F4EA),
    onPrimaryContainer = Color(0xFF005331),
    secondary = EnpoInstitutionalNavy,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE8EEF5),
    onSecondaryContainer = EnpoInstitutionalNavy,
    tertiary = EnpoAttentionAmber,
    onTertiary = Color(0xFF352100),
    tertiaryContainer = Color(0xFFFFF1D2),
    onTertiaryContainer = Color(0xFF6A4200),
    background = Color(0xFFF7F9F8),
    onBackground = Color(0xFF16231D),
    surface = Color.White,
    onSurface = Color(0xFF16231D),
    surfaceVariant = Color(0xFFF1F5F3),
    onSurfaceVariant = Color(0xFF5F6F67),
    outline = Color(0xFF718079),
    outlineVariant = Color(0xFFDDE5E1),
    error = EnpoDanger,
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val DarkColors = darkColorScheme(
    primary = EnpoBrandGreenLight,
    onPrimary = Color(0xFF003821),
    primaryContainer = Color(0xFF005331),
    onPrimaryContainer = Color(0xFFA8F3CD),
    secondary = Color(0xFFB8CBE4),
    onSecondary = Color(0xFF21364F),
    secondaryContainer = Color(0xFF172F4E),
    onSecondaryContainer = Color(0xFFDCE8F5),
    tertiary = Color(0xFFFFC75A),
    onTertiary = Color(0xFF463000),
    tertiaryContainer = Color(0xFF654600),
    onTertiaryContainer = Color(0xFFFFDEA0),
    background = Color(0xFF071812),
    onBackground = Color(0xFFE7F0EB),
    surface = Color(0xFF10251C),
    onSurface = Color(0xFFE7F0EB),
    surfaceVariant = Color(0xFF162C22),
    onSurfaceVariant = Color(0xFFA7B9B0),
    outline = Color(0xFF8A9D93),
    outlineVariant = Color(0xFF2A4437),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val EnpoTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 42.sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 30.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 24.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 27.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 23.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
)

private val EnpoShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
    small = androidx.compose.foundation.shape.RoundedCornerShape(EnpoDimensions.ControlRadius),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(EnpoDimensions.CardRadius),
    large = androidx.compose.foundation.shape.RoundedCornerShape(EnpoDimensions.HeroRadius),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
)

@Composable
fun EnpoTheme(
    appearance: ResolvedAppearance,
    content: @Composable () -> Unit,
) {
    val dark = appearance == ResolvedAppearance.Dark
    CompositionLocalProvider(LocalEnpoSemanticColors provides if (dark) DarkSemanticColors else LightSemanticColors) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            typography = EnpoTypography,
            shapes = EnpoShapes,
            content = content,
        )
    }
}
