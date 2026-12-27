package org.avanevis.mobile

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.widget.Button
import android.widget.CheckBox
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HistoryInstrumentedTest {
    private fun isolatedStorage(checks: (Context, WorkspaceStorage) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "keyboard-history-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = directory
        }
        try {
            checks(context, WorkspaceStorage(context))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun keyboardHistoryPersistsAndCanLoseAudioOrTextIndependently() = isolatedStorage { context, storage ->
        val directory = File(context.noBackupFilesDir, "media").apply { mkdir() }
        val uri = Uri.fromFile(File(directory, "keyboard-123.wav").apply { writeBytes(ByteArray(160)) })
        val title = "پیام‌ها 2026-12-27 17-11-55"
        val text = Transcript("k", title, "پیش‌نویس", true, 12345L, Language.PERSIAN,
            recordingSource = uri, kind = InputKind.KEYBOARD, durationMillis = 3000L, modelLabel = "شنوا ریزه")
        val audio = SavedRecording(text.id, uri, text.kind, text.originalTitle, text.title, text.createdAt, text.durationMillis)
        val saved = WorkspaceStorage.Saved(emptyList(), listOf(text), Language.PERSIAN, listOf(audio))
        storage.write(saved)
        assertEquals(saved, storage.read())
        assertNotNull(AudioExport.original(context, uri, title))
        storage.write(saved.copy(history = emptyList()))
        assertEquals(listOf(audio), storage.read().recordings)
        assertTrue(storage.read().history.isEmpty())
        val detached = text.copy(recordingSource = null)
        storage.write(saved.copy(history = listOf(detached), recordings = emptyList()))
        assertEquals(listOf(detached), storage.read().history)
        assertTrue(storage.read().recordings.isEmpty())
    }

    @Test
    fun historyPreservesPreviousModelAndPartitionsKeyboardEntries() = isolatedStorage { context, storage ->
        val old = JSONObject().put("id", "old").put("title", "record")
            .put("text", "متن قدیمی").put("kind", "LIVE").put("language", "fa")
        File(context.noBackupFilesDir, "workspace.json").writeText(JSONObject().put("version", 2)
            .put("history", JSONArray().put(old)).toString())
        val legacy = storage.read().history.single()
        assertEquals("آوا", legacy.modelLabel)
        assertTrue(HistorySection.CONVERSIONS.includes(legacy.kind))
        assertFalse(HistorySection.KEYBOARD.includes(legacy.kind))
        for (kind in InputKind.entries) {
            assertEquals(kind == InputKind.KEYBOARD, HistorySection.KEYBOARD.includes(kind))
            assertEquals(1, HistorySection.entries.count { it.includes(kind) })
        }
    }

    @Test
    fun selectAllSkipsActiveAndOutOfScopeRowsAndSupportsPartialSelection() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        var failure: Throwable? = null
        instrument.runOnMainSync {
            failure = runCatching {
                val action = Button(context)
                val selected = linkedSetOf("stale", "a", "active")
                val group = HistorySelection(MobileStyle(context), action, selected, setOf("a", "b"))
                val a = CheckBox(context)
                val b = CheckBox(context)
                val active = CheckBox(context)
                group.bind("a", a)
                group.bind("b", b)
                group.bind("active", active)
                assertFalse(active.isEnabled)
                assertEquals(setOf("a"), selected)
                assertTrue(a.isChecked)
                assertFalse(group.all.isChecked)
                group.all.performClick()
                assertEquals(setOf("a", "b"), selected)
                assertTrue(a.isChecked && b.isChecked && group.all.isChecked && action.isEnabled)
                b.performClick()
                assertFalse(group.all.isChecked)
                assertTrue(action.isEnabled)
                group.all.performClick()
                group.all.performClick()
                assertTrue(selected.isEmpty())
                assertFalse(action.isEnabled || active.isChecked || a.isChecked || b.isChecked)
                val empty = HistorySelection(MobileStyle(context), action, selected, emptySet())
                assertFalse(empty.all.isEnabled || action.isEnabled)
            }.exceptionOrNull()
        }
        failure?.let { throw it }
    }
}
