package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.HorseApi
import app.horserevenue.horsekit.internal.HorseCore
import app.horserevenue.horsekit.internal.HorseLog
import app.horserevenue.horsekit.internal.HorseStorage
import app.horserevenue.horsekit.internal.HttpResponse
import app.horserevenue.horsekit.internal.HttpTransport
import app.horserevenue.horsekit.internal.MemoryKeyValueStore
import app.horserevenue.horsekit.internal.MemoryTextFile
import app.horserevenue.horsekit.internal.OwnedPurchase
import app.horserevenue.horsekit.internal.PlayKind
import app.horserevenue.horsekit.internal.StaticDeviceInfo
import app.horserevenue.horsekit.internal.UrlConnectionTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * HorseKit Android against a real Horse server (Firestore emulator, Google's API faked): the
 * phone's side is [FakeBilling], everything from the SDK's requests to the server's answers is
 * real. Needs a Horse test server (HORSE_E2E_CONFIG); skipped without it.
 */
class HorseCoreE2ETest {
    private lateinit var baseUrl: String
    private lateinit var publicKey: String
    private lateinit var controlUrl: String
    private val warnings = mutableListOf<String>()

    @Before fun setUp() {
        val path = System.getenv("HORSE_E2E_CONFIG")
        assumeTrue("HORSE_E2E_CONFIG not set: needs a Horse test server", path != null && File(path).exists())
        val cfg = Json.parseToJsonElement(File(path!!).readText()).jsonObject
        baseUrl = cfg["baseUrl"]!!.jsonPrimitive.content
        publicKey = cfg["publicKey"]!!.jsonPrimitive.content
        controlUrl = cfg["controlUrl"]!!.jsonPrimitive.content
        HorseLog.level = HorseLogLevel.INFO
        HorseLog.handler = { level, message -> if (level >= HorseLogLevel.WARN) synchronized(warnings) { warnings += message }; println("[$level] $message") }
    }

    /** The real transport, which a test can switch off to play "no network". */
    private class Switchable : HttpTransport {
        @Volatile var down = false
        override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpResponse {
            if (down) throw IOException("offline (test)")
            return UrlConnectionTransport.send(method, url, headers, body)
        }
    }

    private fun core(
        billing: FakeBilling = FakeBilling(controlUrl),
        store: MemoryKeyValueStore = MemoryKeyValueStore(),
        appUserId: String? = null,
        transport: HttpTransport = UrlConnectionTransport,
        restorePolicy: RestorePolicy = RestorePolicy.ON_RESTORE,
    ): HorseCore {
        val config = HorseConfiguration(apiKey = publicKey, appUserId = appUserId, baseUrl = baseUrl, restorePolicy = restorePolicy)
        val device = StaticDeviceInfo()
        val api = HorseApi(baseUrl, publicKey, device, transport) { "US" }
        return HorseCore(config, api, HorseStorage(store, publicKey), billing, device, MemoryTextFile(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    private fun acknowledgedAtGoogle(): List<String> =
        Json.parseToJsonElement(FakeBilling.get("$controlUrl/control/acknowledged")).jsonObject["tokens"]!!.jsonArray.map { it.jsonPrimitive.content }

    @Test fun `an anonymous user buys the trial from the paywall, then signs in`() = runBlocking {
        val billing = FakeBilling(controlUrl)
        val horse = core(billing)
        val before = horse.customerInfo(FetchPolicy.FETCH_CURRENT)
        assertFalse(before.isEntitled("pro"))
        assertTrue("the account id every purchase carries", before.appAccountToken.isNotEmpty())
        assertEquals("https://play.google.com/store/account/subscriptions", before.managementUrl)

        val offerings = horse.offerings()
        val current = offerings.current!!
        assertEquals("default", current.identifier)
        assertEquals(listOf("\$rc_monthly", "\$rc_annual", "\$rc_lifetime", "coins"), current.availablePackages.map { it.identifier })
        assertEquals("Go Pro", current.string("headline"))
        assertEquals(2, current.int("close_count"))
        val monthly = current.monthly!!
        assertEquals("premium:monthly", monthly.storeProduct.id)
        assertEquals("trial", monthly.storeProduct.defaultOption!!.offerId)

        horse.paywallShown("default", "onboarding")
        val result = horse.purchase(Any(), monthly, null, null)
        assertTrue(result.syncedWithServer)
        assertEquals(before.appAccountToken, billing.accountIds.last())
        val pro = result.customerInfo.entitlements.active["pro"]!!
        assertEquals(Store.PLAY_STORE, pro.store)
        assertEquals(PeriodType.TRIAL, pro.periodType)
        assertEquals("premium:monthly", pro.productIdentifier)
        assertTrue(pro.isSandbox)
        assertTrue(horse.isEntitled("pro"))
        assertTrue("the server acknowledged it at Google", result.purchase!!.purchaseToken in acknowledgedAtGoogle())
        assertTrue(result.customerInfo.managementUrl!!.contains("sku=premium"))

        val (afterLogin, created) = horse.logIn("e2e-${UUID.randomUUID()}")
        assertTrue(created)
        assertTrue("the anonymous purchase moved to the signed-in user", afterLogin.isEntitled("pro"))
        horse.paywallClosed("default", "onboarding")
        horse.analytics!!.flush()
        assertTrue("no batch refused: $warnings", warnings.none { "refused" in it })
    }

    @Test fun `a new install starts locked, and Restore claims what the Google account owns`() = runBlocking {
        val billing = FakeBilling(controlUrl)
        val first = core(billing, appUserId = "e2e-${UUID.randomUUID()}")
        first.customerInfo(FetchPolicy.FETCH_CURRENT)
        first.purchase(Any(), first.offerings().current!!.lifetime!!, null, null)
        assertTrue(first.isEntitled("pro"))

        val reinstall = core(billing) // same Google account, new install, anonymous
        assertFalse(reinstall.customerInfo(FetchPolicy.FETCH_CURRENT).isEntitled("pro"))
        val restored = reinstall.restorePurchases()
        assertTrue(restored.isEntitled("pro"))
        assertEquals(Store.PLAY_STORE, restored.entitlements.active["pro"]!!.store)
    }

    @Test fun `with the server down a purchase unlocks on the device, waits, then reaches the server`() = runBlocking {
        val net = Switchable()
        val store = MemoryKeyValueStore()
        val billing = FakeBilling(controlUrl)
        val horse = core(billing, store, appUserId = "e2e-${UUID.randomUUID()}", transport = net)
        horse.customerInfo(FetchPolicy.FETCH_CURRENT)
        val lifetime = horse.offerings().current!!.lifetime!!
        net.down = true
        val offline = horse.purchase(Any(), lifetime, null, null)
        assertFalse(offline.syncedWithServer)
        assertTrue("unlocked from Play alone", offline.customerInfo.isEntitled("pro"))
        assertEquals(1, HorseStorage(store, publicKey).pending.size)
        assertTrue("nobody acknowledged it yet", billing.acknowledged.isEmpty())

        net.down = false
        horse.retryPending()
        assertTrue(HorseStorage(store, publicKey).pending.isEmpty())
        val info = horse.customerInfo(FetchPolicy.FETCH_CURRENT)
        assertTrue(info.isFromServer)
        assertTrue(info.isEntitled("pro"))
        assertTrue(offline.purchase!!.purchaseToken in acknowledgedAtGoogle())
    }

    @Test fun `a consumable is consumed once the server has it`() = runBlocking {
        val billing = FakeBilling(controlUrl)
        val horse = core(billing, appUserId = "e2e-${UUID.randomUUID()}")
        val coins = horse.offerings().current!!.getPackage("coins")!!
        val r = horse.purchase(Any(), coins, null, null)
        assertEquals(listOf(r.purchase!!.purchaseToken), billing.consumed)
        assertEquals(listOf("coins"), r.customerInfo.nonSubscriptions.map { it.productIdentifier })
        assertFalse(r.customerInfo.isEntitled("pro"))
    }

    @Test fun `a purchase that arrives outside the app is claimed`() = runBlocking {
        val billing = FakeBilling(controlUrl)
        val horse = core(billing, appUserId = "e2e-${UUID.randomUUID()}")
        val token = horse.customerInfo(FetchPolicy.FETCH_CURRENT).appAccountToken
        horse.offerings()
        val p = OwnedPurchase("premium.${UUID.randomUUID()}.AO-J1Oy" + "u".repeat(60), listOf("premium"), null, System.currentTimeMillis(), PlayKind.SUBS, pending = false, acknowledged = false)
        billing.register(p, SubscriptionOption("yearly", null, emptyList(), emptyList(), "t"), token)
        billing.deliver(p)
        for (i in 0 until 50) { if (horse.isEntitled("pro")) break; delay(100) }
        assertTrue(horse.isEntitled("pro"))
        assertTrue("premium:yearly" in horse.customerInfo.value!!.activeSubscriptions)
    }

    @Test fun `an upgrade replaces the monthly plan with the yearly one`() = runBlocking {
        val billing = FakeBilling(controlUrl)
        val horse = core(billing, appUserId = "e2e-${UUID.randomUUID()}")
        horse.customerInfo(FetchPolicy.FETCH_CURRENT)
        val current = horse.offerings().current!!
        val monthly = horse.purchase(Any(), current.monthly!!, null, null)
        val yearly = horse.purchase(Any(), current.annual!!, null, monthly.purchase!!.purchaseToken)
        assertTrue(yearly.customerInfo.isEntitled("pro"))
        assertEquals(setOf("premium:yearly"), yearly.customerInfo.activeSubscriptions)
        assertEquals("one chain, one subscription", 1, yearly.customerInfo.subscriptions.values.count { it.isActive })
    }

    @Test fun `codes, remote config and attributes`() = runBlocking {
        val horse = core(appUserId = "e2e-${UUID.randomUUID()}")
        try {
            horse.redeem("NOPE-NOPE-NOPE", null)
            fail("an unknown code")
        } catch (e: RedeemCodeException.Invalid) {
            // expected
        }
        val cfg = horse.fetchRemoteConfig(force = true)
        assertEquals("Hello from Horse", cfg.string("paywall_headline"))
        assertNotNull(horse.remoteConfig.value.fetchedAt)
        horse.setAttributes(mapOf("\$email" to "e2e@example.com", "plan" to null))
        assertTrue("attributes went through: $warnings", warnings.none { "setAttributes" in it })
    }
}
