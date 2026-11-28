package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.EventRules
import app.horserevenue.horsekit.internal.HorseEvent
import app.horserevenue.horsekit.internal.StaticDeviceInfo
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone
import kotlin.random.Random

class EventRulesTest {
    @Test fun `names, screens and ids the server refuses are refused here`() {
        assertEquals("export_started", EventRules.cleanCustomName(" export_started "))
        assertNull(EventRules.cleanCustomName("Export"))
        assertNull(EventRules.cleanCustomName("1st"))
        assertNull(EventRules.cleanCustomName("a".repeat(49)))
        assertEquals("Settings/Pro", EventRules.cleanScreen("Settings/Pro"))
        assertNull(EventRules.cleanScreen("Pay€"))
        assertEquals("on-boarding.v2", EventRules.cleanId("on-boarding.v2"))
        assertNull(EventRules.cleanId("has space"))
    }

    @Test fun `properties keep at most 20 good values and lose only the bad ones`() {
        val props = EventRules.cleanProperties(mapOf("stems" to 4, "ratio" to 0.5, "ok" to true, "name" to "x".repeat(300), "Bad" to 1, "nan" to Double.NaN, "list" to listOf(1), "empty" to " "))
        assertEquals(setOf("stems", "ratio", "ok", "name"), props.keys)
        assertEquals(JsonPrimitive(4), props["stems"])
        assertEquals(200, props["name"]!!.content.length)
        assertEquals(20, EventRules.cleanProperties((1..30).associate { "k$it" to it }).size)
    }

    @Test fun `first today counts once a local day and keeps three days`() {
        val utc = TimeZone.getTimeZone("UTC")
        val day = 86_400_000L
        val t = 1_786_000_000_000L
        val (a, m1) = EventRules.markFirstToday("x", t, emptyMap(), utc)
        val (b, m2) = EventRules.markFirstToday("x", t + 1000, m1, utc)
        val (c, m3) = EventRules.markFirstToday("x", t + day, m2, utc)
        assertTrue(a); assertFalse(b); assertTrue(c)
        val (_, m4) = EventRules.markFirstToday("y", t + 5 * day, m3 + ("old" to "2000-01-01"), utc)
        assertEquals(setOf("y"), m4.keys)
    }

    @Test fun `sessions, batches, trimming and ids`() {
        assertTrue(EventRules.sessionIsAlive(1000, 1000 + 29 * 60_000))
        assertFalse(EventRules.sessionIsAlive(1000, 1000 + 31 * 60_000))
        assertFalse(EventRules.sessionIsAlive(null, 1000))
        val ev = { id: Int, user: String -> HorseEvent(id = "e$id", name = "n", at = id.toLong(), appUserId = user) }
        val batches = EventRules.batches((1..60).map { ev(it, "a") } + ev(61, "b") + ev(62, "a"))
        assertEquals(listOf(50, 10, 1, 1), batches.map { it.size })
        val (kept, dropped) = EventRules.trim((1..1005).map { ev(it, "a") })
        assertEquals(5, dropped)
        assertEquals("e6", kept.first().id)
        val id = EventRules.newId(1_786_000_000_000L, Random(1))
        assertTrue(Regex("^[a-z0-9]+_[a-z0-9]{8,}$").matches(id))
        assertTrue(EventRules.retryDelayMs(1) in 1000..1250)
        assertTrue(EventRules.retryDelayMs(99) >= 900_000)
    }

    @Test fun `a batch body is what the server's events route takes`() {
        val e = HorseEvent(id = "e1", name = "\$paywall_shown", at = 5, sessionId = "s", sessionSeq = 2, firstToday = true, offeringId = "default", entitled = false, props = mapOf("k" to JsonPrimitive(1)), appUserId = "u")
        val body = EventRules.body(listOf(e), "b1", 10, "install", listOf("pro"), "Xcode", StaticDeviceInfo())
        assertEquals("install", body["installId"]!!.jsonPrimitive.content)
        val first = body["events"]!!.jsonArray[0].jsonObject
        assertEquals("Xcode", first["environment"]!!.jsonPrimitive.content)
        assertEquals("default", first["offeringId"]!!.jsonPrimitive.content)
        assertNull(first["screen"])
        assertEquals("15", body["device"]!!.jsonObject["osVersion"]!!.jsonPrimitive.content)
    }
}
