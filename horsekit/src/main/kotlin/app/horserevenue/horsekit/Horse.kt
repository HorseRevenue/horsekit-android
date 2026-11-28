package app.horserevenue.horsekit

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.horserevenue.horsekit.internal.AndroidDeviceInfo
import app.horserevenue.horsekit.internal.FileTextFile
import app.horserevenue.horsekit.internal.GooglePlayBilling
import app.horserevenue.horsekit.internal.HorseApi
import app.horserevenue.horsekit.internal.HorseCore
import app.horserevenue.horsekit.internal.HorseLog
import app.horserevenue.horsekit.internal.HorseStorage
import app.horserevenue.horsekit.internal.SharedPreferencesStore
import app.horserevenue.horsekit.internal.logcat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** How fresh [Horse.customerInfo] must be. */
public enum class FetchPolicy {
    /** The cache when the server sent it in the last 5 minutes, else the server. */
    CACHED_OR_FETCHED,
    /** Always the server (the cache, or what Play says, when it can't be reached). */
    FETCH_CURRENT,
    /** Never the network. */
    CACHED_ONLY,
}

/**
 * The Horse Revenue SDK for Android: Google Play purchases, entitlements, offerings (paywalls),
 * remote config, access codes and product analytics — HorseKit iOS's API, the Kotlin way.
 *
 * ```kotlin
 * Horse.configure(this, HorseConfiguration(apiKey = "pk_…", appUserId = firebaseUid))   // Application.onCreate
 * val offerings = Horse.shared.offerings()
 * val result = Horse.shared.purchase(activity, offerings.current!!.monthly!!)
 * if (Horse.shared.isEntitled("pro")) unlock()
 * ```
 *
 * An app sold on both stores is one Horse app: the same customers, entitlements, offerings and
 * remote config on Android and iPhone.
 */
public class Horse private constructor(private val core: HorseCore) {

    public companion object {
        @Volatile private var instance: Horse? = null

        /** The configured instance. */
        @JvmStatic public val shared: Horse
            get() = instance ?: throw HorseException.NotConfigured()

        @JvmStatic public val isConfigured: Boolean get() = instance != null

        /**
         * Configure once, in `Application.onCreate`. Loads the cache at once, then refreshes from the
         * server in the background. A second call is ignored.
         */
        @JvmStatic
        public fun configure(context: Context, configuration: HorseConfiguration): Horse {
            instance?.let {
                HorseLog.warn("Horse.configure called twice; ignoring the second call")
                return it
            }
            synchronized(this) {
                instance?.let { return it }
                HorseLog.level = configuration.logLevel
                HorseLog.sink = ::logcat
                val app = context.applicationContext
                val device = AndroidDeviceInfo(app)
                val billing = GooglePlayBilling(app)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val api = HorseApi(configuration.baseUrl, configuration.apiKey, device, country = { billing.countryCode() })
                val storage = HorseStorage(SharedPreferencesStore(app), configuration.apiKey)
                val events = FileTextFile(File(app.filesDir, "horsekit/events-${configuration.apiKey.takeLast(8)}.json"))
                val core = HorseCore(configuration, api, storage, billing, device, events, scope)
                val horse = Horse(core)
                instance = horse
                core.start()
                horse.observeLifecycle(scope)
                return horse
            }
        }

        /** Send HorseKit's log lines somewhere other than Logcat (null: back to Logcat). */
        @JvmStatic
        public fun setLogHandler(handler: ((HorseLogLevel, String) -> Unit)?) { HorseLog.handler = handler }
    }

    private fun observeLifecycle(scope: CoroutineScope) {
        val observer = object : DefaultLifecycleObserver {
            private var started = false
            override fun onStart(owner: LifecycleOwner) {
                // The first onStart is the launch, which configure() already handled.
                if (!started) { started = true; return }
                scope.launch { core.onForeground() }
            }
            override fun onStop(owner: LifecycleOwner) { scope.launch { core.onBackground() } }
        }
        val add = { ProcessLifecycleOwner.get().lifecycle.addObserver(observer) }
        if (Looper.myLooper() == Looper.getMainLooper()) add() else Handler(Looper.getMainLooper()).post { add() }
    }

    // ---- Identity and customer info ---------------------------------------------------------------

    public val appUserId: String get() = core.appUserId
    public val isAnonymous: Boolean get() = core.isAnonymous

    /** The last known customer info, updated whenever it changes. Null until the first answer (or the cache). */
    public val customerInfoFlow: StateFlow<CustomerInfo?> get() = core.customerInfo
    /** The last known customer info (the cache), from any thread. */
    public val latestCustomerInfo: CustomerInfo? get() = core.customerInfo.value

    public suspend fun customerInfo(fetchPolicy: FetchPolicy = FetchPolicy.CACHED_OR_FETCHED): CustomerInfo = core.customerInfo(fetchPolicy)

    /** For gating UI without waiting: the last known state, re-checked against the clock. */
    public fun isEntitled(identifier: String): Boolean = core.isEntitled(identifier)

    /** Called on every change of customer info (on a background thread). */
    public fun addCustomerInfoListener(listener: (CustomerInfo) -> Unit) { core.addListener(listener) }
    public fun removeCustomerInfoListener(listener: (CustomerInfo) -> Unit) { core.removeListener(listener) }

