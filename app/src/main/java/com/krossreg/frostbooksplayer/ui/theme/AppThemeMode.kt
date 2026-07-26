package com.krossreg.frostbooksplayer.ui.theme

import androidx.appcompat.app.AppCompatDelegate

object AppThemeMode {
    const val AUTOMATIC_PREFERENCE = "system"

    @Suppress("DEPRECATION")
    fun nightMode(preference: String?): Int = when (preference) {
        "light", "eink" -> AppCompatDelegate.MODE_NIGHT_NO
        "dark" -> AppCompatDelegate.MODE_NIGHT_YES
        AUTOMATIC_PREFERENCE, null -> AppCompatDelegate.MODE_NIGHT_AUTO_TIME
        else -> AppCompatDelegate.MODE_NIGHT_AUTO_TIME
    }
}
