package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.HorseApi
import app.horserevenue.horsekit.internal.HorseCore
import app.horserevenue.horsekit.internal.HorseStorage
import app.horserevenue.horsekit.internal.HttpResponse
import app.horserevenue.horsekit.internal.HttpTransport
import app.horserevenue.horsekit.internal.MemoryKeyValueStore
import app.horserevenue.horsekit.internal.MemoryTextFile
import app.horserevenue.horsekit.internal.StaticDeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** What the SDK does when Horse can't be reached at all. */
class HorseCoreOfflineTest {
    private val offerings = """
        {"currentOfferingId":"default","offerings":[{"identifier":"default","description":"","metadata":{},"packages":[{"identifier":"${'$'}rc_lifetime","platformProductIdentifier":"lifetime","packageType":"lifetime"}]}],
         "placements":{},"products":{"lifetime":{"type":"non_consumable","entitlementIds":["pro"]}}}
    """.trimIndent()

    /** Offerings answer once; everything after that fails like a phone without signal. */
    private class Outage(private val offerings: String) : HttpTransport {
        @Volatile var online = true
        override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpResponse {
            if (online && url.endsWith("/v1/offerings")) return HttpResponse(200, offerings)
            throw IOException("no signal")
        }
    }

    @Test fun `a purchase the server never gets is acknowledged on the device before Google refunds it`() = runBlocking {
        var clock = 1_786_000_000_000L
        val net = Outage(offerings)
        val billing = FakeBilling()
        val store = MemoryKeyValueStore()
        val device = StaticDeviceInfo()
        val horse = HorseCore(
            HorseConfiguration(apiKey = "pk_test_offline_123456", analytics = false), HorseApi("http://horse.invalid", "pk_test_offline_123456", device, net),
            HorseStorage(store, "pk_test_offline_123456"), billing, device, MemoryTextFile(), CoroutineScope(SupervisorJob() + Dispatchers.IO), now = { clock },
        )
        val lifetime = horse.offerings().current!!.lifetime!!
        net.online = false

        val r = horse.purchase(Any(), lifetime, null, null)
        assertFalse(r.syncedWithServer)
        assertTrue(r.customerInfo.isEntitled("pro", java.util.Date(clock)))
        assertFalse(r.customerInfo.isFromServer)

        horse.retryPending()
        assertTrue("a day later it is still the server's to acknowledge", billing.acknowledged.isEmpty())
        clock += 2 * 86_400_000L + 1
        horse.retryPending()
        assertEquals(listOf(r.purchase!!.purchaseToken), billing.acknowledged)
        assertEquals("still queued for the server", 1, HorseStorage(store, "pk_test_offline_123456").pending.size)
    }

    @Test fun `a fresh install with no server and nothing bought is not entitled`() = runBlocking {
        val device = StaticDeviceInfo()
        val horse = HorseCore(
            HorseConfiguration(apiKey = "pk_test_offline_123456", analytics = false), HorseApi("http://horse.invalid", "pk_test_offline_123456", device, Outage(offerings).apply { online = false }),
            HorseStorage(MemoryKeyValueStore(), "pk_test_offline_123456"), FakeBilling(), device, MemoryTextFile(), CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        val info = horse.customerInfo(FetchPolicy.FETCH_CURRENT)
        assertFalse(info.isFromServer)
        assertTrue(info.entitlements.active.isEmpty())
        assertTrue(horse.isAnonymous)
    }
}
