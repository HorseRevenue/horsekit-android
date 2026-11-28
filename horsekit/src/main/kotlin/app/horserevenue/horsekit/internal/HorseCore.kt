package app.horserevenue.horsekit.internal

import app.horserevenue.horsekit.CodeRedemption
import app.horserevenue.horsekit.CustomerInfo
import app.horserevenue.horsekit.EntitlementInfo
import app.horserevenue.horsekit.EntitlementInfos
import app.horserevenue.horsekit.FetchPolicy
import app.horserevenue.horsekit.HorseConfiguration
import app.horserevenue.horsekit.HorseException
import app.horserevenue.horsekit.Offering
import app.horserevenue.horsekit.Offerings
import app.horserevenue.horsekit.Package
import app.horserevenue.horsekit.PackageType
import app.horserevenue.horsekit.PeriodType
import app.horserevenue.horsekit.ProductType
import app.horserevenue.horsekit.PurchaseResult
import app.horserevenue.horsekit.RedeemCodeException
import app.horserevenue.horsekit.RemoteConfig
import app.horserevenue.horsekit.RestorePolicy
import app.horserevenue.horsekit.StartPolicy
import app.horserevenue.horsekit.Store
import app.horserevenue.horsekit.StoreProduct
import app.horserevenue.horsekit.SubscriptionOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Everything HorseKit does, without Android: identity, customer info, offerings, purchases,
 * restores, the queue of purchases on their way to the server, remote config, codes and the
 * analytics hooks. [app.horserevenue.horsekit.Horse] hands it the real Play Billing, storage and
 * device; tests hand it fakes and a real server.
 *
 * The rules are HorseKit iOS's: entitlements follow the app user id, a fresh install starts locked
 * under [RestorePolicy.ON_RESTORE], a purchase made here is always recognised, and a purchase the
 * server couldn't take is kept and sent again — on Android also before Google refunds an
 * unacknowledged one after three days.
 */
