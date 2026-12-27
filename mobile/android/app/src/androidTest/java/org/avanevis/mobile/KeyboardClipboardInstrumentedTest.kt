package org.avanevis.mobile

import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.PersistableBundle
import android.text.InputType
import android.text.SpannableString
import android.view.inputmethod.EditorInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class KeyboardClipboardInstrumentedTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun clipboardRejectsSensitiveAndNonTextClips() {
        val secret = ClipData.newPlainText("fixture", "sensitive")
        secret.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        assertNull(safeClipText(secret))
        assertNull(safeClipText(ClipData.newRawUri("fixture", Uri.parse("content://fixture/item"))))
        assertNull(safeClipText(ClipData.newPlainText("fixture", " \n ")))
        val long = "گفت‌وگو 🎙️ ".repeat(1200)
        assertEquals(long, safeClipText(ClipData.newPlainText("fixture", long)))
        assertEquals("سلام", safeClipText(ClipData.newPlainText("fixture", SpannableString("سلام"))))
    }

    @Test
    fun noTimeOrCountEvictionRestoresAcrossServicesAndWipesOnBoot() {
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "clip-test").toFile()
        val file = File(dir, "test.db")
        try {
            KeyboardClipStore(app, file, 74).use { store ->
                repeat(100) { store.remember("آزمون $it", it.toLong()) }
                assertTrue(store.page(0).more)
                assertEquals("آزمون 99", store.page(0).recent.first())
                assertEquals("آزمون 0", store.page(3).recent.last())
                assertTrue(store.pin(setOf("آزمون 1", "آزمون 2")))
                store.remember("آزمون 2", 101)
                store.remember("آزمون 3", 5_000_000_000)
                assertEquals("آزمون 3", store.page(0).recent.first())
                store.delete(setOf("آزمون 3", "آزمون 1"), 5_000_000_000L)
            }
            KeyboardClipStore(app, file, 74).use { store ->
                store.remember("آزمون 3", 5_000_000_000)
                val values = (0..3).flatMap { store.page(it).recent }
                assertEquals(97, values.size)
                assertEquals(97, values.distinct().size)
                assertFalse("آزمون 3" in values)
                assertEquals(listOf("آزمون 2"), store.page(0).pinned)
                assertEquals("آزمون 0", values.last())
                store.remember("آزمون 3", 5_000_000_001)
                assertEquals("آزمون 3", store.page(0).recent.first())
            }
            KeyboardClipStore(app, file, 75).use { store ->
                assertEquals(ClipPage(), store.page(0))
                assertFalse(store.dismissed(5_000_000_000))
                store.remember("copied after reboot", 200)
            }
            KeyboardClipStore(app, file, 75).use {
                assertEquals(listOf("copied after reboot"), it.page(0).recent)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun clipPinLimitAndSelectiveDeleteAreAtomic() {
        KeyboardClipStore(app, null, 2).use { store ->
            val pins = (1..11).map { "pin-$it" }.toSet()
            assertTrue(store.pin(pins))
            store.remember("clip-a", 1)
            store.remember("clip-b", 2)
            assertFalse(store.pin(setOf("clip-a", "clip-b")))
            assertEquals(pins, store.page(0).pinned.toSet())
            assertEquals(listOf("clip-b", "clip-a"), store.page(0).recent)
            store.delete(setOf("clip-a", "pin-1"))
            assertTrue(store.pin(setOf("clip-b")))
            store.unpin(setOf("clip-b"))
            assertEquals(listOf("clip-b"), store.page(0).recent)
            assertFalse("pin-1" in store.page(0).pinned)
            assertEquals(10, store.page(0).pinned.size)
        }
    }

    @Test
    fun languageIsRestoredByAppAndIgnoresPrivateAndForcedFields() {
        val key = "test-keyboard-language-" + System.nanoTime()
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(key, mode)
        }
        try {
            val preferences = KeyboardOptions(isolated)
            val text = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
            val ascii = text.copy(options = EditorInfo.IME_FLAG_FORCE_ASCII)
            val secret = text.copy(options = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
            preferences.rememberLanguage("chat", text, Language.ENGLISH)
            preferences.rememberLanguage("notes", text, Language.ARABIC)
            preferences.rememberLanguage("chat", secret, Language.PERSIAN)
            preferences.rememberLanguage("notes", ascii, Language.ENGLISH)
            val restored = KeyboardOptions(isolated)
            assertEquals(Language.ENGLISH, restored.languageFor("chat", text))
            assertEquals(Language.ARABIC, restored.languageFor("notes", text))
            assertEquals(Language.PERSIAN, restored.languageFor("other", text))
            assertEquals(Language.ENGLISH, restored.languageFor("notes", ascii))
            assertEquals(Language.PERSIAN, restored.languageFor("chat", secret))
            restored.setFlag("lang_en", false)
            assertEquals(Language.PERSIAN, restored.languageFor("chat", text))
        } finally { app.deleteSharedPreferences(key) }
    }
}
