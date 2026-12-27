package org.avanevis.mobile

import android.content.ClipData
import android.net.Uri
import android.os.PersistableBundle
import android.text.SpannableString
import org.junit.Assert.*
import org.junit.Test

class KeyboardClipboardInstrumentedTest {
    @Test
    fun clipboardRejectsSensitiveAndNonTextClips() {
        val secret = ClipData.newPlainText("fixture", "sensitive")
        secret.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        assertNull(safeClipText(secret))
        assertNull(safeClipText(ClipData.newRawUri("fixture", Uri.parse("content://fixture/item"))))
        assertNull(safeClipText(ClipData.newPlainText("fixture", " \n ")))
        assertNull(safeClipText(ClipData.newPlainText("fixture", "a".repeat(4097))))
        assertEquals("سلام", safeClipText(ClipData.newPlainText("fixture", SpannableString("سلام"))))
    }

    @Test
    fun recentClipsAreOrderedBoundedAndExpireWithoutErasingPins() {
        val store = KeyboardClipStore()
        repeat(30) { store.remember("clip-$it", it.toLong()) }
        assertEquals(24, store.recent.size)
        assertEquals("clip-29", store.recent.first())
        assertFalse("clip-5" in store.recent)
        store.remember("clip-7", 30L)
        assertEquals(24, store.recent.size)
        assertEquals("clip-7", store.recent.first())
        assertTrue(store.pin(setOf("clip-6", "clip-7")))
        assertEquals(22, store.recent.size)
        store.remember("clip-7", 31L)
        assertFalse("clip-7" in store.recent)
        assertEquals(KeyboardClipStore.LIFETIME + 8, store.deadline)
        assertFalse(store.expire(KeyboardClipStore.LIFETIME + 7))
        assertTrue(store.expire(KeyboardClipStore.LIFETIME + 8))
        assertEquals(21, store.recent.size)
        assertTrue(store.expire(KeyboardClipStore.LIFETIME + 29))
        assertTrue(store.recent.isEmpty())
        assertNull(store.deadline)
        assertEquals(setOf("clip-6", "clip-7"), store.pinned)
        store.clear()
        assertTrue(store.pinned.isEmpty())
    }

    @Test
    fun clipPinLimitAndSelectiveDeleteAreAtomic() {
        val store = KeyboardClipStore()
        val pins = (1..11).map { "pin-$it" }.toSet()
        assertTrue(store.pin(pins))
        store.remember("clip-a", 1)
        store.remember("clip-b", 2)
        assertFalse(store.pin(setOf("clip-a", "clip-b")))
        assertEquals(pins, store.pinned)
        assertEquals(listOf("clip-b", "clip-a"), store.recent)
        store.delete(setOf("clip-a", "pin-1"))
        assertEquals(listOf("clip-b"), store.recent)
        assertFalse("pin-1" in store.pinned)
        store.clearHistory()
        assertTrue(store.recent.isEmpty())
        assertEquals(10, store.pinned.size)
    }
}
