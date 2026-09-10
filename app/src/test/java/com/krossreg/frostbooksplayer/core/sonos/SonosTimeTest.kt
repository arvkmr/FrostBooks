package com.krossreg.frostbooksplayer.core.sonos

import org.junit.Assert.assertEquals
import org.junit.Test

class SonosTimeTest {

    @Test
    fun format_zero() {
        assertEquals("00:00:00", SonosTime.format(0f))
    }

    @Test
    fun format_secondsAndMinutes() {
        assertEquals("00:01:23", SonosTime.format(83f))
        assertEquals("00:59:59", SonosTime.format(3599f))
    }

    @Test
    fun format_hours() {
        assertEquals("01:00:00", SonosTime.format(3600f))
        assertEquals("02:03:04", SonosTime.format((2 * 3600 + 3 * 60 + 4).toFloat()))
    }

    @Test
    fun format_truncatesFraction() {
        assertEquals("00:00:01", SonosTime.format(1.9f))
    }

    @Test
    fun format_clampsNegative() {
        assertEquals("00:00:00", SonosTime.format(-5f))
    }

    @Test
    fun parse_standard() {
        assertEquals(83f, SonosTime.parseToSeconds("00:01:23"), 0.001f)
        assertEquals(7384f, SonosTime.parseToSeconds("02:03:04"), 0.001f)
    }

    @Test
    fun parse_singleDigitHour() {
        assertEquals(83f, SonosTime.parseToSeconds("0:01:23"), 0.001f)
    }

    @Test
    fun parse_handlesEmptyAndNotImplemented() {
        assertEquals(0f, SonosTime.parseToSeconds(""), 0.001f)
        assertEquals(0f, SonosTime.parseToSeconds(null), 0.001f)
        assertEquals(0f, SonosTime.parseToSeconds("NOT_IMPLEMENTED"), 0.001f)
    }

    @Test
    fun parse_handlesGarbage() {
        assertEquals(0f, SonosTime.parseToSeconds("abc"), 0.001f)
        assertEquals(0f, SonosTime.parseToSeconds("1:2"), 0.001f)
    }

    @Test
    fun roundTrip() {
        val seconds = 4271f
        assertEquals(seconds, SonosTime.parseToSeconds(SonosTime.format(seconds)), 0.001f)
    }
}

class SonosTimeLocaleTest {

    /**
     * The timestamp goes to the speaker, not the screen. Under a locale whose digits are not
     * Latin, a default-locale format emits characters Sonos rejects and the seek silently fails.
     */
    @org.junit.Test
    fun formatsAsciiDigitsUnderANonLatinDigitLocale() {
        val original = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"))
            org.junit.Assert.assertEquals("01:02:03", SonosTime.format(3723f))
        } finally {
            java.util.Locale.setDefault(original)
        }
    }
}
