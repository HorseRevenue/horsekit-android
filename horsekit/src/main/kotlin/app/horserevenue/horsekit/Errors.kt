package app.horserevenue.horsekit

/** Everything a HorseKit call can throw, besides [RedeemCodeException] from [Horse.redeem]. */
public sealed class HorseException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    public class NotConfigured : HorseException("Horse is not configured. Call Horse.configure(context, …) at launch.")
    public class Network(cause: Throwable) : HorseException("Network error: ${cause.message ?: cause::class.java.simpleName}", cause)
    public class Server(public val status: Int, public val code: String, detail: String) : HorseException("Server error $status ($code): $detail")
    public class InvalidResponse(detail: String = "") : HorseException("Invalid server response${if (detail.isEmpty()) "" else ": $detail"}")
    public class ProductNotFound(public val productId: String) : HorseException("Product $productId not found in Google Play")
    public class PurchaseCancelled : HorseException("Purchase cancelled")
    /** Google Play holds the payment (cash, a slow card): the purchase arrives on its own once it is paid. */
    public class PurchasePending : HorseException("Purchase is pending payment")
    /** Google Play Billing refused; [responseCode] is Play's `BillingResponseCode`. */
    public class Store(public val responseCode: Int, detail: String) : HorseException("Google Play error $responseCode: $detail")

    public val isCancellation: Boolean get() = this is PurchaseCancelled
}

/** Why a code couldn't be redeemed. */
public sealed class RedeemCodeException(message: String) : Exception(message) {
    /** No such code. */
    public class Invalid : RedeemCodeException("No such code")
    /** Switched off, or the access it gave was taken away. */
    public class Disabled : RedeemCodeException("This code is no longer valid")
    /** Past its last day, or the access it gave has ended. */
    public class Expired : RedeemCodeException("This code has expired")
    /** Everyone it was for has redeemed it. */
    public class UsedUp : RedeemCodeException("This code has already been used")
    /** Not an access code but a discount code: the promo code of this offering. */
    public class DiscountCode(public val offeringId: String) : RedeemCodeException("This code opens the offering $offeringId")
    /** Too many attempts from this device; try again in a minute. */
    public class RateLimited : RedeemCodeException("Too many attempts; try again in a minute")
}
