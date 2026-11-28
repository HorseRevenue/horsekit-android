package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.HorseJson
import app.horserevenue.horsekit.internal.ProductMapping
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class ModelsTest {
    private val ent = { store: String, exp: Long -> """{"identifier":"pro","isActive":true,"willRenew":true,"periodType":"trial","latestPurchaseDate":1786000000000,"originalPurchaseDate":1780000000000,"expirationDate":$exp,"store":"$store","productIdentifier":"premium:monthly","isSandbox":true,"ownershipType":"PURCHASED"}""" }

    @Test fun `decodes what the server sends, and words it doesn't know yet`() {
        val json = """
            {"originalAppUserId":"u1","requestDate":1787000000000,"firstSeen":1780000000000,
             "entitlements":{"all":{"pro":${ent("play_store", 4102444800000)},"x":${ent("stripe", 4102444800000)}},"active":{"pro":${ent("play_store", 4102444800000)}}},
             "activeSubscriptions":["premium:monthly"],"allPurchasedProductIdentifiers":["premium:monthly"],"allExpirationDatesByProduct":{},"allPurchaseDatesByProduct":{},
             "subscriptions":{"premium:monthly":{"productIdentifier":"premium:monthly","originalTransactionId":"gp_1","status":"paused","isActive":false,"willRenew":false,"periodType":"brand_new","purchaseDate":1786000000000,"originalPurchaseDate":1780000000000,"isSandbox":true,"ownershipType":"PURCHASED","store":"play_store","price":{"amount":9.99,"currency":"USD"}},
                              "old":{"productIdentifier":"old","originalTransactionId":"1","status":"on_vacation","isActive":false,"willRenew":false,"periodType":"normal","purchaseDate":1,"originalPurchaseDate":1,"isSandbox":false,"ownershipType":"PURCHASED"}},
             "nonSubscriptions":[],"managementURL":"https://play.google.com/store/account/subscriptions?sku=premium&package=x","appAccountToken":"3fa85f64-5717-4562-b3fc-2c963f66afa6","newField":{"a":1}}
        """.trimIndent()
        val info = HorseJson.decodeFromString(CustomerInfo.serializer(), json)
        assertTrue(info.isEntitled("pro", Date(1787000000000)))
        assertEquals(Store.PLAY_STORE, info.entitlements["pro"]!!.store)
        assertEquals(PeriodType.TRIAL, info.entitlements["pro"]!!.periodType)
        assertEquals(Store.PLAY_STORE, info.entitlements["x"]!!.store) // an unknown store doesn't sink the answer
        assertEquals(SubscriptionStatus.PAUSED, info.subscriptions["premium:monthly"]!!.status)
        assertEquals(PeriodType.NORMAL, info.subscriptions["premium:monthly"]!!.periodType)
        assertEquals(9.99, info.subscriptions["premium:monthly"]!!.price!!.amount, 0.0)
        assertEquals(SubscriptionStatus.EXPIRED, info.subscriptions["old"]!!.status)
        assertEquals(Store.APP_STORE, info.subscriptions["old"]!!.store) // servers before Play don't say
        assertEquals("3fa85f64-5717-4562-b3fc-2c963f66afa6", info.appAccountToken)
        assertTrue(info.managementUrl!!.startsWith("https://play.google.com/"))
        // The cache round-trips.
        assertEquals(info, HorseJson.decodeFromString(CustomerInfo.serializer(), HorseJson.encodeToString(CustomerInfo.serializer(), info)))
    }

    @Test fun `an entitlement past its expiration or blocked is not entitled`() {
        val past = HorseJson.decodeFromString(CustomerInfo.serializer(), """{"originalAppUserId":"u","requestDate":1,"firstSeen":1,"entitlements":{"all":{},"active":{"pro":${ent("play_store", 1000)}}}}""")
        assertFalse(past.isEntitled("pro"))
        val blocked = HorseJson.decodeFromString(CustomerInfo.serializer(), """{"originalAppUserId":"u","requestDate":1,"firstSeen":1,"entitlements":{"active":{"pro":${ent("play_store", 4102444800000)}}},"blockedEntitlements":["*"]}""")
        assertFalse(blocked.isEntitled("pro"))
        assertFalse(blocked.isEntitled("missing"))
    }

    @Test fun `a code redemption decodes with the server's names`() {
        val r = HorseJson.decodeFromString(CodeRedemption.serializer(), """{"code":"7KQ4-XM9P-R2DW","entitlementId":"pro","expiresAt":null,"redeemedAt":1786000000000,"token":"red_abc","created":false,"moved":true}""")
        assertNull(r.expirationDate)
        assertFalse(r.isNew)
        assertTrue(r.moved)
    }

    @Serializable data class Layout(val columns: Int, val title: String)

    @Test fun `remote config and custom fields read leniently`() {
        val cfg = HorseJson.decodeFromString(RemoteConfig.serializer(), """{"values":{"n":"3","b":"yes","s":5,"f":2.5,"o":{"columns":2,"title":"Hi"}},"experiments":{"e":"b"}}""")
        assertEquals(3, cfg.int("n"))
        assertTrue(cfg.bool("b"))
        assertEquals("5", cfg.string("s"))
        assertEquals("2.5", cfg.string("f"))
        assertEquals("fallback", cfg.string("missing", "fallback"))
        assertEquals(Layout(2, "Hi"), cfg.decode("o", Layout.serializer()))
        assertNull(cfg.decode("n", Layout.serializer()))
        assertTrue(cfg.isIn("e", "b"))
    }

    @Test fun `the default option is the longest trial, else the cheapest intro, else the base plan`() {
        val p = { period: String, micros: Long, cycles: Int, mode: RecurrenceMode -> PricingPhase(period, Price("", micros, "USD"), cycles, mode) }
        val full = p("P1M", 9_990_000, 0, RecurrenceMode.INFINITE)
        val base = SubscriptionOption("monthly", null, emptyList(), listOf(full), "b")
        val week = SubscriptionOption("monthly", "week", emptyList(), listOf(p("P1W", 0, 1, RecurrenceMode.FINITE), full), "w")
        val days3 = SubscriptionOption("monthly", "d3", emptyList(), listOf(p("P3D", 0, 1, RecurrenceMode.FINITE), full), "d")
        val intro = SubscriptionOption("monthly", "intro", emptyList(), listOf(p("P1M", 990_000, 3, RecurrenceMode.FINITE), full), "i")
        val ignored = SubscriptionOption("monthly", "winback", listOf(ProductMapping.IGNORE_TAG), listOf(p("P1M", 0, 1, RecurrenceMode.FINITE), full), "x")
        assertEquals("week", ProductMapping.defaultOption(listOf(base, days3, week, intro, ignored))!!.offerId)
        assertEquals("intro", ProductMapping.defaultOption(listOf(base, intro))!!.offerId)
        assertTrue(ProductMapping.defaultOption(listOf(base, ignored))!!.isBasePlan)
        assertEquals(7, ProductMapping.days(week.freePhase!!))
        assertEquals(90, ProductMapping.days(intro.introPhase!!))
    }

    @Test fun `a Horse product is one base plan of a Play subscription, or a one-time product`() {
        val play = FakeBilling().catalog
        val monthly = ProductMapping.storeProduct("premium:monthly", play[0])!!
        assertEquals("premium", monthly.playProductId)
        assertEquals("P1M", monthly.period)
        assertEquals(9_990_000, monthly.price.amountMicros)
        assertEquals(2, monthly.subscriptionOptions.size)
        assertEquals("trial", monthly.defaultOption!!.offerId)
        val yearly = ProductMapping.storeProduct("premium:yearly", play[0])!!
        assertTrue(yearly.defaultOption!!.isBasePlan)
        assertNull("a base plan Play didn't return", ProductMapping.storeProduct("premium:weekly", play[0]))
        assertNull("a subscription id asked for as one-time", ProductMapping.storeProduct("premium", play[0]))
        val lifetime = ProductMapping.storeProduct("lifetime", play[1])!!
        assertEquals(ProductType.ONE_TIME, lifetime.type)
        assertNull(lifetime.defaultOption)
    }
}
