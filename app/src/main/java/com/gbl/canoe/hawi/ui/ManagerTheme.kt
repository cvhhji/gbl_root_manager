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
        "green" -> if (dark) Color(0xFF2CC894) else Color(0xFF137757)
        "violet" -> if (dark) Color(0xFF9A8AFF) else Color(0xFF6C5CE7)
        "amber" -> if (dark) Color(0xFFFBB552) else Color(0xFF9A5B05)
        else -> if (dark) Color(0xFF8AB5F4) else Color(0xFF2467BE)
    }
    val scheme = if (dark) darkColorScheme(
        primary = primary, onPrimary = Color(0xFF102432),
        background = Color(0xFF101318), surface = Color(0xFF191E26),
        surfaceContainer = Color(0xFF1E2530), surfaceContainerLow = Color(0xFF171C24),
        surfaceContainerHigh = Color(0xFF242C37),
        onSurface = Color(0xFFEBEEF5), onSurfaceVariant = Color(0xFFACB6C6),
        outline = Color(0xFF68758A), outlineVariant = Color(0xFF364252), error = Color(0xFFFF8D87),
        primaryContainer = primary.copy(alpha = 0.12f), onPrimaryContainer = primary,
    ) else lightColorScheme(
        primary = primary, onPrimary = Color.White,
        background = Color(0xFFF2F5F9), surface = Color(0xFFFCFDFF),
        surfaceContainer = Color(0xFFEBF0F7), surfaceContainerLow = Color(0xFFF7F9FC),
        surfaceContainerHigh = Color(0xFFE4EBF4),
        onSurface = Color(0xFF202C3E), onSurfaceVariant = Color(0xFF647186),
        outline = Color(0xFF8190A4), outlineVariant = Color(0xFFD5DFEC), error = Color(0xFFBD302B),
        primaryContainer = primary.copy(alpha = 0.07f), onPrimaryContainer = primary,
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
