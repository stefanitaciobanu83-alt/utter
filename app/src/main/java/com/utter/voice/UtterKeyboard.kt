package com.utter.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The voice keyboard: a big mic button plus the few keys you need around dictation.
 * Tap the mic to start/stop, or hold it down to talk and release to finish.
 */
class UtterKeyboard : InputMethodService(), Dictation.Listener {

    private lateinit var prefs: Prefs
    private lateinit var dictation: Dictation
    private var whisper: WhisperDictation? = null
    /** The engine used for the current/last dictation. */
    private lateinit var engine: SpeechEngine
    /** Shown instead of "Listening…" when Whisper was chosen but can't be used. */
    private var engineNotice: String? = null
    private val main = Handler(Looper.getMainLooper())

    private var preview: TextView? = null
    private var mic: MicView? = null
    private var langKey: TextView? = null

    /** Raw phrases collected this session (used by AI polish mode). */
    private val sessionPhrases = mutableListOf<String>()
    /** Text inserted this session (for history). */
    private val sessionInserted = StringBuilder()
    /** The last chunk we typed, so "scratch that" can remove it. */
    private var lastInserted = ""
    private var aiThisSession = false

    private var pressStartedListening = false
    private var pressStart = 0L

    private val dark get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private val bg get() = if (dark) 0xFF1C1B22.toInt() else 0xFFECEAF4.toInt()
    private val keyBg get() = if (dark) 0xFF2E2C38.toInt() else 0xFFFFFFFF.toInt()
    private val fg get() = if (dark) 0xFFECEAF4.toInt() else 0xFF1C1B22.toInt()
    private val muted get() = if (dark) 0xFF9E9AAE.toInt() else 0xFF6B6780.toInt()

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        dictation = Dictation(this, this)
        engine = dictation
    }

    override fun onDestroy() {
        engine.cancel()
        dictation.cancel()
        whisper?.cancel()
        WhisperEngine.release()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Free the Whisper model if Android is short on memory (it reloads on next use).
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL && !engine.isListening) WhisperEngine.release()
    }

    // ------------------------------------------------------------------ UI

    // ---- Layout modes: the voice panel, a letter keyboard, and numbers/symbols.
    private enum class Mode { VOICE, LETTERS, SYMBOLS }
    private enum class Shift { OFF, ONCE, LOCK }

    private var mode = Mode.VOICE
    private var shift = Shift.OFF
    private var lastShiftTap = 0L
    private var lastSpaceTap = 0L
    private var panels: FrameLayout? = null
    private var altBar: LinearLayout? = null
    private val letterKeys = mutableListOf<Pair<TextView, Char>>()
    private var shiftKey: TextView? = null

    private val ALTERNATES = mapOf(
        'a' to "ăâàáä", 'i' to "îíìï", 's' to "șśß", 't' to "ț", 'e' to "éèêë€",
        'o' to "öóòô", 'u' to "üúùû", 'c' to "çć", 'n' to "ñ", 'z' to "žź", 'l' to "ł",
    )

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(6), dp(4), dp(6), dp(8))
        }

        // Top strip: status / live text, or accent choices after a long-press.
        val strip = FrameLayout(this)
        preview = TextView(this).apply {
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(2), dp(12), dp(4))
        }
        strip.addView(preview, FrameLayout.LayoutParams(-1, -1))
        altBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setBackgroundColor(bg)
        }
        strip.addView(altBar, FrameLayout.LayoutParams(-1, -1))
        root.addView(strip, LinearLayout.LayoutParams(-1, dp(44)))

        panels = FrameLayout(this)
        root.addView(panels, LinearLayout.LayoutParams(-1, -2))
        showMode(mode)
        return root
    }

    private fun showMode(m: Mode) {
        mode = m
        hideAlternates()
        val container = panels ?: return
        container.removeAllViews()
        letterKeys.clear()
        shiftKey = null
        container.addView(when (m) {
            Mode.VOICE -> buildVoicePanel()
            Mode.LETTERS -> buildLetterPanel()
            Mode.SYMBOLS -> buildSymbolPanel()
        })
        if (m == Mode.LETTERS) updateAutoShift()
        if (m == Mode.VOICE) {
            mic?.setListening(engine.isListening)
            if (!engine.isListening) showIdle()
        } else if (!engine.isListening) {
            showMessage("Hold a, i, s, t for ă â î ș ț  ·  🎤 to talk")
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun rowOf() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun buildVoicePanel(): View {
        val col = column()
        // Row 1:  globe   ,   [ MIC ]   .   backspace
        val row1 = rowOf()
        row1.addView(key("🌐", "Switch keyboard") { switchKeyboard() }, weight(1f, dp(56)))
        row1.addView(key(",", "Comma") { type(",") }, weight(1f, dp(56)))
        mic = MicView(this).apply {
            contentDescription = "Dictate"
            setOnTouchListener { v, e -> onMicTouch(v, e) }
        }
        val micFrame = FrameLayout(this).apply {
            addView(mic, FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER))
        }
        row1.addView(micFrame, weight(2f, dp(112)))
        row1.addView(key(".", "Period") { type(".") }, weight(1f, dp(56)))
        row1.addView(repeatKey("⌫", "Backspace") { backspace() }, weight(1f, dp(56)))
        col.addView(row1, LinearLayout.LayoutParams(-1, -2))

        // Row 2:  settings  ABC  language  [ space ]  ?  enter
        val row2 = rowOf()
        row2.addView(key("⚙", "Utter settings") { openSettings() }, weight(1f, dp(48)))
        row2.addView(key("ABC", "Letter keyboard") { showMode(Mode.LETTERS) }, weight(1.3f, dp(48)))
        langKey = key(langLabel(), "Switch dictation language") { cycleLanguage() }.apply {
            setOnLongClickListener { openSettings(MainActivity.TAB_LANGUAGES); true }
        }
        row2.addView(langKey, weight(1f, dp(48)))
        row2.addView(key("space", "Space") { type(" ") }, weight(2.6f, dp(48)))
        row2.addView(key("?", "Question mark") { type("?") }, weight(1f, dp(48)))
        row2.addView(key("⏎", "Enter") { enter() }, weight(1.3f, dp(48)))
        col.addView(row2, LinearLayout.LayoutParams(-1, -2))
        return col
    }

    private val keyH get() = dp(46)

    private fun letterKey(c: Char): TextView {
        val k = key(c.toString(), c.toString()) { typeLetter(c) }
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        k.typeface = Typeface.DEFAULT
        ALTERNATES[c]?.let { alts ->
            k.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showAlternates(alts)
                true
            }
        }
        letterKeys += k to c
        return k
    }

    private fun spacer(w: Float) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, keyH, w)
    }

    private fun buildLetterPanel(): View {
        val col = column()
        val r1 = rowOf(); "qwertyuiop".forEach { r1.addView(letterKey(it), weight(1f, keyH)) }
        val r2 = rowOf(); r2.addView(spacer(0.5f))
        "asdfghjkl".forEach { r2.addView(letterKey(it), weight(1f, keyH)) }
        r2.addView(spacer(0.5f))
        val r3 = rowOf()
        shiftKey = key("⇧", "Shift") { onShift() }
        r3.addView(shiftKey, weight(1.5f, keyH))
        "zxcvbnm".forEach { r3.addView(letterKey(it), weight(1f, keyH)) }
        r3.addView(repeatKey("⌫", "Backspace") { backspace(); updateAutoShift() }, weight(1.5f, keyH))
        col.addView(r1); col.addView(r2); col.addView(r3)
        col.addView(bottomRow(switchLabel = "?123") { showMode(Mode.SYMBOLS) })
        return col
    }

    private fun buildSymbolPanel(): View {
        val col = column()
        val r1 = rowOf(); "1234567890".forEach { ch -> r1.addView(symKey(ch.toString()), weight(1f, keyH)) }
        val r2 = rowOf(); listOf("@", "#", "€", "£", "%", "&", "-", "+", "(", ")").forEach { r2.addView(symKey(it), weight(1f, keyH)) }
        val r3 = rowOf()
        listOf("_", "/", "*", "\"", "'", ":", ";", "!", "?").forEach { r3.addView(symKey(it), weight(1f, keyH)) }
        r3.addView(repeatKey("⌫", "Backspace") { backspace() }, weight(1.5f, keyH))
        col.addView(r1); col.addView(r2); col.addView(r3)
        col.addView(bottomRow(switchLabel = "ABC") { showMode(Mode.LETTERS) })
        return col
    }

    private fun symKey(s: String) = key(s, s) { type(s) }.apply { typeface = Typeface.DEFAULT }

    /** ?123/ABC · mic · , · space · . · enter */
    private fun bottomRow(switchLabel: String, onSwitch: () -> Unit): View {
        val r = rowOf()
        r.addView(key(switchLabel, if (switchLabel == "ABC") "Letters" else "Numbers and symbols") { onSwitch() },
            weight(1.5f, keyH))
        r.addView(key("🎤", "Back to voice") {
            showMode(Mode.VOICE)
            if (hasMicPermission() && !engine.isListening) startDictation()
        }.apply { setOnLongClickListener { showMode(Mode.VOICE); true } }, weight(1.2f, keyH))
        r.addView(key(",", "Comma") { type(","); updateAutoShift() }, weight(1f, keyH))
        r.addView(key("space", "Space") { typeSpace() }, weight(4f, keyH))
        r.addView(key(".", "Period") { type("."); updateAutoShift() }, weight(1f, keyH))
        r.addView(key("⏎", "Enter") { enter(); updateAutoShift() }, weight(1.5f, keyH))
        return r
    }

    // ---- typing on the letter keyboard

    private fun typeLetter(c: Char) {
        hideAlternates()
        val out = if (shift != Shift.OFF) c.uppercaseChar() else c
        type(out.toString())
        if (shift == Shift.ONCE) setShift(Shift.OFF)
    }

    private fun typeSpace() {
        hideAlternates()
        val now = SystemClock.uptimeMillis()
        val before = textBeforeCursor()
        // Double-tap space after a word = ". "
        if (now - lastSpaceTap < 450 && before.length >= 2 && before.last() == ' ' &&
            before[before.length - 2].isLetterOrDigit()
        ) {
            currentInputConnection?.deleteSurroundingText(1, 0)
            type(". ")
            lastSpaceTap = 0
        } else {
            type(" ")
            lastSpaceTap = now
        }
        updateAutoShift()
    }

    private fun onShift() {
        val now = SystemClock.uptimeMillis()
        setShift(when {
            shift == Shift.LOCK -> Shift.OFF
            shift == Shift.ONCE && now - lastShiftTap < 400 -> Shift.LOCK
            shift == Shift.OFF -> Shift.ONCE
            else -> Shift.OFF
        })
        lastShiftTap = now
    }

    private fun setShift(s: Shift) {
        shift = s
        val upper = s != Shift.OFF
        for ((k, c) in letterKeys) k.text = (if (upper) c.uppercaseChar() else c).toString()
        shiftKey?.text = if (s == Shift.LOCK) "⇪" else "⇧"
        shiftKey?.setTextColor(if (upper) 0xFF5B4BDB.toInt() else fg)
    }

    /** Capital letter automatically at the start of a sentence (if the text field wants it). */
    private fun updateAutoShift() {
        if (mode != Mode.LETTERS || shift == Shift.LOCK) return
        val info = currentInputEditorInfo ?: return
        val caps = currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0
        setShift(if (caps != 0) Shift.ONCE else Shift.OFF)
    }

    private fun showAlternates(alts: String) {
        val bar = altBar ?: return
        bar.removeAllViews()
        val upper = shift != Shift.OFF
        for (ch in alts) {
            val label = (if (upper) ch.uppercaseChar() else ch).toString()
            bar.addView(key(label, label) {
                type(label)
                if (shift == Shift.ONCE) setShift(Shift.OFF)
                hideAlternates()
            }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f) }, LinearLayout.LayoutParams(dp(52), dp(40)).apply {
                setMargins(dp(4), dp(2), dp(4), dp(2))
            })
        }
        bar.visibility = View.VISIBLE
    }

    private fun hideAlternates() {
        altBar?.visibility = View.GONE
    }

    /** Which layout a text field should open with. */
    private fun modeFor(info: EditorInfo?): Mode {
        val type = info?.inputType ?: return Mode.VOICE
        val cls = type and android.text.InputType.TYPE_MASK_CLASS
        val variation = type and android.text.InputType.TYPE_MASK_VARIATION
        return when {
            cls == android.text.InputType.TYPE_CLASS_NUMBER ||
                cls == android.text.InputType.TYPE_CLASS_PHONE ||
                cls == android.text.InputType.TYPE_CLASS_DATETIME -> Mode.SYMBOLS
            cls == android.text.InputType.TYPE_CLASS_TEXT && (
                variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                ) -> Mode.LETTERS
            else -> Mode.VOICE
        }
    }

    private fun key(label: String, desc: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length > 2) 15f else 20f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(keyBg); cornerRadius = dp(10).toFloat()
            }
            isClickable = true
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun repeatKey(label: String, desc: String, action: () -> Unit): TextView {
        val view = key(label, desc) {}
        val repeater = object : Runnable {
            override fun run() {
                action()
                main.postDelayed(this, 60)
            }
        }
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    action()
                    main.postDelayed(repeater, 450)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    main.removeCallbacks(repeater)
                }
            }
            true
        }
        return view
    }

    private fun weight(w: Float, height: Int) =
        LinearLayout.LayoutParams(0, height, w).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun showIdle() {
        preview?.setTextColor(muted)
        preview?.text = when {
            !hasMicPermission() -> "Tap the mic to allow microphone access"
            else -> "Tap to talk  ·  hold to talk, release to finish"
        }
    }

    private fun showMessage(text: String, error: Boolean = false) {
        preview?.setTextColor(if (error) 0xFFE5484D.toInt() else muted)
        preview?.text = text
    }

    // ------------------------------------------------------------------ lifecycle

    /** Never take over the whole screen in landscape; the keyboard is small. */
    override fun onEvaluateFullscreenMode() = false

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (!restarting) {
            setShift(Shift.OFF)
            showMode(modeFor(info))
        } else if (mode == Mode.LETTERS) {
            updateAutoShift()
        }
        mic?.setListening(engine.isListening)
        langKey?.text = langLabel()
        if (mode == Mode.VOICE && !engine.isListening) showIdle()
        if (prefs.engine == "whisper") { // on-phone mode: load the model early
            WhisperModels.byId(prefs.whisperModel)?.takeIf { WhisperModels.isDownloaded(this, it) }?.let {
                if (WhisperLib.isLoaded) WhisperEngine.preload(WhisperModels.file(this, it))
            }
        }
        if (!restarting && mode == Mode.VOICE && prefs.autoStart && hasMicPermission() && !engine.isListening) {
            startDictation()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (engine.isListening) engine.stop()
        super.onFinishInputView(finishingInput)
    }

    // ------------------------------------------------------------------ mic

    @SuppressLint("ClickableViewAccessibility")
    private fun onMicTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!hasMicPermission()) {
                    openSettings()
                    return true
                }
                pressStart = SystemClock.uptimeMillis()
                if (engine.isListening) {
                    pressStartedListening = false
                    engine.stop()
                } else {
                    pressStartedListening = true
                    startDictation()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // Held for a while = push-to-talk, so releasing finishes.
                val held = SystemClock.uptimeMillis() - pressStart
                if (pressStartedListening && held > 600 && engine.isListening) engine.stop()
                pressStartedListening = false
                if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            }
        }
        return true
    }

    private fun startDictation() {
        flushPendingAi()
        sessionPhrases.clear()
        sessionInserted.setLength(0)
        aiThisSession = prefs.aiEnabled && prefs.aiBaseUrl.isNotBlank()
        engine = pickEngine()
        engine.start(prefs.activeLanguage, prefs.preferOffline, prefs.autoPunctuation)
    }

    /** The engine chosen in Settings if it's ready, otherwise the best fallback (with a note why). */
    private fun pickEngine(): SpeechEngine {
        val engineChoice = prefs.engine
        if (engineChoice == "android") return dictation

        val localModel = WhisperModels.byId(prefs.whisperModel)
            ?.takeIf { WhisperModels.isDownloaded(this, it) && WhisperLib.isLoaded }
            ?.let { WhisperModels.file(this, it) }
        var key: String? = null
        if (engineChoice == "groq") {
            key = prefs.groqKey.ifBlank { null }
            if (key == null) {
                engineNotice = "Add your free Groq key in Utter → Settings → Speech engine" +
                    if (localModel != null) " — using on-phone Whisper" else " — using Android speech"
            }
        }
        if (key == null && localModel == null) {
            if (engineNotice == null) {
                engineNotice = if (!WhisperLib.isLoaded) "Whisper can't run on this phone — using Android speech"
                else "Whisper model not downloaded yet — using Android speech (Utter → Settings)"
            }
            return dictation
        }
        val current = whisper
        if (current != null && current.modelFile == localModel && current.groqKey == key) return current
        return WhisperDictation(this, localModel, key) {
            TextCleaner.parseDictionary(prefs.dictionary).values.filter { !it.contains('\n') }
        }.also { whisper = it }
    }

    private fun hasMicPermission() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ Dictation.Listener

    override fun onListeningChanged(listening: Boolean) {
        mic?.setListening(listening)
        if (listening) {
            val label = when {
                engine !is WhisperDictation -> "Listening…"
                (engine as WhisperDictation).groqKey != null -> "Listening (Whisper Cloud)…"
                else -> "Listening (Whisper)…"
            }
            showMessage(engineNotice ?: label)
            engineNotice = null
        }
        else if (!aiThisSession || sessionPhrases.isEmpty()) showIdle()
    }

    override fun onPartial(text: String) {
        val soFar = if (aiThisSession) (sessionPhrases + text).joinToString(" ") else text
        preview?.setTextColor(fg)
        preview?.text = soFar
    }

    override fun onLevel(rmsDb: Float) {
        mic?.setLevel(rmsDb)
    }

    override fun onPhrase(text: String) {
        if (TextCleaner.isScratchCommand(text)) {
            if (aiThisSession && sessionPhrases.isNotEmpty()) {
                sessionPhrases.removeAt(sessionPhrases.lastIndex)
                preview?.text = sessionPhrases.joinToString(" ").ifEmpty { "Removed." }
            } else {
                deleteLastInserted()
            }
            return
        }
        if (aiThisSession) {
            sessionPhrases += text
            preview?.setTextColor(fg)
            preview?.text = sessionPhrases.joinToString(" ")
            return
        }
        insertCleaned(text)
        if (engine.isListening) showMessage("Listening…")
    }

    override fun onFinished() {
        if (aiThisSession && sessionPhrases.isNotEmpty()) {
            polishAndInsert()
        } else {
            if (prefs.autoPunctuation && sessionInserted.isNotEmpty()) closeSentence()
            saveHistory()
        }
    }

    /** Adds "." or "?" after what we just typed, if it ends mid-sentence and the cursor hasn't moved. */
    private fun closeSentence() {
        val ic = currentInputConnection ?: return
        if (lastInserted.isEmpty()) return
        val before = textBeforeCursor().toString()
        if (!before.endsWith(lastInserted)) return
        val end = TextCleaner.sentenceEnd(before) ?: return
        ic.commitText(end, 1)
        lastInserted += end
        sessionInserted.append(end)
    }

    override fun onInfo(message: String) {
        showMessage(message)
    }

    override fun onError(message: String) {
        showMessage(message, error = true)
        flushPendingAi()
    }

    // ------------------------------------------------------------------ inserting text

    private fun textBeforeCursor(): CharSequence =
        currentInputConnection?.getTextBeforeCursor(200, 0) ?: ""

    private fun insertCleaned(raw: String) {
        // A pause ended the previous phrase: close that sentence before continuing.
        if (prefs.autoPunctuation && sessionInserted.isNotEmpty()) closeSentence()
        val text = TextCleaner.clean(raw, textBeforeCursor(), prefs.cleanerOptions())
        insertFinal(text)
    }

    private fun insertFinal(text: String) {
        if (text.isEmpty()) return
        val ic = currentInputConnection ?: return
        ic.commitText(text, 1)
        lastInserted = text
        sessionInserted.append(text)
    }

    private fun deleteLastInserted() {
        val ic = currentInputConnection ?: return
        if (lastInserted.isEmpty()) return
        val before = ic.getTextBeforeCursor(lastInserted.length, 0)?.toString()
        if (before == lastInserted) {
            ic.deleteSurroundingText(lastInserted.length, 0)
            if (sessionInserted.endsWith(lastInserted)) {
                sessionInserted.setLength(sessionInserted.length - lastInserted.length)
            }
            showMessage("Removed: ${lastInserted.trim()}")
        }
        lastInserted = ""
    }

    private fun polishAndInsert() {
        val phrases = sessionPhrases.toList()
        sessionPhrases.clear()
        // Local cleanup first (dictionary, spoken punctuation), then the AI pass.
        val local = TextCleaner.clean(phrases.joinToString(" "), null, prefs.cleanerOptions())
        if (local.isBlank()) { showIdle(); return }
        if (prefs.effectiveAiKey.isBlank() && prefs.aiBaseUrl.contains("groq.com")) {
            insertFinal(TextCleaner.fitToContext(local, textBeforeCursor()))
            saveHistory()
            showMessage("AI polish is on but no API key is set — inserted without AI.", error = true)
            return
        }
        showMessage("✨ Polishing…")
        val app = currentInputEditorInfo?.packageName
        AiPolisher.polish(local, prefs, app) { result ->
            val text = result.getOrNull() ?: local
            insertFinal(TextCleaner.fitToContext(text, textBeforeCursor()))
            saveHistory()
            if (result.isFailure) {
                showMessage("AI polish failed (${result.exceptionOrNull()?.message?.take(80)}). Inserted without AI.", true)
            } else showIdle()
        }
    }

    /** If a new session starts before the last AI session finished, don't lose its words. */
    private fun flushPendingAi() {
        if (sessionPhrases.isEmpty()) return
        val local = TextCleaner.clean(sessionPhrases.joinToString(" "), null, prefs.cleanerOptions())
        sessionPhrases.clear()
        insertFinal(TextCleaner.fitToContext(local, textBeforeCursor()))
        saveHistory()
    }

    private fun saveHistory() {
        if (sessionInserted.isNotBlank()) prefs.addHistory(sessionInserted.toString())
        sessionInserted.setLength(0)
    }

    // ------------------------------------------------------------------ keys

    private fun type(s: String) {
        currentInputConnection?.commitText(s, 1)
        lastInserted = ""
    }

    private fun backspace() {
        val ic = currentInputConnection ?: return
        lastInserted = ""
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) ic.commitText("", 1)
        else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        }
    }

    private fun enter() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noAction = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val multiLine = ((info?.inputType ?: 0) and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (!noAction && !multiLine && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        lastInserted = ""
    }

    private fun switchKeyboard() {
        if (engine.isListening) engine.stop()
        if (!switchToNextInputMethod(false)) {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
    }

    private fun langLabel(): String {
        val lang = prefs.activeLanguage
        return if (lang.isBlank()) "🌍" else LanguageSupport.shortLabel(lang)
    }

    private fun cycleLanguage() {
        val list = prefs.languages
        if (list.size < 2) {
            showMessage(if (list.isEmpty()) "Hold this key to choose your languages" else
                "Only one language. Hold this key to add more.")
            return
        }
        if (engine.isListening) engine.stop()
        val next = prefs.cycleLanguage()
        langKey?.text = langLabel()
        showMessage("Language: ${LanguageSupport.displayName(next)}")
    }

    private fun openSettings(tab: Int = MainActivity.TAB_HOME) {
        startActivity(Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_TAB, tab)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }
}

/** Round mic button that glows and pulses with your voice while listening. */
class MicView(context: android.content.Context) : View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private var listening = false
    private var level = 0f

    fun setListening(on: Boolean) {
        listening = on
        if (!on) level = 0f
        invalidate()
    }

    fun setLevel(rmsDb: Float) {
        // rmsDb is roughly -2..10; map to 0..1 and smooth.
        val target = ((rmsDb + 2f) / 12f).coerceIn(0f, 1f)
        level = level * 0.6f + target * 0.4f
        if (listening) invalidate()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f * 0.78f

        if (listening) {
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Color.argb(70, 229, 72, 77)
            canvas.drawCircle(cx, cy, r * (1f + 0.28f * level), paint)
        }
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = if (listening) 0xFFE5484D.toInt() else 0xFF5B4BDB.toInt()
        canvas.drawCircle(cx, cy, r, paint)

        // Mic glyph.
        paint.color = Color.WHITE
        val w = r * 0.36f
        val h = r * 0.72f
        val top = cy - h * 0.62f
        canvas.drawRoundRect(cx - w / 2, top, cx + w / 2, top + h * 0.78f, w / 2, w / 2, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = r * 0.08f
        paint.strokeCap = android.graphics.Paint.Cap.ROUND
        val arcR = w * 0.95f
        val arcCy = top + h * 0.45f
        canvas.drawArc(cx - arcR, arcCy - arcR, cx + arcR, arcCy + arcR, 20f, 140f, false, paint)
        canvas.drawLine(cx, arcCy + arcR, cx, arcCy + arcR + h * 0.18f, paint)
    }
}
