package org.avanevis.mobile

import android.content.ComponentName
import android.content.res.Configuration
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherNameInstrumentedTest {
    @Test
    fun labelUsesTheSystemLocaleAndTheInstalledVersion() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = app.packageManager
        val launcher = pm.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        val version = pm.getPackageInfo(app.packageName, 0).versionName
        for ((language, name) in listOf("fa-IR" to "آوانویس", "en-US" to "AvaNevis", "de" to "AvaNevis")) {
            val config = Configuration(app.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
            }
            assertEquals("$name $version", app.createConfigurationContext(config).getString(launcher.labelRes))
        }
    }
}
