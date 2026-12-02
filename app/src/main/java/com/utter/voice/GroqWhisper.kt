package com.utter.voice

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Cloud speech-to-text with Groq's hosted Whisper Large (free tier with a personal API key).
 * Very fast and accurate in almost any language, but needs internet and sends the audio to Groq.
 */
object GroqWhisper {

    private const val BASE = "https://api.groq.com/openai/v1"
    private val MODELS = listOf("whisper-large-v3-turbo", "whisper-large-v3")

    /** A failure with a message that can be shown to the user as-is. */
    class GroqException(message: String, val limitedForSec: Long? = null) : IOException(message)

    /** model -> time (elapsedRealtime ms) until which its free limit is used up. */
    private val limitedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Blocking. Returns the transcript. */
    fun transcribe(key: String, pcm: ShortArray, sampleRate: Int, language: String, prompt: String): String {
        val wav = wav(pcm, sampleRate)
        var lastError: GroqException? = null
        for (model in MODELS) {
            // Skip a model whose free limit is used up (each model has its own limit).
            if ((limitedUntil[model] ?: 0L) > android.os.SystemClock.elapsedRealtime()) continue
            try {
                return request(key, wav, model, language, prompt)
            } catch (e: GroqException) {
                lastError = e
                if (e.limitedForSec != null) {
                    limitedUntil[model] = android.os.SystemClock.elapsedRealtime() + e.limitedForSec * 1000
                    continue
                }
                // Also try the next model if this one doesn't exist (renamed/retired).
                if (!(e.message ?: "").contains("model", ignoreCase = true)) throw e
            }
        }
        throw lastError ?: GroqException("Groq's free limit is used up for now")
    }

    /** Checks that the key works. Returns null if OK, otherwise a readable problem. */
    fun checkKey(key: String): String? = try {
        val conn = URL("$BASE/models").openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Authorization", "Bearer $key")
        val code = conn.responseCode
        conn.disconnect()
        when (code) {
            in 200..299 -> null
            401, 403 -> "Groq didn't accept this key. Copy it again from console.groq.com."
            else -> "Groq answered with an error (HTTP $code). Try again later."
        }
    } catch (e: UnknownHostException) {
        "No internet connection."
    } catch (e: Exception) {
        "Couldn't reach Groq: ${e.message}"
    }

    private fun request(key: String, wav: ByteArray, model: String, language: String, prompt: String): String {
        val boundary = "utter" + System.nanoTime()
        val fields = buildMap {
            put("model", model)
            put("response_format", "json")
            put("temperature", "0")
            if (language.isNotBlank() && language != "auto") put("language", language)
            if (prompt.isNotBlank()) put("prompt", prompt)
        }
        val body = multipart(boundary, fields, "file", "audio.wav", "audio/wav", wav)

        val conn = try {
            (URL("$BASE/audio/transcriptions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 60000
                doOutput = true
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                outputStream.use { it.write(body) }
            }
        } catch (e: UnknownHostException) {
            throw GroqException("no internet connection")
        } catch (e: IOException) {
            throw GroqException("couldn't reach Groq (${e.message})")
        }
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            when {
                code in 200..299 -> return parseText(text)
                code == 401 || code == 403 -> throw GroqException("Groq didn't accept your key — check it in Utter → Settings")
                code == 429 -> {
                    val retry = conn.getHeaderField("retry-after")?.toDoubleOrNull()?.toLong()
                    throw GroqException("Groq's free limit is used up for now", (retry ?: 60L).coerceIn(5L, 24 * 3600L))
                }
                code == 413 -> throw GroqException("recording too long for Groq")
                else -> throw GroqException("Groq error ${code}: ${errorMessage(text)}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun errorMessage(json: String): String =
        runCatching { JSONObject(json).getJSONObject("error").getString("message") }.getOrNull()
            ?: json.take(120)

    fun parseText(json: String): String = JSONObject(json).optString("text", "").trim()

    /** 16-bit mono PCM -> a WAV file in memory. */
    fun wav(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataLen = pcm.size * 2
        val b = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataLen)
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        b.putShort(1).putShort(1)                 // PCM, mono
        b.putInt(sampleRate).putInt(sampleRate * 2)
        b.putShort(2).putShort(16)                // block align, bits per sample
        b.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataLen)
        for (s in pcm) b.putShort(s)
        return b.array()
    }

    /** Builds a multipart/form-data body with text fields and one file. */
    fun multipart(
        boundary: String, fields: Map<String, String>,
        fileField: String, fileName: String, fileType: String, file: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun line(s: String = "") = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
        for ((name, value) in fields) {
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"$name\"")
            line()
            line(value)
        }
        line("--$boundary")
        line("Content-Disposition: form-data; name=\"$fileField\"; filename=\"$fileName\"")
        line("Content-Type: $fileType")
        line()
        out.write(file)
        line()
        line("--$boundary--")
        return out.toByteArray()
    }
}