    /** Identify the user. Anonymous purchases move to the new id. Returns the info and whether the customer is new. */
    public suspend fun logIn(appUserId: String): Pair<CustomerInfo, Boolean> = core.logIn(appUserId)

    /** Back to a fresh anonymous id. Purchases stay with the identified user; restorePurchases brings them back. */
    public suspend fun logOut(): CustomerInfo = core.logOut()

    // ---- Offerings and purchases ------------------------------------------------------------------

    /** Offerings with Google Play's products in them. Cached for 5 minutes. */
    public suspend fun offerings(): Offerings = core.offerings()

    public fun invalidateOfferingsCache() { core.invalidateOfferingsCache() }

    /** Products by Horse product id ("subscription:basePlan" or a one-time product id), for a paywall not driven by offerings. */
    public suspend fun products(identifiers: List<String>): List<StoreProduct> = core.products(identifiers)

    /**
     * Buy a package: its product's [StoreProduct.defaultOption] (the longest free trial the user
     * can still take, else the cheapest intro price, else the base plan), or [option]. Credited to
     * the package's offering, with the placement `paywallShown` gave it. [oldPurchaseToken] makes it
     * an upgrade or downgrade of that subscription (prorated).
     *
     * A cancel comes back as `userCancelled`; a payment Play holds throws [HorseException.PurchasePending].
     */
    public suspend fun purchase(activity: Activity, pkg: Package, option: SubscriptionOption? = null, oldPurchaseToken: String? = null): PurchaseResult =
        core.purchase(activity, pkg, option, oldPurchaseToken)

    /** Buy a product directly; credited to the paywall shown in the last 30 minutes, if any. */
    public suspend fun purchase(activity: Activity, product: StoreProduct, option: SubscriptionOption? = null, oldPurchaseToken: String? = null): PurchaseResult =
        core.purchase(activity, product, option, core.paywalls.contextForProduct(), oldPurchaseToken)

    /** Restore Purchases — for a Restore button: claims everything the Google account owns for this user. */
    public suspend fun restorePurchases(): CustomerInfo = core.restorePurchases()

    /** The same claim as [restorePurchases], silently (no analytics event): after a login, say. */
    public suspend fun syncPurchases(): CustomerInfo = core.syncPurchases(isRestore = true)

    // ---- Access codes, remote config, attributes --------------------------------------------------

    /**
     * Redeem an access code made in the dashboard. With the `token` an earlier redemption returned,
     * it moves that access to this install instead, without using the code again.
     * Throws [RedeemCodeException] when it can't be redeemed.
     */
    public suspend fun redeem(code: String, token: String? = null): Pair<CustomerInfo, CodeRedemption> = core.redeem(code, token)

    /** This user's remote config (cached; refreshed at launch, on foreground and after logIn). */
    public val remoteConfig: RemoteConfig get() = core.remoteConfig.value
    public val remoteConfigFlow: StateFlow<RemoteConfig> get() = core.remoteConfig

    /** Fetch remote config now (at most every 5 minutes unless [force]). Never throws: the cache on failure. */
    public suspend fun fetchRemoteConfig(force: Boolean = false): RemoteConfig = core.fetchRemoteConfig(force)

    public suspend fun setAttributes(attributes: Map<String, String?>) { core.setAttributes(attributes) }
    public suspend fun setEmail(email: String?) { core.setAttributes(mapOf("\$email" to email)) }
    public suspend fun setDisplayName(name: String?) { core.setAttributes(mapOf("\$displayName" to name)) }
    /** The device's Firebase Cloud Messaging token. */
    public suspend fun setPushToken(token: String?) { core.setAttributes(mapOf("\$fcmToken" to token)) }

    // ---- Paywalls and analytics ------------------------------------------------------------------

    /** A paywall is on screen. The dashboard divides each paywall's purchases by the times it was seen. */
    public fun paywallShown(offering: String, placement: String? = null) { core.paywallShown(offering, placement) }
    public fun paywallShown(offering: Offering, placement: String? = null) { core.paywallShown(offering.identifier, placement) }

    /** The paywall went away: closed, swiped, or after a purchase. */
    public fun paywallClosed(offering: String, placement: String? = null) { core.paywallClosed(offering, placement) }
    public fun paywallClosed(offering: Offering, placement: String? = null) { core.paywallClosed(offering.identifier, placement) }

    /** The plan the user picked before buying: the funnel step that usually explains a bad conversion. */
    public fun paywallPlanSelected(offering: String, productId: String? = null, placement: String? = null) { core.paywallPlanSelected(offering, productId, placement) }
    public fun paywallPlanSelected(pkg: Package, placement: String? = null) { core.paywallPlanSelected(pkg.offeringIdentifier, pkg.storeProduct.id, placement) }

    /**
     * Something the app did: `Horse.shared.track("export_started", mapOf("stems" to 4))`. Names are
     * snake_case up to 48 characters and never start with `$`; properties are strings, numbers and
     * booleans (at most 20). Nothing throws or waits: events go out in batches and survive being offline.
     */
    public fun track(name: String, properties: Map<String, Any?>? = null) { core.analytics?.track(name, properties) }

    /** A screen appeared. Repeating the current screen is ignored. */
    public fun screen(name: String) { core.analytics?.screen(name) }

    /** Send waiting analytics events now (the SDK does every 10 seconds and when the app goes to the background). */
    public suspend fun flushEvents() { core.analytics?.flush() }
}
