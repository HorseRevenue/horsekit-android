package app.horserevenue.horsekit.internal

import app.horserevenue.horsekit.CodeRedemption
import app.horserevenue.horsekit.CustomerInfo
import app.horserevenue.horsekit.HorseException
import app.horserevenue.horsekit.RedeemCodeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// ---- Wire types (what the server answers) -----------------------------------------------------

@Serializable internal data class CustomerInfoResponse(val customerInfo: CustomerInfo)

@Serializable internal data class SyncResponse(val customerInfo: CustomerInfo, val sync: Sync? = null) {
    @Serializable data class Sync(val applied: Int = 0, val skipped: Int = 0, val warnings: List<String> = emptyList())
}

@Serializable internal data class OfferingsResponse(
    val currentOfferingId: String? = null,
    val offerings: List<OfferingWire> = emptyList(),
    val placements: Map<String, String> = emptyMap(),
    val products: Map<String, ProductWire> = emptyMap(),
) {
    @Serializable data class OfferingWire(
        val identifier: String,
        val description: String = "",
        val metadata: Map<String, JsonElement> = emptyMap(),
        val packages: List<PackageWire> = emptyList(),
        val paywall: PaywallRef? = null,
    )
    @Serializable data class PackageWire(val identifier: String, val platformProductIdentifier: String, val packageType: String = "custom")
    @Serializable data class PaywallRef(val version: Int)
}

@Serializable internal data class ProductWire(val type: String, val entitlementIds: List<String> = emptyList(), val period: String? = null, val nonRenewingDurationDays: Int? = null)

@Serializable internal data class ConfigResponse(
    val appId: String,
    val bundleId: String = "",
    val entitlements: List<String> = emptyList(),
    val products: Map<String, ProductWire> = emptyMap(),
)

@Serializable internal data class RemoteConfigResponse(val params: Map<String, JsonElement> = emptyMap(), val experiments: Map<String, String> = emptyMap(), val ttlSeconds: Int? = null)

@Serializable internal data class RedeemResponse(val customerInfo: CustomerInfo, val redemption: CodeRedemption)

@Serializable internal data class ErrorResponse(val error: Inner) {
    @Serializable data class Inner(val code: String, val message: String? = null, val details: Map<String, JsonElement>? = null)
}

/** The paywall a purchase came from, as the transactions body carries it. */
internal data class PaywallContext(val offeringId: String, val placement: String?) {
    fun json(): JsonObject = buildJsonObject {
        put("offeringId", offeringId)
        placement?.let { put("placement", it) }
    }
}

// ---- HTTP ---------------------------------------------------------------------------------------

internal data class HttpResponse(val status: Int, val body: String)

/** One HTTP exchange. [UrlConnectionTransport] is the real one; tests may hand in another. */
internal fun interface HttpTransport {
    suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpResponse
}

internal object UrlConnectionTransport : HttpTransport {
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpResponse = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 20_000
            c.readTimeout = 20_000
            c.useCaches = false
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else c.inputStream
            HttpResponse(status, stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
        } finally {
            c.disconnect()
        }
    }
}

/**
 * The Horse Revenue API, as HorseKit iOS speaks it. Every request carries the app's public key and
 * the device facts the dashboard shows; `X-Tally-*` header names are the server's contract.
 */
