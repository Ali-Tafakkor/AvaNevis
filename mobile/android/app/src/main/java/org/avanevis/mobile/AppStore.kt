package org.avanevis.mobile

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class JobStatus { IMPORTING, WAITING, PROCESSING, COMPLETE, PARTIAL, FAILED }

enum class InputKind(val label: String) {
    FILE("انتخاب فایل"), MICROPHONE("ضبط صدا"), LIVE("تبدیل در لحظه")
}

internal data class SavedRecording(
    val id: String,
    val source: Uri,
    val kind: InputKind,
    val audioTitle: String,
    val textTitle: String,
    val createdAt: Long,
    val durationMillis: Long?,
)

data class QueueItem(
    val id: String,
    val title: String,
    val status: JobStatus,
    val progress: Int = 0,
    val text: String = "",
    val error: String? = null,
    internal val source: Uri? = null,
    internal val language: Language? = null,
    internal val elapsedMillis: Long? = null,
    val kind: InputKind = InputKind.FILE,
    val durationMillis: Long? = null,
)

data class Transcript(
    val id: String,
    val title: String,
    val text: String,
    val partial: Boolean,
    val createdAt: Long,
    val language: Language,
    val originalTitle: String = title,
    val elapsedMillis: Long? = null,
    internal val recordingSource: Uri? = null,
    val kind: InputKind = InputKind.FILE,
    val durationMillis: Long? = null,
)

data class ModelStatus(val ready: Boolean, val downloading: Boolean, val progress: Int, val error: String?)

data class AppSnapshot(
    val queue: List<QueueItem>,
    val history: List<Transcript>,
    val language: Language,
    val model: ModelStatus,
    val active: Boolean,
    val error: String?,
    val recording: Boolean,
    val live: LiveStatus?,
    val liveResult: Transcript?,
)

data class LiveStatus(val id: String, val text: String = "", val paused: Boolean = false, val finishing: Boolean = false)

class AppStore private constructor(private val context: Context) {
    private val callbacks = linkedSetOf<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val recognition = Executors.newSingleThreadExecutor()
    private val imports = Executors.newSingleThreadExecutor()
    private val model = AvaModel(context)
    private val decoder = AudioDecoder(context)
    private val storage = WorkspaceStorage(context)
    private val saved = storage.read()
    private val queue = saved.queue.toMutableList()
    private val history = saved.history.toMutableList()
    private val recordings = saved.recordings.toMutableList()
    private val mediaDir = File(context.noBackupFilesDir, "media")
    private val pendingImports = mutableMapOf<String, AtomicBoolean>()
    private var language = saved.language
    private var error: String? = null
    private var modelError: String? = null
    private var download: AtomicBoolean? = null
    private var downloadProgress = 0
    private var currentRun: AtomicBoolean? = null
    private var recording: Recording? = null
    private var dictation: LiveCapture? = null
    private var live: LiveCapture? = null
    private var liveStatus: LiveStatus? = null
    private var nameLiveResult = false
    private var lastLiveId: String? = null
    internal var pendingRecordingName: String? = null
        private set
    internal val diagnostics = MobileDiagnostics(context)

    init {
        recoverRemovedRecordings()
        for ((index, item) in queue.withIndex()) {
            when (item.status) {
                JobStatus.IMPORTING -> queue[index] = if (item.source == null) {
                    item.copy(status = JobStatus.FAILED, error = "ورود فایل ناتمام ماند. فایل را دوباره انتخاب کنید.")
                } else item.copy(status = JobStatus.WAITING)
                JobStatus.PROCESSING -> {
                    if (item.text.isBlank()) queue[index] = item.copy(status = JobStatus.WAITING, progress = 0)
                    else {
                        queue[index] = item.copy(status = JobStatus.PARTIAL)
                        remember(queue[index], true)
                    }
                }
                else -> Unit
            }
        }
        if (queue != saved.queue) persist()
        imports.execute {
            mediaDir.listFiles()?.filter { it.extension == "pending" }?.forEach { it.delete() }
        }
    }

