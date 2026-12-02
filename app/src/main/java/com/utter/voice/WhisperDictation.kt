package com.utter.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Dictation with Whisper: records while you talk, then transcribes the whole recording
 * on the phone when you stop. More accurate than Android's recogniser and fully offline,
 * but the text appears after you finish instead of word by word.
 */
class WhisperDictation(
    private val listener: Dictation.Listener,
    /** On-phone model; also the fallback for cloud mode. Null = none downloaded. */
    val modelFile: File?,
    /** Groq API key for cloud transcription; null = on-phone only. */
    val groqKey: String?,
    /** Extra words to help Whisper (names etc.), e.g. from the personal dictionary. */
    private val vocabulary: () -> List<String>,
) : SpeechEngine {

    companion object {
        private const val RATE = 16000
        private const val MAX_SECONDS = 10 * 60
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var recording = false
    @Volatile private var cancelled = false
    @Volatile private var busy = false
    private var language = ""

    override val isListening get() = recording

    @SuppressLint("MissingPermission") // The keyboard checks RECORD_AUDIO before starting.
    override fun start(language: String, preferOffline: Boolean, autoPunctuation: Boolean) {
        if (recording) return
        if (busy) {
            listener.onInfo("Still writing the last recording… one moment")
            return
        }
        this.language = language
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, RATE))
        } catch (e: Exception) {
            listener.onError("Couldn't open the microphone: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            listener.onError("Couldn't open the microphone. Is another app using it?")
            return
        }
        cancelled = false
        recording = true
        listener.onListeningChanged(true)
        // On-phone mode: load the model while the user talks.
        if (groqKey == null && modelFile != null) WhisperEngine.preload(modelFile)
        thread(name = "utter-whisper-record") { record(rec) }
    }

    override fun stop() {
        if (!recording) return
        recording = false
        listener.onListeningChanged(false)
    }

    override fun cancel() {
        cancelled = true
        if (recording) {
            recording = false
            listener.onListeningChanged(false)
        }
    }

    private fun record(rec: AudioRecord) {
        val chunk = ShortArray(RATE / 10) // 100 ms
        var data = ShortArray(RATE * 30)
        var size = 0
        var peak = 0.0
        val started = SystemClock.elapsedRealtime()
        var lastTick = -1L
        try {
            rec.startRecording()
            while (recording) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n < 0) break
                if (n == 0) continue
                if (size + n > data.size) {
                    if (data.size >= RATE * MAX_SECONDS) {
                        main.post { stop() }
                        break
                    }
                    data = data.copyOf(minOf(data.size * 2, RATE * MAX_SECONDS))
                }
                System.arraycopy(chunk, 0, data, size, n)
                size += n

                var sum = 0.0
                for (i in 0 until n) sum += chunk[i].toDouble() * chunk[i]
                val rms = sqrt(sum / n)
                peak = max(peak, rms)
                // MicView expects roughly -2..10; map -60..0 dBFS onto that.
                val db = 20 * log10(max(rms, 1.0) / 32768.0)
                val level = ((db + 60) / 60 * 12 - 2).toFloat()
                main.post { listener.onLevel(level) }

                val secs = (SystemClock.elapsedRealtime() - started) / 1000
                if (secs != lastTick) {
                    lastTick = secs
                    val label = String.format(Locale.US, "🎙  %d:%02d  ·  tap the mic when you're done", secs / 60, secs % 60)
                    main.post { if (recording) listener.onPartial(label) }
                }
            }
        } catch (e: Exception) {
            main.post { listener.onError("Recording failed: ${e.message}") }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        if (recording) main.post { stop() }
        if (cancelled) return
        transcribe(data.copyOf(size), peak)
    }

    private fun transcribe(pcm: ShortArray, peak: Double) {
        // Too short or silent: Whisper tends to invent text ("Thank you.") for silence.
        if (pcm.size < RATE * 4 / 10 || peak < 250) {
            main.post {
                listener.onInfo("Didn't hear anything")
                listener.onFinished()
            }
            return
        }
        busy = true
        val started = SystemClock.elapsedRealtime()
        val ticker = object : Runnable {
            override fun run() {
                if (!busy) return
                val secs = (SystemClock.elapsedRealtime() - started) / 1000
                listener.onInfo(if (secs == 0L) "✍️  Writing…" else "✍️  Writing… ${secs}s")
                main.postDelayed(this, 1000)
            }
        }
        main.post(ticker)
        val lang = whisperLanguage(language)
        var where = if (groqKey != null) "Groq" else "on phone"
        var note: String? = null
        val result = runCatching {
            if (groqKey != null) {
                try {
                    GroqWhisper.transcribe(groqKey, pcm, RATE, lang, prompt(lang))
                } catch (e: GroqWhisper.GroqException) {
                    val local = modelFile ?: throw e
                    // No internet / limit reached: use the on-phone model instead.
                    where = "on phone"
                    note = "Groq unavailable (${e.message}) — used on-phone Whisper"
                    transcribeLocally(local, pcm, lang)
                }
            } else {
                transcribeLocally(modelFile ?: error("No Whisper model downloaded"), pcm, lang)
            }
        }
        busy = false
        val took = (SystemClock.elapsedRealtime() - started) / 1000.0
        val spoke = pcm.size / RATE.toDouble()
        main.post {
            main.removeCallbacks(ticker)
            result.onSuccess { raw ->
                val text = tidy(raw)
                if (text.isNotBlank()) {
                    listener.onPhrase(text)
                    listener.onInfo(note ?: String.format(Locale.US,
                        "%.0f s of speech · written in %.1f s (%s)", spoke, took, where))
                } else listener.onInfo("Didn't catch that")
            }.onFailure {
                listener.onError(it.message ?: "Whisper failed")
            }
            listener.onFinished()
        }
    }

    private fun transcribeLocally(model: File, pcm: ShortArray, lang: String): String {
        // Whisper needs at least ~1 second of audio.
        val audio = FloatArray(max(pcm.size, RATE + RATE / 10))
        for (i in pcm.indices) audio[i] = pcm[i] / 32768f
        return WhisperEngine.transcribe(model, audio, lang, prompt(lang))
    }

    /** "ro-RO" -> "ro"; blank -> "auto" (Whisper detects the language). */
    private fun whisperLanguage(tag: String): String {
        if (tag.isBlank()) return "auto"
        return when (val code = Locale.forLanguageTag(tag).language.lowercase()) {
            "fil" -> "tl"
            "nb", "nn" -> "no"
            "iw" -> "he"
            "in" -> "id"
            "" -> "auto"
            else -> code
        }
    }

    /** A short example in the right language nudges Whisper toward proper punctuation and diacritics. */
    private fun prompt(lang: String): String {
        val example = when (lang) {
            "ro" -> "Bună ziua. Ce mai faci? Totul e bine, mulțumesc."
            "en", "auto" -> "Hello. How are you? I'm fine, thanks."
            else -> ""
        }
        val words = vocabulary().filter { it.isNotBlank() && it.length < 40 }.take(30)
        return if (words.isEmpty()) example else (example + " " + words.joinToString(", ") + ".").trim()
    }

    /** Removes Whisper's non-speech tags like [BLANK_AUDIO] or [Music]. */
    private fun tidy(raw: String): String =
        raw.replace(Regex("""\[[^\]]*]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
}