internal class HorseCore(
    val configuration: HorseConfiguration,
    private val api: HorseApi,
    private val storage: HorseStorage,
    private val billing: BillingGateway,
    device: DeviceInfo,
    eventFile: TextFile,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _customerInfo = MutableStateFlow<CustomerInfo?>(null)
    val customerInfo: StateFlow<CustomerInfo?> = _customerInfo
    private val _remoteConfig = MutableStateFlow(RemoteConfig.EMPTY)
    val remoteConfig: StateFlow<RemoteConfig> = _remoteConfig
    private val listeners = CopyOnWriteArrayList<(CustomerInfo) -> Unit>()

    @Volatile var appUserId: String
        private set
    val isAnonymous: Boolean get() = appUserId.startsWith(ANONYMOUS_PREFIX)

    val paywalls: PaywallReporter
    val analytics: AnalyticsRecorder?

    @Volatile private var config: ConfigResponse? = storage.config
    @Volatile private var cachedOfferings: Pair<Long, Offerings>? = null
    /** Horse's products (type and entitlements), from config and offerings: what the device can vouch for offline. */
    @Volatile private var knownProducts: Map<String, ProductWire> = config?.products ?: emptyMap()
    @Volatile private var lastCustomerInfoFetch = 0L
    @Volatile private var lastConfigFetch = 0L
    @Volatile private var configFetch: CompletableDeferred<RemoteConfig>? = null
    @Volatile private var lastActiveEntitlements: Set<String> = emptySet()
    private val syncMutex = Mutex()
    private val identityMutex = Mutex()

    init {
        val provided = configuration.appUserId?.trim()?.takeIf { it.isNotEmpty() }
        appUserId = provided ?: storage.appUserId ?: storage.anonymousId ?: newAnonymousId().also { storage.anonymousId = it }
        storage.appUserId = appUserId
        storage.customerInfo?.takeIf { it.originalAppUserId == appUserId || it.originalAppUserId == storage.anonymousId }?.let { _customerInfo.value = it }
        storage.remoteConfig?.let { _remoteConfig.value = it }
        lastActiveEntitlements = _customerInfo.value?.entitlements?.active?.keys ?: emptySet()

        paywalls = PaywallReporter(storage, scope, device.environment, { id, body -> api.postPaywallEvents(id, body) }, now)
        analytics = if (configuration.analytics) {
            val reporter = EventReporter(eventFile, scope, { id, body -> api.postEvents(id, body) }, now)
            AnalyticsRecorder(storage, reporter, device, {
                val active = _customerInfo.value?.entitlements?.active ?: emptyMap()
                AnalyticsRecorder.Context(appUserId, active.keys.sorted(), active.isNotEmpty())
            }, now)
        } else null
        // A purchase made in this install must be recognised whatever the policy; listening costs no request.
        billing.setUpdateListener { purchases -> scope.launch { handleUpdates(purchases) } }
    }

    // ---- Lifecycle -------------------------------------------------------------------------------

    fun start() {
        if (configuration.startPolicy != StartPolicy.AUTOMATIC) {
            HorseLog.info("startPolicy is ON_DEMAND: nothing is fetched until the app asks")
            return
        }
        scope.launch {
            // Analytics must not wait on the network to start counting.
            analytics?.start()
            refreshConfig()
            runCatching { fetchCustomerInfoFromServer() }.onFailure { HorseLog.warn("customer fetch at launch failed: ${it.message}") }
            fetchRemoteConfig()
            retryPending()
            if (configuration.restorePolicy == RestorePolicy.AUTOMATIC) syncIfNeeded(force = false)
        }
    }

    /** The app came back (not the cold start: Android reports that one as well, and it is ignored there). */
    suspend fun onForeground() {
        if (configuration.startPolicy != StartPolicy.AUTOMATIC) return
        analytics?.appWillEnterForeground()
        retryPending()
        if (configuration.restorePolicy == RestorePolicy.AUTOMATIC) syncIfNeeded(force = false)
        // The server may have changed entitlements with nothing changing on the device: a refund,
        // a support grant, a testing block.
        if (now() - lastCustomerInfoFetch > 60_000) runCatching { fetchCustomerInfoFromServer() }
        fetchRemoteConfig()
    }

    suspend fun onBackground() {
        analytics?.appDidEnterBackground()
    }

    private suspend fun refreshConfig() {
        try {
            val c = api.config()
            config = c
            storage.config = c
            knownProducts = knownProducts + c.products
        } catch (e: Exception) {
            HorseLog.warn("config refresh failed: ${e.message}")
        }
    }

    // ---- Customer info ---------------------------------------------------------------------------

    fun addListener(listener: (CustomerInfo) -> Unit) { listeners += listener }
    fun removeListener(listener: (CustomerInfo) -> Unit) { listeners -= listener }

    private fun publish(info: CustomerInfo) {
        _customerInfo.value = info
        storage.customerInfo = info
        noteEntitlementChanges(info)
        for (l in listeners) runCatching { l(info) }
    }

    suspend fun customerInfo(policy: FetchPolicy): CustomerInfo {
        if (configuration.startPolicy == StartPolicy.ON_DEMAND) retryPending()
        val cached = _customerInfo.value
        when (policy) {
            FetchPolicy.CACHED_ONLY -> return cached ?: localOnlyCustomerInfo()
            FetchPolicy.CACHED_OR_FETCHED -> if (cached != null && cached.isFromServer && now() - cached.requestDate.time < 300_000) return cached
            FetchPolicy.FETCH_CURRENT -> Unit
        }
        return try {
            fetchCustomerInfoFromServer()
        } catch (e: Exception) {
            HorseLog.warn("customerInfo fetch failed, using cache/local: ${e.message}")
            _customerInfo.value ?: localOnlyCustomerInfo()
        }
    }

    fun isEntitled(identifier: String): Boolean = _customerInfo.value?.isEntitled(identifier) ?: false

    private suspend fun fetchCustomerInfoFromServer(): CustomerInfo {
        val info = mergedWithLocal(api.getOrCreateCustomer(appUserId))
        lastCustomerInfoFetch = now()
        publish(info)
        return info
    }

    /**
     * Under [RestorePolicy.AUTOMATIC] what Play holds is a safety net and a way to find purchases the
     * server lacks; under the default the device must not hand out entitlements the server didn't
     * grant, or a reinstall would unlock itself.
     */
    private suspend fun mergedWithLocal(server: CustomerInfo): CustomerInfo {
        if (configuration.restorePolicy != RestorePolicy.AUTOMATIC) return server
        val local = localEntitlements(ownedOrEmpty())
        if (local.keys.any { it !in server.entitlements.active }) {
            HorseLog.info("Google Play holds entitlements the server lacks; scheduling a sync")
            scope.launch { syncIfNeeded(force = true) }
        }
        return merge(server, local)
    }

    private suspend fun localOnlyCustomerInfo(): CustomerInfo {
        // Under ON_RESTORE a fresh install must not unlock from what the Google account owns.
        val local = if (configuration.restorePolicy == RestorePolicy.AUTOMATIC) localEntitlements(ownedOrEmpty()) else emptyMap()
        val info = standalone(local)
        publish(info)
        return info
    }

    private suspend fun ownedOrEmpty(): List<OwnedPurchase> = try { billing.owned() } catch (e: Exception) {
        HorseLog.warn("Google Play purchases unavailable: ${e.message}")
        emptyList()
    }

    /** Entitlements the device can vouch for from Play alone: live subscriptions and owned one-time products. */
    private fun localEntitlements(owned: List<OwnedPurchase>): Map<String, EntitlementInfo> {
        val products = knownProducts
        val out = LinkedHashMap<String, EntitlementInfo>()
        for (p in owned.filter { !it.pending }) {
            for (playId in p.productIds) {
                val horseIds = if (p.kind == PlayKind.SUBS) products.keys.filter { it.startsWith("$playId:") } else listOf(playId).filter { it in products }
                for (horseId in horseIds) for (ent in products[horseId]?.entitlementIds ?: emptyList()) {
                    out.getOrPut(ent) {
                        EntitlementInfo(
                            identifier = ent, isActive = true, willRenew = p.kind == PlayKind.SUBS, periodType = PeriodType.NORMAL,
                            latestPurchaseDate = Date(p.purchaseTime), originalPurchaseDate = Date(p.purchaseTime), expirationDate = null,
                            store = Store.PLAY_STORE, productIdentifier = horseId, isSandbox = false,
                        )
                    }
                }
            }
        }
        return out
    }

    private fun merge(server: CustomerInfo, local: Map<String, EntitlementInfo>): CustomerInfo {
        val blocked = server.blockedEntitlements
        val extra = local.filterKeys { it !in server.entitlements.active && "*" !in blocked && it !in blocked }
        if (extra.isEmpty()) return server
        return server.copy(entitlements = EntitlementInfos(server.entitlements.all + extra, server.entitlements.active + extra))
    }

    private fun standalone(local: Map<String, EntitlementInfo>): CustomerInfo {
        val at = Date(now())
        return CustomerInfo(
            originalAppUserId = appUserId, requestDate = at, firstSeen = at,
            entitlements = EntitlementInfos(local, local),
            allPurchasedProductIdentifiers = local.values.map { it.productIdentifier }.toSet(),
            appAccountToken = _customerInfo.value?.appAccountToken ?: "", isFromServer = false,
        )
    }

    // ---- Identity --------------------------------------------------------------------------------

    suspend fun logIn(newAppUserId: String): Pair<CustomerInfo, Boolean> = identityMutex.withLock {
        val trimmed = newAppUserId.trim()
        if (trimmed.isEmpty()) throw HorseException.InvalidResponse("logIn needs a non-empty app user id")
        _customerInfo.value?.let { if (trimmed == appUserId) return it to false }
        analytics?.customerWillChange()
        val previous = appUserId
        val info = if (previous.startsWith(ANONYMOUS_PREFIX)) api.alias(previous, trimmed) else api.getOrCreateCustomer(trimmed)
        appUserId = trimmed
        storage.appUserId = trimmed
        cachedOfferings = null
        val merged = mergedWithLocal(info)
        lastCustomerInfoFetch = now()
        publish(merged)
        // Logging in identifies a user; it doesn't claim what the Google account owns (syncPurchases does).
        if (configuration.restorePolicy == RestorePolicy.AUTOMATIC) syncIfNeeded(force = true)
        fetchRemoteConfig(force = true)
        merged to (now() - info.firstSeen.time < 60_000)
    }

    suspend fun logOut(): CustomerInfo = identityMutex.withLock {
        analytics?.customerWillChange()
        val anon = newAnonymousId()
        storage.anonymousId = anon
        appUserId = anon
        storage.appUserId = anon
        storage.customerInfo = null
        storage.remoteConfig = null
        storage.lastSyncFingerprint = null
        cachedOfferings = null
        _customerInfo.value = null
        _remoteConfig.value = RemoteConfig.EMPTY
        val info = fetchCustomerInfoFromServer()
        fetchRemoteConfig(force = true)
        info
    }

    // ---- Access codes ----------------------------------------------------------------------------

    suspend fun redeem(code: String, token: String?): Pair<CustomerInfo, CodeRedemption> {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) throw RedeemCodeException.Invalid()
        val r = api.redeem(appUserId, trimmed, token)
        lastCustomerInfoFetch = now()
        val info = mergedWithLocal(r.customerInfo)
        publish(info)
        analytics?.record(EventRules.Name.CODE_REDEEMED, mapOf("entitlement_id" to r.redemption.entitlementId, "moved" to r.redemption.moved))
        return info to r.redemption
    }

    // ---- Offerings -------------------------------------------------------------------------------

    suspend fun offerings(): Offerings {
        if (configuration.startPolicy == StartPolicy.ON_DEMAND) retryPending()
        cachedOfferings?.let { (at, value) -> if (now() - at < 300_000) return value }
        val wire = api.offerings(appUserId)
        knownProducts = knownProducts + wire.products
        val ids = wire.offerings.flatMap { o -> o.packages.map { it.platformProductIdentifier } }.toSet()
        val subs = ids.filter { ProductMapping.isSubscriptionId(it) }.map { ProductMapping.playProductId(it) }.distinct()
        val oneTime = ids.filterNot { ProductMapping.isSubscriptionId(it) }
        val data = if (ids.isEmpty()) emptyList() else billing.products(subs, oneTime)
        val subsData = data.filter { it.type == ProductType.SUBSCRIPTION }.associateBy { it.productId }
        val oneTimeData = data.filter { it.type == ProductType.ONE_TIME }.associateBy { it.productId }
        val all = LinkedHashMap<String, Offering>()
        for (o in wire.offerings) {
            val packages = o.packages.mapNotNull { p ->
                val id = p.platformProductIdentifier
                val d = if (ProductMapping.isSubscriptionId(id)) subsData[ProductMapping.playProductId(id)] else oneTimeData[id]
                val product = ProductMapping.storeProduct(id, d)
                if (product == null) HorseLog.warn("offering ${o.identifier}: product $id not returned by Google Play (not active in Play Console, wrong package, or a base plan that isn't live) — skipped")
                product?.let { Package(p.identifier, PackageType.of(p.packageType), it, o.identifier) }
            }
            all[o.identifier] = Offering(o.identifier, o.description, o.metadata, packages, o.paywall?.version)
        }
        val offerings = Offerings(all, wire.currentOfferingId?.let { all[it] }, wire.placements)
        cachedOfferings = now() to offerings
        analytics?.record(EventRules.Name.OFFERINGS_FETCHED, mapOf("count" to all.size), offeringId = wire.currentOfferingId)
        return offerings
    }

    fun invalidateOfferingsCache() { cachedOfferings = null }

    /** Products by Horse id, for a paywall not driven by offerings. */
    suspend fun products(ids: List<String>): List<StoreProduct> {
        val data = billing.products(ids.filter { ProductMapping.isSubscriptionId(it) }.map { ProductMapping.playProductId(it) }.distinct(), ids.filterNot { ProductMapping.isSubscriptionId(it) })
        return ids.mapNotNull { id ->
            val type = if (ProductMapping.isSubscriptionId(id)) ProductType.SUBSCRIPTION else ProductType.ONE_TIME
            ProductMapping.storeProduct(id, data.firstOrNull { it.productId == ProductMapping.playProductId(id) && it.type == type })
        }
    }

    // ---- Purchasing ------------------------------------------------------------------------------

    suspend fun purchase(activity: Any, pkg: Package, option: SubscriptionOption?, oldPurchaseToken: String?): PurchaseResult =
        purchase(activity, pkg.storeProduct, option, paywalls.contextForPackage(pkg.offeringIdentifier), oldPurchaseToken)

    suspend fun purchase(activity: Any, product: StoreProduct, option: SubscriptionOption?, paywall: PaywallContext?, oldPurchaseToken: String?): PurchaseResult {
        val chosen = if (product.type == ProductType.SUBSCRIPTION) option ?: product.defaultOption ?: throw HorseException.ProductNotFound(product.id) else null
        val props = buildMap<String, Any?> { put("product_id", product.id); chosen?.offerId?.let { put("offer_id", it) } }
        analytics?.record(EventRules.Name.PURCHASE_STARTED, props, paywall?.offeringId, paywall?.placement)
        // The account id ties Google's notifications to this customer; fetch it if the app hasn't yet.
        if (_customerInfo.value?.appAccountToken.isNullOrEmpty()) runCatching { fetchCustomerInfoFromServer() }
        val accountId = _customerInfo.value?.appAccountToken?.takeIf { it.isNotEmpty() }
        return when (val outcome = billing.purchase(activity, product, chosen, accountId, oldPurchaseToken)) {
            is BillingOutcome.Cancelled -> {
                analytics?.record(EventRules.Name.PURCHASE_CANCELLED, props, paywall?.offeringId, paywall?.placement)
                PurchaseResult(_customerInfo.value ?: localOnlyCustomerInfo(), null, userCancelled = true, syncedWithServer = true)
            }
            is BillingOutcome.Pending -> {
                analytics?.record(EventRules.Name.PURCHASE_FAILED, props + ("error" to "pending"), paywall?.offeringId, paywall?.placement)
                throw HorseException.PurchasePending()
            }
            is BillingOutcome.Failed -> {
                if (outcome.responseCode == ITEM_ALREADY_OWNED) {
                    // The Google account owns it already: buying it is asking for it, so claim it.
                    val owned = ownedOrEmpty().firstOrNull { !it.pending && product.playProductId in it.productIds }
                    if (owned != null) return claimPurchased(owned, props, paywall)
                }
                analytics?.record(EventRules.Name.PURCHASE_FAILED, props + ("error" to "${outcome.responseCode} ${outcome.message}"), paywall?.offeringId, paywall?.placement)
                throw HorseException.Store(outcome.responseCode, outcome.message)
            }
            is BillingOutcome.Purchased -> claimPurchased(outcome.purchase, props, paywall)
        }
    }

    private suspend fun claimPurchased(purchase: OwnedPurchase, props: Map<String, Any?>, paywall: PaywallContext?): PurchaseResult {
        analytics?.record(EventRules.Name.PURCHASE_SUCCEEDED, props, paywall?.offeringId, paywall?.placement)
        val pending = purchase.toPending()
        return try {
            val info = postPurchases(listOf(pending), isRestore = false, paywall = paywall)
            finish(purchase)
            PurchaseResult(info, purchase.toStorePurchase(), userCancelled = false, syncedWithServer = true)
        } catch (e: Exception) {
            // Server unreachable: unlock from what Play says, keep the purchase queued for the server.
            HorseLog.warn("purchase sync failed (${e.message}); unlocking locally and queuing")
            storage.pending = storage.pending + pending
            val info = localFallbackAfterPurchase(purchase)
            PurchaseResult(info, purchase.toStorePurchase(), userCancelled = false, syncedWithServer = false)
        }
    }

    /** Only this purchase's entitlements: a failed sync must not restore everything else the account owns. */
    private fun localFallbackAfterPurchase(purchase: OwnedPurchase): CustomerInfo {
        val local = localEntitlements(listOf(purchase))
        val info = _customerInfo.value?.let { merge(it, local) } ?: standalone(local)
        publish(info)
        return info
    }

    /** After the server has a purchase: consume a consumable (Horse acknowledged it already), acknowledge anything else Play still waits on. */
    private suspend fun finish(purchase: OwnedPurchase) {
        val consumable = purchase.kind == PlayKind.INAPP && purchase.productIds.any { knownProducts[it]?.type == "consumable" }
        if (consumable && configuration.consumeConsumables) {
            if (!billing.consume(purchase.purchaseToken)) HorseLog.warn("consume ${purchase.productId} failed; it is tried again on the next sync")
        } else if (!purchase.acknowledged) {
            billing.acknowledge(purchase.purchaseToken)
        }
    }

    /** Claims everything the Google account owns for the current app user id, silently. */
    suspend fun syncPurchases(isRestore: Boolean): CustomerInfo = syncMutex.withLock {
        val owned = billing.owned().filter { !it.pending }
        val all = (owned.map { it.toPending() } + storage.pending).distinctBy { it.purchaseToken }
        if (all.isEmpty()) return fetchCustomerInfoFromServer()
        val info = postPurchases(all, isRestore)
        storage.pending = emptyList()
        for (p in owned) finish(p)
        storage.lastSyncFingerprint = fingerprint(owned)
        storage.lastSyncAt = now()
        info
    }

    suspend fun restorePurchases(): CustomerInfo {
        analytics?.record(EventRules.Name.RESTORE)
        return syncPurchases(isRestore = true)
    }

    /** RestorePolicy.AUTOMATIC: send what Play holds when it changed since the last sync (or daily). */
    private suspend fun syncIfNeeded(force: Boolean) {
        val owned = ownedOrEmpty().filter { !it.pending }
        val fp = fingerprint(owned)
        val stale = storage.lastSyncAt?.let { now() - it > 86_400_000 } ?: true
        if (!force && storage.pending.isEmpty() && fp == storage.lastSyncFingerprint && !stale) return
        if (owned.isEmpty() && storage.pending.isEmpty()) {
            storage.lastSyncFingerprint = fp; storage.lastSyncAt = now(); return
        }
        runCatching { syncPurchases(isRestore = false) }.onFailure { HorseLog.warn("purchase sync failed: ${it.message}") }
    }

    /**
     * Purchases the server didn't take yet. Google refunds a purchase nobody acknowledged within
     * three days, so one still unsent after two is acknowledged on the device; the server learns of
     * it on a later retry all the same.
     */
    suspend fun retryPending() {
        val pending = storage.pending
        if (pending.isEmpty()) return
        try {
            syncMutex.withLock {
                postPurchases(pending, isRestore = false)
                storage.pending = storage.pending.filter { p -> pending.none { it.purchaseToken == p.purchaseToken } }
            }
            val owned = ownedOrEmpty()
            for (p in pending) owned.firstOrNull { it.purchaseToken == p.purchaseToken }?.let { finish(it) }
        } catch (e: Exception) {
            HorseLog.warn("pending retry failed: ${e.message}")
            val old = pending.filter { now() - it.since > ACKNOWLEDGE_LOCALLY_AFTER_MS }
            if (old.isNotEmpty()) {
                for (o in ownedOrEmpty().filter { !it.acknowledged && !it.pending && old.any { p -> p.purchaseToken == it.purchaseToken } }) {
                    HorseLog.warn("acknowledging ${o.productId} on the device: the server hasn't had it for two days and Google refunds after three")
                    billing.acknowledge(o.purchaseToken)
                }
            }
        }
    }

    /** Purchases that reached the app outside purchase(): a pending one paid, one bought in the Play Store. */
    private suspend fun handleUpdates(purchases: List<OwnedPurchase>) {
        for (p in purchases.filter { !it.pending }) {
            if (configuration.startPolicy != StartPolicy.AUTOMATIC) {
                // The app promised nothing leaves on the SDK's own initiative: the next call sends it.
                storage.pending = storage.pending + p.toPending()
                continue
            }
            try {
                postPurchases(listOf(p.toPending()), isRestore = false)
                finish(p)
            } catch (e: Exception) {
                HorseLog.warn("update sync failed, queued: ${e.message}")
                storage.pending = storage.pending + p.toPending()
                localFallbackAfterPurchase(p)
            }
        }
    }

    private suspend fun postPurchases(purchases: List<PendingPlayPurchase>, isRestore: Boolean, paywall: PaywallContext? = null): CustomerInfo {
        val r = api.postPlayPurchases(appUserId, purchases, isRestore, paywall)
        r.sync?.warnings?.takeIf { it.isNotEmpty() }?.let { HorseLog.info("sync warnings: ${it.joinToString("; ")}") }
        val merged = mergedWithLocal(r.customerInfo)
        lastCustomerInfoFetch = now()
        publish(merged)
        return merged
    }

    private fun OwnedPurchase.toPending() = PendingPlayPurchase(purchaseToken, productId, kind.wire, now())

    private fun fingerprint(owned: List<OwnedPurchase>) = owned.map { "${it.purchaseToken.takeLast(16)}@${it.purchaseTime}" }.sorted().joinToString(",")

    // ---- Remote config ---------------------------------------------------------------------------

    suspend fun fetchRemoteConfig(force: Boolean = false): RemoteConfig {
        if (configuration.startPolicy == StartPolicy.ON_DEMAND) retryPending()
        configFetch?.let { return it.await() }
        if (!force && now() - lastConfigFetch < 300_000) return _remoteConfig.value
        val deferred = CompletableDeferred<RemoteConfig>()
        configFetch = deferred
        val result = try {
            val r = api.remoteConfig(appUserId)
            val cfg = RemoteConfig(r.params, r.experiments, Date(now()))
            lastConfigFetch = now()
            analytics?.record(EventRules.Name.CONFIG_FETCHED, mapOf("params" to r.params.size, "experiments" to r.experiments.size))
            if (cfg.values != _remoteConfig.value.values || cfg.experiments != _remoteConfig.value.experiments) storage.remoteConfig = cfg
            _remoteConfig.value = cfg
            cfg
        } catch (e: Exception) {
            HorseLog.warn("remote config fetch failed: ${e.message}")
            _remoteConfig.value
        }
        deferred.complete(result)
        configFetch = null
        return result
    }

    // ---- Attributes ------------------------------------------------------------------------------

    suspend fun setAttributes(attributes: Map<String, String?>) {
        try { api.setAttributes(appUserId, attributes) } catch (e: Exception) { HorseLog.warn("setAttributes failed: ${e.message}") }
    }

    // ---- Analytics -------------------------------------------------------------------------------

    fun paywallShown(offering: String, placement: String?) {
        // With analytics on the impression is an event; the old paywall-events request would count it twice.
        paywalls.shown(offering, placement, appUserId, sendImpression = analytics == null)
        val a = analytics ?: return
        val id = EventRules.cleanId(offering) ?: return
        a.record(EventRules.Name.PAYWALL_SHOWN, offeringId = id, placement = EventRules.cleanId(placement), markKey = EventRules.Name.PAYWALL_SHOWN + ":" + id)
    }

    fun paywallClosed(offering: String, placement: String?) {
        val dwell = paywalls.dwellMs(offering)
        paywalls.closed(offering, placement, appUserId, sendImpression = analytics == null)
        val a = analytics ?: return
        val id = EventRules.cleanId(offering) ?: return
        a.record(EventRules.Name.PAYWALL_CLOSED, offeringId = id, placement = EventRules.cleanId(placement), durationMs = dwell)
    }

    fun paywallPlanSelected(offering: String, productId: String?, placement: String?) {
        val a = analytics ?: return
        val id = EventRules.cleanId(offering) ?: return
        a.record(EventRules.Name.PAYWALL_PLAN_SELECTED, productId?.let { mapOf("product_id" to it) }, offeringId = id, placement = EventRules.cleanId(placement))
    }

    /** Entitlements coming and going are funnel steps too, and the only ones the device can report as they happen. */
    private fun noteEntitlementChanges(info: CustomerInfo) {
        val nowActive = info.entitlements.active.keys
        val before = lastActiveEntitlements
        lastActiveEntitlements = nowActive
        val a = analytics ?: return
        if ((before.isEmpty() && nowActive.isEmpty()) || before == nowActive) return
        for (id in (nowActive - before).sorted()) a.record(EventRules.Name.ENTITLEMENT_GAINED, mapOf("entitlement_id" to id))
        for (id in (before - nowActive).sorted()) a.record(EventRules.Name.ENTITLEMENT_LOST, mapOf("entitlement_id" to id))
    }

    companion object {
        /** HorseKit iOS's spelling, which the server and the dashboard recognise as anonymous. */
        const val ANONYMOUS_PREFIX = "\$TallyAnonymousID:"
        const val ITEM_ALREADY_OWNED = 7
        const val ACKNOWLEDGE_LOCALLY_AFTER_MS = 2 * 86_400_000L

        fun newAnonymousId() = ANONYMOUS_PREFIX + UUID.randomUUID().toString().lowercase()
    }
}