    fun snapshot() = AppSnapshot(
        queue.toList(), history.toList(), language,
        ModelStatus(model.ready(language), download != null, downloadProgress, modelError),
        currentRun != null, error, recording != null, liveStatus,
        lastLiveId?.let { id -> history.firstOrNull { it.id == id } },
    )

    fun addListener(listener: () -> Unit): () -> Unit {
        callbacks += listener
        return { callbacks -= listener }
    }

    fun setLanguage(value: Language) {
        if (value == language || currentRun != null || download != null || live != null || recording != null) return
        language = value
        modelError = null
        downloadProgress = 0
        persist()
        notifyListeners()
    }

    fun downloadModel(packageUri: Uri? = null) {
        if (dictation != null || download != null || currentRun != null || live != null || recording != null ||
            (packageUri == null && model.ready(language))) return
        val target = language
        val stopped = AtomicBoolean()
        download = stopped
        downloadProgress = 0
        modelError = null
        notifyListeners()
        recognition.execute {
            var lastPercent = -1
            val failure = try {
                model.install(target, stopped::get, packageUri) { percent ->
                    if (percent != lastPercent) {
                        lastPercent = percent
                        main.post {
                            downloadProgress = percent
                            notifyListeners()
                        }
                    }
                }
                null
            } catch (_: CancellationException) {
                null
            } catch (problem: Exception) {
                Log.w(TAG, "Model setup failed", problem)
                if (packageUri != null) "ZIP معتبر برای زبان انتخاب‌شده پیدا نشد یا فضای آزاد کافی نیست."
                else "دریافت یا آماده‌سازی مدل کامل نشد. اتصال اینترنت و فضای آزاد را بررسی کنید."
            } catch (problem: UnsatisfiedLinkError) {
                Log.w(TAG, "Native model runtime is unavailable", problem)
                "موتور آوا روی این دستگاه در دسترس نیست."
            }
            main.post {
                download = null
                downloadProgress = 0
                modelError = failure
                diagnostics.event("model_setup", if (failure != null) "failed" else if (stopped.get()) "cancelled" else "completed",
                    "install", if (packageUri == null) "github" else "upload")
                notifyListeners()
            }
        }
    }

    fun cancelDownload() {
        download?.set(true)
    }

    fun addMedia(uris: List<Uri>) {
        val incoming = uris.distinct().filter { it.scheme == "content" }
        for (uri in incoming) {
            val persisted = try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (_: SecurityException) { false }
            val item = QueueItem(UUID.randomUUID().toString(), "فایل رسانه‌ای", JobStatus.IMPORTING, source = uri.takeIf { persisted })
            val cancelled = AtomicBoolean()
            queue.add(0, item)
            pendingImports[item.id] = cancelled
            imports.execute { import(item.id, uri, persisted, cancelled) }
        }
        if (incoming.isNotEmpty()) {
            persist()
            notifyListeners()
        }
    }

