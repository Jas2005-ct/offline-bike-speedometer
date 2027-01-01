package com.example.bikemeter.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object BikeColors {
    val OledBlack = Color(0xFF090B0E)
    val CardSlate = Color(0xFF14181F)
    val CardSlateElevated = Color(0xFF1B212B)
    val CardBorder = Color(0xFF232A35)

    val ElectricCyan = Color(0xFF00E5FF)
    val ElectricCyanDark = Color(0xFF00363D)

    val EmeraldOk = Color(0xFF00E676)
    val AmberWarn = Color(0xFFFFAB00)
    val CrimsonStop = Color(0xFFFF5252)

    val TextPrimary = Color(0xFFFFFFFF)
    val MutedSlate = Color(0xFF8E99A8)
}

private val CockpitColorScheme = darkColorScheme(
    primary = BikeColors.ElectricCyan,
    onPrimary = BikeColors.OledBlack,
    primaryContainer = BikeColors.ElectricCyanDark,
    onPrimaryContainer = BikeColors.ElectricCyan,
    secondary = BikeColors.EmeraldOk,
    onSecondary = BikeColors.OledBlack,
    background = BikeColors.OledBlack,
    onBackground = BikeColors.TextPrimary,
    surface = BikeColors.CardSlate,
    onSurface = BikeColors.TextPrimary,
    surfaceVariant = BikeColors.CardSlateElevated,
    onSurfaceVariant = BikeColors.MutedSlate,
    outline = BikeColors.CardBorder,
    error = BikeColors.CrimsonStop,
    onError = BikeColors.OledBlack
)

val MicroLabelStyle = TextStyle(
    fontSize = 11.sp,
    fontWeight = FontWeight.SemiBold,
    letterSpacing = 1.2.sp,
    color = BikeColors.MutedSlate
)

@Composable
fun BikeMeterTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CockpitColorScheme,
        content = content
    )
}
