package com.utter.voice

import android.content.Context

/** Picks the speech engine from Settings, shared by the keyboard and the floating bubble. */
object Engines {

    class Choice(
        val engine: SpeechEngine,
        /** Why the chosen engine isn't the one in Settings (shown to the user), or null. */
        val notice: String?,
        /** The Whisper engine to keep for next time (null = keep the old one). */
        val whisper: WhisperDictation?,
    )

    fun choose(
        context: Context,
        prefs: Prefs,
        listener: Dictation.Listener,
        android: Dictation,
        current: WhisperDictation?,
    ): Choice {
        val engineChoice = prefs.engine
        if (engineChoice == "android") return Choice(android, null, null)

        val localModel = WhisperModels.byId(prefs.whisperModel)
            ?.takeIf { WhisperModels.isDownloaded(context, it) && WhisperLib.isLoaded }
            ?.let { WhisperModels.file(context, it) }
        var notice: String? = null
        var key: String? = null
        if (engineChoice == "groq") {
            key = prefs.groqKey.ifBlank { null }
            if (key == null) {
                notice = "Add your free Groq key in Utter → Settings → Speech engine" +
                    if (localModel != null) " — using on-phone Whisper" else " — using Android speech"
            }
        }
        if (key == null && localModel == null) {
            if (notice == null) {
                notice = if (!WhisperLib.isLoaded) "Whisper can't run on this phone — using Android speech"
                else "Whisper model not downloaded yet — using Android speech (Utter → Settings)"
            }
            return Choice(android, notice, null)
        }
        if (current != null && current.modelFile == localModel && current.groqKey == key) {
            return Choice(current, notice, null)
        }
        val w = WhisperDictation(listener, localModel, key) {
            TextCleaner.parseDictionary(prefs.dictionary).values.filter { !it.contains('\n') }
        }
        return Choice(w, notice, w)
    }
}