    private fun import(id: String, uri: Uri, persisted: Boolean, cancelled: AtomicBoolean) {
        val title = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) safeTitle(it.getString(0)) else null
            }
        } catch (_: Exception) { null } ?: "فایل رسانه‌ای"
        val source = try {
            checkCancelled(cancelled::get)
            if (persisted) uri else importLocalFile(id, uri, cancelled::get)
        } catch (_: CancellationException) {
            null
        } catch (failure: Exception) {
            Log.w(TAG, "Media import failed", failure)
            null
        }
        main.post {
            pendingImports.remove(id)
            val index = queue.indexOfFirst { it.id == id }
            if (index < 0 || source == null) {
                if (index >= 0) {
                    queue[index] = queue[index].copy(title = title, status = JobStatus.FAILED, source = null,
                        error = "خواندن فایل ممکن نبود. دوباره آن را انتخاب کنید.")
                }
                releaseSource(source ?: uri.takeIf { persisted })
            } else {
                queue[index] = queue[index].copy(title = title, status = JobStatus.WAITING, source = source)
            }
            persist()
            notifyListeners()
        }
    }

    private fun importLocalFile(id: String, uri: Uri, cancelled: () -> Boolean): Uri {
        ensureMediaDirectory()
        val local = File(mediaDir, "$id.media")
        val staging = File(mediaDir, "$id.pending")
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                staging.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        checkCancelled(cancelled)
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                    }
                    copied
                }
            } ?: throw IOException("Media is unavailable")
            if (bytes == 0L || !staging.renameTo(local)) throw IOException("Media copy failed")
            return Uri.fromFile(local)
        } finally {
            staging.delete()
        }
    }

    fun move(id: String, offset: Int) {
        if (currentRun != null) return
        val from = queue.indexOfFirst { it.id == id }
        val to = from + offset
        if (from < 0 || to !in queue.indices || to == from) return
        queue.add(to, queue.removeAt(from))
        persist()
        notifyListeners()
    }

    fun remove(id: String) {
        if (currentRun != null) return
        val index = queue.indexOfFirst { it.id == id }
        if (index < 0) return
        val removed = queue.removeAt(index)
        pendingImports.remove(id)?.set(true)
        persist()
        releaseSource(removed.source)
        notifyListeners()
    }

    fun clearQueue() {
        if (currentRun != null) return
        val sources = queue.mapNotNull { it.source }.toSet()
        pendingImports.values.forEach { it.set(true) }
        pendingImports.clear()
        queue.clear()
        persist()
        sources.forEach(::releaseSource)
        notifyListeners()
    }

    fun retry(id: String) {
        if (currentRun != null) return
        val index = queue.indexOfFirst { it.id == id }
        if (index < 0) return
        val item = queue[index]
        if (item.source == null || item.status !in listOf(JobStatus.FAILED, JobStatus.PARTIAL, JobStatus.COMPLETE)) return
        queue[index] = item.copy(status = JobStatus.WAITING, progress = 0, text = "", error = null)
        persist()
        notifyListeners()
    }

    fun start() {
        if (live != null || dictation != null) return
        if (currentRun != null || recording != null || download != null) return
        if (queue.any { it.status == JobStatus.IMPORTING }) return
        val work = queue.filter { it.status == JobStatus.WAITING && it.source != null }
        if (work.isEmpty()) return
        if (!model.ready(language)) {
            error = "ابتدا بستهٔ مدل آوا را دریافت کنید."
            notifyListeners()
            return
        }
        val selected = language
        val stopped = AtomicBoolean()
        currentRun = stopped
        error = null
        ProcessingService.start(context)
        notifyListeners()
        recognition.execute { runQueue(work, selected, stopped) }
    }

    fun cancel() {
        currentRun?.set(true)
    }

    internal val captureId get() = recording?.id ?: live?.id
    internal val dictating get() = dictation != null

    internal fun reportCaptureFailure() {
        error = "ضبط شروع نشد. دسترسی میکروفون را بررسی کنید و پس از پایان کار جاری دوباره تلاش کنید."
        notifyListeners()
    }

    internal fun reportBackgroundFailure() {
        error = "تبدیل در برنامه ادامه دارد. برای تکمیل تبدیل، آوانویس را باز نگه دارید."
        notifyListeners()
    }

    private fun runQueue(items: List<QueueItem>, language: Language, stopped: AtomicBoolean) {
        try {
            for (item in items) {
                if (stopped.get()) break
                runItem(item, language, stopped)
            }
        } finally {
            main.post {
                currentRun = null
                notifyListeners()
            }
        }
    }

    private fun runItem(item: QueueItem, language: Language, stopped: AtomicBoolean) {
        val started = SystemClock.elapsedRealtime()
        val result = StringBuilder()
        var progress = 0
        var lastSaved = 0L
        var duration = item.durationMillis
        var decodedSamples = 0L
        setItem(item.copy(status = JobStatus.PROCESSING, language = language), save = true)
        var outcome = JobStatus.COMPLETE
        var problem: String? = null
        try {
            val profile = InferenceProfile.select(context)
            val engine = model.open(language, profile.threads)
            try {
                decoder.process(requireNotNull(item.source), stopped::get) { pcm, processed, expectedMicros ->
                    if (expectedMicros != null) duration = expectedMicros / 1000
                    decodedSamples = processed + pcm.size
                    checkCancelled(stopped::get)
                    val beam = InferenceProfile.select(context).beam.coerceAtMost(profile.beam)
                    val session = NativeAva.start(engine, pcm, language.code, beam)
                    try {
                        while (true) {
                            checkCancelled(stopped::get)
                            val segment = NativeAva.next(session) ?: break
                            LiveWords.appendWords(result, JSONArray(segment))
                            val position = processed + (pcm.size * NativeAva.progress(session).coerceIn(0f, 1f)).toLong()
                            val percent = progress(position, expectedMicros)
                            val now = SystemClock.elapsedRealtime()
                            val save = now - lastSaved >= 1_000L
                            progress = maxOf(progress, percent)
                            setItem(item.copy(status = JobStatus.PROCESSING, text = result.toString(), progress = progress, language = language), save)
                            if (save) lastSaved = now
                        }
                    } finally {
                        NativeAva.closeFile(session)
                    }
                    val percent = progress(processed + pcm.size, expectedMicros)
                    if (percent > progress) {
                        progress = percent
                        setItem(item.copy(status = JobStatus.PROCESSING, text = result.toString(), progress = progress, language = language), save = false)
                    }
                }
                checkCancelled(stopped::get)
            } finally {
                NativeAva.close(engine)
            }
        } catch (_: CancellationException) {
            outcome = if (result.isBlank()) JobStatus.WAITING else JobStatus.PARTIAL
        } catch (failure: Exception) {
            Log.w(TAG, "Transcription failed", failure)
            outcome = if (result.isBlank()) JobStatus.FAILED else JobStatus.PARTIAL
            problem = when (failure) {
                is AudioDecoder.NoAudioException -> "صدای قابل‌خواندن در این فایل پیدا نشد."
                is AvaModel.LoadException -> "مدل آوا باز نشد. دوباره بستهٔ مدل را آماده کنید."
                else -> "خواندن فایل یا تبدیل صدا کامل نشد. دسترسی فایل و قالب آن را بررسی کنید."
            }
        } catch (failure: UnsatisfiedLinkError) {
            Log.w(TAG, "Native model runtime is unavailable", failure)
            outcome = JobStatus.FAILED
            problem = "موتور آوا روی این دستگاه در دسترس نیست."
        }
        val finalProgress = when (outcome) {
            JobStatus.COMPLETE -> 100
            JobStatus.WAITING -> 0
            else -> progress
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        if (duration == null && outcome == JobStatus.COMPLETE && decodedSamples > 0) {
            duration = decodedSamples * 1000 / AudioDecoder.SAMPLE_RATE
        }
        val finished = item.copy(status = outcome, progress = finalProgress, text = result.toString(), error = problem,
            language = language, elapsedMillis = elapsed, durationMillis = duration)
        diagnostics.conversion("file", language, outcome, elapsed)
        setItem(finished, save = true)
    }

    private fun setItem(state: QueueItem, save: Boolean) = main.post {
        val index = queue.indexOfFirst { it.id == state.id }
        if (index >= 0) {
            val retained = state.copy(title = queue[index].title)
            queue[index] = retained
            if (state.status == JobStatus.COMPLETE || state.status == JobStatus.PARTIAL) {
                remember(retained, state.status == JobStatus.PARTIAL)
            }
            if (save) persist()
            notifyListeners()
        }
    }

    private fun remember(item: QueueItem, partial: Boolean) {
        if (item.text.isBlank() || item.language == null) return
        val existing = history.indexOfFirst { it.id == item.id }
        val created = if (existing < 0) System.currentTimeMillis() else history[existing].createdAt
        val old = history.getOrNull(existing)
        val recording = recordings.firstOrNull { it.id == item.id }
        val value = Transcript(item.id, old?.title ?: recording?.textTitle ?: item.title, item.text, partial,
            old?.createdAt ?: recording?.createdAt ?: created, item.language,
            recording?.audioTitle ?: item.title, item.elapsedMillis, item.source, item.kind, item.durationMillis)
        if (existing < 0) history.add(0, value) else history[existing] = value
    }

    fun deleteTranscript(id: String) = deleteTranscripts(setOf(id))

    fun deleteTranscripts(ids: Set<String>): Boolean {
        val removed = history.filter { it.id in ids && it.id != live?.id &&
            (currentRun == null || queue.none { item -> item.id == it.id }) }
        if (removed.isEmpty()) return false
        val keys = removed.map(Transcript::id).toSet()
        val related = queue.filter { it.id in keys }
        if (!saveWorkspace(queue.filterNot { it.id in keys }, history - removed.toSet(), recordings)) return false
        (related.map { it.source } + removed.map { it.recordingSource }).toSet().forEach(::releaseSource)
        notifyListeners()
        return true
    }

    internal fun savedRecordings() = recordings.filter { recordingFile(it.source)?.isFile == true }
        .sortedByDescending(SavedRecording::createdAt)

    internal fun deleteRecordings(ids: Set<String>): Boolean {
        if (currentRun != null || live != null || recording != null) return false
        val selected = savedRecordings().filter { it.id in ids }
        if (selected.isEmpty()) return false
        val sources = selected.map(SavedRecording::source).toSet()
        val newQueue = queue.mapNotNull { item ->
            if (item.source !in sources) item
            else if (item.text.isNotBlank()) item.copy(source = null) else null
        }
        val newHistory = history.map { if (it.recordingSource in sources) it.copy(recordingSource = null) else it }
        val moved = mutableListOf<Pair<File, File>>()
        for (source in sources) {
            val original = requireNotNull(recordingFile(source))
            val staged = File(mediaDir, "${original.name}.removed")
            if (staged.exists() || !original.renameTo(staged)) {
                moved.forEach { (file, holding) -> holding.renameTo(file) }
                return false
            }
            moved.add(original to staged)
        }
        if (!saveWorkspace(newQueue, newHistory, recordings - selected.toSet())) {
            moved.forEach { (file, holding) -> holding.renameTo(file) }
            return false
        }
        moved.forEach { (_, holding) -> holding.delete() }
        notifyListeners()
        return true
    }

    private fun recoverRemovedRecordings() {
        val kept = recordings.mapNotNull { recordingFile(it.source)?.name }.toSet()
        mediaDir.listFiles()?.filter { it.extension == "removed" }?.forEach { staged ->
            val name = staged.nameWithoutExtension
            val original = File(mediaDir, name)
            if (name in kept && !original.exists()) staged.renameTo(original)
            else staged.delete()
        }
    }

    internal fun nameRecording(id: String, audioName: String, textName: String): Boolean {
        val old = recordings.firstOrNull { it.id == id } ?: return false
        val audio = audioName.trim().ifBlank { old.audioTitle }
        val title = textName.trim().ifBlank { old.textTitle }
        if (!validName(audio) || !validName(title)) return false
        val next = old.copy(audioTitle = audio, textTitle = title)
        if (!saveWorkspace(queue.map { if (it.id == id) it.copy(title = audio) else it },
                history.map { if (it.id == id) it.copy(title = title, originalTitle = audio) else it },
                recordings.map { if (it.id == id) next else it })) return false
        dismissRecordingName(id)
        notifyListeners()
        return true
    }

    internal fun dismissRecordingName(id: String) {
        if (pendingRecordingName == id) pendingRecordingName = null
    }

    private fun validName(value: String) = value.length <= 100 && value.none(Char::isISOControl)

    fun updateTranscript(id: String, text: String) {
        if (text.isBlank()) return
        val index = history.indexOfFirst { it.id == id }
        if (index < 0) return
        history[index] = history[index].copy(text = text)
        val itemIndex = queue.indexOfFirst { it.id == id && it.status in listOf(JobStatus.COMPLETE, JobStatus.PARTIAL) }
        if (itemIndex >= 0) queue[itemIndex] = queue[itemIndex].copy(text = text)
        persist()
        notifyListeners()
    }

    fun renameTranscript(id: String, title: String): Boolean {
        val index = history.indexOfFirst { it.id == id }
        val value = title.trim()
        if (index < 0 || !validName(value)) return false
        val saved = history[index]
        val titleValue = value.ifBlank { saved.originalTitle }
        if (!saveWorkspace(queue, history.map { if (it.id == id) it.copy(title = titleValue) else it },
                recordings.map { if (it.id == id) it.copy(textTitle = titleValue) else it })) return false
        notifyListeners()
        return true
    }

    // IME sessions share the recognizer and microphone, but have no file or history entry.
    internal fun dictate(capture: LiveCapture, update: (String) -> Unit, done: (LiveCapture.Result) -> Unit): Boolean {
        if (recording != null || live != null || dictation != null || currentRun != null ||
            download != null || !model.ready(language)) return false
        dictation = capture
        val target = language
        recognition.execute {
            val result = try {
                capture.run(context, model, target) { text -> main.post { update(text) } }
            } catch (_: Exception) {
                LiveCapture.Result("", 0, true)
            } catch (_: LinkageError) {
                LiveCapture.Result("", 0, true)
            }
            main.post {
                dictation = null
                done(result)
            }
        }
        return true
    }

    fun startLive() = startLive { id, file -> LiveCapture(id, file) }

    internal fun startLive(makeCapture: (String, File) -> LiveCapture) {
        if (dictation != null || recording != null || live != null || currentRun != null || download != null || !model.ready(language)) return
        val target = language
        val id = UUID.randomUUID().toString()
        if (!mediaDir.isDirectory && !mediaDir.mkdirs()) {
            error = "ساخت پوشهٔ ضبط ممکن نبود."
            notifyListeners()
            return
        }
        val capture = makeCapture(id, File(mediaDir, "$id.wav"))
        val created = System.currentTimeMillis()
        val title = defaultRecordingName(InputKind.LIVE, created)
        fun saveResult(text: String, partial: Boolean, elapsed: Long?, source: Uri?, duration: Long? = null) {
            val entry = Transcript(id, title, text, partial, created, target, elapsedMillis = elapsed,
                recordingSource = source, kind = InputKind.LIVE, durationMillis = duration)
            val existing = history.indexOfFirst { it.id == id }
            if (existing < 0) history.add(0, entry) else history[existing] = entry
            persist()
        }
        live = capture
        nameLiveResult = false
        lastLiveId = null
        liveStatus = LiveStatus(id)
        error = null
        notifyListeners()
        recognition.execute {
            val began = SystemClock.elapsedRealtime()
            val result = capture.run(context, model, target) { text ->
                main.post {
                    if (live === capture && text.isNotBlank() && liveStatus?.text != text) {
                        liveStatus = liveStatus?.copy(text = text)
                        if (capture.action == LiveCapture.Action.SAVE && history.none { it.id == id }) {
                            saveResult(text, partial = true, elapsed = null, source = null)
                        }
                        notifyListeners()
                    }
                }
            }
            val elapsed = SystemClock.elapsedRealtime() - began
            main.post {
                val cancelled = capture.action == LiveCapture.Action.CANCEL
                if (!cancelled && result.samples > 0) {
                    val source = Uri.fromFile(requireNotNull(capture.file))
                    val duration = result.samples.toLong() * 1000 / AudioDecoder.SAMPLE_RATE
                    recordings.add(0, SavedRecording(id, source, InputKind.LIVE, title, title, created, duration))
                    if (nameLiveResult) pendingRecordingName = id
                    val text = result.text.ifBlank { liveStatus?.text.orEmpty() }
                    if (text.isBlank()) {
                        queue.add(0, QueueItem(id, title, JobStatus.WAITING, source = source,
                            kind = InputKind.LIVE, durationMillis = duration))
                        error = "متنی از این ضبط به دست نیامد. صدا در صف تبدیل ذخیره شد."
                        persist()
                    } else {
                        saveResult(text, result.interrupted || result.text.isBlank(), elapsed, source, duration)
                        lastLiveId = id
                    }
                } else {
                    capture.file?.delete()
                    if (!cancelled) {
                        error = if (result.interrupted) "صدایی ثبت نشد. دسترسی میکروفون و آماده‌بودن مدل را بررسی کنید."
                            else "پیش از اتمام، صدایی ثبت نشد."
                    }
                }
                diagnostics.conversion("live", target, when {
                    cancelled -> JobStatus.WAITING
                    result.interrupted -> JobStatus.PARTIAL
                    else -> JobStatus.COMPLETE
                }, elapsed)
                live = null
                liveStatus = null
                notifyListeners()
            }
        }
    }

    fun pauseLive() {
        val capture = live ?: return
        val paused = when (capture.action) {
            LiveCapture.Action.RECORD -> true
            LiveCapture.Action.PAUSE -> false
            else -> return
        }
        capture.action = if (paused) LiveCapture.Action.PAUSE else LiveCapture.Action.RECORD
        liveStatus = liveStatus?.copy(paused = paused)
        notifyListeners()
    }

    fun finishLive(save: Boolean, askForNames: Boolean = false) {
        val capture = live ?: return
        if (liveStatus?.finishing == true) return
        nameLiveResult = save && askForNames
        capture.action = if (save) LiveCapture.Action.SAVE else LiveCapture.Action.CANCEL
        liveStatus = liveStatus?.copy(finishing = true)
        val visible = liveStatus?.text.orEmpty()
        if (save && visible.isNotBlank() && history.none { it.id == capture.id }) {
            val now = System.currentTimeMillis()
            val title = defaultRecordingName(InputKind.LIVE, now)
            history.add(0, Transcript(capture.id, title, visible, true, now, language, kind = InputKind.LIVE))
            persist()
        }
        notifyListeners()
    }

    fun clearError() {
        if (error == null) return
        error = null
        notifyListeners()
    }

    fun startRecording() {
        if (dictation != null || recording != null || currentRun != null || live != null || download != null) return
        var pending: MediaRecorder? = null
        var path: File? = null
        error = null
        try {
            ensureMediaDirectory()
            val id = UUID.randomUUID().toString()
            val file = File(mediaDir, "$id.m4a")
            path = file
            @Suppress("DEPRECATION")
            val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
            pending = recorder
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioChannels(1)
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setAudioSamplingRate(44_100)
            recorder.setOutputFile(file.path)
            recorder.setOnErrorListener { _, _, _ ->
                main.post {
                    if (recording?.id == id) {
                        stopRecording(keep = true, transcribe = false)
                        error = "ضبط میکروفون قطع شد."
                        notifyListeners()
                    }
                }
            }
            recorder.prepare()
            recorder.start()
            recording = Recording(id, file, recorder, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        } catch (failure: Exception) {
            Log.w(TAG, "Microphone could not start", failure)
            pending?.release()
            path?.delete()
            error = "میکروفون در دسترس نیست. اجازهٔ دسترسی را بررسی کنید."
        }
        notifyListeners()
    }

    fun stopRecording(keep: Boolean, transcribe: Boolean = true, askForNames: Boolean = false) {
        val capture = recording ?: return
        recording = null
        var successful = false
        try {
            capture.recorder.stop()
            successful = capture.file.length() > 0L
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Recording ended before media was available", failure)
        } finally {
            capture.recorder.release()
        }
        if (keep && successful) {
            val duration = (SystemClock.elapsedRealtime() - capture.began).coerceAtLeast(0)
            val title = defaultRecordingName(InputKind.MICROPHONE, capture.createdAt)
            val source = Uri.fromFile(capture.file)
            recordings.add(0, SavedRecording(capture.id, source, InputKind.MICROPHONE, title, title, capture.createdAt, duration))
            queue.add(0, QueueItem(capture.id, title, JobStatus.WAITING, source = source,
                kind = InputKind.MICROPHONE, durationMillis = duration))
            if (askForNames) pendingRecordingName = capture.id
            persist()
        } else {
            capture.file.delete()
            if (keep) error = "زمان ضبط خیلی کوتاه بود یا صدایی ذخیره نشد."
        }
        notifyListeners()
        if (keep && successful && transcribe && !askForNames) start()
    }

    internal fun microphoneLevel(): Int = runCatching { recording?.recorder?.maxAmplitude ?: 0 }.getOrDefault(0)

    private fun defaultRecordingName(kind: InputKind, time: Long) = "${kind.label} " +
        java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", java.util.Locale.ROOT).format(java.util.Date(time))

    private fun recordingFile(uri: Uri): File? = uri.path?.let(::File)?.takeIf {
        uri.scheme == "file" && it.parentFile == mediaDir
    }

    private fun ensureMediaDirectory() {
        if (!mediaDir.isDirectory && !mediaDir.mkdirs()) throw IOException("Could not create media directory")
    }

    private fun releaseSource(uri: Uri?) {
        if (uri == null || queue.any { it.source == uri } || history.any { it.recordingSource == uri } ||
            recordings.any { it.source == uri }) return
        when (uri.scheme) {
            "content" -> try {
                context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) { /* Temporary grants belong to Android. */ }
            "file" -> uri.path?.let { File(it).takeIf { file -> file.parentFile == mediaDir }?.delete() }
        }
    }

    private fun persist() = writeWorkspace(queue, history, recordings)

    private fun writeWorkspace(items: List<QueueItem>, entries: List<Transcript>, audio: List<SavedRecording>): Boolean {
        return try {
            storage.write(WorkspaceStorage.Saved(items, entries, language, audio))
            true
        } catch (failure: Exception) {
            Log.w(TAG, "Could not save workspace", failure)
            error = "ذخیرهٔ تغییرات ممکن نبود. فضای آزاد دستگاه را بررسی کنید."
            false
        }
    }

    private fun saveWorkspace(items: List<QueueItem>, entries: List<Transcript>, audio: List<SavedRecording>): Boolean {
        if (!writeWorkspace(items, entries, audio)) return false
        if (items !== queue) {
            queue.clear()
            queue.addAll(items)
        }
        if (entries !== history) {
            history.clear()
            history.addAll(entries)
        }
        if (audio !== recordings) {
            recordings.clear()
            recordings.addAll(audio)
        }
        return true
    }

    private fun notifyListeners() {
        callbacks.toList().forEach { it() }
    }

    private data class Recording(val id: String, val file: File, val recorder: MediaRecorder, val createdAt: Long, val began: Long)

    companion object {
        private const val TAG = "AvaNevis"
        @Volatile private var instance: AppStore? = null

        fun get(context: Context): AppStore = instance ?: synchronized(this) {
            instance ?: AppStore(context.applicationContext).also { instance = it }
        }

        private fun safeTitle(title: String?) = title?.replace(Regex("[\\p{Cntrl}]+"), " ")?.trim()?.take(240)
            ?.takeIf { it.isNotEmpty() }

        private fun progress(samples: Long, expectedMicros: Long?): Int {
            val position = samples * 1_000_000L / AudioDecoder.SAMPLE_RATE
            return if (expectedMicros == null) 0 else (position * 100 / expectedMicros).coerceIn(0L, 99L).toInt()
        }

    }
}
