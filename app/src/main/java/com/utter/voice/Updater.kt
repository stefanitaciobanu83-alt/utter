package com.utter.voice

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * In-app updates from the GitHub "latest" release: checks version.json, downloads
 * Utter.apk and hands it to Android's installer (the user confirms with one tap).
 */
object Updater {

    private const val BASE = "https://github.com/stefanitaciobanu83-alt/utter/releases/latest/download/"
    private const val VERSION_URL = BASE + "version.json"
    const val APK_URL = BASE + "Utter.apk"

    /** Set by the open screen to show install failures in full (instead of a short toast). */
    var onInstallFailed: ((String) -> Unit)? = null

    data class Available(val versionCode: Long, val versionName: String)

    private val main = Handler(Looper.getMainLooper())

    fun installedVersionCode(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    fun installedVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    /** Calls back on the main thread with the newer version, null if up to date, or a failure. */
    fun check(context: Context, callback: (Result<Available?>) -> Unit) {
        val app = context.applicationContext
        thread(name = "utter-update-check") {
            val result = runCatching {
                val json = JSONObject(httpGet(VERSION_URL))
                val latest = Available(json.getLong("versionCode"), json.optString("versionName", "?"))
                latest.takeIf { it.versionCode > installedVersionCode(app) }
            }
            main.post { callback(result) }
        }
    }

    /** True if Android lets Utter install updates; otherwise the user must allow it once. */
    fun canInstall(context: Context) = context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Downloads the APK (progress 0..100 on the main thread) and starts the system installer. */
    fun downloadAndInstall(context: Context, onProgress: (Int) -> Unit, onError: (String) -> Unit) {
        val app = context.applicationContext
        thread(name = "utter-update-download") {
            try {
                val file = File(app.cacheDir, "Utter-update.apk")
                download(APK_URL, file) { p -> main.post { onProgress(p) } }
                install(app, file)
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        var current = url
        // Follow GitHub's redirects to its download servers ourselves (robust across hosts).
        repeat(5) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "Utter-Android")
            val code = conn.responseCode
            if (code in 300..399) {
                current = conn.getHeaderField("Location") ?: error("Bad redirect")
                conn.disconnect()
            } else {
                if (code !in 200..299) error("HTTP $code")
                return conn
            }
        }
        error("Too many redirects")
    }

    private fun httpGet(url: String): String {
        val conn = open(url)
        try {
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads [url] to [to], following redirects; progress 0..100 (called on this thread). */
    fun download(url: String, to: File, progress: (Int) -> Unit) {
        val conn = open(url)
        try {
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; progress(pct) }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        // Always use the normal "Update this app?" confirmation; silent self-updates are
        // refused on some phones (INSTALL_FAILED_ABORTED).
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("Utter.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(context, InstallReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pending.intentSender)
        }
    }

    /** Receives the installer's answer; shows the "Update?" confirmation when Android asks for it. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> Unit // The app restarts into the new version.
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error $status"
                    val text = when (status) {
                        PackageInstaller.STATUS_FAILURE_ABORTED -> "Install was cancelled or blocked ($msg)"
                        PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                            "$msg — uninstall Utter once and install it from the website"
                        else -> msg
                    }
                    val screen = onInstallFailed
                    if (screen != null) screen(text)
                    else Toast.makeText(context, "Update failed: $text", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
