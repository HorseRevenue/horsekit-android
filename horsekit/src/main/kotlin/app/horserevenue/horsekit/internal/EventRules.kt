package app.horserevenue.horsekit.internal

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

/** One analytics event waiting to be sent (server design §7.10). Serializable: the queue is a file. */
@Serializable
internal data class HorseEvent(
    val id: String,
    val name: String,
    val at: Long,
    var sessionId: String? = null,
    var sessionSeq: Int? = null,
    var firstToday: Boolean = false,
    var screen: String? = null,
    var previousScreen: String? = null,
    var offeringId: String? = null,
    var placement: String? = null,
    var durationMs: Long? = null,
    var entitled: Boolean? = null,
    val props: Map<String, JsonPrimitive> = emptyMap(),
    /** Who it happened to: a batch is cut when this changes, so events never land on the wrong customer. */
    val appUserId: String,
)

/** The rules of HorseKit iOS's EventRules, in Kotlin: same names, limits and batch shape. Pure. */
internal object EventRules {
    /** The SDK's own events; `$` is reserved, so `track` can't move one of these counters. */
    object Name {
        const val FIRST_OPEN = "\$first_open"
        const val APP_OPEN = "\$app_open"
        const val APP_UPDATE = "\$app_update"
        const val SESSION_START = "\$session_start"
        const val SESSION_END = "\$session_end"
        const val SCREEN_VIEW = "\$screen_view"
        const val PAYWALL_SHOWN = "\$paywall_shown"
        const val PAYWALL_PLAN_SELECTED = "\$paywall_plan_selected"
        const val PAYWALL_CLOSED = "\$paywall_closed"
        const val PURCHASE_STARTED = "\$purchase_started"
        const val PURCHASE_SUCCEEDED = "\$purchase_succeeded"
        const val PURCHASE_CANCELLED = "\$purchase_cancelled"
        const val PURCHASE_FAILED = "\$purchase_failed"
        const val RESTORE = "\$restore"
        const val ENTITLEMENT_GAINED = "\$entitlement_gained"
        const val ENTITLEMENT_LOST = "\$entitlement_lost"
        const val OFFERINGS_FETCHED = "\$offerings_fetched"
        const val CONFIG_FETCHED = "\$config_fetched"
        const val CODE_REDEEMED = "\$code_redeemed"
        const val EVENTS_DROPPED = "\$events_dropped"
    }

    const val MAX_NAME_LENGTH = 48
    const val MAX_PROPERTY_KEY_LENGTH = 40
    const val MAX_PROPERTY_VALUE_LENGTH = 200
    const val MAX_PROPERTIES = 20
    const val MAX_SCREEN_LENGTH = 64
    const val BATCH_SIZE = 50
    /** Events wait this long for company before a request goes out. */
    const val BATCH_DELAY_MS = 10_000L
    /** A session ends after this long in the background (or on a cold start). */
    const val SESSION_TIMEOUT_MS = 30 * 60 * 1000L
    /** The queue holds this many; past it the **oldest** go, and `$events_dropped` says how many. */
    const val MAX_QUEUED_EVENTS = 1_000
    const val DAYS_KEPT = 3
    /** Retry schedule after a failed send, in seconds; the last one repeats. */
    val BACKOFF_SECONDS = listOf(1L, 5L, 30L, 120L, 900L)

    private val nameRegex = Regex("^[a-z][a-z0-9_]*$")
    private val keyRegex = Regex("^[a-z][a-z0-9_.]*$")
    private val screenRegex = Regex("^[A-Za-z0-9 ._/-]+$")
    private val idRegex = Regex("^[A-Za-z0-9_.-]+$")
    const val MAX_ID_LENGTH = 64

