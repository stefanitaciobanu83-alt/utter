package com.utter.voice

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/** All user settings, stored locally on the phone. */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("utter", Context.MODE_PRIVATE)

    init {
        // v1.17: models are now chosen per request (with fallback); drop the one 1.16 auto-saved.
        if (!sp.getBoolean("ai_model_auto_v2", false)) {
            val saved = sp.getString("ai_model", "") ?: ""
            val edit = sp.edit().putBoolean("ai_model_auto_v2", true)
            if (saved in AiPolisher.PREFERRED) edit.putString("ai_model", "")
            edit.apply()
        }
    }

    var language: String
        get() = sp.getString("language", "") ?: ""
        set(v) = sp.edit().putString("language", v.trim()).apply()

    /** The user's languages, in order. Empty = use the phone's default language. */
    var languages: List<String>
        get() = sp.getString("languages", null)
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: listOfNotNull(language.ifBlank { null })
        set(v) = sp.edit().putString("languages", v.distinct().joinToString(",")).apply()

    /** The language the keyboard is dictating in right now ("" = phone default). */
    var activeLanguage: String
        get() {
            val list = languages
            val saved = sp.getString("active_language", "") ?: ""
            return if (saved in list) saved else list.firstOrNull() ?: ""
        }
        set(v) = sp.edit().putString("active_language", v).apply()

    /** Switches to the next language in the list and returns it. */
    fun cycleLanguage(): String {
        val list = languages
        if (list.size < 2) return activeLanguage
        val next = list[(list.indexOf(activeLanguage) + 1) % list.size]
        activeLanguage = next
        return next
    }

    var preferOffline: Boolean
        get() = sp.getBoolean("prefer_offline", true)
        set(v) = sp.edit().putBoolean("prefer_offline", v).apply()

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", false)
        set(v) = sp.edit().putBoolean("auto_start", v).apply()

    /** "android" (live), "whisper" (on-phone Whisper) or "groq" (cloud Whisper via Groq). */
    var engine: String
        get() = sp.getString("engine", "android") ?: "android"
        set(v) = sp.edit().putString("engine", v).apply()

    /** Personal Groq API key (console.groq.com) for cloud Whisper and AI polish. */
    var groqKey: String
        get() = sp.getString("groq_key", "") ?: ""
        set(v) = sp.edit().putString("groq_key", v.trim()).apply()

    /** The key AI polish should send: its own, or the Groq key when polishing with Groq. */
    val effectiveAiKey: String
        get() = aiKey.ifBlank { if (aiBaseUrl.contains("groq.com")) groqKey else "" }

    var whisperModel: String
        get() = sp.getString("whisper_model", WhisperModels.DEFAULT_ID) ?: WhisperModels.DEFAULT_ID
        set(v) = sp.edit().putString("whisper_model", v).apply()

    var autoPunctuation: Boolean
        get() = sp.getBoolean("auto_punct", true)
        set(v) = sp.edit().putBoolean("auto_punct", v).apply()

    var removeFillers: Boolean
        get() = sp.getBoolean("remove_fillers", true)
        set(v) = sp.edit().putBoolean("remove_fillers", v).apply()

    var spokenPunctuation: Boolean
        get() = sp.getBoolean("spoken_punct", true)
        set(v) = sp.edit().putBoolean("spoken_punct", v).apply()

    var autoCapitalize: Boolean
        get() = sp.getBoolean("auto_cap", true)
        set(v) = sp.edit().putBoolean("auto_cap", v).apply()

    var removeRepeats: Boolean
        get() = sp.getBoolean("remove_repeats", true)
        set(v) = sp.edit().putBoolean("remove_repeats", v).apply()

    var dictionary: String
        get() = sp.getString("dictionary", DEFAULT_DICTIONARY) ?: ""
        set(v) = sp.edit().putString("dictionary", v).apply()

    /** Show the floating dictation bubble (when its accessibility service is on). */
    var bubbleEnabled: Boolean
        get() = sp.getBoolean("bubble_enabled", true)
        set(v) = sp.edit().putBoolean("bubble_enabled", v).apply()

    var bubbleRight: Boolean
        get() = sp.getBoolean("bubble_right", true)
        set(v) = sp.edit().putBoolean("bubble_right", v).apply()

    /** How far (dp) the user dragged the bubble above its default spot. */
    var bubbleLiftDp: Int
        get() = sp.getInt("bubble_lift", 0)
        set(v) = sp.edit().putInt("bubble_lift", v).apply()

    var aiEnabled: Boolean
        get() = sp.getBoolean("ai_enabled", false)
        set(v) = sp.edit().putBoolean("ai_enabled", v).apply()

    var aiBaseUrl: String
        get() = sp.getString("ai_base_url", "https://api.groq.com/openai/v1") ?: ""
        set(v) = sp.edit().putString("ai_base_url", v.trim().trimEnd('/')).apply()

    var aiKey: String
        get() = sp.getString("ai_key", "") ?: ""
        set(v) = sp.edit().putString("ai_key", v.trim()).apply()

    /** Blank = choose automatically from what the service offers. */
    var aiModel: String
        get() = (sp.getString("ai_model", "") ?: "").let { if (it == "llama-3.1-8b-instant") "" else it }
        set(v) = sp.edit().putString("ai_model", v.trim()).apply()

    var aiStyle: String
        get() = sp.getString("ai_style", "") ?: ""
        set(v) = sp.edit().putString("ai_style", v).apply()

    fun cleanerOptions() = TextCleaner.Options(
        removeFillers = removeFillers,
        spokenPunctuation = spokenPunctuation,
        autoCapitalize = autoCapitalize,
        removeRepeats = removeRepeats,
        replacements = TextCleaner.parseDictionary(dictionary),
    )

    // ---- history (last 50 dictations, newest first) ----

    fun history(): List<String> {
        val arr = runCatching { JSONArray(sp.getString("history", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).map { arr.getString(it) }
    }

    fun addHistory(text: String) {
        if (text.isBlank()) return
        val list = listOf(text.trim()) + history()
        val arr = JSONArray()
        list.take(50).forEach { arr.put(it) }
        sp.edit().putString("history", arr.toString()).apply()
    }

    fun clearHistory() = sp.edit().remove("history").apply()

    companion object {
        const val DEFAULT_DICTIONARY = """# One entry per line:  what you say = what gets typed
# Use \n for a line break. Lines starting with # are ignored.
gonna = going to
wanna = want to
"""
    }
}
