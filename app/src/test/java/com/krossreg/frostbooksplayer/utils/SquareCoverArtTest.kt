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
    fun `palette selects one dominant color from each image quadrant`() {
        val red = Color.rgb(220, 30, 20)
        val green = Color.rgb(30, 210, 40)
        val blue = Color.rgb(20, 60, 210)
        val yellow = Color.rgb(220, 200, 20)
        val pixels = intArrayOf(
            red, red, green, green,
            red, Color.TRANSPARENT, green, green,
            blue, blue, yellow, yellow,
            blue, blue, yellow, yellow,
        )

        val palette = SquareCoverArt.quadrantDominantColors(pixels, 4, 4)

        assertTrue(Color.red(palette[0]) > 180)
        assertTrue(Color.green(palette[1]) > 170)
        assertTrue(Color.blue(palette[2]) > 170)
        assertTrue(Color.red(palette[3]) > 180 && Color.green(palette[3]) > 160)
    }

    @Test
    fun `chromatic quadrant color is not swallowed by a larger black area`() {
        val black = Color.rgb(5, 5, 5)
        val red = Color.rgb(220, 25, 20)
        val pixels = intArrayOf(
            black, red, black, red,
            black, black, black, black,
            black, red, black, red,
            black, black, black, black,
        )

        val palette = SquareCoverArt.quadrantDominantColors(pixels, 4, 4)

        palette.forEach { assertTrue(Color.red(it) > 180) }
    }

    private fun Bitmap.toJpeg(): ByteArray = ByteArrayOutputStream().use { output ->
        compress(Bitmap.CompressFormat.JPEG, 100, output)
        output.toByteArray()
    }
}
