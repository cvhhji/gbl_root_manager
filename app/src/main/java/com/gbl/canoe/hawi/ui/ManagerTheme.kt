package com.gbl.canoe.hawi.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Composable
fun managerDark(mode: String): Boolean = when (mode) {
    "light" -> false
    "dark" -> true
    else -> isSystemInDarkTheme()
}

@Composable
fun ManagerTheme(mode: String, accent: String, content: @Composable () -> Unit) {
    val dark = managerDark(mode)
    val primary = when (accent) {
        "green" -> if (dark) Color(0xFF2CC894) else Color(0xFF0E9F6E)
        "violet" -> if (dark) Color(0xFF9A8AFF) else Color(0xFF6C5CE7)
        "amber" -> if (dark) Color(0xFFFBB552) else Color(0xFFB86B08)
        else -> if (dark) Color(0xFF5AA0FF) else Color(0xFF007AFF)
    }
    val scheme = if (dark) darkColorScheme(
        primary = primary, onPrimary = Color.White,
        background = Color(0xFF000000), surface = Color(0xFF17181C),
        surfaceContainer = Color(0xFF1E2026), surfaceContainerLow = Color(0xFF141518),
        surfaceContainerHigh = Color(0xFF193B60),
        onSurface = Color(0xFFF2F3F7), onSurfaceVariant = Color(0xFFA1A5B0),
        outlineVariant = Color(0xFF2B2D35), error = Color(0xFFFF746C),
        primaryContainer = primary.copy(alpha = 0.18f), onPrimaryContainer = primary,
    ) else lightColorScheme(
        primary = primary, onPrimary = Color.White,
        background = Color(0xFFF4F6FA), surface = Color.White,
        surfaceContainer = Color(0xFFEDF0F6), surfaceContainerLow = Color.White,
        surfaceContainerHigh = Color(0xFFA3CDFA),
        onSurface = Color(0xFF1C2333), onSurfaceVariant = Color(0xFF3D526D),
        outlineVariant = Color(0xFFE6EAF0), error = Color(0xFFD9382C),
        primaryContainer = primary.copy(alpha = 0.09f), onPrimaryContainer = primary,
    )
    MaterialTheme(colorScheme = scheme, typography = Typography(
        headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
        headlineMedium = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
        titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
        bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp),
        labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    ), content = content)
}
