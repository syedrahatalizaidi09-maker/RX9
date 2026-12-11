package com.rx9.proxy.data

import java.util.Locale

data class Country(val code: String, val name: String) {
    val flag: String get() = Countries.flagOf(code)
}

object Countries {
    const val AUTO = "AUTO"
    const val CUSTOM = "CUSTOM"

    val popularCodes = listOf(
        "US", "GB", "DE", "NL", "FR", "CA", "SG", "JP", "IN", "AE", "TR", "SA", "PK", "HK"
    )

    /** Every country in the world (ISO 3166), sorted by English name */
    val all: List<Country> by lazy {
        Locale.getISOCountries()
            .map { Country(it, displayName(it)) }
            .sortedBy { it.name }
    }

    val popular: List<Country> by lazy {
        popularCodes.map { Country(it, displayName(it)) }
    }

    @Suppress("DEPRECATION")
    private fun displayName(code: String): String =
        Locale("", code).getDisplayCountry(Locale.ENGLISH).ifBlank { code }

    fun nameOf(code: String): String = when (code) {
        AUTO -> "Auto (Fastest)"
        CUSTOM -> "My Server"
        else -> displayName(code)
    }

    fun flagOf(code: String): String {
        if (code == AUTO) return "🌐"   // globe
        if (code == CUSTOM) return "🔒" // lock
        if (code.length != 2) return "🌐"
        val up = code.uppercase(Locale.ROOT)
        val first = Character.codePointAt(up, 0) - 0x41 + 0x1F1E6
        val second = Character.codePointAt(up, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }
}
