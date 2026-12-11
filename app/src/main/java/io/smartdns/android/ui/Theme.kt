package io.smartdns.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Brand = Color(0xFF1B7F3B)
private val BrandLight = Color(0xFF7ED957)

@Composable
fun SmartDnsTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) {
        darkColorScheme(primary = BrandLight, secondary = Color(0xFF4FA3FF))
    } else {
        lightColorScheme(primary = Brand, secondary = Color(0xFF1565C0))
    }
    MaterialTheme(colorScheme = colors, content = content)
}