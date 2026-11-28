package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.HorseJson
import app.horserevenue.horsekit.internal.JsonValues
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

public enum class PackageType(internal val wire: String) {
    LIFETIME("lifetime"), ANNUAL("annual"), SIX_MONTH("six_month"), THREE_MONTH("three_month"),
    TWO_MONTH("two_month"), MONTHLY("monthly"), WEEKLY("weekly"), CUSTOM("custom");

    internal companion object {
        fun of(wire: String): PackageType = entries.firstOrNull { it.wire == wire } ?: CUSTOM
    }
}

public enum class ProductType { SUBSCRIPTION, ONE_TIME }

/** A price as Google Play shows it to this user, in their currency. */
public data class Price(val formatted: String, val amountMicros: Long, val currencyCode: String) {
    val amount: Double get() = amountMicros / 1_000_000.0
}

public enum class RecurrenceMode { INFINITE, FINITE, NON_RECURRING }

/** One step of what a subscription costs: a free trial, an intro price, then the full price. */
public data class PricingPhase(
    /** ISO 8601 duration of one billing period: "P1W", "P1M", "P1Y". */
    val billingPeriod: String,
    val price: Price,
    /** How many periods this phase lasts (0 for the full price, which repeats). */
    val billingCycleCount: Int,
    val recurrenceMode: RecurrenceMode,
) {
    val isFree: Boolean get() = price.amountMicros == 0L
}

/**
 * A way to buy a subscription's base plan: the base plan itself, or one of its offers (a free
 * trial, an intro price). Google Play only lists the offers this user can still take.
 */
public data class SubscriptionOption(
    val basePlanId: String,
    /** Null for the base plan itself. */
    val offerId: String?,
    val tags: List<String>,
    val pricingPhases: List<PricingPhase>,
    internal val offerToken: String,
) {
    /** "basePlan" or "basePlan:offer". */
    val id: String get() = offerId?.let { "$basePlanId:$it" } ?: basePlanId
    val isBasePlan: Boolean get() = offerId == null
    val fullPricePhase: PricingPhase? get() = pricingPhases.lastOrNull { it.recurrenceMode == RecurrenceMode.INFINITE } ?: pricingPhases.lastOrNull()
    val freePhase: PricingPhase? get() = pricingPhases.firstOrNull { it.isFree }
    val introPhase: PricingPhase? get() = pricingPhases.firstOrNull { !it.isFree && it.recurrenceMode == RecurrenceMode.FINITE }
}

/**
 * A product as Google Play describes it. [id] is Horse's product id: `"subscription:basePlan"`
 * for a subscription (one base plan of it), the product id for a one-time product.
 */
public class StoreProduct internal constructor(
    public val id: String,
    /** The product id in Play Console (the subscription's, without the base plan). */
    public val playProductId: String,
    public val type: ProductType,
    public val name: String,
    public val title: String,
    public val description: String,
    /** The full price: the base plan's renewing price, or the one-time price. */
    public val price: Price,
    /** ISO 8601 period of the full price ("P1M"); null for a one-time product. */
    public val period: String?,
    /** Every way this user can buy this base plan; empty for a one-time product. */
    public val subscriptionOptions: List<SubscriptionOption>,
    /** What [Horse.purchase] buys: the longest free trial, else the cheapest intro price, else the base plan. */
    public val defaultOption: SubscriptionOption?,
    /** Play's ProductDetails, kept for the purchase. */
    internal val details: Any?,
) {
    public val localizedPriceString: String get() = price.formatted
    override fun toString(): String = "StoreProduct($id, ${price.formatted}${period?.let { "/$it" } ?: ""})"
}

public class Package internal constructor(
    public val identifier: String,
    public val packageType: PackageType,
    public val storeProduct: StoreProduct,
    public val offeringIdentifier: String,
) {
    public val localizedPriceString: String get() = storeProduct.localizedPriceString
    public val productIdentifier: String get() = storeProduct.id
    override fun toString(): String = "Package($identifier, $storeProduct)"
}

public class Offering internal constructor(
    public val identifier: String,
    public val serverDescription: String,
    /** The offering's custom fields from the dashboard (Offerings → Custom fields). */
    public val metadata: Map<String, JsonElement>,
    public val availablePackages: List<Package>,
    /** The version of the paywall designed for this offering in the dashboard; null when it has none. */
    public val paywallVersion: Int?,
) {
    public val hasPaywall: Boolean get() = paywallVersion != null

    public val lifetime: Package? get() = byType(PackageType.LIFETIME)
    public val annual: Package? get() = byType(PackageType.ANNUAL)
    public val sixMonth: Package? get() = byType(PackageType.SIX_MONTH)
    public val threeMonth: Package? get() = byType(PackageType.THREE_MONTH)
    public val twoMonth: Package? get() = byType(PackageType.TWO_MONTH)
    public val monthly: Package? get() = byType(PackageType.MONTHLY)
    public val weekly: Package? get() = byType(PackageType.WEEKLY)
    public fun getPackage(identifier: String): Package? = availablePackages.firstOrNull { it.identifier == identifier }
    public fun packageForProduct(productId: String): Package? = availablePackages.firstOrNull { it.storeProduct.id == productId }
    private fun byType(t: PackageType) = availablePackages.firstOrNull { it.packageType == t }

    // Custom fields, read like remote config: a missing or wrong-typed key falls back to the default.
    public fun string(key: String, default: String = ""): String = JsonValues.string(metadata[key], default)
    public fun bool(key: String, default: Boolean = false): Boolean = JsonValues.bool(metadata[key], default)
    public fun number(key: String, default: Double = 0.0): Double = JsonValues.number(metadata[key], default)
    public fun int(key: String, default: Int = 0): Int = number(key, default.toDouble()).toInt()
    public fun json(key: String): JsonElement? = metadata[key]
    public fun hasMetadata(key: String): Boolean = key in metadata
    public fun <T> decode(key: String, deserializer: DeserializationStrategy<T>): T? =
        metadata[key]?.let { runCatching { HorseJson.decodeFromJsonElement(deserializer, it) }.getOrNull() }
    public fun <T> decodeMetadata(deserializer: DeserializationStrategy<T>): T? =
        runCatching { HorseJson.decodeFromJsonElement(deserializer, JsonObject(metadata)) }.getOrNull()

    override fun toString(): String = "Offering($identifier, ${availablePackages.size} packages)"
}

public class Offerings internal constructor(
    public val all: Map<String, Offering>,
    public val current: Offering?,
    public val placements: Map<String, String>,
) {
    public operator fun get(identifier: String): Offering? = all[identifier]
    public fun offering(identifier: String): Offering? = all[identifier]
    /** The offering for a placement ("onboarding"), falling back to [current]. */
    public fun currentOffering(forPlacement: String): Offering? = placements[forPlacement]?.let { all[it] } ?: current
}

/** A Google Play purchase as the device saw it. */
public data class StorePurchase(
    val purchaseToken: String,
    val orderId: String?,
    val productIds: List<String>,
    val purchaseTime: Long,
)

public data class PurchaseResult(
    val customerInfo: CustomerInfo,
    val purchase: StorePurchase?,
    val userCancelled: Boolean,
    /** False when the server couldn't be reached: the purchase is queued and reaches it later. */
    val syncedWithServer: Boolean,
)
