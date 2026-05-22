package com.krossreg.frostbooksplayer.utils

import android.os.Build

object DeviceUtils {
    /**
     * Checks if the device is a known E-ink device (Boox, Onyx, Moaan, etc.)
     * This is used to apply specific UI optimizations like higher contrast, 
     * thicker icons, and heavier fonts.
     */
    fun isEinkDevice(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val mod = Build.MODEL.lowercase()
        return m.contains("onyx") ||
                m.contains("bigme") ||
                m.contains("boox") ||
               m.contains("boyue") || 
               m.contains("moaan") || 
               m.contains("pocketbook") || 
               m.contains("hisense") || 
               mod.contains("eink") || 
               mod.contains("epaper")
    }
}
