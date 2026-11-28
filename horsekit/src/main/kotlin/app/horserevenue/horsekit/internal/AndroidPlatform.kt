package app.horserevenue.horsekit.internal

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.horserevenue.horsekit.HorseLogLevel
import java.io.File
import java.util.Locale

internal class SharedPreferencesStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences("app.horserevenue.horsekit", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

/** Written to a temporary file and renamed over the old one, so a kill mid-write can't leave half a queue. */
internal class FileTextFile(private val file: File) : TextFile {
    override fun read(): String? = runCatching { if (file.exists()) file.readText() else null }.getOrNull()
    override fun write(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}

internal class AndroidDeviceInfo(context: Context) : DeviceInfo {
    private val app = context.applicationContext
    private val info = runCatching {
        if (Build.VERSION.SDK_INT >= 33) app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        else @Suppress("DEPRECATION") app.packageManager.getPackageInfo(app.packageName, 0)
    }.getOrNull()

    override val appVersion: String = info?.versionName ?: ""
    override val appBuild: String = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode.toString() else @Suppress("DEPRECATION") it.versionCode.toString() } ?: ""
    override val osVersion: String = Build.VERSION.RELEASE ?: ""
    override val platform: String = "Android $osVersion"
    override val deviceModel: String? = listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" ").ifBlank { null }
    override val locale: String? = Locale.getDefault().toString().ifBlank { null }
    /** A debuggable build is a developer's own: the server's "Xcode", kept out of production numbers. */
    override val environment: String = if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) "Xcode" else "Production"
}

internal fun logcat(level: HorseLogLevel, message: String) {
    when (level) {
        HorseLogLevel.DEBUG -> Log.d("HorseKit", message)
        HorseLogLevel.INFO -> Log.i("HorseKit", message)
        HorseLogLevel.WARN -> Log.w("HorseKit", message)
        HorseLogLevel.ERROR -> Log.e("HorseKit", message)
        HorseLogLevel.NONE -> Unit
    }
}
