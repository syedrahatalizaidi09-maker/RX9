package com.rx9.proxy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rx9.proxy.data.Countries
import com.rx9.proxy.vpn.ProxyServer

@Composable
fun CountryScreen(
    current: String,
    customServer: String,
    onPick: (String) -> Unit,
    onSaveCustom: (String) -> Unit,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var showCustom by remember { mutableStateOf(false) }
    val q = query.trim()
    val filtered = remember(q) {
        if (q.isEmpty()) Countries.all
        else Countries.all.filter { it.name.contains(q, ignoreCase = true) || it.code.equals(q, ignoreCase = true) }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .systemBarsPadding()
            .imePadding()
    ) {
        TopBar("Choose location", onBack)
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            singleLine = true,
            placeholder = { Text("Search country (${Countries.all.size})") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            shape = RoundedCornerShape(14.dp),
        )
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            if (q.isEmpty()) {
                item { Header("Smart") }
                item {
                    CountryRow(Countries.flagOf(Countries.AUTO), "Auto (Fastest)",
                        "Best free server from any country", current == Countries.AUTO) { onPick(Countries.AUTO) }
                }
                item {
                    CountryRow(
                        Countries.flagOf(Countries.CUSTOM), "My Server",
                        if (customServer.isBlank()) "Add your own SOCKS5 / HTTP server" else customServer,
                        current == Countries.CUSTOM,
                        trailing = {
                            IconButton(onClick = { showCustom = true }) {
                                Icon(Icons.Filled.Edit, contentDescription = "Edit", tint = TextDim)
                            }
                        }
                    ) { if (customServer.isBlank()) showCustom = true else onPick(Countries.CUSTOM) }
                }
                item { Header("Popular") }
                items(Countries.popular, key = { "p_" + it.code }) { c ->
                    CountryRow(c.flag, c.name, null, current == c.code) { onPick(c.code) }
                }
                item { Header("All countries") }
            }
            items(filtered, key = { it.code }) { c ->
                CountryRow(c.flag, c.name, null, current == c.code) { onPick(c.code) }
            }
        }
    }

    if (showCustom) {
        CustomServerDialog(
            initial = customServer,
            onDismiss = { showCustom = false },
            onSave = {
                onSaveCustom(it)
                showCustom = false
                onPick(Countries.CUSTOM)
            }
        )
    }
}

@Composable
private fun Header(text: String) {
    Text(
        text.uppercase(), color = TextDim, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        letterSpacing = 1.5.sp, modifier = Modifier.padding(start = 8.dp, top = 16.dp, bottom = 6.dp)
    )
}

@Composable
private fun CountryRow(
    flag: String,
    name: String,
    subtitle: String?,
    selected: Boolean,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) CardBorder else CardBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(flag, fontSize = 26.sp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            if (subtitle != null) Text(subtitle, color = TextDim, fontSize = 12.sp, maxLines = 1)
        }
        trailing?.invoke()
        if (selected) Icon(Icons.Filled.Check, contentDescription = "Selected", tint = Accent)
    }
}

@Composable
private fun CustomServerDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val valid = ProxyServer.parse(text) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("My Server") },
        text = {
            Column {
                Text(
                    "Enter your own proxy server:\n• socks5://host:port\n• socks5://user:pass@host:port\n• http://host:port",
                    color = TextDim, fontSize = 13.sp
                )
                Spacer(Modifier.width(1.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    isError = text.isNotBlank() && !valid,
                    placeholder = { Text("socks5://1.2.3.4:1080") },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text.trim()) }, enabled = valid) { Text("Save & use") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