    /** A custom event name, or null when the server would refuse it: snake_case, ≤ 48, never `$`. */
    fun cleanCustomName(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > MAX_NAME_LENGTH || !nameRegex.matches(s)) return null
        return s
    }

    fun cleanScreen(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > MAX_SCREEN_LENGTH || !screenRegex.matches(s)) return null
        return s
    }

    /** An offering or placement id: letters, digits, `_`, `.` and `-`, at most 64. */
    fun cleanId(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > MAX_ID_LENGTH || !idRegex.matches(s)) return null
        return s
    }

    /** At most 20 properties with lower-case keys; strings cut to 200, finite numbers, booleans. One bad value costs only itself. */
    fun cleanProperties(raw: Map<String, Any?>?): Map<String, JsonPrimitive> {
        raw ?: return emptyMap()
        val out = LinkedHashMap<String, JsonPrimitive>()
        for (key in raw.keys.sorted()) {
            if (out.size >= MAX_PROPERTIES) break
            val k = key.trim()
            if (k.isEmpty() || k.length > MAX_PROPERTY_KEY_LENGTH || !keyRegex.matches(k)) continue
            out[k] = cleanValue(raw[key]) ?: continue
        }
        return out
    }

    fun cleanValue(value: Any?): JsonPrimitive? = when (value) {
        is String -> value.trim().takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it.take(MAX_PROPERTY_VALUE_LENGTH)) }
        is Boolean -> JsonPrimitive(value)
        is Int, is Long, is Short, is Byte -> JsonPrimitive(value as Number)
        is Double -> value.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
        is Float -> value.takeIf { it.isFinite() }?.let { JsonPrimitive(it.toDouble()) }
        else -> null
    }

    /** Short, sortable, unique: milliseconds in base 36, then randomness. The server takes `[A-Za-z0-9_-]{8,64}`. */
    fun newId(now: Long, random: Random = Random.Default): String {
        val tail = (random.nextLong() and Long.MAX_VALUE).rem(0x10000000000L).toString(36).padStart(8, '0')
        return maxOf(0L, now).toString(36) + "_" + tail
    }

    fun dayKey(at: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone, Locale.US).apply { timeInMillis = at }
        return String.format(Locale.US, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** Whether this is the first `key` of the local day on this install, and the marks to keep. */
    fun markFirstToday(key: String, at: Long, marks: Map<String, String>, zone: TimeZone = TimeZone.getDefault()): Pair<Boolean, Map<String, String>> {
        val today = dayKey(at, zone)
        val oldest = dayKey(at - (DAYS_KEPT - 1) * 86_400_000L, zone)
        val kept = marks.filterValues { it in oldest..today }.toMutableMap()
        val first = kept[key] != today
        kept[key] = today
        // Marks are only worth keeping for names seen recently; an app sending many names would grow them for ever.
        val trimmed = if (kept.size > 200) kept.entries.sortedByDescending { it.value }.take(200).associate { it.key to it.value } else kept
        return first to trimmed
    }

    fun sessionIsAlive(lastActivity: Long?, now: Long, timeout: Long = SESSION_TIMEOUT_MS): Boolean {
        lastActivity ?: return false
        val gap = now - lastActivity
        return gap in 0 until timeout
    }

    /** Requests to make: consecutive events of one customer, at most [BATCH_SIZE] each. */
    fun batches(events: List<HorseEvent>): List<List<HorseEvent>> {
        val out = mutableListOf<MutableList<HorseEvent>>()
        for (e in events) {
            val last = out.lastOrNull()
            if (last != null && last[0].appUserId == e.appUserId && last.size < BATCH_SIZE) last.add(e) else out.add(mutableListOf(e))
        }
        return out
    }

    /** Keeps the queue inside its cap by dropping the **oldest**: the newest are what a funnel is read for. */
    fun trim(events: List<HorseEvent>, max: Int = MAX_QUEUED_EVENTS): Pair<List<HorseEvent>, Int> =
        if (events.size <= max) events to 0 else events.takeLast(max) to events.size - max

    fun retryDelayMs(attempt: Int, random: Random = Random.Default): Long {
        val base = BACKOFF_SECONDS[(attempt.coerceIn(1, BACKOFF_SECONDS.size)) - 1] * 1000
        // Jitter, so every install that lost the network at once doesn't come back at once.
        return base + random.nextLong(0, base / 4 + 1)
    }

    /** One batch's body. `sentAt` lets the server correct a whole offline backlog by one clock skew. */
    fun body(events: List<HorseEvent>, batchId: String, sentAt: Long, installId: String, entitlements: List<String>, environment: String, device: DeviceInfo): JsonObject = buildJsonObject {
        put("batchId", batchId)
        put("sentAt", sentAt)
        put("installId", installId)
        put("entitlements", buildJsonArray { entitlements.forEach { add(JsonPrimitive(it)) } })
        put("events", buildJsonArray {
            for (e in events) add(buildJsonObject {
                put("id", e.id); put("name", e.name); put("at", e.at); put("environment", environment); put("firstToday", e.firstToday)
                e.sessionId?.let { put("sessionId", it) }
                e.sessionSeq?.let { put("sessionSeq", it) }
                e.screen?.let { put("screen", it) }
                e.previousScreen?.let { put("previousScreen", it) }
                e.offeringId?.let { put("offeringId", it) }
                e.placement?.let { put("placement", it) }
                e.durationMs?.let { put("durationMs", it) }
                e.entitled?.let { put("entitled", it) }
                if (e.props.isNotEmpty()) put("props", JsonObject(e.props as Map<String, JsonElement>))
            })
        })
        val d = buildJsonObject {
            put("osVersion", device.osVersion)
            device.deviceModel?.let { put("deviceModel", it) }
            device.locale?.let { put("locale", it) }
        }
        put("device", d)
    }
}
