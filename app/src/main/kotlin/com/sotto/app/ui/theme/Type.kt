package com.sotto.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// The phone's own font (Roboto, One UI's, …), so Sotto reads like the rest of the phone.
private fun style(weight: FontWeight, size: Int, line: Int, tracking: Double = 0.0) = TextStyle(
    fontFamily = FontFamily.Default,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = tracking.sp,
)

val AppTypography = Typography(
    displayLarge = style(FontWeight.Bold, 48, 54),
    displayMedium = style(FontWeight.Bold, 40, 46),
    displaySmall = style(FontWeight.Bold, 34, 40),
    headlineLarge = style(FontWeight.Bold, 30, 36),
    headlineMedium = style(FontWeight.Bold, 28, 34),
    headlineSmall = style(FontWeight.SemiBold, 22, 28),
    titleLarge = style(FontWeight.SemiBold, 20, 26),
    titleMedium = style(FontWeight.SemiBold, 16, 22, 0.1),
    titleSmall = style(FontWeight.SemiBold, 14, 20, 0.1),
    bodyLarge = style(FontWeight.Normal, 16, 23, 0.15),
    bodyMedium = style(FontWeight.Normal, 14, 20, 0.15),
    bodySmall = style(FontWeight.Normal, 12, 17, 0.2),
    labelLarge = style(FontWeight.Medium, 15, 20, 0.1),
    labelMedium = style(FontWeight.Medium, 12, 16, 0.3),
    labelSmall = style(FontWeight.Medium, 11, 14, 0.4),
)
