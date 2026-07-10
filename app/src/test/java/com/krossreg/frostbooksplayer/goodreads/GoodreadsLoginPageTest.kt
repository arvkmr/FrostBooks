package com.krossreg.frostbooksplayer.goodreads

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoodreadsLoginPageTest {
    @Test
    fun `only Goodreads pages can complete the WebView login`() {
        assertTrue(GoodreadsLoginPage.isGoodreadsPage("https://www.goodreads.com/"))
        assertTrue(GoodreadsLoginPage.isGoodreadsPage("https://auth.goodreads.com/user/sign_in"))
        assertFalse(GoodreadsLoginPage.isGoodreadsPage("https://www.amazon.com/ap/signin"))
        assertFalse(GoodreadsLoginPage.isGoodreadsPage("https://notgoodreads.com/"))
    }
}
