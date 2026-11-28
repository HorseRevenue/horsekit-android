package app.horserevenue.horsekit

import app.horserevenue.horsekit.internal.EpochDate
import app.horserevenue.horsekit.internal.HorseJson
import app.horserevenue.horsekit.internal.JsonValues
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.util.Date

/**
 * Values from the Horse Revenue dashboard (Remote config tab), already evaluated for this user:
 * rules by app version / country / subscription state applied, and experiment variants assigned.
 * Read like Firebase Remote Config; refreshed by the SDK, cached offline.
 */
@Serializable
public data class RemoteConfig(
    /** key → value (string, number, boolean, or a JSON object or array). */
    val values: Map<String, JsonElement> = emptyMap(),
    /** experimentId → variantId for experiments this user is in right now. */
    val experiments: Map<String, String> = emptyMap(),
    @Serializable(with = EpochDate::class) val fetchedAt: Date = Date(0),
) {
    public fun string(key: String, default: String = ""): String = JsonValues.string(values[key], default)
    public fun bool(key: String, default: Boolean = false): Boolean = JsonValues.bool(values[key], default)
    public fun number(key: String, default: Double = 0.0): Double = JsonValues.number(values[key], default)
    public fun int(key: String, default: Int = 0): Int = number(key, default.toDouble()).toInt()
    /** A JSON value (object or array) as it came. */
    public fun json(key: String): JsonElement? = values[key]
    /** A JSON value decoded into your own `@Serializable` type; null when it is missing or doesn't fit. */
    public fun <T> decode(key: String, deserializer: DeserializationStrategy<T>): T? =
        values[key]?.let { runCatching { HorseJson.decodeFromJsonElement(deserializer, it) }.getOrNull() }
    public fun has(key: String): Boolean = key in values
    /** The variant this user is in, or null when not in the experiment (or it isn't running). */
    public fun variant(experimentId: String): String? = experiments[experimentId]
    public fun isIn(experimentId: String, variant: String): Boolean = experiments[experimentId] == variant

    public companion object {
        public val EMPTY: RemoteConfig = RemoteConfig()
    }
}
