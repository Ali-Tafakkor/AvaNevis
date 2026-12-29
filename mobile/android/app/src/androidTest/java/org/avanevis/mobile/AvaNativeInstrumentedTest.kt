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
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AvaNativeInstrumentedTest {
    @Test
    fun opensTranscriptionHistoryAndSettingsInSelectedLocale() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val checks = FutureTask {
            try {
                val root = activity.window.decorView
                fun tab(label: String) = descendants(root).filterIsInstance<Button>().first { it.text.toString() == tr(label) }
                fun showsText(label: String) = descendants(root).any { it is TextView && it !is Button && it.text.toString() == tr(label) }

                val locale = instrumentation.targetContext.getSharedPreferences("appearance", 0).getString("locale", "fa")
                val (heading, direction) = when (locale) {
                    "en" -> "Transcription queue" to View.LAYOUT_DIRECTION_LTR
                    "ar" -> "قائمة انتظار النسخ" to View.LAYOUT_DIRECTION_RTL
                    else -> "صف تبدیل" to View.LAYOUT_DIRECTION_RTL
                }
                assertEquals(heading, tr("صف تبدیل"))
                assertTrue("Transcription screen did not open", showsText("صف تبدیل"))
                assertEquals(direction, tab("تبدیل").layoutDirection)
                assertTrue("History tab did not respond", tab("تاریخچه").performClick())
                assertTrue("History screen did not open", showsText("تاریخچه"))
                assertTrue("Settings tab did not respond", tab("تنظیمات").performClick())
                assertTrue("Missing theme selector", showsText("تم برنامه"))
                assertTrue("Missing interface language selector", showsText("زبان برنامه"))
                assertTrue("Missing keyboard settings", showsText("کیبورد آوانویس"))
                val models = descendants(root).filterIsInstance<TextView>().first {
                    it.text.toString() == tr("مدل‌ها و زبان گفتار")
                }
                val row = generateSequence<View>(models) { it.parent as? View }.first { it.isClickable }
                assertTrue("Speech settings did not respond", row.performClick())
                assertTrue("Speech settings did not show automatic tuning", showsText("تنظیم خودکار"))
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
        val offlineModel = File(context.cacheDir, "qa-model.zip").takeIf(File::isFile)?.let(Uri::fromFile)
        if (!model.ready(language)) model.install(language, { false }, offlineModel) {}
        assertTrue("Verified model should be installed", model.ready(language))

        val fixture = File.createTempFile("native-smoke-", ".wav", context.cacheDir)
        try {
            instrumentation.context.assets.open("jfk-inaugural-sample.wav").use { input ->
                fixture.outputStream().use { output -> input.copyTo(output) }
            }
            val words = mutableListOf<String>()
            val live = LiveWords()
            val modelHandle = model.open(language, profile.threads)
            try {
                val streaming = NativeAva.openLive(modelHandle, language.code, 4)
                try {
                    AudioDecoder(context).process(Uri.fromFile(fixture), { false }) { pcm, _, _ ->
                        for (offset in pcm.indices step 5120) {
                            live.accept(NativeAva.pushLive(streaming, pcm.copyOfRange(offset, minOf(pcm.size, offset + 5120))))
                        }
                    }
                    live.accept(NativeAva.finishLive(streaming))
                    assertTrue("Unexpected live transcript: ${live.text()}",
                        "fellow americans" in live.text().lowercase(Locale.ROOT))
                } finally {
                    NativeAva.closeLive(streaming)
                }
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

    @Test
    fun keepsRepeatedSpeechAtDistinctTimesInFilesAndLive() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val model = AvaModel(context)
        val language = Language.ENGLISH
        val offline = File(context.cacheDir, "qa-model.zip").takeIf(File::isFile)?.let(Uri::fromFile)
        if (!model.ready(language)) model.install(language, { false }, offline) {}
        val fixture = File.createTempFile("native-repeat-", ".wav", context.cacheDir)
        try {
            instrumentation.context.assets.open("jfk-inaugural-sample.wav").use { input ->
                fixture.outputStream().use { output -> input.copyTo(output) }
            }
            val speech = mutableListOf<FloatArray>()
            AudioDecoder(context).process(Uri.fromFile(fixture), { false }) { pcm, _, _ -> speech.add(pcm) }
            val sample = speech.single()
            val repeat = FloatArray(3 * sample.size)
            for (i in 0..2) sample.copyInto(repeat, i * sample.size)
            val engine = model.open(language, 2)
            try {
                // Narrow search on this fixture used to emit just the first phrase.
                val file = NativeAva.start(engine, repeat, language.code, 2)
                val starts = mutableListOf<Double>()
                try {
                    while (true) {
                        val words = JSONArray(NativeAva.next(file) ?: break)
                        for (i in 0 until words.length()) {
                            val word = words.getJSONObject(i)
                            if (word.getString("text").startsWith("fellow", ignoreCase = true)) {
                                starts += word.getDouble("start")
                            }
                        }
                    }
                } finally {
                    NativeAva.closeFile(file)
                }
                assertEquals(3, starts.size)
                starts.forEachIndexed { index, start ->
                    val period = sample.size / 16000.0
                    assertTrue("Wrong occurrence time: $starts", start >= index * period && start < (index + 1) * period)
                }
                val session = NativeAva.openLive(engine, language.code, 2)
                val live = LiveWords()
                try {
                    for (i in repeat.indices step 5120) {
                        live.accept(NativeAva.pushLive(session, repeat.copyOfRange(i, minOf(i + 5120, repeat.size))))
                    }
                    live.accept(NativeAva.finishLive(session))
                    assertEquals(3, Regex("fellow americans", RegexOption.IGNORE_CASE).findAll(live.finalText()).count())
                } finally {
                    NativeAva.closeLive(session)
                }
            } finally {
                NativeAva.close(engine)
            }
        } finally {
            fixture.delete()
        }
    }

    @Test
    fun exportsEditedTextAndSelectsAndroidUpdatesOnly() {
        val text = "یک. دو. سه. چهار. پنج. شش\nبند دستی & متن <ویرایش‌شده>"
        val paragraphs = TranscriptExport.paragraphs(text)
        assertEquals(listOf("یک. دو. سه. چهار. پنج.", "شش", "بند دستی & متن <ویرایش‌شده>"), paragraphs)
        val out = ByteArrayOutputStream()
        TranscriptExport.word(out, text, Language.PERSIAN)
        val parts = mutableMapOf<String, String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val part = zip.nextEntry ?: break
                parts[part.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        val document = requireNotNull(parts["word/document.xml"])
        assertTrue(document.contains("<w:bidi/>") && document.contains("&amp; متن &lt;ویرایش‌شده&gt;"))
        fun release(version: String, draft: Boolean = false, digest: String = "sha256:" + "f".repeat(64)): JSONObject {
            val name = "AvaNevis-$version-Android-arm64.apk"
            val url = "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/android-v$version/$name"
            val asset = JSONObject().put("name", name).put("browser_download_url", url).put("size", 1_000_000)
                .put("digest", digest).put("state", "uploaded")
            return JSONObject().put("tag_name", "android-v$version").put("draft", draft)
                .put("assets", JSONArray().put(asset))
        }
        val releases = JSONArray().put(JSONObject().put("tag_name", "v1.9.4"))
            .put(release("0.3.0")).put(release("0.4.0", draft = true)).put(release("0.4.1", digest = ""))
        assertEquals("0.3.0", AndroidReleases.newest("0.2.0", releases)?.version)
        assertEquals(null, AndroidReleases.newest("0.3.0", releases))
        releases.put(release("0.4.0")).put(release("0.3.5"))
        assertEquals("0.3.5", AndroidReleases.newest("0.3.0", releases)?.version)
        assertEquals(null, AndroidReleases.newest("0.3.5", releases))
        val old = release("0.4.0").getJSONArray("assets").getJSONObject(0)
        val cached = AndroidRelease("0.4.0", old.getString("browser_download_url"), 1_000_000, "f".repeat(64))
        assertEquals(null, AndroidReleases.restore(cached.json().toString(), "0.3.5"))
        assertEquals("0.4.1", AndroidReleases.newest("0.3.5", releases.put(release("0.4.1")))?.version)
        val stable = release("2.0.0")
        val assets = stable.getJSONArray("assets")
        assets.put(1, assets.getJSONObject(0)).put(0, JSONObject.NULL)
        val mixed = JSONArray().put(JSONObject.NULL).put(release("2.1.0").put("prerelease", true))
            .put(release("3.0.0", digest = "f".repeat(64))).put(stable)
        assertEquals("2.0.0", AndroidReleases.newest("1.0.1", mixed)?.version)
        assertEquals(null, AndroidReleases.newest("2.0.0", mixed))
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
        }
    }
}
