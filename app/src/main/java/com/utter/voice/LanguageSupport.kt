package com.utter.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.speech.ModelDownloadListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Finds out which speech languages the phone supports / has downloaded, and downloads more.
 * Live status + in-app download need Android 13+; older phones get a fixed list and a
 * shortcut to the Google app's offline-language screen.
 */
object LanguageSupport {

    data class Status(
        /** Downloaded and usable offline. */
        val installed: Set<String>,
        /** Download in progress / scheduled. */
        val pending: Set<String>,
        /** Can be downloaded for offline use. */
        val offlineCapable: Set<String>,
        /** Works with an internet connection. */
        val online: Set<String>,
    ) {
        fun all(): Set<String> = installed + pending + offlineCapable + online
    }

    /** Used when the phone can't tell us (Android 12 and older). */
    val COMMON = listOf(
        "en-US", "en-GB", "en-AU", "en-IN", "ro-RO", "es-ES", "es-US", "fr-FR", "de-DE", "it-IT",
        "pt-BR", "pt-PT", "nl-NL", "pl-PL", "ru-RU", "uk-UA", "tr-TR", "el-GR", "hu-HU", "cs-CZ",
        "sk-SK", "bg-BG", "hr-HR", "sr-RS", "sv-SE", "da-DK", "nb-NO", "fi-FI", "ar-SA", "he-IL",
        "hi-IN", "bn-IN", "ur-PK", "fa-IR", "id-ID", "ms-MY", "th-TH", "vi-VN", "fil-PH",
        "zh-CN", "zh-TW", "ja-JP", "ko-KR",
    )

    fun canQuery() = Build.VERSION.SDK_INT >= 33

    fun canDownloadInApp(context: Context) =
        Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    fun displayName(tag: String): String {
        val loc = Locale.forLanguageTag(tag)
        val name = loc.getDisplayName(loc).replaceFirstChar { it.titlecase(loc) }
        return name.ifBlank { tag }
    }

    fun shortLabel(tag: String): String =
        Locale.forLanguageTag(tag).language.uppercase().ifBlank { tag.take(2).uppercase() }

    private fun intentFor(tag: String?) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        if (!tag.isNullOrBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
    }

    /** Must be called on the main thread. Calls back with null if unsupported or on error. */
    fun query(context: Context, callback: (Status?) -> Unit) {
        if (!canQuery() || !SpeechRecognizer.isRecognitionAvailable(context)) {
            callback(null); return
        }
        // Ask the regular recogniser (online + its own offline packs) and, if present,
        // the fully on-device one, then merge what they report.
        queryOne(context, onDevice = false) { regular ->
            if (!canDownloadInApp(context)) {
                callback(regular); return@queryOne
            }
            queryOne(context, onDevice = true) { device ->
                callback(merge(regular, device))
            }
        }
    }

    private fun merge(a: Status?, b: Status?): Status? {
        if (a == null) return b
        if (b == null) return a
        return Status(
            installed = a.installed + b.installed,
            pending = a.pending + b.pending,
            offlineCapable = a.offlineCapable + b.offlineCapable,
            online = a.online + b.online,
        )
    }

    private fun queryOne(context: Context, onDevice: Boolean, callback: (Status?) -> Unit) {
        val recognizer = try {
            if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else SpeechRecognizer.createSpeechRecognizer(context)
        } catch (e: Exception) {
            callback(null); return
        }
        var done = false
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        fun finish(s: Status?) {
            if (done) return
            done = true
            runCatching { recognizer.destroy() }
            callback(s)
        }
        // Some engines never answer; don't leave the screen waiting forever.
        main.postDelayed({ finish(null) }, 5000)
        try {
            recognizer.checkRecognitionSupport(intentFor(null), context.mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(r: RecognitionSupport) {
                        finish(Status(
                            installed = r.installedOnDeviceLanguages.toSet(),
                            pending = r.pendingOnDeviceLanguages.toSet(),
                            offlineCapable = r.supportedOnDeviceLanguages.toSet(),
                            online = r.onlineLanguages.toSet(),
                        ))
                    }
                    override fun onError(error: Int) = finish(null)
                })
        } catch (e: Exception) {
            finish(null)
        }
    }

    interface DownloadListener {
        fun onProgress(percent: Int)
        fun onDone(message: String)
        fun onFailed(message: String)
    }

    /** Starts downloading [tag] for offline use. Main thread only. */
    fun download(context: Context, tag: String, listener: DownloadListener) {
        if (!canDownloadInApp(context)) {
            if (!openOfflineSettings(context)) listener.onFailed("Couldn't open the offline speech settings.")
            else listener.onDone("Pick your language in the screen that just opened.")
            return
        }
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                recognizer.triggerModelDownload(intentFor(tag), context.mainExecutor,
                    object : ModelDownloadListener {
                        override fun onProgress(completedPercent: Int) = listener.onProgress(completedPercent)
                        override fun onSuccess() { recognizer.destroy(); listener.onDone("Downloaded") }
                        override fun onScheduled() {
                            recognizer.destroy()
                            listener.onDone("Download scheduled — it will finish on Wi-Fi")
                        }
                        override fun onError(error: Int) {
                            recognizer.destroy()
                            listener.onFailed("Download failed (error $error)")
                        }
                    })
            } else {
                recognizer.triggerModelDownload(intentFor(tag))
                // Android 13 gives no progress; the system shows its own notification.
                context.mainExecutor.execute { recognizer.destroy() }
                listener.onDone("Download started — check your notifications")
            }
        } catch (e: Exception) {
            recognizer.destroy()
            listener.onFailed("Download failed: ${e.message}")
        }
    }

    /** Opens the Google app's offline speech-language screen, or the closest system screen. */
    fun openOfflineSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.greco3.languagepack.InstallActivity")),
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in candidates) {
            try {
                context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }
}
