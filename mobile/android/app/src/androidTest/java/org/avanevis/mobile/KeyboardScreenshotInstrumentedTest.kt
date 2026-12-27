package org.avanevis.mobile

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class KeyboardScreenshotInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext

    private fun isolated(test: (Context) -> Unit) {
        val key = "test-shot-" + System.nanoTime()
        val isolated = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(key, mode)
        }
        try { test(isolated) } finally { app.deleteSharedPreferences(key) }
    }

    @Test
    fun onlyLatestScreenshotIsOfferedAndNeverResurfacesAfterDismissal() = isolated { context ->
        if (Build.VERSION.SDK_INT < 29) return@isolated
        val resolver = context.contentResolver
        val created = mutableListOf<Uri>()
        val source = KeyboardScreenshot(context) {}
        fun add(prefix: String, album: String): Long {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, prefix + System.nanoTime() + ".png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$album/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
            created.add(uri)
            requireNotNull(resolver.openOutputStream(uri)).use {
                assertTrue(Bitmap.createBitmap(360, 720, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return ContentUris.parseId(uri)
        }
        try {
            assertNull(source.latest())
            context.enableScreenshots(true)
            val first = add("Display_", "Screenshots")
            assertEquals(first, source.latest()?.key?.id)
            val second = add("Screenshot_", "TestAlbum")
            add("Camera_", "TestAlbum")
            val offer = requireNotNull(source.latest())
            assertEquals(second, offer.key.id)
            assertTrue(offer.preview.height in 1..192)
            val cursor = ScreenshotCursor(context)
            cursor.mark(offer.key, used = false)
            assertTrue(ScreenshotCursor(context).eligible(offer.key))
            cursor.mark(offer.key, used = true)
            assertFalse(ScreenshotCursor(context).eligible(offer.key))
            assertNull(source.latest())
            assertNotNull(resolver.openInputStream(offer.uri)?.use { it.read() })
            val next = add("Screenshot_", "Screenshots")
            assertEquals(next, source.latest()?.key?.id)
            context.enableScreenshots(false)
            assertNull(source.latest())
        } finally {
            source.close()
            created.forEach { resolver.delete(it, null, null) }
        }
    }

    private fun offer() = ScreenshotOffer(ScreenshotId(100L, 24L),
        Uri.parse("content://media/external/images/media/24"), "image/png",
        Bitmap.createBitmap(12, 24, Bitmap.Config.ARGB_8888))

    private fun onMain(block: () -> Unit) {
        val task = java.util.concurrent.FutureTask { block() }
        instrumentation.runOnMainSync(task)
        task.get()
    }

    @Test
    fun commitOnlyToAnAcceptingEditorWithTemporaryReadPermission() = onMain {
        val item = offer()
        val info = EditorInfo().apply {
            packageName = "test.chat"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        var commits = 0
        val connection = object : BaseInputConnection(View(app), false) {
            override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
                assertEquals(InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, flags)
                assertEquals(item.uri, inputContentInfo.contentUri)
                assertTrue(inputContentInfo.description.hasMimeType("image/png"))
                commits++
                return true
            }
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                error("Never paste the URI as text")
        }
        assertFalse(item.paste(info, connection))
        info.contentMimeTypes = arrayOf("image/jpeg")
        assertFalse(item.paste(info, connection))
        info.contentMimeTypes = arrayOf("image/*")
        assertTrue(item.paste(info, connection))
        info.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        assertFalse(item.paste(info, connection))
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        info.imeOptions = 0
        assertFalse(item.paste(info, connection))
        assertEquals(1, commits)
    }

    @Test
    fun bothSkinsLocalizeTheChipAndPreventPrivatePreviews() = onMain {
        fun all(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(all(v.getChildAt(i)))
        }
        val field = KeyboardField(InputType.TYPE_CLASS_TEXT, 0, false)
        val shot = offer()
        for (skin in KeyboardSkin.entries) {
            for ((language, label) in listOf(Language.PERSIAN to "جاگذاری", Language.ENGLISH to "Paste",
                Language.ARABIC to "لصق")) {
                val bar = KeyboardBar(app, MobileStyle(app)) {}
                val taps = mutableListOf<Boolean>()
                bar.render(skin, true, KeyboardPanel.KEYS, field, false, "", shot, language) { taps.add(it) }
                assertTrue(all(bar).filterIsInstance<TextView>().any { it.text.toString() == label })
                assertTrue(all(bar).first { it.contentDescription == label }.performClick())
                assertTrue(all(bar).filterIsInstance<TextView>().first { it.text.toString() == "×" }.performClick())
                assertEquals(listOf(true, false), taps)
                bar.render(skin, false, KeyboardPanel.KEYS, field.copy(locked = true), false, "", shot, language)
                assertFalse(all(bar).any { it.contentDescription == label })
            }
        }
    }
}
