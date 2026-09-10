package com.krossreg.frostbooksplayer.premium

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.core.content.edit
import androidx.appcompat.app.AlertDialog
import com.krossreg.frostbooksplayer.BuildConfig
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
import com.krossreg.frostbooksplayer.R

/**
 * The sole client-side source of truth for the permanent FrostBooks Premium purchase.
 * A backend should verify purchase tokens for stronger fraud protection when one exists.
 */
class PremiumEntitlementManager private constructor(context: Context) {

    enum class State { UNKNOWN, FREE, PREMIUM }

    private val appContext = context.applicationContext
    private val debugPreferences = appContext.getSharedPreferences(DEBUG_PREFS, Context.MODE_PRIVATE)
    private val cachePreferences = appContext.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)

    /**
     * The last verdict Google Play actually gave us, so it survives a restart with no Play
     * connection. Without it, every offline launch started at UNKNOWN, which the gate below
     * treats as entitled -- a device that never reached Billing kept Premium indefinitely.
     */
    private var billingState = readCachedState()
    private val _state = MutableStateFlow(
        if (BuildConfig.DEBUG && debugPreferences.getBoolean(DEBUG_OVERRIDE_KEY, false)) State.PREMIUM
        else billingState
    )
    val state: StateFlow<State> = _state
    val isPremium: Boolean get() = _state.value == State.PREMIUM
    val canOverrideForDebugging: Boolean get() = BuildConfig.DEBUG

    /**
     * Offline-friendly gate: while the state is UNKNOWN -- Play has never answered on this
     * install -- listening and reading stay available, so a first launch without connectivity is
     * never blocked. A FREE verdict blocks them, and is now remembered across restarts, so
     * turning off the network no longer restores entitlement. A PREMIUM verdict is remembered
     * too, so a paying user is never blocked while offline.
     */
    val canUsePremiumFeatures: Boolean get() = _state.value != State.FREE

    /** Returns true when the action may proceed; otherwise shows the paywall and returns false. */
    fun requirePremium(activity: Activity, feature: String): Boolean {
        if (canUsePremiumFeatures) return true
        showPaywall(activity, feature)
        return false
    }
    val debugPremiumEnabled: Boolean get() = BuildConfig.DEBUG && debugPreferences.getBoolean(DEBUG_OVERRIDE_KEY, false)

    /** Debug builds can exercise every Premium path without a Play Store transaction. */
    fun setDebugPremiumEnabled(enabled: Boolean) {
        if (!BuildConfig.DEBUG) return
        debugPreferences.edit { putBoolean(DEBUG_OVERRIDE_KEY, enabled) }
        _state.value = if (enabled) State.PREMIUM else billingState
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
        // The explanation must not depend on Play Store availability. Product details
        // are only required once the user explicitly chooses to purchase.
        AlertDialog.Builder(activity)
            .setTitle(R.string.msg_frostbooks_premium)
            .setMessage("Unlock $feature with FrostBooks Premium — a one-time purchase.")
            .setPositiveButton(R.string.msg_buy_premium) { _, _ -> launchPurchase(activity) }
            .setNeutralButton(R.string.msg_restore_purchases) { _, _ -> refresh() }
            .setNegativeButton(R.string.msg_not_now, null)
            .show()
    }

    fun launchPurchase(activity: Activity) {
        fetchProductDetails { details ->
            if (details == null) {
                Toast.makeText(activity, R.string.msg_premium_is_unavailable_check_your_play_store_connectio, Toast.LENGTH_LONG).show()
            } else {
                launchPurchase(activity, details)
            }
        }
    }

    private fun launchPurchase(activity: Activity, details: ProductDetails) {
        val offerToken = details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken
        if (offerToken.isNullOrBlank()) {
            Toast.makeText(activity, R.string.msg_no_eligible_premium_offer_is_available, Toast.LENGTH_LONG).show()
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
        billingState = if (premiumPurchase == null) State.FREE else State.PREMIUM
        cachePreferences.edit().putString(CACHED_STATE_KEY, billingState.name).apply()
        if (!debugPremiumEnabled) _state.value = billingState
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

    private fun readCachedState(): State = runCatching {
        State.valueOf(cachePreferences.getString(CACHED_STATE_KEY, State.UNKNOWN.name).orEmpty())
    }.getOrDefault(State.UNKNOWN)

    companion object {
        const val PRODUCT_ID = "premium"
        private const val CACHE_PREFS = "premium_entitlement"
        private const val CACHED_STATE_KEY = "last_billing_verdict"
        private const val DEBUG_PREFS = "premium_debug"
        private const val DEBUG_OVERRIDE_KEY = "premium_enabled"

        @Volatile private var instance: PremiumEntitlementManager? = null

        fun get(context: Context): PremiumEntitlementManager = instance ?: synchronized(this) {
            instance ?: PremiumEntitlementManager(context).also { instance = it }
        }
    }
}
