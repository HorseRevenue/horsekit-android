package app.horserevenue.horsekit.internal

import app.horserevenue.horsekit.Price
import app.horserevenue.horsekit.PricingPhase
import app.horserevenue.horsekit.ProductType
import app.horserevenue.horsekit.StorePurchase
import app.horserevenue.horsekit.StoreProduct
import app.horserevenue.horsekit.SubscriptionOption

/** "subs" or "inapp": Google Play's two product types, as the server's transactions body names them. */
internal enum class PlayKind(val wire: String) { SUBS("subs"), INAPP("inapp") }

/** A purchase Google Play holds for this Google account. */
internal data class OwnedPurchase(
    val purchaseToken: String,
    val productIds: List<String>,
    val orderId: String?,
    val purchaseTime: Long,
    val kind: PlayKind,
    val pending: Boolean,
    val acknowledged: Boolean,
) {
    val productId: String get() = productIds.firstOrNull() ?: ""
    fun toStorePurchase() = StorePurchase(purchaseToken, orderId, productIds, purchaseTime)
}

/** Play's ProductDetails, reduced to what HorseKit reads (so the mapping is tested without Play). */
internal data class PlayProductData(
    val productId: String,
    val type: ProductType,
    val name: String,
    val title: String,
    val description: String,
    val oneTimePrice: Price?,
    val offers: List<PlayOfferData>,
    val details: Any?,
)

internal data class PlayOfferData(
    val basePlanId: String,
    val offerId: String?,
    val offerToken: String,
    val tags: List<String>,
    val phases: List<PricingPhase>,
)

internal sealed class BillingOutcome {
    data class Purchased(val purchase: OwnedPurchase) : BillingOutcome()
    data class Pending(val purchase: OwnedPurchase) : BillingOutcome()
    object Cancelled : BillingOutcome()
    data class Failed(val responseCode: Int, val message: String) : BillingOutcome()
}

/** Google Play Billing, as HorseCore uses it. GooglePlayBilling is the real one. */
internal interface BillingGateway {
    suspend fun products(subscriptionIds: List<String>, oneTimeIds: List<String>): List<PlayProductData>
    /** Launches Play's purchase sheet; returns once Play has answered for this purchase. */
    suspend fun purchase(activity: Any, product: StoreProduct, option: SubscriptionOption?, obfuscatedAccountId: String?, oldPurchaseToken: String?): BillingOutcome
    /** Everything this Google account owns now: live subscriptions and unconsumed one-time products. */
    suspend fun owned(): List<OwnedPurchase>
    suspend fun acknowledge(purchaseToken: String): Boolean
    suspend fun consume(purchaseToken: String): Boolean
    /** The Play account's country (ISO alpha-2), for the requests' `X-Tally-Country`. */
    suspend fun countryCode(): String?
    /** Purchases that arrive outside [purchase]: a pending one paid, one bought in the Play Store app. */
    fun setUpdateListener(listener: (List<OwnedPurchase>) -> Unit)
}

/** Builds Horse's products from Play's, and picks what a purchase buys by default. Pure. */
internal object ProductMapping {
    /** Offers carrying this tag in Play Console are never chosen by default (still listed in subscriptionOptions). */
    const val IGNORE_TAG = "horse-ignore-offer"

    fun isSubscriptionId(horseId: String) = ':' in horseId

    fun playProductId(horseId: String) = horseId.substringBefore(':')

    /** The StoreProduct for one Horse product, or null when Play didn't return it (or its base plan). */
    fun storeProduct(horseId: String, data: PlayProductData?): StoreProduct? {
        data ?: return null
        if (!isSubscriptionId(horseId)) {
            if (data.type != ProductType.ONE_TIME) return null
            val price = data.oneTimePrice ?: return null
            return StoreProduct(horseId, data.productId, ProductType.ONE_TIME, data.name, data.title, data.description, price, null, emptyList(), null, data.details)
        }
        if (data.type != ProductType.SUBSCRIPTION) return null
        val basePlan = horseId.substringAfter(':')
        val options = data.offers.filter { it.basePlanId == basePlan }.map { SubscriptionOption(it.basePlanId, it.offerId, it.tags, it.phases, it.offerToken) }
        val base = options.firstOrNull { it.isBasePlan } ?: options.firstOrNull() ?: return null
        val full = base.fullPricePhase ?: return null
        return StoreProduct(horseId, data.productId, ProductType.SUBSCRIPTION, data.name, data.title, data.description, full.price, full.billingPeriod, options, defaultOption(options), data.details)
    }

    /** The longest free trial, else the cheapest intro price, else the base plan. */
    fun defaultOption(options: List<SubscriptionOption>): SubscriptionOption? {
        val usable = options.filter { IGNORE_TAG !in it.tags }
        val base = usable.firstOrNull { it.isBasePlan } ?: options.firstOrNull { it.isBasePlan }
        val offers = usable.filter { !it.isBasePlan }
        offers.filter { it.freePhase != null }.maxByOrNull { days(it.freePhase!!) }?.let { return it }
        offers.filter { it.introPhase != null }.minByOrNull { it.introPhase!!.price.amountMicros }?.let { return it }
        return base ?: usable.firstOrNull()
    }

    /** Days in a phase, roughly: enough to compare trials ("P3D" < "P1W" < "P1M"). */
    fun days(phase: PricingPhase): Int = periodDays(phase.billingPeriod) * maxOf(1, phase.billingCycleCount)

    fun periodDays(iso: String): Int {
        val m = Regex("""^P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)W)?(?:(\d+)D)?$""").matchEntire(iso) ?: return 0
        val (y, mo, w, d) = m.destructured
        return (y.toIntOrNull() ?: 0) * 365 + (mo.toIntOrNull() ?: 0) * 30 + (w.toIntOrNull() ?: 0) * 7 + (d.toIntOrNull() ?: 0)
    }
}
