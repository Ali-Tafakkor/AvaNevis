package org.avanevis.mobile

import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class JobStatus { IMPORTING, WAITING, PROCESSING, COMPLETE, PARTIAL, FAILED }

enum class InputKind(val label: String) {
    FILE("انتخاب فایل"), MICROPHONE("ضبط صدا"), LIVE("تبدیل در لحظه"), SYSTEM("ضبط صدای سیستم"),
    KEYBOARD("تایپ صوتی کیبورد")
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
    val separateSpeakers: Boolean? = null,
) {
    val supportsSpeakerSeparation get() = kind == InputKind.FILE || kind == InputKind.MICROPHONE
}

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
    val conversation: Conversation? = null,
    val modelLabel: String = "آوا",
    val speakerElapsedMillis: Long? = null,
)

data class ModelStatus(val ready: Boolean, val downloading: Boolean, val progress: Int, val error: String?)
data class SpeakerStatus(val ready: Boolean, val enabled: Boolean, val installing: Int?, val error: String?)
data class SpeakerProgress(val id: String, val label: String, val percent: Int)

data class AppSnapshot(
    val queue: List<QueueItem>,
    val history: List<Transcript>,
    val language: Language,
    val model: ModelStatus,
    val active: Boolean,
    val error: String?,
    val recording: Boolean,
    val dictating: Boolean,
    val live: LiveStatus?,
    val liveResult: Transcript?,
    val speakers: SpeakerStatus,
    val speakerProgress: SpeakerProgress?,
    val dictationId: String? = null,
    val speechModel: SpeechModel = SpeechModel.AVA,
    val recordingPaused: Boolean = false,
)

data class LiveStatus(
    val id: String,
    val text: String = "",
    val paused: Boolean = false,
    val finishing: Boolean = false,
    val kind: InputKind = InputKind.LIVE,
    val systemAudio: SystemAudioStatus? = null,
    val canDisableMicrophone: Boolean = false,
)

