package com.rx9.proxy

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.rx9.proxy.data.Phase
import com.rx9.proxy.data.Prefs
import com.rx9.proxy.data.Rx9State
import com.rx9.proxy.ui.AppsScreen
import com.rx9.proxy.ui.CountryScreen
import com.rx9.proxy.ui.HomeScreen
import com.rx9.proxy.ui.Rx9Theme
import com.rx9.proxy.vpn.Rx9VpnService

private enum class Screen { HOME, COUNTRY, APPS }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Rx9Theme { Rx9Root() }
        }
    }
}

@Composable
private fun Rx9Root() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val ui by Rx9State.state.collectAsState()

    var screen by remember { mutableStateOf(Screen.HOME) }
    var country by remember { mutableStateOf(prefs.country) }
    var secureMode by remember { mutableStateOf(prefs.serverMode == Prefs.SERVER_SECURE) }
    var secureCountry by remember { mutableStateOf(prefs.secureCountry) }
    var appMode by remember { mutableStateOf(prefs.appMode) }
    var selected by remember { mutableStateOf(prefs.selectedApps) }
    var customServer by remember { mutableStateOf(prefs.customServer) }
    var appsChanged by remember { mutableStateOf(false) }

    val vpnPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Rx9VpnService.send(ctx, Rx9VpnService.ACTION_CONNECT)
        } else {
            Toast.makeText(ctx, "VPN permission is needed to use RX9", Toast.LENGTH_LONG).show()
        }
    }
    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        // Ask once for notification permission (shows connection status / Disconnect button)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun startConnect() {
        if (appMode == Prefs.MODE_SELECTED && selected.isEmpty()) {
            Toast.makeText(ctx, "Select at least one app first", Toast.LENGTH_SHORT).show()
            screen = Screen.APPS
            return
        }
        val intent = VpnService.prepare(ctx)
        if (intent != null) vpnPermission.launch(intent)
        else Rx9VpnService.send(ctx, Rx9VpnService.ACTION_CONNECT)
    }

    BackHandler(enabled = screen != Screen.HOME) {
        if (screen == Screen.APPS && appsChanged && ui.phase == Phase.CONNECTED) {
            Rx9VpnService.send(ctx, Rx9VpnService.ACTION_REAPPLY)
        }
        appsChanged = false
        screen = Screen.HOME
    }

    when (screen) {
        Screen.HOME -> HomeScreen(
            ui = ui,
            country = if (secureMode) secureCountry else country,
            secureMode = secureMode,
            appMode = appMode,
            selectedCount = selected.size,
            onPower = {
                if (ui.phase == Phase.IDLE || ui.phase == Phase.ERROR) startConnect()
                else Rx9VpnService.send(ctx, Rx9VpnService.ACTION_DISCONNECT)
            },
            onCountry = { screen = Screen.COUNTRY },
            onApps = { screen = Screen.APPS },
            onNextServer = { Rx9VpnService.send(ctx, Rx9VpnService.ACTION_NEXT) },
        )

        Screen.COUNTRY -> CountryScreen(
            secureMode = secureMode,
            secureCountry = secureCountry,
            proxyCountry = country,
            customServer = customServer,
            onPick = { secure, code ->
                val changed = secure != secureMode || code != (if (secure) secureCountry else country)
                secureMode = secure
                prefs.serverMode = if (secure) Prefs.SERVER_SECURE else Prefs.SERVER_PROXY
                if (secure) { secureCountry = code; prefs.secureCountry = code }
                else { country = code; prefs.country = code }
                screen = Screen.HOME
                if (changed && Rx9State.isBusy) {
                    // Switch location while connected
                    Rx9VpnService.send(ctx, Rx9VpnService.ACTION_RECONNECT)
                }
            },
            onSaveCustom = {
                customServer = it
                prefs.customServer = it
            },
            onBack = { screen = Screen.HOME },
        )

        Screen.APPS -> AppsScreen(
            mode = appMode,
            selected = selected,
            onChange = { m, s ->
                appMode = m
                selected = s
                prefs.appMode = m
                prefs.selectedApps = s
                appsChanged = true
            },
            onBack = {
                if (appsChanged && ui.phase == Phase.CONNECTED) {
                    Rx9VpnService.send(ctx, Rx9VpnService.ACTION_REAPPLY)
                }
                appsChanged = false
                screen = Screen.HOME
            },
        )
    }
}
