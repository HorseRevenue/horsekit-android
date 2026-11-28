package app.horserevenue.horsekit.internal

/**
 * What the SDK records on its own, and what `track` records for the app: sessions, screens, the
 * paywall funnel, purchases and custom events. The state machine of HorseKit iOS's
 * AnalyticsRecorder: a session survives 30 minutes in the background, a killed app's session ends
 * where it was last seen, and `firstToday` gives the server its unique counts.
 */
internal class AnalyticsRecorder(
    private val storage: HorseStorage,
    private val reporter: EventReporter,
    private val device: DeviceInfo,
    private val context: () -> Context,
    private val now: () -> Long,
) {
    /** What Horse knows when an event happens. */
    data class Context(val appUserId: String, val entitlements: List<String>, val entitled: Boolean)

    private val lock = Any()
    private var sessionId: String? = null
    private var sessionSeq = 0
    private var currentScreen: String? = null
    private var currentScreenAt: Long? = null
    private var started = false
    private var openingSession = false
    /** "Came back" has to mean it left first. */
    private var hasBeenBackgrounded = false

    init {
        reporter.bodyBuilder = { batch, batchId ->
            val ctx = context()
            EventRules.body(batch, batchId, now(), storage.installId, ctx.entitlements, device.environment, device)
        }
    }

    /** At launch: pick up the last run's queue, tell a new install or an update, open a session. */
    suspend fun start() {
        synchronized(lock) { if (started) return; started = true }
        reporter.loadPersisted()
        val version = device.appVersion
        val lastRun = storage.lastRunVersion
        if (lastRun == null) record(EventRules.Name.FIRST_OPEN)
        else if (lastRun != version && version.isNotEmpty()) record(EventRules.Name.APP_UPDATE, mapOf("from" to lastRun, "to" to version))
        storage.lastRunVersion = version
        resumeOrStartSession(launch = true)
        record(EventRules.Name.APP_OPEN)
        reportDroppedIfAny()
    }

    fun appWillEnterForeground() {
        synchronized(lock) { if (!hasBeenBackgrounded) return; hasBeenBackgrounded = false }
        resumeOrStartSession(launch = false)
        record(EventRules.Name.APP_OPEN)
        reportDroppedIfAny()
    }

    /** Backgrounding closes nothing (a session survives a glance at another app), but it is the last safe moment to send. */
    suspend fun appDidEnterBackground() {
        synchronized(lock) { hasBeenBackgrounded = true }
        touch()
        reporter.flush()
    }

    /** Events carry whoever was current when they happened: send the old customer's before logIn/logOut. */
    suspend fun customerWillChange() = reporter.flush()

    suspend fun flush() = reporter.flush()

    private fun resumeOrStartSession(launch: Boolean) {
        synchronized(lock) {
            if (openingSession) return
            openingSession = true
        }
        try {
            val at = now()
            val existing = storage.sessionId
            if (EventRules.sessionIsAlive(storage.sessionLastActivityAt, at) && existing != null) {
                synchronized(lock) { sessionId = existing; sessionSeq = storage.sessionSeq }
                touch()
                return
            }
            // A session that was never closed (the app was killed) ends where it was last seen.
            endSessionIfOpen(storage.sessionLastActivityAt)
            val id = EventRules.newId(at)
            synchronized(lock) { sessionId = id; sessionSeq = 0 }
            storage.sessionId = id
            storage.sessionSeq = 0
            storage.sessionStartedAt = at
            touch()
            record(EventRules.Name.SESSION_START, mapOf("reason" to if (launch) "launch" else "foreground"))
        } finally {
            synchronized(lock) { openingSession = false }
        }
    }

    private fun endSessionIfOpen(lastSeen: Long?) {
        val openId = storage.sessionId
        val startedAt = storage.sessionStartedAt
        if (openId == null || startedAt == null || lastSeen == null) {
            storage.sessionId = null
            return
        }
        val lastSeq = storage.sessionSeq
        val event = makeEvent(EventRules.Name.SESSION_END, lastSeen, emptyMap()).apply {
            sessionId = openId
            sessionSeq = lastSeq
            durationMs = maxOf(0L, lastSeen - startedAt)
        }
        reporter.enqueue(event)
        storage.sessionId = null
    }

    private fun touch() { storage.sessionLastActivityAt = now() }

    fun screen(raw: String) {
        val name = EventRules.cleanScreen(raw)
        if (name == null) {
            HorseLog.warn("screen \"$raw\" is empty, over ${EventRules.MAX_SCREEN_LENGTH} characters or has characters the server refuses — not counted")
            return
        }
        val at = now()
        val previous = synchronized(lock) {
            if (name == currentScreen) return
            val p = currentScreen
            currentScreen = name
            currentScreenAt = at
            p
        }
        val event = makeEvent(EventRules.Name.SCREEN_VIEW, at, emptyMap()).apply {
            screen = name
            previousScreen = previous
        }
        val (first, marks) = EventRules.markFirstToday("screen:$name", event.at, storage.eventDayMarks)
        storage.eventDayMarks = marks
        event.firstToday = first
        reporter.enqueue(event)
    }

    /** The app's own event; a reserved, bad name or property is refused out loud rather than dropped by the server. */
    fun track(rawName: String, props: Map<String, Any?>?) {
        if (rawName.startsWith("$")) {
            HorseLog.warn("track(\"$rawName\"): names starting with \$ belong to the SDK — not sent")
            return
        }
        val name = EventRules.cleanCustomName(rawName)
        if (name == null) {
            HorseLog.warn("track(\"$rawName\"): a name must be 1–${EventRules.MAX_NAME_LENGTH} characters of a-z, 0-9 and _, starting with a letter — not sent")
            return
        }
        record(name, props)
    }

    /**
     * An SDK event (`$…`) or a checked custom one. [markKey] is what `firstToday` counts once a day:
     * the name, or the name and the offering for a paywall (the server's `viewers` per paywall).
     */
    fun record(name: String, props: Map<String, Any?>? = null, offeringId: String? = null, placement: String? = null, durationMs: Long? = null, markKey: String? = null) {
        val event = makeEvent(name, now(), EventRules.cleanProperties(props)).apply {
            this.offeringId = offeringId
            this.placement = placement
            this.durationMs = durationMs
        }
        val (first, marks) = EventRules.markFirstToday(markKey ?: name, event.at, storage.eventDayMarks)
        storage.eventDayMarks = marks
        event.firstToday = first
        reporter.enqueue(event)
        touch()
    }

    private fun makeEvent(name: String, at: Long, props: Map<String, kotlinx.serialization.json.JsonPrimitive>): HorseEvent {
        // An event can come before start() (a screen during the splash): open the session here
        // rather than send it with none and a sequence number the real first event reuses.
        if (synchronized(lock) { sessionId == null }) resumeOrStartSession(launch = true)
        val (sid, seq, screen) = synchronized(lock) {
            sessionSeq += 1
            Triple(sessionId, sessionSeq, currentScreen)
        }
        storage.sessionSeq = seq
        val ctx = context()
        return HorseEvent(id = EventRules.newId(at), name = name, at = at, sessionId = sid, sessionSeq = seq, screen = screen, entitled = ctx.entitled, props = props, appUserId = ctx.appUserId)
    }

    /** A gap in the data says so out loud rather than reading as a quiet drop in usage. */
    private fun reportDroppedIfAny() {
        val dropped = reporter.takeDropped()
        if (dropped > 0) record(EventRules.Name.EVENTS_DROPPED, mapOf("count" to dropped))
    }
}
