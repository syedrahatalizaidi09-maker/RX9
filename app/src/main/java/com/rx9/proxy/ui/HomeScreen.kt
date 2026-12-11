package com.rx9.proxy.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rx9.proxy.data.Countries
import com.rx9.proxy.data.Phase
import com.rx9.proxy.data.Prefs
import com.rx9.proxy.data.UiState
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    ui: UiState,
    country: String,
    secureMode: Boolean,
    appMode: String,
    selectedCount: Int,
    onPower: () -> Unit,
    onCountry: () -> Unit,
    onApps: () -> Unit,
    onNextServer: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Bg2, Bg)))
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Header
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("RX9", color = Accent, fontSize = 30.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.width(8.dp))
                Text("PROXY", color = TextDim, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = 3.sp, modifier = Modifier.padding(top = 8.dp))
            }

            Spacer(Modifier.height(36.dp))
            PowerButton(ui.phase, onPower)
            Spacer(Modifier.height(24.dp))

            val title = when (ui.phase) {
                Phase.IDLE -> "Not connected"
                Phase.FINDING -> "Finding servers…"
                Phase.CONNECTING -> "Connecting…"
                Phase.CONNECTED -> "Connected"
                Phase.ERROR -> "Couldn't connect"
            }
            val titleColor = when (ui.phase) {
                Phase.CONNECTED -> Accent
                Phase.ERROR -> Danger
                Phase.FINDING, Phase.CONNECTING -> Amber
                else -> TextMain
            }
            Text(title, color = titleColor, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            val sub = when (ui.phase) {
                Phase.IDLE -> "Tap the button to connect"
                Phase.CONNECTED -> (if (ui.secure) "🔒 Encrypted  •  " else "") +
                    "${Countries.flagOf(ui.countryCode)} ${Countries.nameOf(ui.countryCode)}"
                else -> ui.message
            }
            Text(sub, color = TextDim, fontSize = 14.sp, textAlign = TextAlign.Center)

            if (ui.phase == Phase.CONNECTED) {
                Spacer(Modifier.height(18.dp))
                ConnectedInfo(ui)
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onNextServer,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Accent)
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Change server")
                }
            }

            Spacer(Modifier.height(28.dp))

            SettingCard(
                leading = Countries.flagOf(country),
                title = Countries.nameOf(country),
                subtitle = if (secureMode) "🔒 Secure (encrypted)  •  tap to change"
                else "🌐 Free proxy  •  tap to change",
                onClick = onCountry
            )
            Spacer(Modifier.height(12.dp))
            SettingCard(
                leading = "📱",
                title = if (appMode == Prefs.MODE_SELECTED) "$selectedCount apps selected" else "All apps",
                subtitle = "Apps using RX9  •  tap to choose apps",
                onClick = onApps
            )

            Spacer(Modifier.height(20.dp))
            Text(
                if (secureMode) "Secure servers: VPN Gate volunteer network (vpngate.net). Encrypted, but run by volunteers — avoid banking on free servers."
                else "Free proxies are NOT encrypted and may not open blocked sites. Use Secure mode for that.",
                color = TextDim.copy(alpha = 0.7f), fontSize = 11.sp, textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun ConnectedInfo(ui: UiState) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(ui.connectedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val secs = if (ui.connectedAt > 0) (now - ui.connectedAt) / 1000 else 0
    val time = String.format("%02d:%02d:%02d", secs / 3600, (secs % 3600) / 60, secs % 60)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
            .padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        InfoCell("Time", time)
        InfoCell("Ping", if (ui.pingMs > 0) "${ui.pingMs} ms" else "—")
        InfoCell("Data", formatBytes(ui.bytes))
        InfoCell("Type", ui.typeLabel.ifBlank { "—" })
    }
    if (ui.serverLabel.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text("Server ${ui.serverLabel}  •  ${ui.serversFound} found", color = TextDim, fontSize = 12.sp)
    }
}

@Composable
private fun InfoCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(label, color = TextDim, fontSize = 11.sp)
    }
}

private fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.2f GB", b / 1073741824.0)
    b >= 1L shl 20 -> String.format("%.1f MB", b / 1048576.0)
    b >= 1L shl 10 -> String.format("%.0f KB", b / 1024.0)
    else -> "$b B"
}

@Composable
private fun SettingCard(leading: String, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(leading, fontSize = 28.sp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = TextDim, fontSize = 12.sp)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = TextDim)
    }
}

@Composable
private fun PowerButton(phase: Phase, onClick: () -> Unit) {
    val busy = phase == Phase.FINDING || phase == Phase.CONNECTING
    val color by animateColorAsState(
        when (phase) {
            Phase.CONNECTED -> Accent
            Phase.FINDING, Phase.CONNECTING -> Amber
            Phase.ERROR -> Danger
            Phase.IDLE -> Color(0xFF5B6795)
        }, label = "power"
    )
    val transition = rememberInfiniteTransition(label = "spin")
    val angle by transition.animateFloat(
        0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "angle"
    )
    val pulse by transition.animateFloat(
        0.92f, 1.06f, infiniteRepeatable(tween(1400), RepeatMode.Reverse), label = "pulse"
    )

    Box(
        Modifier
            .size(220.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(220.dp)) {
            val c = Offset(size.width / 2, size.height / 2)
            val r = size.minDimension / 2
            // glow
            val glowScale = if (phase == Phase.CONNECTED) pulse else 1f
            drawCircle(
                Brush.radialGradient(
                    listOf(color.copy(alpha = 0.35f), Color.Transparent),
                    center = c, radius = r * glowScale
                ),
                radius = r * glowScale, center = c
            )
            // outer ring
            drawCircle(color.copy(alpha = 0.25f), radius = r * 0.78f, center = c, style = Stroke(6.dp.toPx()))
            if (busy) {
                val ringR = r * 0.78f
                drawArc(
                    color, startAngle = angle, sweepAngle = 90f, useCenter = false,
                    topLeft = Offset(c.x - ringR, c.y - ringR), size = Size(ringR * 2, ringR * 2),
                    style = Stroke(6.dp.toPx(), cap = StrokeCap.Round)
                )
            }
            // inner disc
            drawCircle(
                if (phase == Phase.CONNECTED) color else Color(0xFF1C2548),
                radius = r * 0.62f, center = c
            )
            // power symbol
            val iconColor = if (phase == Phase.CONNECTED) Bg else color
            val ir = r * 0.24f
            val sw = 7.dp.toPx()
            drawArc(
                iconColor, startAngle = -60f, sweepAngle = 300f, useCenter = false,
                topLeft = Offset(c.x - ir, c.y - ir), size = Size(ir * 2, ir * 2),
                style = Stroke(sw, cap = StrokeCap.Round)
            )
            drawLine(
                iconColor, Offset(c.x, c.y - ir * 1.25f), Offset(c.x, c.y - ir * 0.15f),
                strokeWidth = sw, cap = StrokeCap.Round
            )
        }
    }
}
