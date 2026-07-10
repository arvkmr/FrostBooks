package com.krossreg.frostbooksplayer.premium

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.core.content.edit
import androidx.appcompat.app.AlertDialog
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.krossreg.frostbooksplayer.core.voice.VoiceCatalog

/**
 * The sole client-side source of truth for the permanent FrostBooks Premium purchase.
 * A backend should verify purchase tokens for stronger fraud protection when one exists.
 */
class PremiumEntitlementManager private constructor(context: Context) {

    enum class State { UNKNOWN, FREE, PREMIUM }

    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(State.UNKNOWN)
    val state: StateFlow<State> = _state
    val isPremium: Boolean get() = _state.value == State.PREMIUM

    /** Unknown entitlement is deliberately restricted to the free defaults. */
    fun allowedVoiceName(name: String): String = if (isPremium || VoiceCatalog.isFreeVoice(name)) name else "alba"

    fun sanitizeSavedVoice(preferences: SharedPreferences): String {
        val saved = preferences.getString("tts_voice", "alba") ?: "alba"
        return allowedVoiceName(saved).also { allowed ->
            if (allowed != saved) preferences.edit { putString("tts_voice", allowed) }
        }
    }

    private val billingClient = BillingClient.newBuilder(appContext)
        .setListener { result, purchases ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                processPurchases(purchases.orEmpty())
            }
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    @Volatile private var connecting = false
    private val pendingConnectionCallbacks = mutableListOf<(Boolean) -> Unit>()

    fun refresh() {
        runWhenReady { ready -> if (ready) queryOwnedPurchases() }
    }

    /** Shows one reusable explanation before entering the Google Play purchase flow. */
    fun showPaywall(activity: Activity, feature: String) {
        if (isPremium) return
        fetchProductDetails { details ->
            if (details == null) {
                Toast.makeText(activity, "Premium is unavailable. Check your Play Store connection and try again.", Toast.LENGTH_LONG).show()
                return@fetchProductDetails
            }
            val offer = details.oneTimePurchaseOfferDetailsList?.firstOrNull()
            val price = offer?.formattedPrice ?: ""
            AlertDialog.Builder(activity)
                .setTitle("FrostBooks Premium")
                .setMessage("Unlock $feature, voice cloning, Goodreads and StoryGraph sync, and every AI voice.${if (price.isBlank()) "" else "\n\nOne-time purchase: $price"}")
                .setPositiveButton(if (price.isBlank()) "Buy Premium" else "Buy for $price") { _, _ ->
                    launchPurchase(activity, details)
                }
                .setNeutralButton("Restore purchases") { _, _ -> refresh() }
                .setNegativeButton("Not now", null)
                .show()
        }
    }

    fun launchPurchase(activity: Activity) {
        fetchProductDetails { details ->
            if (details == null) {
                Toast.makeText(activity, "Premium is unavailable. Check your Play Store connection and try again.", Toast.LENGTH_LONG).show()
            } else {
                launchPurchase(activity, details)
            }
        }
    }

    private fun launchPurchase(activity: Activity, details: ProductDetails) {
        val offerToken = details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken
        if (offerToken.isNullOrBlank()) {
            Toast.makeText(activity, "No eligible Premium offer is available.", Toast.LENGTH_LONG).show()
            return
        }
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(
                BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(details)
                    .setOfferToken(offerToken)
                    .build()
            ))
            .build()
        val result = billingClient.launchBillingFlow(activity, params)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            Toast.makeText(activity, "Unable to open Google Play: ${result.debugMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun fetchProductDetails(callback: (ProductDetails?) -> Unit) {
        if (!billingClient.isReady) {
            runWhenReady { ready ->
                if (ready) fetchProductDetails(callback) else callback(null)
            }
            return
        }
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(listOf(
                QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(PRODUCT_ID)
                    .setProductType(BillingClient.ProductType.INAPP)
                    .build()
            ))
            .build()
        billingClient.queryProductDetailsAsync(params) { result, productResult ->
            callback(
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    productResult.productDetailsList.firstOrNull()
                } else null
            )
        }
    }

    private fun queryOwnedPurchases() {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        billingClient.queryPurchasesAsync(params) { result, purchases ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                processPurchases(purchases)
            }
        }
    }

    private fun processPurchases(purchases: List<Purchase>) {
        val premiumPurchase = purchases.firstOrNull { purchase ->
            PRODUCT_ID in purchase.products && purchase.purchaseState == Purchase.PurchaseState.PURCHASED
        }
        _state.value = if (premiumPurchase == null) State.FREE else State.PREMIUM
        premiumPurchase?.takeIf { !it.isAcknowledged }?.let { purchase ->
            billingClient.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
            ) { /* The owned purchase remains valid even if acknowledgement is retried later. */ }
        }
    }

    private fun runWhenReady(callback: (Boolean) -> Unit) {
        if (billingClient.isReady) {
            callback(true)
            return
        }
        val shouldConnect = synchronized(pendingConnectionCallbacks) {
            pendingConnectionCallbacks += callback
            if (connecting) false else {
                connecting = true
                true
            }
        }
        if (!shouldConnect) return
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                val callbacks = synchronized(pendingConnectionCallbacks) {
                    connecting = false
                    pendingConnectionCallbacks.toList().also { pendingConnectionCallbacks.clear() }
                }
                val ready = result.responseCode == BillingClient.BillingResponseCode.OK
                callbacks.forEach { it(ready) }
            }

            override fun onBillingServiceDisconnected() = Unit
        })
    }

    companion object {
        const val PRODUCT_ID = "premium"

        @Volatile private var instance: PremiumEntitlementManager? = null

        fun get(context: Context): PremiumEntitlementManager = instance ?: synchronized(this) {
            instance ?: PremiumEntitlementManager(context).also { instance = it }
        }
    }
}
