package com.krossreg.frostbooksplayer

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FeedbackEmailTest {
    @Test
    fun `mailto uri contains recipient subject and body`() {
        val uri = buildFeedbackMailtoUri(
            recipient = "arveenkb@gmail.com",
            subject = "FrostBooks feedback",
            body = "Hello from FrostBooks"
        )

        assertEquals("mailto", uri.scheme)
        assertEquals("arveenkb@gmail.com", uri.schemeSpecificPart.substringBefore('?'))
        assertEquals(
            "mailto:arveenkb@gmail.com" +
                "?subject=FrostBooks%20feedback" +
                "&body=Hello%20from%20FrostBooks",
            uri.toString()
        )
    }
}
