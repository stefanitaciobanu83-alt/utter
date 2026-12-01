package com.utter.voice

import java.io.File
import kotlin.concurrent.thread

/** JNI bindings to whisper.cpp (see app/src/main/cpp/utter_whisper.cpp). */
object WhisperLib {
    var loadError: String? = null
        private set

    /** Loads the native library on first use; false if this phone can't run it. */
    val isLoaded: Boolean by lazy {
        if (!cpuSupported()) {
            loadError = "this phone's processor is too old for Whisper"
            return@lazy false
        }
        try {
            System.loadLibrary("utterwhisper")
            true
        } catch (t: Throwable) {
            loadError = t.message ?: t.javaClass.simpleName
            false
        }
    }

    /** The native code needs ARMv8.2 dot-product + fp16 (most phones since ~2019). */
    private fun cpuSupported(): Boolean {
        val features = runCatching { java.io.File("/proc/cpuinfo").readText() }.getOrNull() ?: return true
        val line = features.lineSequence().firstOrNull { it.startsWith("Features") } ?: return true
        return "asimddp" in line && ("asimdhp" in line || "fphp" in line)
    }

    @JvmStatic external fun nativeInit(modelPath: String): Long
    @JvmStatic external fun nativeFree(ctx: Long)
    @JvmStatic external fun nativeTranscribe(
        ctx: Long, audio: FloatArray, language: String, threads: Int, prompt: String,
    ): ByteArray?
}

/** Keeps one Whisper model loaded in memory so dictation starts fast. Thread-safe. */
object WhisperEngine {
    private val lock = Any()
    private var ctx = 0L
    private var loadedPath: String? = null

    private val threads: Int
        get() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    private fun ensureLoaded(model: File): Boolean {
        if (ctx != 0L && loadedPath == model.path) return true
        releaseLocked()
        if (!WhisperLib.isLoaded) return false
        ctx = WhisperLib.nativeInit(model.path)
        loadedPath = if (ctx != 0L) model.path else null
        return ctx != 0L
    }

    /** Loads the model in the background (e.g. while the user is still talking). */
    fun preload(model: File) {
        thread(name = "utter-whisper-load") { synchronized(lock) { ensureLoaded(model) } }
    }

    /** Blocking. Returns the transcript, or throws with a readable message. */
    fun transcribe(model: File, audio: FloatArray, language: String, prompt: String): String =
        synchronized(lock) {
            if (!WhisperLib.isLoaded) error("Whisper can't run on this phone (${WhisperLib.loadError})")
            if (!ensureLoaded(model)) error("Couldn't load the Whisper model. Try downloading it again.")
            val bytes = WhisperLib.nativeTranscribe(ctx, audio, language, threads, prompt)
                ?: error("Whisper couldn't process the recording")
            String(bytes, Charsets.UTF_8)
        }

    fun release() = synchronized(lock) { releaseLocked() }

    private fun releaseLocked() {
        if (ctx != 0L) WhisperLib.nativeFree(ctx)
        ctx = 0L
        loadedPath = null
    }
}
