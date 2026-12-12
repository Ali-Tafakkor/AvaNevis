package org.avanevis.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

internal data class AndroidRelease(val version: String, val url: String, val size: Long, val sha256: String) {
    fun json() = JSONObject().put("version", version).put("url", url).put("size", size).put("sha256", sha256)
}

internal object AndroidReleases {
    private const val BASE = "https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/"
    private const val RELEASES = "https://api.github.com/repos/Ali-Tafakkor/AvaNevis-Downloads/releases?per_page=30"
    private val versionPattern = Regex("\\d{1,5}\\.\\d{1,5}\\.\\d{1,5}")
    private val hashPattern = Regex("[0-9a-f]{64}")
    private const val MAX_BYTES = 100L * 1024 * 1024

    fun newest(current: String, releases: JSONArray): AndroidRelease? {
        var best = rank(current)
        var result: AndroidRelease? = null
        for (index in 0 until releases.length()) {
            val release = releases.getJSONObject(index)
            val tag = release.optString("tag_name")
            val version = tag.removePrefix("android-v")
            if (tag == version || !versionPattern.matches(version) || release.optBoolean("draft")) continue
            val candidate = rank(version)
            if (candidate <= best) continue
            val assets = release.optJSONArray("assets") ?: continue
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.getJSONObject(assetIndex)
                if (asset.optString("name") != assetName(version) || asset.optString("state") != "uploaded") continue
                val valid = verifiedMetadata(version, asset.optString("browser_download_url"), asset.optLong("size"),
                    asset.optString("digest").removePrefix("sha256:")) ?: continue
                best = candidate
                result = valid
                break
            }
        }
        return result
    }

    fun restore(json: String?, current: String): AndroidRelease? = runCatching {
        val obj = JSONObject(json ?: return null)
        val value = verifiedMetadata(obj.getString("version"), obj.getString("url"), obj.getLong("size"),
            obj.getString("sha256"))
        value?.takeIf { rank(it.version) > rank(current) }
    }.getOrNull()

    private fun verifiedMetadata(version: String, url: String, size: Long, hash: String): AndroidRelease? {
        // The withdrawn preview can still be cached on devices upgrading from 0.3.0.
        if (version == "0.4.0") return null
        if (!versionPattern.matches(version) || url != "${BASE}android-v$version/${assetName(version)}" ||
            size !in 1..MAX_BYTES || !hashPattern.matches(hash)) return null
        return AndroidRelease(version, url, size, hash)
    }

    private fun assetName(version: String) = "AvaNevis-$version-Android-arm64.apk"
    private fun rank(version: String): Long = version.split('.').fold(0L) { total, part ->
        total * 100_000 + (part.toLongOrNull() ?: 0)
    }

    data class Check(val unchanged: Boolean, val release: AndroidRelease?, val etag: String?)

    fun check(current: String, etag: String?): Check {
        val connection = connect(URL(RELEASES))
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            if (etag != null) connection.setRequestProperty("If-None-Match", etag)
            return when (connection.responseCode) {
                304 -> Check(true, null, etag)
                200 -> Check(false, newest(current, JSONArray(connection.inputStream.bufferedReader().use { it.readText() })),
                    connection.getHeaderField("ETag"))
                403, 429 -> throw IOException("GitHub rate limit or unavailable")
                else -> throw IOException("GitHub update check failed")
            }
        } finally {
            connection.disconnect()
        }
    }

    fun download(release: AndroidRelease, output: File, progress: (Int) -> Unit) {
        var url = URL(release.url)
        repeat(5) {
            if (url.protocol != "https" || url.host !in setOf("github.com", "release-assets.githubusercontent.com",
                    "objects.githubusercontent.com", "github-releases.githubusercontent.com")) throw IOException("Invalid download host")
            val connection = connect(url)
            try {
                val status = connection.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    url = URL(url, connection.getHeaderField("Location") ?: throw IOException("Missing download redirect"))
                } else {
                    if (status != 200) throw IOException("APK download failed")
                    val hash = MessageDigest.getInstance("SHA-256")
                    var written = 0L
                    connection.inputStream.use { input ->
                        output.outputStream().use { stream ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                written += count
                                if (written > release.size) throw IOException("Unexpected APK length")
                                hash.update(buffer, 0, count)
                                stream.write(buffer, 0, count)
                                progress((written * 100 / release.size).toInt().coerceAtMost(99))
                            }
                        }
                    }
                    if (written != release.size || hash.digest().hex() != release.sha256) throw IOException("APK checksum mismatch")
                    return
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many download redirects")
    }

    private fun connect(url: URL) = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 12_000
        readTimeout = 20_000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "AvaNevis-Android")
    }
}

