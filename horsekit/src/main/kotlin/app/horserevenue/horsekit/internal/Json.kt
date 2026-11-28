package app.horserevenue.horsekit.internal

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.Date

/** Reads what the server sends today and whatever it adds tomorrow; a missing optional is its default. */
internal val HorseJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

/** Epoch milliseconds on the wire, [Date] in the API. */
internal object EpochDate : KSerializer<Date> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("HorseEpochDate", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Date) = encoder.encodeLong(value.time)
    override fun deserialize(decoder: Decoder): Date = Date(decoder.decodeDouble().toLong())
}

/** An enum whose unknown values read as [fallback] instead of failing the whole object. */
internal open class LenientEnumSerializer<T : Enum<T>>(
    name: String,
    private val values: List<T>,
    private val wire: (T) -> String,
    private val fallback: T,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("HorseKit.$name", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: T) = encoder.encodeString(wire(value))
    override fun deserialize(decoder: Decoder): T {
        val raw = decoder.decodeString()
        return values.firstOrNull { wire(it) == raw } ?: fallback
    }
}

/** Typed reads of a JSON value, shared by remote config and offering custom fields. */
internal object JsonValues {
    fun string(v: JsonElement?, default: String): String {
        val p = v as? JsonPrimitive ?: return default
        if (p is JsonNull) return default
        if (p.isString) return p.content
        p.booleanOrNull?.let { return if (it) "true" else "false" }
        val n = p.doubleOrNull ?: return default
        return if (n == Math.rint(n) && kotlin.math.abs(n) < 1e15) n.toLong().toString() else n.toString()
    }

    fun bool(v: JsonElement?, default: Boolean): Boolean {
        val p = v as? JsonPrimitive ?: return default
        if (p is JsonNull) return default
        if (p.isString) return p.content.lowercase() in setOf("true", "1", "yes")
        p.booleanOrNull?.let { return it }
        return p.doubleOrNull?.let { it != 0.0 } ?: default
    }

    fun number(v: JsonElement?, default: Double): Double {
        val p = v as? JsonPrimitive ?: return default
        if (p is JsonNull) return default
        if (p.isString) return p.content.toDoubleOrNull() ?: default
        p.booleanOrNull?.let { return if (it) 1.0 else 0.0 }
        return p.doubleOrNull ?: default
    }
}
