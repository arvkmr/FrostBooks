package com.krossreg.frostbooksplayer.premium

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.android.billingclient.api.Purchase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
class PremiumEntitlementManagerTest {

    @Before
    fun resetEntitlement() {
        // The manager is a process-wide singleton; unit tests need a pristine instance.
        val instanceField = PremiumEntitlementManager::class.java.getDeclaredField("instance")
        instanceField.isAccessible = true
        instanceField.set(null, null)
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("premium_debug", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun newManager(): PremiumEntitlementManager =
        PremiumEntitlementManager.get(RuntimeEnvironment.getApplication())

    private fun processPurchases(manager: PremiumEntitlementManager, purchases: List<Purchase>) {
        val method = PremiumEntitlementManager::class.java
            .getDeclaredMethod("processPurchases", List::class.java)
        method.isAccessible = true
        method.invoke(manager, purchases)
    }

    private fun premiumPurchase(): Purchase = Purchase(
        """{"productIds":["premium"],"purchaseState":0,"purchaseToken":"token","acknowledged":true}""",
        "",
    )

    @Test
    fun `unknown billing state allows listening and reading`() = withFreshActivity { activity ->
        val manager = newManager()

        assertEquals(PremiumEntitlementManager.State.UNKNOWN, manager.state.value)
        assertFalse(manager.isPremium)
        assertTrue(manager.canUsePremiumFeatures)
        assertTrue(manager.requirePremium(activity, "Listening"))
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun `confirmed free state blocks features and shows the paywall`() = withFreshActivity { activity ->
        val manager = newManager()
        processPurchases(manager, emptyList())

        assertEquals(PremiumEntitlementManager.State.FREE, manager.state.value)
        assertFalse(manager.canUsePremiumFeatures)
        assertFalse(manager.requirePremium(activity, "Reading"))

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotNull(dialog)
        assertNotNull(dialog.getButton(AlertDialog.BUTTON_POSITIVE))
        assertNotNull(dialog.getButton(AlertDialog.BUTTON_NEUTRAL))
    }

    @Test
    fun `premium purchase unlocks features without a paywall`() = withFreshActivity { activity ->
        val manager = newManager()
        processPurchases(manager, listOf(premiumPurchase()))

        assertEquals(PremiumEntitlementManager.State.PREMIUM, manager.state.value)
        assertTrue(manager.isPremium)
        assertTrue(manager.canUsePremiumFeatures)
        assertTrue(manager.requirePremium(activity, "Listening"))
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun `debug override exercises premium paths without billing`() = withFreshActivity { activity ->
        val manager = newManager()
        processPurchases(manager, emptyList())
        assertEquals(PremiumEntitlementManager.State.FREE, manager.state.value)

        assertTrue(manager.canOverrideForDebugging)
        manager.setDebugPremiumEnabled(true)
        assertTrue(manager.isPremium)
        assertTrue(manager.requirePremium(activity, "Listening"))

        manager.setDebugPremiumEnabled(false)
        assertEquals(PremiumEntitlementManager.State.FREE, manager.state.value)
        assertFalse(manager.canUsePremiumFeatures)
    }

    private fun withFreshActivity(block: (AppCompatActivity) -> Unit) {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        controller.setup()
        block(controller.get())
    }
}
