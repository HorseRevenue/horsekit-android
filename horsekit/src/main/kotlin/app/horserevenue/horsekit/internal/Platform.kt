package app.horserevenue.horsekit.internal

import app.horserevenue.horsekit.HorseLogLevel

// What the SDK needs from Android, as interfaces: the logic in HorseCore runs (and is tested) on a
// plain JVM, and AndroidPlatform.kt supplies the real ones.

/** Small persistent strings (SharedPreferences on a phone). */
internal interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

internal class MemoryKeyValueStore : KeyValueStore {
    private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

/** One file's worth of text (the analytics queue). */
internal interface TextFile {
    fun read(): String?
    fun write(text: String)
}

internal class MemoryTextFile : TextFile {
    @Volatile var text: String? = null
    override fun read(): String? = text
    override fun write(text: String) { this.text = text }
}

/** Facts about the app and the device that requests and events carry. */
internal interface DeviceInfo {
    /** versionName. */
    val appVersion: String
    /** versionCode, as text. */
    val appBuild: String
    /** "Android 15": the server tells the SDKs apart by it. */
    val platform: String
    val osVersion: String
    /** "Google Pixel 9" */
    val deviceModel: String?
    val locale: String?
    /** "Production", or "Xcode" for a debuggable build — the server's name for a developer's own build. */
    val environment: String
}

internal data class StaticDeviceInfo(
    override val appVersion: String = "1.0",
    override val appBuild: String = "1",
    override val platform: String = "Android 15",
    override val osVersion: String = "15",
    override val deviceModel: String? = "Test Device",
    override val locale: String? = "en_US",
    override val environment: String = "Xcode",
) : DeviceInfo

internal object HorseLog {
    @Volatile var level: HorseLogLevel = HorseLogLevel.WARN
    @Volatile var handler: ((HorseLogLevel, String) -> Unit)? = null
    /** Where messages go when the app set no handler: Logcat on a phone. */
    @Volatile var sink: (HorseLogLevel, String) -> Unit = { l, m -> println("[HorseKit] $l $m") }

    fun debug(message: String) = log(HorseLogLevel.DEBUG, message)
    fun info(message: String) = log(HorseLogLevel.INFO, message)
    fun warn(message: String) = log(HorseLogLevel.WARN, message)
    fun error(message: String) = log(HorseLogLevel.ERROR, message)

    private fun log(l: HorseLogLevel, message: String) {
        if (level == HorseLogLevel.NONE || l.ordinal < level.ordinal) return
        handler?.invoke(l, message) ?: sink(l, message)
    }
}