internal class HorseApi(
    baseUrl: String,
    private val apiKey: String,
    private val device: DeviceInfo,
    private val transport: HttpTransport = UrlConnectionTransport,
    /** The Play account's country, when known. */
    private val country: suspend () -> String? = { null },
) {
    private val base = baseUrl.trimEnd('/')

    private suspend fun request(method: String, path: String, body: JsonObject? = null, headers: Map<String, String> = emptyMap(), acceptErrors: Boolean = false): HttpResponse {
        val h = buildMap {
            putAll(headers)
            put("Authorization", "Bearer $apiKey")
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            put("X-Tally-Platform", device.platform)
            put("X-Tally-SDK-Version", SDK_VERSION)
            put("X-App-Version", device.appVersion)
            put("X-App-Build", device.appBuild)
            country()?.let { put("X-Tally-Country", it) }
        }
        val response = try {
            transport.send(method, "$base/$path", h, body?.toString())
        } catch (e: IOException) {
            throw HorseException.Network(e)
        }
        if (response.status >= 400 && !(acceptErrors && response.status < 500)) {
            val err = runCatching { HorseJson.decodeFromString(ErrorResponse.serializer(), response.body).error }.getOrNull()
            throw HorseException.Server(response.status, err?.code ?: "http_${response.status}", err?.message ?: response.body.take(300))
        }
        return response
    }

    private fun <T> decode(deserializer: DeserializationStrategy<T>, body: String): T = try {
        HorseJson.decodeFromString(deserializer, body)
    } catch (e: Exception) {
        HorseLog.error("decode failed: ${e.message}")
        throw HorseException.InvalidResponse(e.message ?: "")
    }

    private fun customer(appUserId: String) = "v1/customers/" + encode(appUserId)

    suspend fun getOrCreateCustomer(appUserId: String): CustomerInfo =
        decode(CustomerInfoResponse.serializer(), request("POST", customer(appUserId), JsonObject(emptyMap())).body).customerInfo

    suspend fun alias(appUserId: String, newAppUserId: String): CustomerInfo =
        decode(CustomerInfoResponse.serializer(), request("POST", customer(appUserId) + "/alias", buildJsonObject { put("newAppUserId", newAppUserId) }).body).customerInfo

    /** `paywall` = the paywall a purchase came from; never sent with a restore. */
    suspend fun postPlayPurchases(appUserId: String, purchases: List<PendingPlayPurchase>, isRestore: Boolean, paywall: PaywallContext? = null): SyncResponse {
        val body = buildJsonObject {
            put("playPurchases", buildJsonArray {
                for (p in purchases) add(buildJsonObject { put("purchaseToken", p.purchaseToken); put("productId", p.productId); put("kind", p.kind) })
            })
            put("isRestore", isRestore)
            if (paywall != null && !isRestore) put("paywall", paywall.json())
        }
        return decode(SyncResponse.serializer(), request("POST", customer(appUserId) + "/transactions", body).body)
    }

    suspend fun postPaywallEvents(appUserId: String, body: JsonObject) {
        request("POST", customer(appUserId) + "/paywall-events", body)
    }

    /** One batch of analytics events. A 4xx means the batch will never be accepted. */
    suspend fun postEvents(appUserId: String, body: JsonObject) {
        request("POST", customer(appUserId) + "/events", body)
    }

    suspend fun setAttributes(appUserId: String, attributes: Map<String, String?>) {
        val attrs = buildJsonObject { for ((k, v) in attributes) put(k, v?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull) }
        request("POST", customer(appUserId) + "/attributes", buildJsonObject { put("attributes", attrs) })
    }

    suspend fun redeem(appUserId: String, code: String, token: String?): RedeemResponse {
        val r = request("POST", customer(appUserId) + "/redeem", buildJsonObject { put("code", code); token?.let { put("token", it) } }, acceptErrors = true)
        if (r.status < 400) return decode(RedeemResponse.serializer(), r.body)
        val err = runCatching { HorseJson.decodeFromString(ErrorResponse.serializer(), r.body).error }.getOrNull()
        when (err?.code) {
            "code_not_found" -> throw RedeemCodeException.Invalid()
            "code_disabled" -> throw RedeemCodeException.Disabled()
            "code_expired" -> throw RedeemCodeException.Expired()
            "code_used_up" -> throw RedeemCodeException.UsedUp()
            "rate_limited" -> throw RedeemCodeException.RateLimited()
            "discount_code" -> (err.details.orEmpty()["offeringId"] as? JsonPrimitive)?.content?.let { throw RedeemCodeException.DiscountCode(it) }
        }
        throw HorseException.Server(r.status, err?.code ?: "http_${r.status}", err?.message ?: "")
    }

    suspend fun remoteConfig(appUserId: String): RemoteConfigResponse {
        val body = buildJsonObject { device.appBuild.toLongOrNull()?.let { put("build", it) } }
        return decode(RemoteConfigResponse.serializer(), request("POST", customer(appUserId) + "/config", body).body)
    }

    /** With the user id the server applies per-user offering targeting (experiments). */
    suspend fun offerings(appUserId: String?): OfferingsResponse =
        decode(OfferingsResponse.serializer(), request("GET", "v1/offerings", headers = appUserId?.let { mapOf("X-Tally-App-User-Id" to encode(it)) } ?: emptyMap()).body)

    suspend fun config(): ConfigResponse = decode(ConfigResponse.serializer(), request("GET", "v1/config").body)

    companion object {
        /** Sent as `X-Tally-SDK-Version`. The Android SDK numbers its own releases; the server knows it by `X-Tally-Platform`. */
        val SDK_VERSION: String get() = app.horserevenue.horsekit.BuildConfig.SDK_VERSION

        fun encode(id: String): String = URLEncoder.encode(id, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
    }
}
