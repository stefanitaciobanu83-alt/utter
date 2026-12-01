package com.utter.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Continuous dictation on top of Android's built-in (free) speech recogniser.
 *
 * Android's recogniser stops after a pause, so while the user is still "recording"
 * we restart it automatically and hand back each finished phrase.
 */
/** A speech-to-text engine the keyboard can drive: Android's recogniser or Whisper. */
interface SpeechEngine {
    val isListening: Boolean
    fun start(language: String, preferOffline: Boolean, autoPunctuation: Boolean)
    fun stop()
    fun cancel()
}

class Dictation(
    private val context: Context,
    private val listener: Listener,
) : SpeechEngine {
    interface Listener {
        fun onListeningChanged(listening: Boolean)
        fun onPartial(text: String)
        fun onPhrase(text: String)
        fun onLevel(rmsDb: Float)
        fun onError(message: String)
        /** Something worth telling the user that doesn't stop dictation. */
        fun onInfo(message: String)
        /** Called once after stop(), when the last phrase has been delivered. */
        fun onFinished()
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var wantListening = false
    private var language = ""
    private var preferOffline = true
    private var autoPunctuation = true
    private var finishPending = false
    /** True when using Android's fully on-device recogniser (Android 12+). */
    private var useOnDevice = false
    /** language -> time the offline recogniser last failed for it (retry after 10 min). */
    private val offlineMissing = mutableMapOf<String, Long>()

    override val isListening get() = wantListening

    fun isAvailable() = SpeechRecognizer.isRecognitionAvailable(context)

    override fun start(language: String, preferOffline: Boolean, autoPunctuation: Boolean) {
        this.language = language
        this.preferOffline = preferOffline
        this.autoPunctuation = autoPunctuation
        if (wantListening) return
        if (!isAvailable()) {
            listener.onError("No speech recognition service found. Install or enable the Google app.")
            return
        }
        wantListening = true
        finishPending = false
        val recentlyMissing = (offlineMissing[language] ?: 0L) > SystemClock.elapsedRealtime() - 10 * 60_000L
        val wantOnDevice = preferOffline && !recentlyMissing && Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        if (wantOnDevice != useOnDevice) release()
        useOnDevice = wantOnDevice
        listener.onListeningChanged(true)
        startRecognizer()
    }

    override fun stop() {
        if (!wantListening) return
        wantListening = false
        finishPending = true
        listener.onListeningChanged(false)
        if (recognizer == null) {
            finish()
            return
        }
        // stopListening() delivers the final result for what was already said.
        recognizer?.stopListening()
        // Safety net in case the engine never calls back.
        main.postDelayed({ if (!wantListening) finish() }, 3000)
    }

    override fun cancel() {
        wantListening = false
        finishPending = false
        recognizer?.cancel()
        release()
        listener.onListeningChanged(false)
    }

    private fun finish() {
        release()
        if (finishPending) {
            finishPending = false
            listener.onFinished()
        }
    }

    private fun release() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun startRecognizer() {
        main.removeCallbacksAndMessages(null)
        if (recognizer == null) {
            val r = if (useOnDevice && Build.VERSION.SDK_INT >= 31) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
            recognizer = r.also {
                it.setRecognitionListener(callbacks)
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // Let the user pause to think without the engine giving up too early.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            if (language.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            // Android 13+: ask the engine to add punctuation and formatting itself.
            if (autoPunctuation && Build.VERSION.SDK_INT >= 33) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
                putExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION, true)
            }
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            wantListening = false
            listener.onListeningChanged(false)
            listener.onError("Couldn't start the microphone: ${e.message}")
        }
    }

    private fun restartSoon() {
        if (!wantListening) {
            finish()
            return
        }
        main.postDelayed({ if (wantListening) startRecognizer() }, 150)
    }

    private val callbacks = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) = listener.onLevel(rmsdB)
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty()
            if (text.isNotBlank()) listener.onPartial(text)
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty()
            if (text.isNotBlank()) listener.onPhrase(text)
            restartSoon()
        }

        override fun onError(error: Int) {
            // Offline pack for this language missing: quietly switch to the regular recogniser.
            if (useOnDevice && wantListening && error in listOf(
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                    SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT,
                )
            ) {
                useOnDevice = false
                offlineMissing[language] = SystemClock.elapsedRealtime()
                release()
                listener.onInfo("Offline pack not downloaded for this language — using online recognition. Download it in Utter → Languages.")
                restartSoon()
                return
            }
            when (error) {
                // Silence / nothing understood: just keep listening.
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restartSoon()

                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    release()
                    restartSoon()
                }

                SpeechRecognizer.ERROR_CLIENT -> {
                    // Usually caused by our own stop/cancel.
                    if (wantListening) restartSoon() else finish()
                }

                else -> {
                    val wasListening = wantListening
                    wantListening = false
                    finish()
                    if (wasListening) {
                        listener.onListeningChanged(false)
                        listener.onError(describe(error))
                    }
                }
            }
        }
    }

    private fun describe(error: Int) = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed. Open the Utter app to grant it."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Network error. Download an offline speech pack in your phone's settings to dictate offline."
        SpeechRecognizer.ERROR_AUDIO -> "Microphone error."
        SpeechRecognizer.ERROR_SERVER -> "Speech service error. Try again."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "This language isn't available offline. Download it in your phone's voice settings, or turn off 'Prefer offline'."
        else -> "Speech recognition error ($error)."
    }
}
