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
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

internal data class AndroidRelease(val version: String, val url: String, val size: Long, val sha256: String) {
    fun json() = JSONObject().put("version", version).put("url", url).put("size", size).put("sha256", sha256)
}

internal class UpdateCheckFailure(
    val code: String,
    val httpStatus: Int? = null,
    val retryAtMillis: Long? = null,
    val retryable: Boolean = false,
) : IOException(code)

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
            val release = releases.optJSONObject(index) ?: continue
            val tag = release.optString("tag_name")
            val version = tag.removePrefix("android-v")
            if (tag == version || !versionPattern.matches(version) ||
                release.optBoolean("draft") || release.optBoolean("prerelease")) continue
            val candidate = rank(version)
            if (candidate <= best) continue
            val assets = release.optJSONArray("assets") ?: continue
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.optJSONObject(assetIndex) ?: continue
                if (asset.optString("name") != assetName(version) || asset.optString("state") != "uploaded") continue
                val digest = asset.optString("digest")
                if (!digest.startsWith("sha256:")) continue
                val valid = verifiedMetadata(version, asset.optString("browser_download_url"), asset.optLong("size"),
                    digest.removePrefix("sha256:")) ?: continue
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

    fun check(current: String, etag: String?, connection: HttpURLConnection = connect(URL(RELEASES))): Check {
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            if (etag != null) connection.setRequestProperty("If-None-Match", etag)
            return when (val status = connection.responseCode) {
                304 -> Check(true, null, etag)
                200 -> Check(false, newest(current, ReleaseFeed.read(connection.inputStream)),
                    connection.getHeaderField("ETag"))
                else -> throw responseFailure(connection, status, System.currentTimeMillis())
            }
        } catch (failure: UpdateCheckFailure) {
            throw failure
        } catch (_: SocketTimeoutException) {
            throw UpdateCheckFailure("timeout", retryable = true)
        } catch (_: SSLException) {
            throw UpdateCheckFailure("network")
        } catch (_: IOException) {
            throw UpdateCheckFailure("network", retryable = true)
        } catch (_: JSONException) {
            throw UpdateCheckFailure("invalid_response", httpStatus = 200)
        } finally {
            connection.disconnect()
        }
    }

    private fun responseFailure(connection: HttpURLConnection, status: Int, now: Long): UpdateCheckFailure {
        val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.let { value ->
            val seconds = value.toLongOrNull()?.takeIf { it in 0..(Long.MAX_VALUE - now) / 1000 }
            if (seconds != null) now + seconds * 1000
            else runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                .getOrNull()
        }
        val exhausted = connection.getHeaderField("X-RateLimit-Remaining") == "0"
        val reset = if (exhausted) connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
            ?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000) else null
        val rateLimited = status == 429 || (status == 403 && (exhausted || retryAfter != null))
        val serverRetryAt = maxOf(retryAfter ?: 0L, reset ?: 0L).takeIf { it > now }
        // A 403 without rate-limit headers can also be a secondary rate limit.
        val retryAt = serverRetryAt ?: (now + 60_000L).takeIf { status == 403 || status == 429 }
        return UpdateCheckFailure(if (rateLimited) "rate_limit" else "http_status", status, retryAt,
            retryable = retryAt == null && (status == 408 || status in 500..599))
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
    private var nextAutomaticCheck = 0L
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

    fun check(automatic: Boolean = false) {
        if (state.checking || state.stage in listOf(Stage.DOWNLOAD, Stage.INSTALL)) return
        if (System.currentTimeMillis() < preferences.getLong("checkRetryAt", 0L)) {
            if (!automatic) update(state.copy(message = "بررسی نسخه موقتاً در دسترس نیست. کمی بعد دوباره تلاش کنید."))
            return
        }
        if (automatic && SystemClock.elapsedRealtime() < nextAutomaticCheck) return
        update(state.copy(checking = true, message = null))
        val diagnostics = AppStore.get(context).diagnostics
        worker.execute {
            val etag = preferences.getString("etag", null).takeIf { preferences.getString("checkedVersion", null) == version }
            val response = runCatching {
                try {
                    AndroidReleases.check(version, etag)
                } catch (failure: UpdateCheckFailure) {
                    if (!failure.retryable) throw failure
                    diagnostics.event("update", "failed", "request", error = failure.code, httpStatus = failure.httpStatus)
                    SystemClock.sleep(1_500L)
                    AndroidReleases.check(version, etag)
                }
            }
            main.post {
                response.fold(onSuccess = { checked ->
                    diagnostics.event("update", "completed", "update")
                    nextAutomaticCheck = SystemClock.elapsedRealtime() + 5 * 60_000L
                    val release = if (checked.unchanged) state.release else checked.release
                    preferences.edit().putString("etag", checked.etag).putString("checkedVersion", version)
                        .putString("release", release?.json()?.toString()).remove("checkRetryAt").apply()
                    val stage = if (release != null && isDownloaded(release)) Stage.READY else Stage.IDLE
                    if (release == null) worker.execute { apk.delete(); partial.delete() }
                    update(State(release, stage, message = if (release == null) "نسخهٔ تازه‌ای پیدا نشد." else null))
                }, onFailure = { error ->
                    val failure = error as? UpdateCheckFailure
                    diagnostics.event("update", "failed", "update", error = failure?.code ?: "unexpected_error",
                        httpStatus = failure?.httpStatus)
                    nextAutomaticCheck = SystemClock.elapsedRealtime() + 30_000L
                    failure?.retryAtMillis?.let { preferences.edit().putLong("checkRetryAt", it).apply() }
                    val message = when (failure?.code) {
                        "rate_limit" -> "گیت‌هاب درخواست‌ها را موقتاً محدود کرده است. کمی بعد بررسی کنید."
                        "timeout" -> "پاسخ گیت‌هاب به‌موقع نرسید. دوباره تلاش کنید."
                        "network" -> "اتصال به گیت‌هاب برقرار نشد. اتصال اینترنت را بررسی کنید."
                        else -> "دریافت اطلاعات نسخه از گیت‌هاب انجام نشد. دوباره تلاش کنید."
                    }
                    update(state.copy(checking = false, message = message))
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
                notifications.createNotificationChannel(NotificationChannel(channel, tr("به‌روزرسانی آوانویس"),
                    NotificationManager.IMPORTANCE_DEFAULT))
                val pending = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
                notifications.notify(27, Notification.Builder(context, channel)
                    .setSmallIcon(R.drawable.avanevis_wave).setContentTitle(tr("آوانویس به‌روز شد"))
                    .setContentText(tr("برای باز کردن نسخهٔ جدید بزنید.")).setContentIntent(pending).setAutoCancel(true).build())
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