internal class AndroidUpdates private constructor(private val context: Context) {
    enum class Stage { IDLE, DOWNLOAD, READY, INSTALL }
    data class State(val release: AndroidRelease?, val stage: Stage, val checking: Boolean = false,
        val percent: Int = 0, val message: String? = null)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val directory = File(context.noBackupFilesDir, "updates")
    private val apk = File(directory, "update.apk")
    private val partial = File(directory, "update-staging.apk")
    private val pm = context.packageManager
    private val installed = pm.getPackageInfo(context.packageName, signingFlag())
    val version: String = installed.versionName.orEmpty()
    private val listeners = linkedSetOf<() -> Unit>()
    private var confirmation: Intent? = null
    var state = State(AndroidReleases.restore(preferences.getString("release", null), version), Stage.IDLE)
        private set

    init {
        if (state.release != null && isDownloaded(requireNotNull(state.release))) state = state.copy(stage = Stage.READY)
        val session = preferences.getInt("session", -1)
        if (session != -1 && pm.packageInstaller.getSessionInfo(session)?.let {
                Build.VERSION.SDK_INT < 31 || it.isCommitted
            } == true) {
            state = state.copy(stage = Stage.INSTALL)
        }
    }

    fun addListener(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    private fun update(value: State) {
        state = value
        listeners.toList().forEach { it() }
    }

    fun check() {
        if (state.checking || state.stage in listOf(Stage.DOWNLOAD, Stage.INSTALL)) return
        update(state.copy(checking = true, message = null))
        worker.execute {
            val response = runCatching {
                AndroidReleases.check(version, preferences.getString("etag", null).takeIf {
                    preferences.getString("checkedVersion", null) == version
                })
            }
            main.post {
                AppStore.get(context).diagnostics.event("update", if (response.isSuccess) "completed" else "failed", "update")
                response.fold(onSuccess = { checked ->
                    val release = if (checked.unchanged) state.release else checked.release
                    preferences.edit().putString("etag", checked.etag).putString("checkedVersion", version)
                        .putString("release", release?.json()?.toString()).apply()
                    val stage = if (release != null && isDownloaded(release)) Stage.READY else Stage.IDLE
                    if (release == null) worker.execute { apk.delete(); partial.delete() }
                    update(State(release, stage, message = if (release == null) "نسخهٔ تازه‌ای پیدا نشد." else null))
                }, onFailure = {
                    update(state.copy(checking = false, message = "بررسی گیت‌هاب انجام نشد. اتصال اینترنت را بررسی کنید."))
                })
            }
        }
    }

    fun download() {
        val release = state.release ?: return
        if (state.checking || state.stage != Stage.IDLE) return
        update(State(release, Stage.DOWNLOAD))
        worker.execute {
            val result = runCatching {
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create update directory")
                var previous = 0
                AndroidReleases.download(release, partial) { percent ->
                    if (percent >= previous + 4) {
                        previous = percent
                        main.post { update(state.copy(percent = percent)) }
                    }
                }
                verifyPackage(partial, release)
                if (!partial.renameTo(apk)) throw IOException("Could not store verified APK")
                if (!preferences.edit().putString("downloaded", release.sha256).commit()) throw IOException("Could not save update state")
            }
            partial.delete()
            main.post {
                update(if (result.isSuccess) State(release, Stage.READY)
                else State(release, Stage.IDLE, message = "دانلود یا بررسی اصالت بسته انجام نشد. دوباره تلاش کنید."))
            }
        }
    }

    fun install() {
        val release = state.release ?: return
        if (state.stage != Stage.READY || state.checking || !pm.canRequestPackageInstalls()) return
        update(State(release, Stage.INSTALL))
        worker.execute {
            val expectedCode = runCatching {
                if (apk.inputStream().use(::checksum) != release.sha256) throw IOException("APK changed after download")
                verifyPackage(apk, release)
            }.getOrNull()
            if (expectedCode == null) {
                apk.delete()
                preferences.edit().remove("downloaded").apply()
                main.post { installFailed("اصالت فایل نصب تأیید نشد. بسته را دوباره دانلود کنید.") }
                return@execute
            }
            val installer = pm.packageInstaller
            var sessionId = -1
            val started = runCatching {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(context.packageName)
                params.setSize(release.size)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0, release.size).use { target ->
                        apk.inputStream().use { it.copyTo(target) }
                        session.fsync(target)
                    }
                    val callback = PendingIntent.getBroadcast(context, sessionId,
                        Intent(context, UpdateInstallReceiver::class.java).setAction(UpdateInstallReceiver.STATUS),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    if (!preferences.edit().putInt("session", sessionId).putLong("reopenVersion", expectedCode).commit()) {
                        throw IOException("Could not persist install session")
                    }
                    session.commit(callback.intentSender)
                }
            }
            if (started.isFailure) {
                Log.w("AvaNevis", "Could not start app update", started.exceptionOrNull())
                if (sessionId != -1) runCatching { installer.abandonSession(sessionId) }
                main.post { installFailed("شروع نصب انجام نشد. دسترسی نصب و فضای گوشی را بررسی کنید.") }
            }
        }
    }

