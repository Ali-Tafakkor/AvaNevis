package org.avanevis.mobile

import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AvaNativeInstrumentedTest {
    @Test
    fun opensPersianHistoryAndSettings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val checks = FutureTask {
            try {
                val root = activity.window.decorView
                fun tab(label: String) = descendants(root).filterIsInstance<Button>().first { it.text.toString() == label }
                fun showsText(label: String) = descendants(root).any { it is TextView && it !is Button && it.text.toString() == label }

                assertTrue("Transcription screen did not open", showsText("صف تبدیل"))
                assertEquals(View.LAYOUT_DIRECTION_RTL, tab("تبدیل").layoutDirection)
                assertTrue("History tab did not respond", tab("تاریخچه").performClick())
                assertTrue("History screen did not open", showsText("تاریخچه"))
                assertTrue("Settings tab did not respond", tab("تنظیمات").performClick())
                assertTrue("Settings screen did not show automatic tuning", showsText("تنظیم خودکار"))
            } finally {
                activity.finish()
            }
        }
        instrumentation.runOnMainSync(checks)
        checks.get()
    }

    @Test
    fun transcribesBundledEnglishSpeech() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val model = AvaModel(context)
        val language = Language.ENGLISH
        val profile = InferenceProfile.select(context)
        if (!model.ready(language)) model.install(language, { false }, {})
        assertTrue("Verified model should be installed", model.ready(language))

        val fixture = File.createTempFile("native-smoke-", ".wav", context.cacheDir)
        try {
            instrumentation.context.assets.open("jfk-inaugural-sample.wav").use { input ->
                fixture.outputStream().use { output -> input.copyTo(output) }
            }
            val words = mutableListOf<String>()
            val modelHandle = model.open(language, profile.threads)
            try {
                AudioDecoder(context).process(Uri.fromFile(fixture), { false }) { pcm, _, _ ->
                    val fileHandle = NativeAva.start(modelHandle, pcm, language.code, 4)
                    try {
                        var previousProgress = 0f
                        while (true) {
                            val segment = NativeAva.next(fileHandle) ?: break
                            val entries = JSONArray(segment)
                            for (i in 0 until entries.length()) {
                                words += entries.getJSONObject(i).getString("text")
                            }
                            val progress = NativeAva.progress(fileHandle)
                            assertTrue("Invalid native progress: $progress", progress in previousProgress..1f)
                            previousProgress = progress
                        }
                    } finally {
                        NativeAva.closeFile(fileHandle)
                    }
                }
            } finally {
                NativeAva.close(modelHandle)
            }

            val transcript = words.joinToString(" ").lowercase(Locale.ROOT)
            assertTrue("Unexpected native transcript: $transcript", "fellow americans" in transcript)
        } finally {
            fixture.delete()
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
        }
    }
}
