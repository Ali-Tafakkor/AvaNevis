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
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

class HistoryInstrumentedTest {
    private fun isolatedStorage(checks: (Context, WorkspaceStorage) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "keyboard-history-").toFile()
        val cache = File(directory, "cache").apply { mkdir() }
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = directory
            override fun getCacheDir() = cache
        }
        try {
            checks(context, WorkspaceStorage(context))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun withStore(context: Context, checks: (AppStore) -> Unit) {
        val store = AppStore::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        fun worker(name: String) = AppStore::class.java.getDeclaredField(name).apply { isAccessible = true }
            .get(store) as ExecutorService
        val workers = listOf("recognition", "imports", "workspaceWrites").map(::worker)
        try {
            worker("imports").submit {}.get(10, TimeUnit.SECONDS)
            checks(store)
        } finally {
            workers.forEach { it.shutdown() }
            workers.forEach { assertTrue(it.awaitTermination(10, TimeUnit.SECONDS)) }
        }
    }

    @Test
    fun damagedWorkspaceIsPreservedBeforeWritingANewOne() = isolatedStorage { context, storage ->
        val directory = context.noBackupFilesDir
        val workspace = File(directory, "workspace.json")
        val damaged = """{"version":2,"history":[{"title":"fragment"}"""
        workspace.writeText(damaged)
        assertTrue(storage.read().history.isEmpty())
        assertTrue(storage.unreadable)
        assertEquals(damaged, workspace.readText())
        val saved = WorkspaceStorage.Saved(emptyList(), emptyList(), Language.ARABIC)
        storage.write(saved)
        assertFalse(storage.unreadable)
        assertEquals(saved, storage.read())
        val recovery = directory.listFiles()!!.single { it.name.startsWith("workspace-recovery-") }
        assertEquals(damaged, recovery.readText())
        storage.write(saved.copy(language = Language.ENGLISH))
        assertEquals(damaged, recovery.readText())
        workspace.writeText("""{"version":2,"history":false}""")
        storage.read()
        assertTrue(storage.unreadable)
    }

    @Test
    fun damagedRowsDoNotDiscardTheOtherRowsOrLoseTheOriginal() = isolatedStorage { context, storage ->
        val directory = context.noBackupFilesDir
        val file = File(directory, "workspace.json")
        val before = """{"version":2,"queue":false,"history":[{"id":"a","text":"kept"},
            {"id":"a","text":"second version"},null,{"text":"missing id"},
            {"id":null,"text":"invalid id"},{"id":"b","text":null},
            {"id":"c","text":"readable","conversation":{"schema":9}}]}"""
        file.writeText(before)
        val saved = storage.read()
        assertTrue(storage.unreadable)
        assertEquals(listOf("kept", "readable"), saved.history.map(Transcript::text))
        assertEquals(before, file.readText())
        storage.write(saved)
        assertEquals(saved, storage.read())
        assertFalse(storage.unreadable)
        assertEquals(before, directory.listFiles()!!.single { it.name.startsWith("workspace-recovery-") }.readText())
        for (version in listOf("3", "null", "2.5", "\"unknown\"")) {
            file.writeText("""{"version":$version,"queue":[]}""")
            storage.read()
            assertTrue(storage.unreadable)
        }
    }

    @Test
    fun streamedWorkspaceKeepsUnicodeNumbersAndConversationFields() = isolatedStorage { context, storage ->
        val filename = File(context.noBackupFilesDir, "workspace.json")
        val local = Uri.fromFile(File(context.noBackupFilesDir, "media/voice.wav"))
        val sample = "«آزمون» 🎤\tتوضیحات \"test\" / \\ \nسطر دوم\u0000"
        val conversation = Conversation(mapOf(0 to "First", 1 to "سارا"),
            listOf(Conversation.Turn(0.375, 4.875, 1)),
            listOf(Conversation.Row(0, 0.375, 2.45, sample, 1, true, 3, true),
                Conversation.Row(1, 2.45, 4.875, "…", null, false, 1)), listOf(0 to 1))
        val queue = QueueItem("pending", sample, JobStatus.WAITING, source = Uri.parse("content://qa/123"),
            language = Language.ENGLISH, separateSpeakers = false)
        val time = 1_798_123_456_789L
        val item = Transcript("v", "گفت‌وگو", sample.repeat(100), false, time, Language.PERSIAN,
            "صدای من", 123456L, local, InputKind.LIVE, 4875L, conversation)
        val recording = SavedRecording(item.id, local, item.kind, item.originalTitle, item.title, time, 4875L)
        val data = WorkspaceStorage.Saved(listOf(queue), listOf(item) + List(80) { i ->
            Transcript("entry-$i", "Title $i", sample.repeat(48) + i, true, time - i, Language.ARABIC)
        }, Language.ENGLISH, listOf(recording))
        storage.write(data)
        assertEquals(data, storage.read())
        assertFalse(storage.unreadable)
        val legacyReader = JSONObject(filename.readText())
        assertEquals(2, legacyReader.getInt("version"))
        assertEquals(item.text, legacyReader.getJSONArray("history").getJSONObject(0).getString("text"))
        val reordered = JSONObject().put("history", legacyReader.getJSONArray("history"))
            .put("recordings", legacyReader.getJSONArray("recordings"))
            .put("other", JSONObject().put("extra", JSONArray().put(true)))
            .put("queue", legacyReader.getJSONArray("queue"))
            .put("language", "en").put("version", 2)
        filename.writeText(reordered.toString())
        assertEquals(data, storage.read())
        assertFalse(storage.unreadable)
    }

    @Test
    fun speakerTimingIsOptionalAndSurvivesEditsIndependentlyOfTranscription() = isolatedStorage { context, storage ->
        val phrase = Conversation(mapOf(0 to "First"),
            listOf(Conversation.Turn(0.0, 3.0, 0)),
            listOf(Conversation.Row(0, 0.0, 2.7, "hello", 0, false, 0)))
        val record = Transcript("fresh", "Meeting", "hello", false, 10, Language.PERSIAN, elapsedMillis = 3465)
        val older = record.copy(id = "older", conversation = phrase)
        storage.write(WorkspaceStorage.Saved(emptyList(), listOf(older, record), Language.PERSIAN))
        withStore(context) { store ->
            assertTrue(store.updateConversation(record.id, 17341) { phrase })
            assertTrue(store.updateConversation(record.id) { it?.copy(speakers = mapOf(0 to "سارا")) })
            assertFalse(store.updateConversation(record.id, 99000) { null })
            assertTrue(store.updateConversation(older.id) { it?.copy(merges = emptyList()) })
            val saved = storage.read().history.associateBy { it.id }
            assertEquals(older, saved[older.id])
            assertNull(saved[older.id]?.speakerElapsedMillis)
            val updated = saved.getValue(record.id)
            assertEquals(3465L, updated.elapsedMillis)
            assertEquals(17341L, updated.speakerElapsedMillis)
            assertEquals("سارا", updated.conversation?.name(0))
            assertFalse(storage.unreadable)
        }
    }

    @Test
    fun retryKeepsTheEditedPartialResultAndItsMediaIndependent() = isolatedStorage { context, storage ->
        val media = File(context.noBackupFilesDir, "media").apply { mkdir() }
        val file = File(media, "prior.media").apply { writeText("fixture") }
        val source = Uri.fromFile(file)
        val item = QueueItem("prior", "Meeting.m4a", JobStatus.PARTIAL, progress = 42, text = "first",
            source = source, language = Language.PERSIAN, elapsedMillis = 3500)
        val record = Transcript(item.id, "My meeting", item.text, true, 1, Language.PERSIAN, item.title,
            recordingSource = source)
        storage.write(WorkspaceStorage.Saved(listOf(item), listOf(record), Language.PERSIAN))
        withStore(context) { store ->
            assertTrue(store.updateTranscript(item.id, "edited"))
            store.retry(item.id)
            val retry = storage.read().queue.single()
            assertNotEquals(item.id, retry.id)
            assertEquals(JobStatus.WAITING, retry.status)
            assertEquals(source, retry.source)
            assertEquals("", retry.text)
            assertNull(retry.elapsedMillis)
            assertEquals(record.copy(text = "edited"), storage.read().history.single())
            assertTrue(store.deleteTranscript(item.id))
            assertEquals(retry, storage.read().queue.single())
            assertTrue(file.exists())
            store.remove(retry.id)
            assertFalse(file.exists())
        }
    }

    @Test
    fun failedSaveDoesNotRemoveMediaOrPretendAnEditWasCommitted() = isolatedStorage { context, storage ->
        val dir = context.noBackupFilesDir
        val media = File(dir, "media").apply { mkdir() }
        val source = Uri.fromFile(File(media, "a.media").apply { writeText("fixture") })
        val item = QueueItem("a", "One", JobStatus.WAITING, source = source)
        val record = Transcript("other", "Other", "first", false, 1, Language.ENGLISH)
        val initial = WorkspaceStorage.Saved(listOf(item), listOf(record), Language.ENGLISH)
        storage.write(initial)
        val workspace = File(dir, "workspace.json")
        val backup = File(dir, "qa-original.json")
        withStore(context) { store ->
            assertTrue(workspace.renameTo(backup))
            // Block both the old AtomicFile base and the newer .new staging path.
            for (file in listOf(workspace, File(dir, "workspace.json.new"), File(dir, "workspace.json.bak"))) {
                file.mkdir()
                File(file, "occupied").writeText("fixture")
            }
            assertFalse(store.updateTranscript("other", "edit"))
            store.remove("a")
            store.clearQueue()
            assertEquals(initial.history, store.snapshot().history)
            assertEquals(initial.queue, store.snapshot().queue)
            assertTrue(File(media, "a.media").exists())
            assertNotNull(store.snapshot().error)
            for (file in dir.listFiles()!!.filter { it.name.startsWith("workspace.json") }) file.deleteRecursively()
            assertTrue(backup.renameTo(workspace))
            assertTrue(store.updateTranscript("other", "edit"))
            assertEquals("edit", storage.read().history.single().text)
            store.remove("a")
            assertTrue(storage.read().queue.isEmpty())
            assertFalse(File(media, "a.media").exists())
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
