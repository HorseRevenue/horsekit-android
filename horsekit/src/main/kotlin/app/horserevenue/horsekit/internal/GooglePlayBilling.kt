package app.horserevenue.horsekit.internal

import android.app.Activity
import android.content.Context
import app.horserevenue.horsekit.Price
import app.horserevenue.horsekit.PricingPhase
import app.horserevenue.horsekit.ProductType
import app.horserevenue.horsekit.RecurrenceMode
import app.horserevenue.horsekit.StoreProduct
import app.horserevenue.horsekit.SubscriptionOption
import app.horserevenue.horsekit.HorseException
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Google Play Billing Library, behind [BillingGateway]. One BillingClient for the app's life,
 * reconnected by the library itself; purchases are told apart from everything else that reaches
 * the listener by the product being bought.
 */
internal class GooglePlayBilling(context: Context) : BillingGateway {
    private val connectMutex = Mutex()
    @Volatile private var updateListener: ((List<OwnedPurchase>) -> Unit)? = null
    /** The purchase in flight: Play answers it through the same listener as everything else. */
    @Volatile private var inFlight: Pair<String, CompletableDeferred<Pair<BillingResult, List<Purchase>>>>? = null
    @Volatile private var country: String? = null

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases -> onPurchasesUpdated(result, purchases ?: emptyList()) }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().enablePrepaidPlans().build())
        .enableAutoServiceReconnection()
        .build()

    override fun setUpdateListener(listener: (List<OwnedPurchase>) -> Unit) { updateListener = listener }

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>) {
        val waiting = inFlight
        // An error, an empty answer or our product: the purchase in flight's answer. Anything else is an update.
        if (waiting != null && (result.responseCode != BillingResponseCode.OK || purchases.isEmpty() || purchases.any { waiting.first in it.products })) {
            inFlight = null
            waiting.second.complete(result to purchases)
            return
        }
        if (result.responseCode == BillingResponseCode.OK && purchases.isNotEmpty()) {
            updateListener?.invoke(purchases.map { it.toOwned(kindOf(it)) })
        }
    }

    /** A purchase outside purchase() doesn't say its type; a subscription's purchase renews, a one-time product's doesn't. */
    private fun kindOf(p: Purchase) = if (p.isAutoRenewing) PlayKind.SUBS else knownKinds[p.products.firstOrNull()] ?: PlayKind.INAPP

    /** Product id → type, learnt from every product query. */
    private val knownKinds = java.util.concurrent.ConcurrentHashMap<String, PlayKind>()

    private suspend fun connect() = connectMutex.withLock {
        if (client.isReady) return@withLock
        val result = suspendCancellableCoroutine { cont ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) { if (cont.isActive) cont.resume(result) }
                override fun onBillingServiceDisconnected() { /* the library reconnects on the next call */ }
            })
        }
        if (result.responseCode != BillingResponseCode.OK) throw HorseException.Store(result.responseCode, "Google Play Billing unavailable: ${result.debugMessage}")
    }

    override suspend fun products(subscriptionIds: List<String>, oneTimeIds: List<String>): List<PlayProductData> {
        connect()
        val out = mutableListOf<PlayProductData>()
        for ((ids, type) in listOf(subscriptionIds to BillingClient.ProductType.SUBS, oneTimeIds to BillingClient.ProductType.INAPP)) {
            // Play takes at most a few dozen products a query.
            for (chunk in ids.distinct().chunked(20)) {
                val params = QueryProductDetailsParams.newBuilder()
                    .setProductList(chunk.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build() })
                    .build()
                val (result, details) = suspendCancellableCoroutine { cont ->
                    client.queryProductDetailsAsync(params) { r, q -> if (cont.isActive) cont.resume(r to q.productDetailsList) }
                }
                if (result.responseCode != BillingResponseCode.OK) throw HorseException.Store(result.responseCode, result.debugMessage)
                for (d in details) {
                    knownKinds[d.productId] = if (type == BillingClient.ProductType.SUBS) PlayKind.SUBS else PlayKind.INAPP
                    out += d.toData()
                }
            }
        }
        return out
    }

    override suspend fun purchase(activity: Any, product: StoreProduct, option: SubscriptionOption?, obfuscatedAccountId: String?, oldPurchaseToken: String?): BillingOutcome {
        val act = activity as? Activity ?: throw IllegalArgumentException("purchase needs an Activity")
        val details = product.details as? ProductDetails ?: throw HorseException.ProductNotFound(product.id)
        connect()
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details)
        // A subscription is bought through one of its offers; a one-time product through its (first) purchase option.
        val offerToken = option?.offerToken ?: details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken
        offerToken?.let { productParams.setOfferToken(it) }
        // An upgrade or downgrade: the new plan replaces the old one now, with the unused time credited.
        val replaced = oldPurchaseToken?.let { token -> owned().firstOrNull { it.purchaseToken == token } ?: throw HorseException.ProductNotFound("the subscription to replace (not owned by this Google account)") }
        if (replaced != null) {
            productParams.setSubscriptionProductReplacementParams(
                BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.newBuilder()
                    .setOldProductId(replaced.productId)
                    .setReplacementMode(BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.WITH_TIME_PRORATION)
                    .build(),
            )
        }
        val flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams.build()))
        obfuscatedAccountId?.let { flow.setObfuscatedAccountId(it) }
        if (replaced != null) flow.setSubscriptionUpdateParams(BillingFlowParams.SubscriptionUpdateParams.newBuilder().setOldPurchaseToken(replaced.purchaseToken).build())
        val waiting = CompletableDeferred<Pair<BillingResult, List<Purchase>>>()
        inFlight = details.productId to waiting
        val launch = withContext(Dispatchers.Main) { client.launchBillingFlow(act, flow.build()) }
        if (launch.responseCode != BillingResponseCode.OK) {
            inFlight = null
            return outcomeOf(launch, emptyList(), details)
        }
        val (result, purchases) = waiting.await()
        return outcomeOf(result, purchases, details)
    }

    private fun outcomeOf(result: BillingResult, purchases: List<Purchase>, details: ProductDetails): BillingOutcome {
        val kind = if (details.productType == BillingClient.ProductType.SUBS) PlayKind.SUBS else PlayKind.INAPP
        return when (result.responseCode) {
            BillingResponseCode.OK -> {
                val p = purchases.firstOrNull { details.productId in it.products } ?: return BillingOutcome.Failed(result.responseCode, "no purchase came back")
                val owned = p.toOwned(kind)
                if (owned.pending) BillingOutcome.Pending(owned) else BillingOutcome.Purchased(owned)
            }
            BillingResponseCode.USER_CANCELED -> BillingOutcome.Cancelled
            else -> BillingOutcome.Failed(result.responseCode, result.debugMessage)
        }
    }

    override suspend fun owned(): List<OwnedPurchase> {
        connect()
        val out = mutableListOf<OwnedPurchase>()
        for ((type, kind) in listOf(BillingClient.ProductType.SUBS to PlayKind.SUBS, BillingClient.ProductType.INAPP to PlayKind.INAPP)) {
            val (result, purchases) = suspendCancellableCoroutine { cont ->
                client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build()) { r, list -> if (cont.isActive) cont.resume(r to list) }
            }
            if (result.responseCode != BillingResponseCode.OK) throw HorseException.Store(result.responseCode, result.debugMessage)
            out += purchases.map { it.toOwned(kind) }
        }
        return out
    }

    override suspend fun acknowledge(purchaseToken: String): Boolean {
        connect()
        val result = suspendCancellableCoroutine { cont ->
            client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()) { r -> if (cont.isActive) cont.resume(r) }
        }
        return result.responseCode == BillingResponseCode.OK
    }

    override suspend fun consume(purchaseToken: String): Boolean {
        connect()
        val result = suspendCancellableCoroutine { cont ->
            client.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(purchaseToken).build()) { r, _ -> if (cont.isActive) cont.resume(r) }
        }
        return result.responseCode == BillingResponseCode.OK
    }

    override suspend fun countryCode(): String? {
        country?.let { return it }
        return try {
            connect()
            suspendCancellableCoroutine<String?> { cont ->
                client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build()) { r, config ->
                    if (cont.isActive) cont.resume(if (r.responseCode == BillingResponseCode.OK) config?.countryCode else null)
                }
            }?.also { country = it }
        } catch (e: Exception) {
            null
        }
    }

    private fun Purchase.toOwned(kind: PlayKind) = OwnedPurchase(
        purchaseToken = purchaseToken, productIds = products, orderId = orderId, purchaseTime = purchaseTime, kind = kind,
        pending = purchaseState != Purchase.PurchaseState.PURCHASED, acknowledged = isAcknowledged,
    )

    private fun ProductDetails.toData(): PlayProductData {
        val isSub = productType == BillingClient.ProductType.SUBS
        val oneTime = oneTimePurchaseOfferDetailsList?.firstOrNull() ?: oneTimePurchaseOfferDetails
        return PlayProductData(
            productId = productId,
            type = if (isSub) ProductType.SUBSCRIPTION else ProductType.ONE_TIME,
            name = name, title = title, description = description,
            oneTimePrice = oneTime?.let { Price(it.formattedPrice, it.priceAmountMicros, it.priceCurrencyCode) },
            offers = subscriptionOfferDetails.orEmpty().map { o ->
                PlayOfferData(o.basePlanId, o.offerId, o.offerToken, o.offerTags, o.pricingPhases.pricingPhaseList.map { ph ->
                    PricingPhase(ph.billingPeriod, Price(ph.formattedPrice, ph.priceAmountMicros, ph.priceCurrencyCode), ph.billingCycleCount, when (ph.recurrenceMode) {
                        ProductDetails.RecurrenceMode.INFINITE_RECURRING -> RecurrenceMode.INFINITE
                        ProductDetails.RecurrenceMode.FINITE_RECURRING -> RecurrenceMode.FINITE
                        else -> RecurrenceMode.NON_RECURRING
                    })
                })
            },
            details = this,
        )
    }
}
