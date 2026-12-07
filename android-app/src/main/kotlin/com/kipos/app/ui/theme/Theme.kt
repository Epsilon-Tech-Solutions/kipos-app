package com.kipos.app.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val KiposForestGreen = Color(0xFF0F5C3B)
val KiposForestGreenContainer = Color(0xFFD7F2E3)
val KiposEmerald = Color(0xFF15803D)
val KiposAmber = Color(0xFFB45309)
val KiposAmberContainer = Color(0xFFFEF3C7)
val KiposCrimson = Color(0xFFB91C1C)
val KiposCrimsonContainer = Color(0xFFFEE2E2)
val KiposSlate = Color(0xFF334155)
val KiposSurface = Color(0xFFFFFFFF)
val KiposBackground = Color(0xFFF4F7F5)
val KiposOnSurface = Color(0xFF111815)
val KiposOutline = Color(0xFFCBD5E1)

@Immutable
data class KiposStatusColors(
    val pendingBg: Color = Color(0xFFFEF3C7),
    val pendingFg: Color = Color(0xFF92400E),
    val syncedBg: Color = Color(0xFFDCFCE7),
    val syncedFg: Color = Color(0xFF166534),
    val deadLetterBg: Color = Color(0xFFFEE2E2),
    val deadLetterFg: Color = Color(0xFF991B1B),
    val offlineLockedBg: Color = Color(0xFF7F1D1D),
    val offlineLockedFg: Color = Color(0xFFFFFFFF),
    val infoBg: Color = Color(0xFFE0F2FE),
    val infoFg: Color = Color(0xFF075985),
)

val LocalKiposStatusColors = staticCompositionLocalOf { KiposStatusColors() }

private val KiposLightColorScheme = lightColorScheme(
    primary = KiposForestGreen,
    onPrimary = Color.White,
    primaryContainer = KiposForestGreenContainer,
    onPrimaryContainer = Color(0xFF063823),
    secondary = KiposSlate,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE2E8F0),
    onSecondaryContainer = Color(0xFF0F172A),
    tertiary = KiposAmber,
    onTertiary = Color.White,
    tertiaryContainer = KiposAmberContainer,
    onTertiaryContainer = Color(0xFF78350F),
    background = KiposBackground,
    onBackground = KiposOnSurface,
    surface = KiposSurface,
    onSurface = KiposOnSurface,
    surfaceVariant = Color(0xFFEBF0EC),
    onSurfaceVariant = Color(0xFF3F4A44),
    error = KiposCrimson,
    onError = Color.White,
    errorContainer = KiposCrimsonContainer,
    onErrorContainer = Color(0xFF7F1D1D),
    outline = KiposOutline,
)

private val KiposTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold,
        color = KiposOnSurface,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        color = KiposOnSurface,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = KiposOnSurface,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.SemiBold,
    ),
)

@Composable
fun KiposTheme(
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalKiposStatusColors provides KiposStatusColors()) {
        MaterialTheme(
            colorScheme = KiposLightColorScheme,
            typography = KiposTypography,
            content = content,
        )
    }
}

@Composable
fun StatusBadge(
    label: String,
    backgroundColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = backgroundColor,
        shape = RoundedCornerShape(6.dp),
        modifier = modifier,
    ) {
        Text(
            text = label,
            color = contentColor,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier
                .background(backgroundColor)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}
