package org.avanevis.mobile

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import java.util.concurrent.Executors

internal fun newEnough(clip: ClipData?): ClipData? {
    val stamp = clip?.description?.timestamp ?: return null
    // A vendor clipboard may restore yesterday's primary clip during boot.
    return clip.takeIf { stamp == 0L || stamp >= System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() }
}

internal const val CLIP_HISTORY = "keepClipsUntilReboot"
internal const val CLIP_NOTICE = "متن‌های کپی‌شده تا حذف دستی یا راه‌اندازی دوباره گوشی روی همین گوشی می‌مانند، حتی وقتی کیبورد پیش‌فرض بسته است. موارد علامت‌خورده به‌عنوان حساس ذخیره نمی‌شوند. خاموش کردن تاریخچه، افزودن متن‌های جدید را متوقف می‌کند."

internal data class ClipPage(
    val pinned: List<String> = emptyList(),
    val recent: List<String> = emptyList(),
    val more: Boolean = false,
)

/** Only the IME's private, credential-protected no-backup directory, never the workspace or diagnostics.
 * All database access, including reboot cleanup, is serialized off the UI thread. */
internal class KeyboardClipStore(context: Context, file: File?, private val boot: Int) :
    SQLiteOpenHelper(context, file?.absolutePath, null, 1), AutoCloseable {
    // Older Android versions expose close() but their SQLiteOpenHelper is not AutoCloseable.
    override fun close() = super.close()

    override fun onConfigure(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE session (boot INTEGER NOT NULL, dismissed INTEGER NOT NULL DEFAULT -1)")
        db.execSQL("INSERT INTO session(boot) VALUES (?)", arrayOf(boot))
        db.execSQL("CREATE TABLE clips (id INTEGER PRIMARY KEY, value TEXT NOT NULL UNIQUE, pinned INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX clip_order ON clips(pinned,id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun onOpen(db: SQLiteDatabase) {
        // BOOT_COMPLETED may be delayed or suppressed. Never return the previous boot's rows.
        val current = db.rawQuery("SELECT boot FROM session", null).use { it.moveToFirst() && it.getInt(0) == boot }
        if (!current) db.transaction {
            delete("clips", null, null)
            delete("session", null, null)
            execSQL("INSERT INTO session(boot) VALUES (?)", arrayOf(boot))
        }
    }

    private inline fun <T> SQLiteDatabase.transaction(block: SQLiteDatabase.() -> T): T {
        beginTransaction()
        return try { block().also { setTransactionSuccessful() } } finally { endTransaction() }
    }

    fun page(index: Int): ClipPage {
        val db = readableDatabase
        fun query(pin: Int, limit: Int, offset: Int) =
            db.rawQuery("SELECT value FROM clips WHERE pinned=$pin ORDER BY id DESC LIMIT $limit OFFSET $offset", null)
                .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
        val recent = query(0, PAGE_SIZE + 1, index * PAGE_SIZE)
        return ClipPage(query(1, MAX_PINS, 0), recent.take(PAGE_SIZE), recent.size > PAGE_SIZE)
    }

    fun dismissed(stamp: Long) = readableDatabase.rawQuery("SELECT dismissed FROM session", null)
        .use { it.moveToFirst() && it.getLong(0) == stamp }

    fun resetUnknownStamp() = writableDatabase.execSQL("UPDATE session SET dismissed=-1 WHERE dismissed=0")

    fun remember(value: String, stamp: Long) {
        if (value.isBlank() || dismissed(stamp)) return
        val db = writableDatabase
        // Reopening an editor must not unpin or reorder an unchanged primary clip.
        val alreadyFirst = db.rawQuery(
            "SELECT 1 FROM clips WHERE value=? AND (pinned=1 OR id=(SELECT MAX(id) FROM clips WHERE pinned=0))",
            arrayOf(value)
        ).use { it.moveToFirst() }
        if (!alreadyFirst) db.execSQL("INSERT OR REPLACE INTO clips(value,pinned) VALUES(?,0)", arrayOf(value))
    }

    fun pin(values: Set<String>): Boolean = writableDatabase.transaction {
        if (values.any { it.isBlank() }) return@transaction false
        val pins = page(0).pinned
        if ((pins.toSet() + values).size > MAX_PINS) return@transaction false
        for (value in values) if (value !in pins)
            execSQL("INSERT OR REPLACE INTO clips(value,pinned) VALUES(?,1)", arrayOf(value))
        true
    }

    fun unpin(values: Set<String>) = writableDatabase.transaction {
        for (value in values) execSQL("UPDATE clips SET pinned=0 WHERE value=?", arrayOf(value))
    }

    fun delete(values: Set<String>, primaryStamp: Long? = null) = writableDatabase.transaction {
        for (value in values) delete("clips", "value=?", arrayOf(value))
        if (primaryStamp != null) execSQL("UPDATE session SET dismissed=?", arrayOf(primaryStamp))
    }

    companion object {
        const val PAGE_SIZE = 30
        const val MAX_PINS = 12
    }
}

internal object KeyboardClipHistory {
    private val worker = Executors.newSingleThreadExecutor()
    private var store: KeyboardClipStore? = null

    fun run(context: Context, failed: () -> Unit = {}, block: (KeyboardClipStore) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            try {
                val db = store ?: run {
                    val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
                    // Without a reliable boot marker, never reopen a prior session.
                    val file = if (boot >= 0) File(app.noBackupFilesDir, "keyboard-clips.db") else null
                    KeyboardClipStore(app, file, boot).also { store = it }
                }
                block(db)
            } catch (_: RuntimeException) { failed() }
        }
    }
}

class KeyboardBootCleanup : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED ||
            !File(context.noBackupFilesDir, "keyboard-clips.db").exists()) return
        val pending = goAsync()
        KeyboardClipHistory.run(context, failed = { pending.finish() }) {
            it.writableDatabase // onOpen checks the boot number before any reads or writes
            pending.finish()
        }
    }
}

/** Listening belongs to the enabled IME service, not a particular view or input window. */
internal class KeyboardClipMonitor(private val context: Context, private val changed: () -> Unit) {
    private val manager = context.getSystemService(ClipboardManager::class.java)
    private var listening = false
    var privateEditor = false
    private val listener = ClipboardManager.OnPrimaryClipChangedListener { capture(changedBySystem = true) }

    fun observe(enabled: Boolean) {
        if (enabled == listening) return
        if (enabled) {
            listening = runCatching { manager.addPrimaryClipChangedListener(listener) }.isSuccess
            capture()
        } else {
            listening = false
            runCatching { manager.removePrimaryClipChangedListener(listener) }
        }
    }

    fun capture(changedBySystem: Boolean = false) {
        if (!listening || privateEditor || !context.getSystemService(PowerManager::class.java).isInteractive ||
            context.getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        val selected = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (selected == null || ComponentName.unflattenFromString(selected) != ComponentName(context, VoiceKeyboard::class.java)) return
        val clip = newEnough(runCatching { manager.primaryClip }.getOrNull())
        val text = safeClipText(clip)
        if (clip != null && text != null) {
            val stamp = clip.description.timestamp
            KeyboardClipHistory.run(context) {
                if (stamp == 0L && changedBySystem) it.resetUnknownStamp()
                it.remember(text, stamp)
            }
        }
        changed()
    }
}
