package com.rx9.proxy.data

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("rx9", Context.MODE_PRIVATE)

    var country: String
        get() = sp.getString("country", Countries.AUTO) ?: Countries.AUTO
        set(v) = sp.edit().putString("country", v).apply()

    /** SERVER_SECURE = encrypted VPN Gate (SSTP), SERVER_PROXY = free public proxies */
    var serverMode: String
        get() = sp.getString("server_mode", SERVER_SECURE) ?: SERVER_SECURE
        set(v) = sp.edit().putString("server_mode", v).apply()

    /** Country for Secure mode (VPN Gate) */
    var secureCountry: String
        get() = sp.getString("secure_country", Countries.AUTO) ?: Countries.AUTO
        set(v) = sp.edit().putString("secure_country", v).apply()

    /** Country currently in use for the selected mode */
    val activeCountry: String
        get() = if (serverMode == SERVER_SECURE) secureCountry else country

    /** MODE_ALL = every app uses RX9, MODE_SELECTED = only the chosen apps */
    var appMode: String
        get() = sp.getString("app_mode", MODE_ALL) ?: MODE_ALL
        set(v) = sp.edit().putString("app_mode", v).apply()

    var selectedApps: Set<String>
        get() = sp.getStringSet("apps", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("apps", HashSet(v)).apply()

    /** e.g. socks5://user:pass@1.2.3.4:1080 or http://1.2.3.4:8080 */
    var customServer: String
        get() = sp.getString("custom", "") ?: ""
        set(v) = sp.edit().putString("custom", v).apply()

    companion object {
        const val MODE_ALL = "ALL"
        const val MODE_SELECTED = "SELECTED"
        const val SERVER_SECURE = "SECURE"
        const val SERVER_PROXY = "PROXY"
    }
}
