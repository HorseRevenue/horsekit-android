package app.horserevenue.horsekit.internal

import app.horserevenue.horsekit.HorseException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject

/**
 * The analytics queue: kept in a file so it survives being offline for a week, being killed and
 * being backgrounded; sent in batches a moment after the first event; retried with backoff, and a
 * batch the server refuses (4xx) is dropped and counted rather than retried for ever.
 */
internal class EventReporter(
    private val file: TextFile,
    private val scope: CoroutineScope,
    private val send: suspend (appUserId: String, body: JsonObject) -> Unit,
    private val now: () -> Long,
) {
    /** Builds a batch's body; the recorder sets it (it knows the install, entitlements and environment). */
    lateinit var bodyBuilder: (batch: List<HorseEvent>, batchId: String) -> JsonObject

    private val lock = Any()
    private val queue = mutableListOf<HorseEvent>()
    private var dropped = 0
    private var attempt = 0
    private var scheduled: Job? = null
    private var loaded = false
    /** One send and one file write at a time; the queue itself is guarded by [lock], so enqueue never waits. */
    private val sending = Mutex()
    private val writing = Mutex()
    private val listSerializer = ListSerializer(HorseEvent.serializer())

    suspend fun loadPersisted() {
        val saved = file.read()?.let { runCatching { HorseJson.decodeFromString(listSerializer, it) }.getOrNull() } ?: emptyList()
        val any = synchronized(lock) {
            if (loaded) return
            loaded = true
            // Whatever was enqueued before the file was read goes after it: it happened later.
            val merged = (saved + queue).distinctBy { it.id }
            queue.clear(); queue.addAll(merged)
            queue.isNotEmpty()
        }
        if (any) schedule(EventRules.BATCH_DELAY_MS)
    }

    fun enqueue(event: HorseEvent) {
        val first = synchronized(lock) {
            queue.add(event)
            val (kept, droppedNow) = EventRules.trim(queue)
            if (droppedNow > 0) { queue.clear(); queue.addAll(kept); dropped += droppedNow }
            scheduled?.isActive != true
        }
        scope.launch { persist() }
        if (first) schedule(EventRules.BATCH_DELAY_MS)
    }

    /** How many events were lost since the last time this was asked, so the recorder can say so. */
    fun takeDropped(): Int = synchronized(lock) { dropped.also { dropped = 0 } }

    fun pendingCount(): Int = synchronized(lock) { queue.size }

    /** Sends everything now (background, a customer change, a test). */
    suspend fun flush() {
        synchronized(lock) { scheduled?.cancel() }
        sendAll()
    }

    private fun schedule(delayMs: Long) {
        synchronized(lock) {
            scheduled?.cancel()
            scheduled = scope.launch {
                delay(delayMs)
                sendAll()
            }
        }
    }

    private suspend fun sendAll(): Unit = sending.withLock {
        val snapshot = synchronized(lock) { queue.toList() }
        for (batch in EventRules.batches(snapshot)) {
            val batchId = EventRules.newId(now())
            val ok = try {
                send(batch[0].appUserId, bodyBuilder(batch, batchId))
                true
            } catch (e: HorseException.Server) {
                if (e.status in 400..499) {
                    HorseLog.warn("analytics batch refused (${e.status} ${e.code}): ${batch.size} events dropped")
                    synchronized(lock) { dropped += batch.size }
                    true
                } else false
            } catch (e: Exception) {
                HorseLog.info("analytics send failed, will retry: ${e.message}")
                false
            }
            if (!ok) {
                attempt += 1
                schedule(EventRules.retryDelayMs(attempt))
                return
            }
            attempt = 0
            val ids = batch.map { it.id }.toSet()
            synchronized(lock) { queue.removeAll { it.id in ids } }
            persist()
        }
    }

    private suspend fun persist() = writing.withLock {
        val snapshot = synchronized(lock) { queue.toList() }
        runCatching { file.write(HorseJson.encodeToString(listSerializer, snapshot)) }.onFailure { HorseLog.warn("analytics queue not saved: ${it.message}") }
    }
}
