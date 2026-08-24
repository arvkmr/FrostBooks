package com.krossreg.frostbooksplayer.core.tts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.krossreg.frostbooksplayer.R
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Exercises the Supertonic engine's preference-driven language resolution on
 * the JVM. No native synthesis is touched: [SupertonicTtsEngine.getInstance]
 * only builds bookkeeping state until ensureReady() runs on a device.
 */
@RunWith(RobolectricTestRunner::class)
class SupertonicLanguageTagTest {

    private lateinit var context: Context
    private lateinit var engine: SupertonicTtsEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val prefs = context.getSharedPreferences(
            context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE,
        )
        prefs.edit().clear().commit()
        // Robolectric rebuilds the application per test method while JVM statics
        // survive, so drop any singleton bound to a previous application.
        SupertonicTtsEngine.resetInstanceForTest()
        engine = SupertonicTtsEngine.getInstance(context)
    }

    private fun setLanguage(value: String?) {
        val prefs = context.getSharedPreferences(
            context.getString(R.string.preferences_open_books), Context.MODE_PRIVATE,
        )
        prefs.edit().putString("tts_language", value).commit()
    }

    @Test
    fun `region codes reduce to the base language`() {
        setLanguage("en-US")
        assertEquals("en", engine.resolveLanguageTag())
        setLanguage("fr-FR")
        assertEquals("fr", engine.resolveLanguageTag())
        setLanguage("zh_CN")
        assertEquals("zh", engine.resolveLanguageTag())
    }

    @Test
    fun `missing or automatic language defaults to english`() {
        setLanguage(null)
        assertEquals("en", engine.resolveLanguageTag())
        setLanguage("")
        assertEquals("en", engine.resolveLanguageTag())
        setLanguage("auto")
        assertEquals("en", engine.resolveLanguageTag())
    }

    @Test
    fun `bare language codes pass through lowercase`() {
        setLanguage("DE")
        assertEquals("de", engine.resolveLanguageTag())
    }
}
