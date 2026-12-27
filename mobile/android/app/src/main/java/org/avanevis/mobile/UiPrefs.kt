package org.avanevis.mobile

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.view.View

// Also initialise when Android starts the IME or a service without an Activity.
class AvaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        UiPrefs.read(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppStore.releaseIdleModel()
    }

    @Deprecated("Legacy Android memory callback")
    override fun onLowMemory() {
        super.onLowMemory()
        AppStore.releaseIdleModel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        UiPrefs.read(this)
    }
}

internal object UiPrefs {
    @Volatile var language = "fa"
        private set
    var theme = 0
        private set
    var light = false
        private set
    val direction get() = if (language == "en") View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
    private fun prefs(context: Context) = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)

    fun read(context: Context) {
        val settings = prefs(context)
        language = settings.getString("locale", null)?.takeIf { it == "ar" || it == "en" } ?: "fa"
        theme = settings.getInt("mode", 0).coerceIn(0, 2)
        light = theme == 1 || (theme == 0 &&
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES)
    }

    fun save(context: Context, locale: String = language, mode: Int = theme) {
        prefs(context).edit().putString("locale", locale).putInt("mode", mode).apply()
        read(context)
    }
}

internal fun tr(key: String): String {
    val locale = UiPrefs.language
    if (locale == "fa" || key.isEmpty()) return key
    val pair = pilotStrings[key] ?: appStrings[key] ?: keyboardStrings[key] ?: return key
    return if (locale == "ar") pair.second else pair.first
}

private val slot = Regex("""\{(\d+)\}""")
// Only translate the template. Substituted user text and filenames stay verbatim.
internal fun trf(pattern: String, vararg values: Any?): String = slot.replace(tr(pattern)) {
    values.getOrNull(it.groupValues[1].toInt())?.toString() ?: it.value
}

internal fun uiNumber(value: Any): String {
    val zero = when (UiPrefs.language) { "ar" -> '٠'; "en" -> '0'; else -> '۰' }
    return value.toString().map { if (it in '0'..'9') zero + (it - '0') else it }.joinToString("")
}
