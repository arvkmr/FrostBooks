package com.krossreg.frostbooksplayer.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SquareCoverArtTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `portrait cover becomes square and keeps undistorted foreground`() {
        val source = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        val destination = temporaryFolder.newFile("portrait_square.jpg")
        val sourceArchive = temporaryFolder.newFile("portrait.original").apply { delete() }

        val generated = SquareCoverArt.generateIfNeeded(
            source.toJpeg(),
            destination,
            sourceArchive,
        )
        val decoded = BitmapFactory.decodeFile(generated!!.file.absolutePath)
        val archived = BitmapFactory.decodeFile(sourceArchive.absolutePath)

        assertEquals(decoded.width, decoded.height)
        assertEquals(200, decoded.width)
        assertTrue(destination.length() > 0)
        assertEquals(100, archived.width)
        assertEquals(200, archived.height)
        // The foreground fills the full height without changing its 1:2 aspect ratio.
        assertEquals(Rect(50, 0, 150, 200), SquareCoverArt.foregroundBounds(100, 200, 200))
    }

    @Test
    fun `already-square cover is not regenerated`() {
        val source = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }
        val destination = temporaryFolder.newFile("unused.jpg").apply { delete() }

        val generated = SquareCoverArt.generateIfNeeded(source.toJpeg(), destination)

        assertNull(generated)
        assertTrue(!destination.exists())
    }

    @Test
    fun `strong blur spreads detail while preserving overall color`() {
        val black = Color.BLACK
        val white = Color.WHITE
        val pixels = IntArray(9 * 9) { black }.apply { this[4 * 9 + 4] = white }

        val blurred = SquareCoverArt.blurPixels(pixels, 9, 9, radius = 2, passes = 3)

        val center = Color.red(blurred[4 * 9 + 4])
        val neighbor = Color.red(blurred[4 * 9 + 3])
        assertTrue(center in 1..254)
        assertTrue(neighbor > 0)
    }

    private fun Bitmap.toJpeg(): ByteArray = ByteArrayOutputStream().use { output ->
        compress(Bitmap.CompressFormat.JPEG, 100, output)
        output.toByteArray()
    }
}
