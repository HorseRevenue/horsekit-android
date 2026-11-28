package app.horserevenue.horsekit.internal

import app.horserevenue.horsekit.CustomerInfo
import app.horserevenue.horsekit.RemoteConfig
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** A Play purchase the server hasn't confirmed yet; retried on launch, foreground and the next call. */
@Serializable
internal data class PendingPlayPurchase(
    val purchaseToken: String,
    val productId: String,
    val kind: String,
    /** When the device first had it: an unacknowledged purchase is refunded by Google after three days. */
    val since: Long,
)

/**
 * What the SDK keeps between launches: the app user id, cached customer info and config, and the
 * purchases still on their way to the server. Namespaced by the end of the API key, like HorseKit
 * iOS, so two apps sharing a store can't collide.
 */
internal class HorseStorage(private val store: KeyValueStore, apiKey: String) {
    private val prefix = "horse." + apiKey.takeLast(8) + "."
    private fun k(name: String) = prefix + name

    var appUserId: String?
        get() = store.get(k("appUserId"))
        set(v) = store.put(k("appUserId"), v)
    var anonymousId: String?
        get() = store.get(k("anonymousId"))
        set(v) = store.put(k("anonymousId"), v)

    var customerInfo: CustomerInfo?
        get() = load(CustomerInfo.serializer(), "customerInfo")
        set(v) = save(CustomerInfo.serializer(), "customerInfo", v)
    var config: ConfigResponse?
        get() = load(ConfigResponse.serializer(), "config")
        set(v) = save(ConfigResponse.serializer(), "config", v)
    var remoteConfig: RemoteConfig?
        get() = load(RemoteConfig.serializer(), "remoteConfig")
        set(v) = save(RemoteConfig.serializer(), "remoteConfig", v)

    var lastSyncFingerprint: String?
        get() = store.get(k("syncFingerprint"))
        set(v) = store.put(k("syncFingerprint"), v)
    var lastSyncAt: Long?
        get() = store.get(k("lastSyncAt"))?.toLongOrNull()
        set(v) = store.put(k("lastSyncAt"), v?.toString())

    var pending: List<PendingPlayPurchase>
        get() = load(ListSerializer(PendingPlayPurchase.serializer()), "pending") ?: emptyList()
        set(v) = save(ListSerializer(PendingPlayPurchase.serializer()), "pending", v.distinctBy { it.purchaseToken }.takeLast(200).ifEmpty { null })

    /** Paywalls seen: offering id → the last local day it was shown, for the paywall-events "first today". */
    var paywallShownDays: Map<String, String>
        get() = load(stringMap, "paywallShownDays") ?: emptyMap()
        set(v) = save(stringMap, "paywallShownDays", v)

    /** This install, for as long as the app is installed: analytics key on it, since logIn changes the customer and not the install. */
    val installId: String
        get() = store.get(k("installId")) ?: java.util.UUID.randomUUID().toString().lowercase().also { store.put(k("installId"), it) }

    /** Analytics: event name (or screen) → the last local day it was seen, for `firstToday`. */
    var eventDayMarks: Map<String, String>
        get() = load(stringMap, "eventDays") ?: emptyMap()
        set(v) = save(stringMap, "eventDays", v)
    var sessionId: String?
        get() = store.get(k("sessionId"))
        set(v) = store.put(k("sessionId"), v)
    var sessionSeq: Int
        get() = store.get(k("sessionSeq"))?.toIntOrNull() ?: 0
        set(v) = store.put(k("sessionSeq"), v.toString())
    var sessionStartedAt: Long?
        get() = store.get(k("sessionStartedAt"))?.toLongOrNull()
        set(v) = store.put(k("sessionStartedAt"), v?.toString())
    var sessionLastActivityAt: Long?
        get() = store.get(k("sessionLastActivityAt"))?.toLongOrNull()
        set(v) = store.put(k("sessionLastActivityAt"), v?.toString())
    /** The version this install last ran, so an update can be told from a first run. */
    var lastRunVersion: String?
        get() = store.get(k("lastRunVersion"))
        set(v) = store.put(k("lastRunVersion"), v)

    private fun <T> load(serializer: KSerializer<T>, name: String): T? =
        store.get(k(name))?.let { runCatching { HorseJson.decodeFromString(serializer, it) }.getOrNull() }

    private fun <T> save(serializer: KSerializer<T>, name: String, value: T?) =
        store.put(k(name), value?.let { HorseJson.encodeToString(serializer, it) })

    private companion object {
        val stringMap = MapSerializer(String.serializer(), String.serializer())
    }
}
