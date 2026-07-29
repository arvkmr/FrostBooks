package com.krossreg.frostbooksplayer.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AndroidAutoArtworkProviderTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun storedArtwork_prefersInlineBytes() {
        val inline = byteArrayOf(1, 2, 3)

        val actual = openStoredAudiobookArtwork(context, inline, "/missing/cover.jpg")
            ?.use { it.readBytes() }

        assertArrayEquals(inline, actual)
    }

    @Test
    fun storedArtwork_fallsBackToTheCommonLocalPathRepresentation() {
        val expected = byteArrayOf(4, 5, 6)
        val cover = File.createTempFile("android-auto-cover", ".jpg", context.cacheDir)
        try {
            cover.writeBytes(expected)

            val actual = openStoredAudiobookArtwork(context, byteArrayOf(), cover.absolutePath)
                ?.use { it.readBytes() }

            assertArrayEquals(expected, actual)
        } finally {
            assertTrue(cover.delete())
        }
    }
}
