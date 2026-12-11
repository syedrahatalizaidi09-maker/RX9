package com.rx9.proxy.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Bg = Color(0xFF0B1020)
val Bg2 = Color(0xFF121A33)
val CardBg = Color(0xFF18213F)
val CardBorder = Color(0xFF26315A)
val Accent = Color(0xFF22E58B)
val Amber = Color(0xFFFFB300)
val Danger = Color(0xFFFF5370)
val TextMain = Color(0xFFEFF3FF)
val TextDim = Color(0xFF8E9AC2)

@Composable
fun Rx9Theme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Bg,
            secondary = Accent,
            background = Bg,
            surface = CardBg,
            onSurface = TextMain,
            onBackground = TextMain,
            surfaceVariant = CardBg,
            onSurfaceVariant = TextDim,
            outline = CardBorder,
        ),
        content = content
    )
}

@Composable
fun TopBar(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextMain)
        }
        Text(title, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
    }
}
