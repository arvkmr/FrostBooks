package com.krossreg.frostbooksplayer.core.sonos

import java.util.Locale

/**
 * Pure, Android-free conversions between seconds and the `HH:MM:SS` timestamp
 * format that Sonos UPnP uses for `Seek` targets and reports in
 * `GetPositionInfo` (`RelTime` / `TrackDuration`).
 *
 * Kept as a pure object so it can be unit-tested under `src/test/` per the
 * project's testing convention.
 */
object SonosTime {

    /** Format a (non-negative) number of seconds as `HH:MM:SS`. */
    fun format(seconds: Float): String {
        val total = seconds.toLong().coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        // Locale.ROOT, not the device locale: this is a UPnP wire value, and a locale with
        // non-Latin digits (fa, ar-EG, some hi variants) would emit a timestamp the speaker
        // rejects, so seeking would silently fail for those users.
        return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
    }

    /**
     * Parse a Sonos timestamp (`H:MM:SS`, `HH:MM:SS`, or empty /
     * `NOT_IMPLEMENTED`) into seconds. Returns 0 for anything unparseable so a
     * transient/garbled response never throws on the player loop.
     */
    fun parseToSeconds(hms: String?): Float {
        if (hms.isNullOrBlank() || hms == "NOT_IMPLEMENTED") return 0f
        val parts = hms.trim().split(":")
        if (parts.size != 3) return 0f
        val h = parts[0].toLongOrNull() ?: return 0f
        val m = parts[1].toLongOrNull() ?: return 0f
        val s = parts[2].toLongOrNull() ?: return 0f
        return (h * 3600 + m * 60 + s).toFloat()
    }
}
