package app.horserevenue.horsekit.internal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The presented paywall (what a purchase is credited to) and, with analytics off, the old
 * `paywall-events` impressions. With analytics on, shown/closed are events instead — the server
 * counts either, and both would count every impression twice.
 */
internal class PaywallReporter(
    private val storage: HorseStorage,
    private val scope: CoroutineScope,
    private val environment: String,
    private val send: suspend (appUserId: String, body: JsonObject) -> Unit,
    private val now: () -> Long,
) {
    data class Presented(val offeringId: String, val placement: String?, val shownAt: Long)

    @Volatile private var presented: Presented? = null

    fun shown(offering: String, placement: String?, appUserId: String, sendImpression: Boolean) {
        val id = EventRules.cleanId(offering) ?: return warnBad("paywallShown", offering)
        val place = cleanPlacement(placement, "paywallShown")
        val at = now()
        val (first, marks) = EventRules.markFirstToday(id, at, storage.paywallShownDays)
        storage.paywallShownDays = marks
        presented = Presented(id, place, at)
        if (sendImpression) impression("shown", id, place, first, at, appUserId)
    }

    fun closed(offering: String, placement: String?, appUserId: String, sendImpression: Boolean) {
        val id = EventRules.cleanId(offering) ?: return warnBad("paywallClosed", offering)
        val place = cleanPlacement(placement, "paywallClosed")
        if (presented?.offeringId == id) presented = null
        if (sendImpression) impression("closed", id, place, false, now(), appUserId)
    }

    /** How long the paywall was up, when it is the presented one. */
    fun dwellMs(offering: String): Long? = presented?.takeIf { it.offeringId == EventRules.cleanId(offering) }?.let { now() - it.shownAt }

    /** A package's purchase: its offering, with the placement when it is the presented paywall. */
    fun contextForPackage(offeringId: String): PaywallContext {
        val p = presented
        return PaywallContext(offeringId, if (p?.offeringId == offeringId) p.placement else null)
    }

    /** A product bought by itself: the paywall shown in the last 30 minutes, if any. */
    fun contextForProduct(): PaywallContext? {
        val p = presented ?: return null
        return if (now() - p.shownAt <= ATTRIBUTION_WINDOW_MS) PaywallContext(p.offeringId, p.placement) else null
    }

    private fun impression(type: String, offeringId: String, placement: String?, firstToday: Boolean, at: Long, appUserId: String) {
        val body = buildJsonObject {
            put("events", buildJsonArray {
                add(buildJsonObject {
                    put("type", type); put("offeringId", offeringId); put("firstToday", firstToday); put("at", at); put("environment", environment)
                    placement?.let { put("placement", it) }
                })
            })
        }
        scope.launch {
            runCatching { send(appUserId, body) }.onFailure { HorseLog.info("paywall $type not sent: ${it.message}") }
        }
    }

    private fun cleanPlacement(placement: String?, call: String): String? {
        if (placement == null) return null
        return EventRules.cleanId(placement) ?: run { HorseLog.warn("$call: placement \"$placement\" isn't a valid id — sent without it"); null }
    }

    private fun warnBad(call: String, offering: String) = HorseLog.warn("$call: offering \"$offering\" isn't a valid id (letters, digits, _ . -, ≤ 64) — not counted")

    companion object {
        const val ATTRIBUTION_WINDOW_MS = 30 * 60 * 1000L
    }
}
