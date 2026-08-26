package com.krossreg.frostbooksplayer.utils

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ImageUtilsTest {

    @Test
    fun decodeSampledBitmapFromBytes_downsamplesLargeImage() {
        val source = Bitmap.createBitmap(2048, 1024, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream().use { output ->
            source.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }

        val decoded = ImageUtils.decodeSampledBitmapFromBytes(encoded, 256, 256)

        assertEquals(512, decoded?.width)
        assertEquals(256, decoded?.height)
    }

    @Test
    fun decodeSampledBitmapFromBytes_rejectsInvalidInput() {
        assertNull(ImageUtils.decodeSampledBitmapFromBytes(byteArrayOf(), 256, 256))
        assertNull(ImageUtils.decodeSampledBitmapFromBytes(byteArrayOf(1), 0, 256))
    }
}
