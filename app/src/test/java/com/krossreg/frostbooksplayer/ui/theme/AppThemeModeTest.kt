package com.krossreg.frostbooksplayer.ui.theme

import androidx.appcompat.app.AppCompatDelegate
import org.junit.Assert.assertEquals
import org.junit.Test

class AppThemeModeTest {
    @Test
    fun `system preference uses time based automatic mode`() {
        @Suppress("DEPRECATION")
        val expected = AppCompatDelegate.MODE_NIGHT_AUTO_TIME

        assertEquals(expected, AppThemeMode.nightMode("system"))
        assertEquals(expected, AppThemeMode.nightMode(null))
    }

    @Test
    fun `explicit and eink preferences keep their fixed modes`() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppThemeMode.nightMode("light"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppThemeMode.nightMode("dark"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppThemeMode.nightMode("eink"))
    }
}
