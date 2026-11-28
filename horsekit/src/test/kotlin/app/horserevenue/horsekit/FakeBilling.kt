package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.BillingGateway
import app.horserevenue.horsekit.internal.BillingOutcome
import app.horserevenue.horsekit.internal.OwnedPurchase
import app.horserevenue.horsekit.internal.PlayKind
import app.horserevenue.horsekit.internal.PlayOfferData
import app.horserevenue.horsekit.internal.PlayProductData
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Google Play on the phone, for tests: "premium" (monthly with a 7-day trial offer, yearly) and the
 * one-time "lifetime" and "coins". With a [controlUrl] each purchase is registered with the e2e
 * server's fake Google, so the server can look it up as it would at Google.
 */
internal class FakeBilling(private val controlUrl: String? = null) : BillingGateway {
    val owned = mutableListOf<OwnedPurchase>()
    val acknowledged = mutableListOf<String>()
    val consumed = mutableListOf<String>()
    val accountIds = mutableListOf<String?>()
    var nextOutcome: ((OwnedPurchase) -> BillingOutcome)? = null
    private var listener: ((List<OwnedPurchase>) -> Unit)? = null

    private fun usd(micros: Long) = Price("$" + "%.2f".format(micros / 1e6), micros, "USD")
    private fun phase(period: String, micros: Long, cycles: Int, mode: RecurrenceMode) = PricingPhase(period, usd(micros), cycles, mode)

    val catalog = listOf(
        PlayProductData(
            "premium", ProductType.SUBSCRIPTION, "Premium", "Premium (Test)", "Everything", null,
            listOf(
                PlayOfferData("monthly", null, "tok-monthly", emptyList(), listOf(phase("P1M", 9_990_000, 0, RecurrenceMode.INFINITE))),
                PlayOfferData("monthly", "trial", "tok-monthly-trial", listOf("trial"), listOf(phase("P1W", 0, 1, RecurrenceMode.FINITE), phase("P1M", 9_990_000, 0, RecurrenceMode.INFINITE))),
                PlayOfferData("yearly", null, "tok-yearly", emptyList(), listOf(phase("P1Y", 59_990_000, 0, RecurrenceMode.INFINITE))),
            ),
            null,
        ),
        PlayProductData("lifetime", ProductType.ONE_TIME, "Lifetime", "Lifetime (Test)", "Forever", usd(49_990_000), emptyList(), null),
        PlayProductData("coins", ProductType.ONE_TIME, "Coins", "100 coins (Test)", "Coins", usd(990_000), emptyList(), null),
    )

    override suspend fun products(subscriptionIds: List<String>, oneTimeIds: List<String>) =
        catalog.filter { (it.type == ProductType.SUBSCRIPTION && it.productId in subscriptionIds) || (it.type == ProductType.ONE_TIME && it.productId in oneTimeIds) }

    override suspend fun purchase(activity: Any, product: StoreProduct, option: SubscriptionOption?, obfuscatedAccountId: String?, oldPurchaseToken: String?): BillingOutcome {
        accountIds += obfuscatedAccountId
        val kind = if (product.type == ProductType.SUBSCRIPTION) PlayKind.SUBS else PlayKind.INAPP
        val p = OwnedPurchase("${product.playProductId}.${UUID.randomUUID()}.AO-J1Oy" + "t".repeat(60), listOf(product.playProductId), null, System.currentTimeMillis(), kind, pending = false, acknowledged = false)
        nextOutcome?.let { nextOutcome = null; return it(p) }
        register(p, option, obfuscatedAccountId, oldPurchaseToken)
        owned.removeAll { it.purchaseToken == oldPurchaseToken }
        owned += p
        return BillingOutcome.Purchased(p)
    }

    fun register(p: OwnedPurchase, option: SubscriptionOption?, accountId: String?, linked: String? = null) {
        val control = controlUrl ?: return
        val body = if (p.kind == PlayKind.SUBS) {
            """{"token":"${p.purchaseToken}","accountToken":"${accountId ?: ""}","productId":"${p.productId}","basePlanId":"${option?.basePlanId}"${option?.offerId?.let { ",\"offerId\":\"$it\"" } ?: ""}${linked?.let { ",\"linkedPurchaseToken\":\"$it\"" } ?: ""}}"""
        } else {
            """{"token":"${p.purchaseToken}","accountToken":"${accountId ?: ""}","productId":"${p.productId}"}"""
        }
        post("$control/control/${if (p.kind == PlayKind.SUBS) "subscription" else "product"}", body)
    }

    /** A purchase arriving outside purchase(): a pending one paid, one bought in the Play Store. */
    fun deliver(p: OwnedPurchase) {
        owned += p
        listener?.invoke(listOf(p))
    }

    override suspend fun owned(): List<OwnedPurchase> = owned.toList()
    override suspend fun acknowledge(purchaseToken: String): Boolean { acknowledged += purchaseToken; return true }
    override suspend fun consume(purchaseToken: String): Boolean { consumed += purchaseToken; owned.removeAll { it.purchaseToken == purchaseToken }; return true }
    override suspend fun countryCode(): String? = "US"
    override fun setUpdateListener(listener: (List<OwnedPurchase>) -> Unit) { this.listener = listener }

    companion object {
        fun post(url: String, body: String): String {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
            check(c.responseCode < 300) { "control $url: ${c.responseCode}" }
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        }

        fun get(url: String): String = (URL(url).openConnection() as HttpURLConnection).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
