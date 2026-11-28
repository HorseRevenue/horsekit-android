package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.EpochDate
import app.horserevenue.horsekit.internal.LenientEnumSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Date

// Mirrors the server's CustomerInfo JSON (and HorseKit iOS's Models.swift). Dates are epoch
// milliseconds on the wire.

/**
 * What the customer pays right now: the list price ([NORMAL]), an introductory free trial, a paid
 * introductory price, or [PROMO] — a promotional offer, an offer code or a win-back offer.
 */
@Serializable(with = PeriodType.Serializer::class)
public enum class PeriodType(internal val wire: String) {
    TRIAL("trial"), INTRO("intro"), NORMAL("normal"), PROMO("promo");

    /** A value this SDK doesn't know reads as [NORMAL]: one new word from the server must never make a whole [CustomerInfo] unreadable. */
    internal object Serializer : LenientEnumSerializer<PeriodType>("PeriodType", entries, { it.wire }, NORMAL)
}

@Serializable(with = OwnershipType.Serializer::class)
public enum class OwnershipType(internal val wire: String) {
    PURCHASED("PURCHASED"), FAMILY_SHARED("FAMILY_SHARED");

    internal object Serializer : LenientEnumSerializer<OwnershipType>("OwnershipType", entries, { it.wire }, PURCHASED)
}

/** Where a purchase was made. An app on both stores shares its customers, so either can show up on either phone. */
@Serializable(with = Store.Serializer::class)
public enum class Store(internal val wire: String) {
    APP_STORE("app_store"), PLAY_STORE("play_store"), PROMOTIONAL("promotional");

    internal object Serializer : LenientEnumSerializer<Store>("Store", entries, { it.wire }, PLAY_STORE)
}

/** `PAUSED` is Google Play's: the subscriber put it on hold, and it grants nothing until it resumes. */
@Serializable(with = SubscriptionStatus.Serializer::class)
public enum class SubscriptionStatus(internal val wire: String) {
    ACTIVE("active"), EXPIRED("expired"), BILLING_RETRY("billing_retry"), GRACE_PERIOD("grace_period"), REVOKED("revoked"), PAUSED("paused");

    /** A status this SDK doesn't know reads as expired: it grants nothing it can't explain. */
    internal object Serializer : LenientEnumSerializer<SubscriptionStatus>("SubscriptionStatus", entries, { it.wire }, EXPIRED)
}

@Serializable
public data class EntitlementInfo(
    val identifier: String,
    val isActive: Boolean,
    val willRenew: Boolean,
    val periodType: PeriodType = PeriodType.NORMAL,
    @Serializable(with = EpochDate::class) val latestPurchaseDate: Date,
    @Serializable(with = EpochDate::class) val originalPurchaseDate: Date,
    @Serializable(with = EpochDate::class) val expirationDate: Date? = null,
    val store: Store = Store.PLAY_STORE,
    val productIdentifier: String,
    val isSandbox: Boolean = false,
    @Serializable(with = EpochDate::class) val unsubscribeDetectedAt: Date? = null,
    @Serializable(with = EpochDate::class) val billingIssueDetectedAt: Date? = null,
    val ownershipType: OwnershipType = OwnershipType.PURCHASED,
)

@Serializable
public data class EntitlementInfos(
    val all: Map<String, EntitlementInfo> = emptyMap(),
    val active: Map<String, EntitlementInfo> = emptyMap(),
) {
    public operator fun get(identifier: String): EntitlementInfo? = all[identifier]
}

