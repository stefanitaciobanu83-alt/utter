package com.utter.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlin.concurrent.thread

/** The Whisper models Utter offers, and downloading/deleting them. */
object WhisperModels {

    data class Model(val id: String, val title: String, val description: String, val sizeMb: Int) {
        val fileName get() = "ggml-$id.bin"
        val url get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$fileName"
    }

    val ALL = listOf(
        Model("base-q5_1", "Fast", "Quick and light. Good for English, weaker for Romanian.", 60),
        Model("small-q5_1", "Balanced", "Recommended. Good in Romanian and English; a few seconds per sentence.", 190),
        Model("large-v3-turbo-q5_0", "Best", "Most accurate, but slower and needs a newer phone with lots of memory.", 575),
    )

    const val DEFAULT_ID = "small-q5_1"

    fun byId(id: String) = ALL.firstOrNull { it.id == id }

    private fun dir(c: Context) = File(c.filesDir, "whisper").apply { mkdirs() }

    fun file(c: Context, m: Model) = File(dir(c), m.fileName)

    fun isDownloaded(c: Context, m: Model) = file(c, m).let { it.exists() && it.length() > 1_000_000 }

    // ---- downloads (survive leaving the screen; the screen re-reads this state)

    /** model id -> percent (0..100) while downloading. */
    val progress = mutableMapOf<String, Int>()
    /** model id -> last error message. */
    val errors = mutableMapOf<String, String>()
    /** Called on the main thread whenever download state changes. */
    var onChange: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private fun changed() = main.post { onChange?.invoke() }

    fun isDownloading(m: Model) = progress.containsKey(m.id)

    fun download(c: Context, m: Model) {
        if (isDownloading(m)) return
        val app = c.applicationContext
        progress[m.id] = 0
        errors.remove(m.id)
        changed()
        thread(name = "utter-model-download") {
            val target = file(app, m)
            val part = File(target.path + ".part")
            try {
                var lastPct = -1
                Updater.download(m.url, part) { pct ->
                    if (pct != lastPct) {
                        lastPct = pct
                        main.post { progress[m.id] = pct; onChange?.invoke() }
                    }
                }
                if (part.length() < 1_000_000) error("Download incomplete")
                if (!part.renameTo(target)) error("Couldn't save the model")
                main.post { progress.remove(m.id); onChange?.invoke() }
            } catch (e: Exception) {
                part.delete()
                main.post {
                    progress.remove(m.id)
                    errors[m.id] = e.message ?: e.javaClass.simpleName
                    onChange?.invoke()
                }
            }
        }
    }

    fun delete(c: Context, m: Model) {
        WhisperEngine.release()
        file(c, m).delete()
        changed()
    }
}