class AppStore private constructor(private val context: Context) {
    private val callbacks = linkedSetOf<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val recognition = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
    }
    private val keyboardModel = KeyboardModelCache(recognition)
    private val imports = Executors.newSingleThreadExecutor()
    // All writes share this FIFO. A later delete, rename or import cannot be overwritten by
    // an older keyboard checkpoint. Only explicit transactional changes wait for the result.
    private val workspaceWrites = Executors.newSingleThreadExecutor()
    private val finishingArchives = mutableSetOf<String>()
    private val model = AvaModel(context)
    private val speakerModels = SpeakerModels(context)
    private val speakerSettings = context.getSharedPreferences("speaker-settings", Context.MODE_PRIVATE)
    private var speakerInstall: AtomicBoolean? = null
    private var speakerInstallProgress: Int? = null
    private var speakerError: String? = null
    private var speakerProgress: SpeakerProgress? = null
    private var speakerCancel: AtomicBoolean? = null
    private val decoder = AudioDecoder(context)
    private val storage = WorkspaceStorage(context)
    private val queue: MutableList<QueueItem>
    private val history: MutableList<Transcript>
    private val recordings: MutableList<SavedRecording>
    private val mediaDir = File(context.noBackupFilesDir, "media")
    private val pendingImports = mutableMapOf<String, AtomicBoolean>()
    private var language: Language
    private var error: String? = null
    private var modelError: String? = null
    private var download: AtomicBoolean? = null
    private var downloadProgress = 0
    private var currentRun: AtomicBoolean? = null
    private var recording: Recording? = null
    private var dictation: LiveCapture? = null
    private var live: LiveCapture? = null
    private var liveStatus: LiveStatus? = null
    private var systemAudioSession: SystemAudioSession? = null
    private var liveInterrupted = false
    private var nameLiveResult = false
    private var lastLiveId: String? = null
    internal var pendingRecordingName: String? = null
        private set
    internal val diagnostics = MobileDiagnostics(context)

    init {
        val saved = storage.read()
        queue = saved.queue.toMutableList()
        history = saved.history.toMutableList()
        recordings = saved.recordings.toMutableList()
        language = saved.language.takeIf { model.selected.supports(it) } ?: Language.PERSIAN
        if (storage.unreadable) {
            error = "تاریخچه کامل خوانده نشد. فایل قبلی در فضای خصوصی برنامه حفظ شده است."
        } else recoverRemovedRecordings()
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
        // Snapshot names before publishing the singleton. The worker must not delete
        // a new decoder or diarization file created while cleanup is running.
        val abandoned = interruptedFiles(context.cacheDir)
        imports.execute {
            mediaDir.listFiles()?.filter { it.extension == "pending" }?.forEach { it.delete() }
            abandoned.forEach { it.delete() }
            AudioExport.removeExpired(context)
        }
    }

    fun snapshot() = AppSnapshot(
        queue.toList(), history.filterNot { it.id in finishingArchives }, language,
        ModelStatus(model.ready(language), download != null, downloadProgress, modelError),
        currentRun != null, error, recording != null, dictation != null, liveStatus,
        lastLiveId?.let { id -> history.firstOrNull { it.id == id } },
        SpeakerStatus(speakerModels.ready(), speakerSettings.getBoolean("enabled", false), speakerInstallProgress, speakerError),
        speakerProgress, dictation?.id, model.selected, recording?.clock?.paused == true,
    )

    fun addListener(listener: () -> Unit): () -> Unit {
        callbacks += listener
        return { callbacks -= listener }
    }

    fun enableSpeakers(enabled: Boolean) {
        speakerSettings.edit().putBoolean("enabled", enabled).apply()
        notifyListeners()
    }

    fun setFileSpeakerSeparation(id: String, enabled: Boolean): Boolean {
        if (currentRun != null || language != Language.PERSIAN || !speakerModels.ready()) return false
        val item = queue.firstOrNull { it.id == id } ?: return false
        if (item.status != JobStatus.WAITING || !item.supportsSpeakerSeparation) return false
        val updated = queue.map { if (it.id == id) it.copy(separateSpeakers = enabled) else it }
        if (!saveWorkspace(updated, history, recordings)) return false
        notifyListeners()
        return true
    }

    fun installSpeakers(uri: Uri? = null) {
        if (speakerInstall != null || download != null || currentRun != null || live != null ||
            recording != null || dictation != null || speakerModels.ready()) return
        val stopped = AtomicBoolean()
        speakerInstall = stopped
        speakerInstallProgress = 0
        speakerError = null
        notifyListeners()
        recognition.execute {
            keyboardModel.clear()
            val status = try {
                speakerModels.install(uri, stopped::get) { percent ->
                    main.post {
                        speakerInstallProgress = percent
                        notifyListeners()
                    }
                }
                "completed"
            } catch (_: CancellationException) {
                "cancelled"
            } catch (failure: Exception) {
                Log.w(TAG, "Speaker model install failed", failure)
                "failed"
            } catch (failure: LinkageError) {
                Log.w(TAG, "Speaker runtime unavailable", failure)
                "failed"
            } catch (failure: OutOfMemoryError) {
                Log.w(TAG, "Speaker model install exceeded memory", failure)
                "failed"
            }
            main.post {
                speakerInstall = null
                speakerInstallProgress = null
                speakerError = if (status == "failed") "آماده‌سازی مدل تفکیک انجام نشد. بسته، اتصال و فضای آزاد را بررسی کنید." else null
                diagnostics.event("model_setup", status, "verify", if (uri == null) "github" else "upload")
                notifyListeners()
            }
        }
    }

    fun cancelSpeakerInstall() { speakerInstall?.set(true) }
    fun cancelSpeakerStage() { speakerCancel?.set(true) }

    fun setSpeechModel(value: SpeechModel) {
        if (model.selected == value || currentRun != null || download != null || live != null ||
            recording != null || dictation != null || speakerInstall != null) return
        model.selected = value
        discardIdleModel()
        if (!value.supports(language)) language = Language.PERSIAN
        modelError = null
        downloadProgress = 0
        persist()
        notifyListeners()
    }

    fun setLanguage(value: Language) {
        if (!model.selected.supports(value) || value == language || currentRun != null || download != null || live != null ||
            recording != null || dictation != null) return
        language = value
        modelError = null
        downloadProgress = 0
        persist()
        notifyListeners()
    }

    fun downloadModel(packageUri: Uri? = null) {
        if (download != null || speakerInstall != null || currentRun != null || live != null || recording != null || dictation != null ||
            (packageUri == null && model.ready(language))) return
        val target = language
        val stopped = AtomicBoolean()
        download = stopped
        downloadProgress = 0
        modelError = null
        notifyListeners()
        recognition.execute {
            keyboardModel.clear()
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
                "موتور تبدیل روی این دستگاه در دسترس نیست."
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
        // Keep the order supplied by a multi-file picker, ahead of the existing queue.
        for ((position, uri) in incoming.withIndex()) {
            val persisted = try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (_: SecurityException) { false }
            val item = QueueItem(UUID.randomUUID().toString(), "فایل رسانه‌ای", JobStatus.IMPORTING, source = uri.takeIf { persisted })
            val cancelled = AtomicBoolean()
            queue.add(position, item)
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
        val to = queue.waitingNeighbor(from, offset) ?: return
        val reordered = queue.toMutableList()
        java.util.Collections.swap(reordered, from, to)
        saveWorkspace(reordered, history, recordings)
        notifyListeners()
    }

    fun remove(id: String) {
        if (currentRun != null) return
        val index = queue.indexOfFirst { it.id == id }
        if (index < 0) return
        val removed = queue[index]
        if (saveWorkspace(queue.filterNot { it.id == id }, history, recordings)) {
            pendingImports.remove(id)?.set(true)
            releaseSource(removed.source)
        }
        notifyListeners()
    }

    fun clearQueue() {
        if (currentRun != null) return
        val sources = queue.mapNotNull { it.source }.toSet()
        if (saveWorkspace(emptyList(), history, recordings)) {
            pendingImports.values.forEach { it.set(true) }
            pendingImports.clear()
            sources.forEach(::releaseSource)
        }
        notifyListeners()
    }

    fun retry(id: String) {
        if (currentRun != null) return
        val index = queue.indexOfFirst { it.id == id }
        if (index < 0) return
        val item = queue[index]
        if (item.source == null || item.status !in listOf(JobStatus.FAILED, JobStatus.PARTIAL, JobStatus.COMPLETE)) return
        val next = queue.toMutableList()
        // A saved partial may have been renamed or edited. It owns its history ID permanently.
        val nextId = if (history.any { it.id == item.id }) UUID.randomUUID().toString() else item.id
        next[index] = item.copy(id = nextId, status = JobStatus.WAITING, progress = 0, text = "",
            error = null, language = null, elapsedMillis = null)
        saveWorkspace(next, history, recordings)
        notifyListeners()
    }

    fun start(recordingId: String? = null) {
        if (live != null || dictation != null) return
        if (currentRun != null || recording != null || download != null || speakerInstall != null) return
        if (recordingId == null && queue.any { it.status == JobStatus.IMPORTING }) return
        val work = queue.filter { it.status == JobStatus.WAITING && it.source != null &&
            (recordingId == null || it.id == recordingId) }
        if (work.isEmpty()) return
        if (!model.ready(language)) {
            error = "ابتدا بستهٔ مدل ${model.selected.label} را دریافت کنید."
            notifyListeners()
            return
        }
        val selected = language
        val speakersAvailable = selected == Language.PERSIAN && speakerModels.ready()
        val defaultSeparation = speakerSettings.getBoolean("enabled", false)
        val stopped = AtomicBoolean()
        currentRun = stopped
        error = null
        ProcessingService.start(context)
        notifyListeners()
        recognition.execute {
            keyboardModel.clear()
            runQueue(work, selected, speakersAvailable, defaultSeparation, stopped)
        }
    }

    fun cancel() {
        currentRun?.set(true)
    }

    internal val captureId get() = recording?.id ?: live?.id

    internal fun reportCaptureFailure(systemAudio: Boolean = false, reason: String = "capture_error") {
        if (systemAudio) diagnostics.event("system_audio", "failed", "startup", error = reason)
        error = if (systemAudio) "ضبط صدای سیستم شروع نشد. اجازهٔ اندروید را دوباره تأیید کنید و پس از پایان کار جاری تلاش کنید."
            else "ضبط شروع نشد. دسترسی میکروفون را بررسی کنید و پس از پایان کار جاری دوباره تلاش کنید."
        notifyListeners()
    }

    internal fun reportBackgroundFailure() {
        error = "تبدیل در برنامه ادامه دارد. برای تکمیل تبدیل، آوانویس را باز نگه دارید."
        notifyListeners()
    }

    private fun runQueue(items: List<QueueItem>, language: Language, speakersAvailable: Boolean,
                         defaultSeparation: Boolean, stopped: AtomicBoolean) {
        try {
            for (item in items) {
                if (stopped.get()) break
                val separate = speakersAvailable && item.supportsSpeakerSeparation &&
                    (item.separateSpeakers ?: defaultSeparation)
                runItem(item, language, separate, stopped)
            }
        } finally {
            main.post {
                currentRun = null
                notifyListeners()
            }
        }
    }

    private fun runItem(item: QueueItem, language: Language, separate: Boolean, stopped: AtomicBoolean) {
        val staging = if (separate) runCatching { File.createTempFile("speaker-audio-", ".pcm", context.cacheDir) }.getOrNull() else null
        try {
            transcribe(item, language, separate, staging, stopped)
        } finally {
            staging?.delete()
        }
    }

    private fun transcribe(item: QueueItem, language: Language, separate: Boolean, staging: File?, stopped: AtomicBoolean) {
        val started = SystemClock.elapsedRealtime()
        val result = StringBuilder()
        var pcmReady = staging != null
        val words = mutableListOf<TimedWord>()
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
                    if (pcmReady) pcmReady = runCatching {
                        val file = requireNotNull(staging)
                        val bytes = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                        bytes.asFloatBuffer().put(pcm)
                        FileOutputStream(file, true).use { it.write(bytes.array()) }
                    }.isSuccess
                    val beam = InferenceProfile.select(context).beam.coerceAtMost(profile.beam)
                    val session = NativeAva.start(engine, pcm, language.code, beam)
                    try {
                        while (true) {
                            checkCancelled(stopped::get)
                            val segment = NativeAva.next(session) ?: break
                            val segmentWords = JSONArray(segment)
                            LiveWords.appendWords(result, segmentWords)
                            if (pcmReady) appendTimedWords(words, segmentWords, processed, pcm.size)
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
                is AvaModel.LoadException -> "مدل ${model.selected.label} باز نشد. دوباره بستهٔ مدل را آماده کنید."
                else -> "خواندن فایل یا تبدیل صدا کامل نشد. دسترسی فایل و قالب آن را بررسی کنید."
            }
        } catch (failure: UnsatisfiedLinkError) {
            Log.w(TAG, "Native model runtime is unavailable", failure)
            outcome = JobStatus.FAILED
            problem = "موتور تبدیل روی این دستگاه در دسترس نیست."
        }
        val noTranscript = outcome == JobStatus.COMPLETE && result.isBlank()
        if (noTranscript) {
            outcome = JobStatus.FAILED
            problem = "گفتاری تشخیص داده نشد. صدا و زبان تبدیل را بررسی کنید و دوباره تلاش کنید."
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
        diagnostics.conversion("file", language, outcome, elapsed,
            phase = if (noTranscript) "transcribe" else null,
            error = if (noTranscript) "no_transcript" else null)
        setItem(finished, save = true)
        if (separate && outcome == JobStatus.COMPLETE && result.isNotBlank()) {
            separateSpeakers(item.id, staging?.takeIf { pcmReady }, words, stopped)
        }
    }

    private fun appendTimedWords(output: MutableList<TimedWord>, segment: JSONArray, processed: Long, samples: Int) {
        val offset = processed / 16000.0
        val duration = samples / 16000.0
        for (index in 0 until segment.length()) {
            val word = segment.getJSONObject(index)
            val text = word.optString("text").trim()
            if (text.isEmpty()) continue
            val start = maxOf(output.lastOrNull()?.start ?: offset, offset + word.optDouble("start", 0.0).coerceIn(0.0, duration))
            val end = maxOf(start, offset + word.optDouble("end", 0.0).coerceIn(0.0, duration))
            output.add(TimedWord(start, end, text, word.optBoolean("join") || text.first() in ".,!?:;؟،؛…»٪"))
        }
    }

    private fun separateSpeakers(id: String, pcm: File?, words: List<TimedWord>, stopped: AtomicBoolean) {
        val started = SystemClock.elapsedRealtime()
        val skip = AtomicBoolean()
        val cancelled = { stopped.get() || skip.get() }
        fun report(label: String, percent: Int) = main.post {
            speakerCancel = skip
            speakerProgress = SpeakerProgress(id, label, percent)
            notifyListeners()
        }
        report("آماده‌سازی تفکیک گویندگان", 0)
        val conversation = try {
            checkCancelled(cancelled)
            check(pcm != null && words.isNotEmpty())
            SpeakerEngine(speakerModels.model(), speakerModels.embedding(), InferenceProfile.select(context).threads, cancelled)
                .analyze(pcm, words, ::report)
        } catch (_: CancellationException) {
            null
        } catch (failure: Exception) {
            Log.w(TAG, "Speaker diarization failed", failure)
            null
        } catch (failure: LinkageError) {
            Log.w(TAG, "Speaker runtime failed", failure)
            null
        } catch (failure: OutOfMemoryError) {
            Log.w(TAG, "Speaker diarization exceeded memory", failure)
            null
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        main.post {
            val saved = conversation != null && !cancelled() && updateConversation(id, elapsed) { conversation }
            val status = if (saved) "completed" else if (cancelled()) "cancelled" else "failed"
            speakerProgress = null
            speakerCancel = null
            if (status == "failed") error = "تفکیک گویندگان کامل نشد. متن ساده در تاریخچه ذخیره شده است."
            diagnostics.event("app", status, "finish")
            notifyListeners()
        }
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
        val value = Transcript(item.id, old?.title ?: recording?.textTitle ?: ResultNames.stem(item.title).ifBlank { item.title }, item.text, partial,
            old?.createdAt ?: recording?.createdAt ?: created, item.language,
            recording?.audioTitle ?: item.title, item.elapsedMillis, item.source, item.kind, item.durationMillis,
            old?.conversation, model.selected.label, old?.speakerElapsedMillis)
        if (existing < 0) history.add(0, value) else history[existing] = value
    }

    fun deleteTranscript(id: String) = deleteTranscripts(setOf(id))

    fun deleteTranscripts(ids: Set<String>): Boolean {
        val removed = history.filter { it.id in ids && it.id != live?.id && it.id != dictation?.id && it.id !in finishingArchives &&
            (currentRun == null || queue.none { item -> item.id == it.id }) }
        if (removed.isEmpty()) return false
        val keys = removed.map(Transcript::id).toSet()
        val related = queue.filter { it.id in keys }
        if (!saveWorkspace(queue.filterNot { it.id in keys }, history - removed.toSet(), recordings)) return false
        if (pendingSpeech?.id in keys) forgetPending()
        (related.map { it.source } + removed.map { it.recordingSource }).toSet().forEach(::releaseSource)
        notifyListeners()
        return true
    }

    internal fun savedRecordings() = recordings.filter { it.id != dictation?.id && it.id !in finishingArchives &&
        recordingFile(it.source)?.isFile == true }
        .sortedByDescending(SavedRecording::createdAt)

    internal fun recordingBytes(recording: SavedRecording): Long? =
        recordingFile(recording.source)?.takeIf(File::isFile)?.length()

    internal fun deleteRecordings(ids: Set<String>): Boolean {
        if (currentRun != null || live != null || recording != null || dictation != null) return false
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
        val audio = ResultNames.stem(audioName.trim()).trim().ifBlank { old.audioTitle }
        val title = ResultNames.stem(textName.trim()).trim().ifBlank { old.textTitle }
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

    fun updateTranscript(id: String, text: String): Boolean {
        if (text.isBlank() || history.none { it.id == id } || id == dictation?.id || id in finishingArchives) return false
        val nextQueue = queue.map { item ->
            if (item.id == id && (item.status == JobStatus.COMPLETE || item.status == JobStatus.PARTIAL))
                item.copy(text = text) else item
        }
        val nextHistory = history.map { if (it.id == id) it.copy(text = text) else it }
        if (!saveWorkspace(nextQueue, nextHistory, recordings)) return false
        notifyListeners()
        return true
    }

    fun updateConversation(id: String, speakerElapsedMillis: Long? = null,
                           change: (Conversation?) -> Conversation?): Boolean {
        val record = history.firstOrNull { it.id == id } ?: return false
        val updated = change(record.conversation) ?: return false
        val next = record.copy(conversation = updated,
            speakerElapsedMillis = speakerElapsedMillis ?: record.speakerElapsedMillis)
        if (!saveWorkspace(queue, history.map { if (it.id == id) next else it }, recordings)) return false
        notifyListeners()
        return true
    }

    fun renameTranscript(id: String, title: String, audioName: String? = null): Boolean {
        val index = history.indexOfFirst { it.id == id }
        if (index < 0 || id in finishingArchives || id == dictation?.id) return false
        val saved = history[index]
        val original = audioName?.let { ResultNames.stem(it.trim()).trim() }?.takeIf { it.isNotBlank() } ?: saved.originalTitle
        val titleValue = ResultNames.stem(title.trim()).trim().ifBlank { ResultNames.stem(original).ifBlank { saved.title } }
        if (original != saved.originalTitle && original != ResultNames.stem(saved.originalTitle) && !validName(original)) return false
        if (titleValue != ResultNames.stem(saved.title) && !validName(titleValue)) return false
        // Only display labels change, never the source URI or the external file.
        val items = if (audioName == null) queue else queue.map { if (it.id == id) it.copy(title = original) else it }
        if (!saveWorkspace(items, history.map { if (it.id == id) it.copy(title = titleValue, originalTitle = original) else it },
                recordings.map { if (it.id == id) it.copy(textTitle = titleValue,
                    audioTitle = if (audioName == null) it.audioTitle else original) else it })) return false
        notifyListeners()
        return true
    }

    internal val keyboardCapture get() = dictation?.takeIf { it.keyboard != null }
    internal data class PendingSpeech(val id: String, val owner: String, val text: String, val until: Long, val full: Boolean)
    internal fun pendingIsFull() = pendingSpeech?.full == true
    private var pendingSpeech: PendingSpeech? = null
    internal fun pendingFor(owner: String): String? {
        val pending = pendingSpeech ?: return null
        if (SystemClock.elapsedRealtime() > pending.until) pendingSpeech = null
        return pendingSpeech?.takeIf { it.owner == owner }?.text
    }
    internal fun forgetPending() { pendingSpeech = null }

    internal fun finishKeyboard(job: LiveCapture, partial: Boolean = false) {
        if (job !== dictation || job.action == LiveCapture.Action.CANCEL) return
        job.keyboard?.leftEarly = partial
        job.action = LiveCapture.Action.SAVE
    }

    // Archive only model output, never the surrounding text, selection, or manual keystrokes.
    private fun checkpointKeyboard(job: LiveCapture, target: Language, partial: Boolean,
                                   modelName: String = model.selected.label) {
        val session = job.keyboard?.takeIf { it.archive } ?: return
        if (job.action == LiveCapture.Action.CANCEL) {
            val staged = File(mediaDir, "${session.file.name}.removed")
            val exists = session.file.isFile
            val moved = !exists || (!staged.exists() && session.file.renameTo(staged))
            if (moved && saveWorkspace(queue, history.filterNot { it.id == job.id },
                    recordings.filterNot { it.id == job.id })) {
                if (exists && !staged.delete()) error = "پاک‌سازی فایل صدا با باز شدن بعدی برنامه تکرار می‌شود."
            } else {
                if (moved && exists) staged.renameTo(session.file)
                if (session.file.isFile && recordings.none { it.id == job.id }) {
                    recordings.add(0, SavedRecording(job.id, Uri.fromFile(session.file), InputKind.KEYBOARD,
                        session.title, session.title, session.created, session.savedFrames * 1000 / AudioDecoder.SAMPLE_RATE))
                    persist()
                }
                error = "حذف کامل انجام نشد. در تاریخچه دوباره تلاش کنید."
                android.widget.Toast.makeText(context, tr(error.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        val frames = session.savedFrames
        if (frames == 0L && session.text.isBlank()) return
        val duration = frames * 1000 / AudioDecoder.SAMPLE_RATE
        val uri = if (frames > 0) Uri.fromFile(session.file) else null
        val now = SystemClock.elapsedRealtime()
        if (uri != null) {
            val savedAudio = SavedRecording(job.id, uri, InputKind.KEYBOARD, session.title, session.title,
                session.created, duration)
            val index = recordings.indexOfFirst { it.id == job.id }
            if (index < 0) recordings.add(0, savedAudio) else recordings[index] = savedAudio
        }
        if (session.text.isNotBlank()) {
            val entry = Transcript(job.id, session.title, session.text, partial, session.created, target,
                elapsedMillis = now - session.began, recordingSource = uri, kind = InputKind.KEYBOARD,
                durationMillis = duration, modelLabel = modelName)
            val index = history.indexOfFirst { it.id == job.id }
            if (index < 0) history.add(0, entry) else history[index] = entry
        }
        session.lastCheckpoint = now
        val snapshot = WorkspaceStorage.Saved(queue.toList(), history.toList(), language, recordings.toList())
        workspaceWrites.execute {
            try {
                storage.write(snapshot)
            } catch (failure: Exception) {
                Log.w(TAG, "Could not save keyboard checkpoint", failure)
                main.post {
                    error = "ذخیرهٔ تغییرات ممکن نبود. فضای آزاد دستگاه را بررسی کنید."
                    notifyListeners()
                }
            }
        }
    }

    // Recognition may finish before a slow disk. Keep unfinished rows out of operations
    // until the final WAV header is written, while allowing another dictation immediately.
    private fun publishArchive(job: LiveCapture, target: Language, partial: Boolean) {
        val session = job.keyboard?.takeIf { it.archive } ?: return
        val modelName = model.selected.label
        fun publish() {
            finishingArchives.remove(job.id)
            checkpointKeyboard(job, target, partial, modelName)
            if (session.archiveFailed && job.action != LiveCapture.Action.CANCEL) {
                android.widget.Toast.makeText(context,
                    tr("ذخیرهٔ صدای کیبورد کامل نشد. فضای آزاد دستگاه را بررسی کنید."),
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        if (session.archiveFinished.isDone) publish()
        else {
            finishingArchives.add(job.id)
            session.archiveFinished.thenRun { main.post { publish(); notifyListeners() } }
        }
    }

    internal fun pauseKeyboard(job: LiveCapture) {
        if (dictation !== job) return
        when (job.action) {
            LiveCapture.Action.PAUSE -> job.action = LiveCapture.Action.RECORD
            LiveCapture.Action.RECORD -> job.action = LiveCapture.Action.PAUSE
            else -> Unit
        }
    }

    internal fun discardIdleModel() = recognition.execute { keyboardModel.clear() }

    internal fun dictate(capture: LiveCapture, update: (String) -> Unit, done: (LiveCapture.Result) -> Unit,
        target: Language = language): Boolean {
        if (recording != null || live != null || dictation != null || currentRun != null ||
            download != null || speakerInstall != null || !model.ready(target)) return false
        dictation = capture
        pendingSpeech = null
        capture.keyboard?.takeIf { it.archive }?.let { session ->
            session.onAudioReady = { paused ->
                main.post {
                    if (dictation === capture && capture.action != LiveCapture.Action.CANCEL &&
                        (paused || recordings.none { it.id == capture.id })) {
                        checkpointKeyboard(capture, target, true)
                        if (paused) notifyListeners()
                    }
                }
            }
        }
        capture.beginDictation(context)
        recognition.execute {
            val result = try {
                capture.run(context, model, target, keyboardModel) { text -> main.post {
                    if (dictation === capture && capture.action != LiveCapture.Action.CANCEL) {
                        capture.keyboard?.let { session ->
                            val first = session.text.isEmpty() && text.isNotBlank()
                            if (text.isNotBlank()) session.text = text
                            if (session.archive && (first || SystemClock.elapsedRealtime() - session.lastCheckpoint >= 5_000)) {
                                checkpointKeyboard(capture, target, true)
                                if (first) notifyListeners()
                            }
                        }
                        update(text)
                    }
                } }
            } catch (_: Exception) {
                LiveCapture.Result("", 0, true)
            } catch (_: LinkageError) {
                LiveCapture.Result("", 0, true)
            }
            main.post {
                capture.keyboard?.let { session ->
                    session.onAudioReady = null
                    session.text = result.text.ifBlank { session.text }
                    publishArchive(capture, target, session.leftEarly || result.interrupted)
                    if (session.detached && capture.action != LiveCapture.Action.CANCEL) {
                        val revised = !session.text.startsWith(session.displayed)
                        val suffix = session.text.removePrefix(session.displayed)
                        if (suffix.isNotBlank()) {
                            val pending = PendingSpeech(capture.id, session.owner, suffix, SystemClock.elapsedRealtime() + 300_000L, revised)
                            pendingSpeech = pending
                            val id = pending.id
                            main.postDelayed({ if (pendingSpeech?.id == id) pendingSpeech = null }, 300_000L)
                        }
                    }
                }
                dictation = null
                done(result)
                notifyListeners()
            }
        }
        notifyListeners()
        return true
    }

    fun startLive() = startLive { id, file -> LiveCapture(id, file) }

    internal fun startLive(makeCapture: (String, File) -> LiveCapture) = startLive(InputKind.LIVE, null, makeCapture)

    @TargetApi(29)
    internal fun startSystemAudio(projection: MediaProjection, includeMicrophone: Boolean) {
        val input = SystemAudioSession(includeMicrophone)
        startLive(InputKind.SYSTEM, input) { id, file ->
            LiveCapture(id, file) {
                SystemAudioInput(projection, context.applicationInfo.uid, input) { audio ->
                    main.post {
                        val current = liveStatus ?: return@post
                        if (current.id != id || current.finishing || current.paused) return@post
                        val status = if (input.includeMicrophone) audio else audio.copy(microphone = CaptureMicrophone.OFF)
                        if (status != current.systemAudio) {
                            liveStatus = current.copy(systemAudio = status)
                            notifyListeners()
                        }
                    }
                }
            }
        }
    }

    internal fun disableSystemMicrophone() {
        val input = systemAudioSession ?: return
        val state = liveStatus ?: return
        if (!input.includeMicrophone || state.finishing) return
        input.disableMicrophone()
        liveStatus = state.copy(canDisableMicrophone = false, systemAudio = state.systemAudio?.copy(microphone = CaptureMicrophone.OFF))
        notifyListeners()
    }

    private fun startLive(kind: InputKind, system: SystemAudioSession?, makeCapture: (String, File) -> LiveCapture) {
        if (recording != null || live != null || dictation != null || currentRun != null ||
            download != null || speakerInstall != null || !model.ready(language)) return
        val target = language
        val id = UUID.randomUUID().toString()
        if (!mediaDir.isDirectory && !mediaDir.mkdirs()) {
            if (system != null) diagnostics.event("system_audio", "failed", "startup", error = "io_error")
            error = "ساخت پوشهٔ ضبط ممکن نبود."
            notifyListeners()
            return
        }
        val recordingFile = File(mediaDir, "$id.wav")
        val capture = makeCapture(id, recordingFile)
        val created = System.currentTimeMillis()
        val title = defaultRecordingName(kind, created)
        fun saveResult(text: String, partial: Boolean, elapsed: Long?, source: Uri?, duration: Long? = null) {
            val entry = Transcript(id, title, text, partial, created, target, elapsedMillis = elapsed,
                recordingSource = source, kind = kind, durationMillis = duration, modelLabel = model.selected.label)
            val existing = history.indexOfFirst { it.id == id }
            if (existing < 0) history.add(0, entry) else history[existing] = entry
            persist()
        }
        live = capture
        systemAudioSession = system
        liveInterrupted = false
        nameLiveResult = false
        lastLiveId = null
        liveStatus = LiveStatus(id, kind = kind, systemAudio = system?.let {
            SystemAudioStatus(PlaybackSignal.WAITING, if (it.includeMicrophone) CaptureMicrophone.STARTING else CaptureMicrophone.OFF)
        }, canDisableMicrophone = system?.includeMicrophone == true)
        error = null
        notifyListeners()
        recognition.execute {
            keyboardModel.clear()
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
                val interrupted = liveInterrupted || result.interrupted
                val duration = result.samples * 1000 / AudioDecoder.SAMPLE_RATE
                val hasRecording = result.samples > 0 && system?.hasAudio != false
                val text = result.text.ifBlank { liveStatus?.text.orEmpty() }
                if (!cancelled && hasRecording) {
                    val source = Uri.fromFile(recordingFile)
                    recordings.add(0, SavedRecording(id, source, kind, title, title, created, duration))
                    if (nameLiveResult || (system != null && interrupted)) pendingRecordingName = id
                    val notice = listOfNotNull(
                        "ضبط صدای سیستم متوقف شد. بخش دریافت‌شده ذخیره شد.".takeIf { system != null && interrupted },
                        "صدای سیستم دریافت نشد. فقط صدای میکروفون ثبت شد.".takeIf { system?.heardPlayback == false },
                    ).joinToString(" ").ifBlank { null }
                    if (text.isBlank()) {
                        queue.add(0, QueueItem(id, title, JobStatus.WAITING, source = source,
                            kind = kind, durationMillis = duration))
                        error = listOfNotNull(notice, "متنی از این ضبط به دست نیامد. صدا در صف تبدیل ذخیره شد.").joinToString(" ")
                        persist()
                    } else {
                        error = notice
                        saveResult(text, interrupted || result.text.isBlank() || system?.heardPlayback == false,
                            elapsed, source, duration)
                        lastLiveId = id
                    }
                } else {
                    recordingFile.delete()
                    if (!cancelled) {
                        error = when {
                            system != null && liveInterrupted ->
                                "ضبط صدای سیستم پیش از دریافت صدا متوقف شد. دسترسی ضبط را بررسی کنید."
                            system != null && result.failurePhase == "load" ->
                                "مدل انتخابی آماده نشد. در تنظیمات، وضعیت مدل را بررسی کنید."
                            system != null && result.error == "permission_denied" ->
                                "اندروید اجازهٔ دریافت صدا را نداد. دسترسی ضبط را دوباره بررسی کنید."
                            system != null && result.error != null ->
                                "ضبط صدای سیستم کامل نشد. دوباره ضبط را شروع کنید یا فایل صوتی را وارد کنید."
                            system?.receivedPlaybackFrames == false ->
                                "داده‌ای از صدای سیستم دریافت نشد. پخش را شروع کنید و ضبط را دوباره امتحان کنید."
                            system != null -> "پخش فعلی صدای قابل‌ضبطی نداشت. پخش یا اجازهٔ ضبط برنامهٔ پخش‌کننده را بررسی کنید."
                            interrupted -> "صدایی ثبت نشد. دسترسی میکروفون و آماده‌بودن مدل را بررسی کنید."
                            else -> "پیش از اتمام، صدایی ثبت نشد."
                        }
                    }
                }
                val reportError = when {
                    cancelled -> null
                    liveInterrupted && system != null -> "projection_ended"
                    result.error != null -> result.error
                    system?.receivedPlaybackFrames == false || result.samples == 0L -> "no_audio_frames"
                    system?.heardPlayback == false -> "no_audio_signal"
                    text.isBlank() -> "no_transcript"
                    else -> null
                }
                diagnostics.conversion(if (system != null) "system_audio" else "live", target, when {
                    cancelled -> JobStatus.WAITING
                    !hasRecording -> JobStatus.FAILED
                    interrupted -> JobStatus.PARTIAL
                    text.isBlank() -> JobStatus.FAILED
                    else -> JobStatus.COMPLETE
                }, elapsed, audioMillis = duration.takeUnless { cancelled },
                    phase = when (reportError) {
                        "projection_ended", "no_audio_frames", "no_audio_signal" -> "capture"
                        "no_transcript" -> "transcribe"
                        else -> if (cancelled) null else result.failurePhase ?: "finish"
                    }, error = reportError)
                live = null
                liveStatus = null
                systemAudioSession = null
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

    fun finishLive(save: Boolean, askForNames: Boolean = false, interrupted: Boolean = false) {
        val capture = live ?: return
        if (liveStatus?.finishing == true) return
        val kind = liveStatus?.kind ?: InputKind.LIVE
        nameLiveResult = save && askForNames
        liveInterrupted = interrupted
        capture.action = if (save) LiveCapture.Action.SAVE else LiveCapture.Action.CANCEL
        liveStatus = liveStatus?.copy(finishing = true)
        val visible = liveStatus?.text.orEmpty()
        if (save && visible.isNotBlank() && history.none { it.id == capture.id }) {
            val now = System.currentTimeMillis()
            val title = defaultRecordingName(kind, now)
            history.add(0, Transcript(capture.id, title, visible, true, now, language, kind = kind, modelLabel = model.selected.label))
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
        if (recording != null || currentRun != null || live != null || dictation != null || download != null || speakerInstall != null) return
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
            recording = Recording(id, file, recorder, System.currentTimeMillis(), RecordingClock(SystemClock.elapsedRealtime()))
        } catch (failure: Exception) {
            Log.w(TAG, "Microphone could not start", failure)
            diagnostics.event("microphone", "failed", "startup",
                error = if (failure is SecurityException) "permission_denied" else "capture_error")
            pending?.release()
            path?.delete()
            error = "میکروفون در دسترس نیست. اجازهٔ دسترسی را بررسی کنید."
        }
        notifyListeners()
    }

    internal fun recordedMillis() = recording?.clock?.elapsed(SystemClock.elapsedRealtime()) ?: 0L

    internal fun toggleRecordingPause() {
        val capture = recording ?: return
        try {
            if (capture.clock.paused) {
                capture.recorder.resume()
                capture.clock.resume(SystemClock.elapsedRealtime())
            } else {
                capture.recorder.pause()
                capture.clock.pause(SystemClock.elapsedRealtime())
            }
        } catch (_: RuntimeException) {
            // If the device rejected a pause, avoid leaving a microphone running unexpectedly.
            stopRecording(keep = true, transcribe = false, askForNames = true)
            error = "ضبط میکروفون قطع شد."
        }
        notifyListeners()
    }

    fun stopRecording(keep: Boolean, transcribe: Boolean = true, askForNames: Boolean = false) {
        val capture = recording ?: return
        val duration = recordedMillis()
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
        if (keep && !successful) diagnostics.event("microphone", "failed", "finish", error = "capture_error")
        if (keep && capture.file.length() > 0) {
            val title = defaultRecordingName(InputKind.MICROPHONE, capture.createdAt)
            val source = Uri.fromFile(capture.file)
            recordings.add(0, SavedRecording(capture.id, source, InputKind.MICROPHONE, title, title, capture.createdAt, duration))
            val warning = if (successful) null else "ضبط کامل نشد. می‌توانید فایل اصلی را بگیرید، اما ممکن است قابل پخش نباشد."
            queue.add(0, QueueItem(capture.id, title, if (successful) JobStatus.WAITING else JobStatus.FAILED,
                source = source, error = warning, kind = InputKind.MICROPHONE, durationMillis = duration))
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
            val saved = WorkspaceStorage.Saved(items, entries, language, audio)
            workspaceWrites.submit { storage.write(saved) }.get()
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

    private data class Recording(val id: String, val file: File, val recorder: MediaRecorder, val createdAt: Long,
        val clock: RecordingClock)

    companion object {
        private const val TAG = "AvaNevis"
        @Volatile private var instance: AppStore? = null

        internal fun releaseIdleModel() {
            instance?.discardIdleModel()
        }

        fun get(context: Context): AppStore = instance ?: synchronized(this) {
            instance ?: AppStore(context.applicationContext).also { instance = it }
        }

        private val scratchName = Regex("""(?:speaker-audio-\d+\.pcm|decode-\d+\.media|(?:ava-model|rizeh)-\d+\.zip)""")

        internal fun interruptedFiles(cache: File): List<File> =
            cache.listFiles()?.filter { scratchName.matches(it.name) && it.isFile }.orEmpty()

        private fun safeTitle(title: String?) = title?.replace(Regex("[\\p{Cntrl}]+"), " ")?.trim()?.take(240)
            ?.takeIf { it.isNotEmpty() }

        private fun progress(samples: Long, expectedMicros: Long?): Int {
            val position = samples * 1_000_000L / AudioDecoder.SAMPLE_RATE
            return if (expectedMicros == null) 0 else (position * 100 / expectedMicros).coerceIn(0L, 99L).toInt()
        }

    }
}