    private fun isDownloaded(release: AndroidRelease) =
        apk.length() == release.size && preferences.getString("downloaded", null) == release.sha256

    private fun verifyPackage(file: File, release: AndroidRelease): Long {
        val candidate = pm.getPackageArchiveInfo(file.absolutePath, signingFlag()) ?: throw IOException("Unreadable APK")
        val code = versionCode(candidate)
        if (file.length() != release.size || candidate.packageName != context.packageName ||
            candidate.versionName != release.version || code <= versionCode(installed) ||
            signatures(candidate).isEmpty() || signatures(candidate) != signatures(installed)) {
            throw IOException("APK package, version or signer does not match")
        }
        return code
    }

    fun takeConfirmation(): Intent? = confirmation.also { confirmation = null }

    fun installStatus(intent: Intent) {
        if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != preferences.getInt("session", -2)) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val action = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirmation = action
                update(state.copy(stage = Stage.INSTALL, message = "تأیید نصب را در پنجرهٔ اندروید انجام دهید."))
            }
            PackageInstaller.STATUS_SUCCESS -> completeUpdate(context)
            PackageInstaller.STATUS_FAILURE_ABORTED -> installFailed("نصب لغو شد. فایل برای تلاش دوباره آماده است.")
            else -> installFailed("اندروید نتوانست به‌روزرسانی را نصب کند.")
        }
    }

    private fun installFailed(message: String) {
        preferences.edit().remove("session").remove("reopenVersion").apply()
        val stage = if (state.release?.let(::isDownloaded) == true) Stage.READY else Stage.IDLE
        update(state.copy(stage = stage, message = message))
    }

    companion object {
        @Volatile private var instance: AndroidUpdates? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: AndroidUpdates(context.applicationContext).also { instance = it }
        }

        fun completeUpdate(context: Context) {
            val preferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
            val code = preferences.getLong("reopenVersion", Long.MAX_VALUE)
            if (versionCode(context.packageManager.getPackageInfo(context.packageName, 0)) < code) return
            preferences.edit().remove("session").remove("reopenVersion").remove("release").remove("downloaded")
                .remove("etag").apply()
            File(context.noBackupFilesDir, "updates/update.apk").delete()
            val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            runCatching { context.startActivity(open) }
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (notifications.areNotificationsEnabled()) {
                val channel = "avanevis-update"
                notifications.createNotificationChannel(NotificationChannel(channel, "به‌روزرسانی آوانویس",
                    NotificationManager.IMPORTANCE_DEFAULT))
                val pending = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
                notifications.notify(27, Notification.Builder(context, channel)
                    .setSmallIcon(R.drawable.avanevis_icon).setContentTitle("آوانویس به‌روز شد")
                    .setContentText("برای باز کردن نسخهٔ جدید بزنید.").setContentIntent(pending).setAutoCancel(true).build())
            }
        }
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            STATUS -> AndroidUpdates.get(context).installStatus(intent)
            Intent.ACTION_MY_PACKAGE_REPLACED -> AndroidUpdates.completeUpdate(context)
        }
    }

    companion object {
        internal const val STATUS = "org.avanevis.mobile.UPDATE_STATUS"
    }
}

@Suppress("DEPRECATION")
private fun signingFlag() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
@Suppress("DEPRECATION")
private fun versionCode(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
@Suppress("DEPRECATION")
private fun signatures(info: PackageInfo) =
    (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)?.toSet().orEmpty()

private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun checksum(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return digest.digest().hex()
}