@Serializable
public data class SubscriptionInfo(
    val productIdentifier: String,
    val originalTransactionId: String,
    val status: SubscriptionStatus,
    val isActive: Boolean,
    val willRenew: Boolean,
    val periodType: PeriodType = PeriodType.NORMAL,
    @Serializable(with = EpochDate::class) val purchaseDate: Date,
    @Serializable(with = EpochDate::class) val originalPurchaseDate: Date,
    @Serializable(with = EpochDate::class) val expiresDate: Date? = null,
    @Serializable(with = EpochDate::class) val gracePeriodExpiresDate: Date? = null,
    @Serializable(with = EpochDate::class) val unsubscribeDetectedAt: Date? = null,
    @Serializable(with = EpochDate::class) val billingIssuesDetectedAt: Date? = null,
    @Serializable(with = EpochDate::class) val refundedAt: Date? = null,
    val isSandbox: Boolean = false,
    val ownershipType: OwnershipType = OwnershipType.PURCHASED,
    val storefront: String? = null,
    val price: Price? = null,
    /** Where it was bought. Servers before Google Play didn't say; everything they knew was the App Store's. */
    val store: Store = Store.APP_STORE,
) {
    @Serializable
    public data class Price(val amount: Double, val currency: String)
}

@Serializable
public data class NonSubscriptionTransaction(
    val transactionIdentifier: String,
    val productIdentifier: String,
    @Serializable(with = EpochDate::class) val purchaseDate: Date,
    val isSandbox: Boolean = false,
    @Serializable(with = EpochDate::class) val revokedAt: Date? = null,
)

/** Who the customer is to Horse and what they may use: the same on Android and iPhone. */
@Serializable
public data class CustomerInfo(
    val originalAppUserId: String,
    @Serializable(with = EpochDate::class) val requestDate: Date,
    @Serializable(with = EpochDate::class) val firstSeen: Date,
    val entitlements: EntitlementInfos = EntitlementInfos(),
    val activeSubscriptions: Set<String> = emptySet(),
    val allPurchasedProductIdentifiers: Set<String> = emptySet(),
    @Serializable(with = EpochDate::class) val latestExpirationDate: Date? = null,
    val subscriptions: Map<String, SubscriptionInfo> = emptyMap(),
    val nonSubscriptions: List<NonSubscriptionTransaction> = emptyList(),
    /** Where the customer manages their subscription: Google Play's page for it, or Apple's when it was bought on an iPhone. */
    @SerialName("managementURL") val managementUrl: String? = null,
    /** Sent with every purchase as Google Play's obfuscated account id, so Google's notifications name this customer. */
    val appAccountToken: String = "",
    /** Entitlements an admin is blocking for this customer (support/testing). "*" = all. */
    val blockedEntitlements: List<String> = emptyList(),
    /** False when this was assembled on the device from Google Play (the server couldn't be reached). */
    val isFromServer: Boolean = true,
) {
    /** Is this entitlement active right now? Also re-checks the expiration on the device's clock. */
    public fun isEntitled(identifier: String, now: Date = Date()): Boolean {
        if ("*" in blockedEntitlements || identifier in blockedEntitlements) return false
        val e = entitlements.active[identifier] ?: return false
        val expires = e.expirationDate
        if (expires != null && expires.before(now)) return false
        return e.isActive
    }
}

/**
 * Access given by redeeming an access code ([Horse.redeem]): an entitlement for a while, or for
 * life, with no purchase. [CustomerInfo] shows it like any other entitlement, with
 * `store == Store.PROMOTIONAL`.
 */
@Serializable
public data class CodeRedemption(
    /** The code as it was handed out, e.g. "7KQ4-XM9P-R2DW". */
    val code: String,
    val entitlementId: String,
    /** When the access ends; null = for life. */
    @SerialName("expiresAt") @Serializable(with = EpochDate::class) val expirationDate: Date? = null,
    @Serializable(with = EpochDate::class) val redeemedAt: Date,
    /** This person's claim on the access: [Horse.redeem] with it moves the access to a new install without using the code again. */
    val token: String,
    /** A new use of the code (false: this person's existing access, claimed again). */
    @SerialName("created") val isNew: Boolean = false,
    /** The access came over from another install. */
    val moved: Boolean = false,
)
