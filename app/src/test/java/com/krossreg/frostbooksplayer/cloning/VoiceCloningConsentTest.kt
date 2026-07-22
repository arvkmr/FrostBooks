package com.krossreg.frostbooksplayer.cloning

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoiceCloningConsentTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("voice_cloning_consent", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun consentIsRequiredUntilExplicitlyRecorded() {
        assertFalse(VoiceCloningConsent.hasAccepted(context))

        VoiceCloningConsent.recordAcceptance(context)

        assertTrue(VoiceCloningConsent.hasAccepted(context))
    }
}
