package com.utter.voice

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * The floating Utter bubble: dictate into any app while keeping your usual keyboard
 * (e.g. Samsung Keyboard). It appears next to the keyboard when you're typing; tap it,
 * speak, tap again, and the cleaned-up text is put into the text box you're in.
 *
 * This is an accessibility service because that's the only way Android lets an app
 * see which text box is focused and put text into it. Utter doesn't read the screen
 * for anything else.
 */
class BubbleService : AccessibilityService(), Dictation.Listener {

    companion object {
        fun isEnabled(context: Context): Boolean {
            val list = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = ComponentName(context, BubbleService::class.java)
            return list.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var wm: WindowManager
    private lateinit var dictation: Dictation
    private val main = Handler(Looper.getMainLooper())
    private var whisper: WhisperDictation? = null
    private var engine: SpeechEngine? = null
    private var notice: String? = null

    private var root: LinearLayout? = null
    private var mic: MicView? = null
    private var label: TextView? = null
    private val params = WindowManager.LayoutParams()
    private var shown = false
    private var keyboardTop = -1
    private var right = true

    /** Phrases heard so far in this dictation. */
    private val phrases = mutableListOf<String>()
    /** The text box that was focused when dictation started. */
    private var target: AccessibilityNodeInfo? = null
    private var targetPackage: String? = null
    /** Between "stop" and the text being inserted (transcribing / polishing). */
    private var busySince = 0L
    private val busy get() = busySince != 0L && SystemClock.elapsedRealtime() - busySince < 90_000

    private val updateRunnable = Runnable { update() }
    private val hideLabel = Runnable { label?.visibility = android.view.View.GONE }

    private val dark get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        dictation = Dictation(this, this)
        update()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::prefs.isInitialized) return
        // Events come in bursts; look once things settle.
        main.removeCallbacks(updateRunnable)
        main.postDelayed(updateRunnable, 120)
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (shown) { styleLabel(); reposition() }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        main.removeCallbacksAndMessages(null)
        if (::dictation.isInitialized) {
            engine?.cancel()
            dictation.cancel()
            whisper?.cancel()
        }
        hide()
    }

    // ------------------------------------------------------------------ when to show the bubble

    private val active get() = engine?.isListening == true || busy

    private fun update() {
        if (active) { if (shown) reposition(); return }

        val node = focusedEditable()
        var imeSeen = false
        var imeIsUtter = false
        keyboardTop = -1
        val wins = runCatching { windows }.getOrNull().orEmpty()
        for (w in wins) {
            if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            imeSeen = true
            val r = Rect()
            w.getBoundsInScreen(r)
            keyboardTop = r.top
            if (runCatching { w.root?.packageName }.getOrNull() == packageName) imeIsUtter = true
        }
        // The Utter keyboard has its own mic.
        val defaultIme = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
        if (defaultIme.startsWith("$packageName/")) imeIsUtter = true

        val show = prefs.bubbleEnabled && node != null && !imeIsUtter && (imeSeen || wins.isEmpty())
        if (show) { show(); reposition() } else hide()
    }

    private fun focusedEditable(): AccessibilityNodeInfo? =
        runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()?.takeIf { it.isEditable }

    // ------------------------------------------------------------------ the bubble window

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private val micSize get() = dp(56)

    @SuppressLint("ClickableViewAccessibility")
    private fun build() {
        val m = MicView(this).apply { contentDescription = "Utter: dictate" }
        val l = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxWidth = dp(250)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.START
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = android.view.View.GONE
        }
        val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        mic = m
        label = l
        root = r
        styleLabel()
        arrange()

        val slop = ViewConfiguration.get(this).scaledTouchSlop * 2
        var downX = 0f
        var downY = 0f
        var startY = 0
        var dragging = false
        m.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startY = params.y; dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) dragging = true
                    if (dragging) {
                        val nowRight = e.rawX > screen().x / 2
                        if (nowRight != right) { right = nowRight; arrange() }
                        params.y = startY + (e.rawY - downY).toInt()
                        params.gravity = Gravity.TOP or if (right) Gravity.END else Gravity.START
                        runCatching { wm.updateViewLayout(root, params) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        // Remember where the user likes it, relative to the keyboard.
                        prefs.bubbleRight = right
                        prefs.bubbleLiftDp = ((defaultY() - params.y) / resources.displayMetrics.density).toInt()
                        reposition()
                    } else {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onTap()
                    }
                }
            }
            true
        }
    }

    /** Label on the inner side of the mic. */
    private fun arrange() {
        val r = root ?: return
        r.removeAllViews()
        val gap = LinearLayout.LayoutParams(-2, -2).apply {
            if (right) rightMargin = dp(6) else leftMargin = dp(6)
        }
        if (right) {
            r.addView(label, gap)
            r.addView(mic, LinearLayout.LayoutParams(micSize, micSize))
        } else {
            r.addView(mic, LinearLayout.LayoutParams(micSize, micSize))
            r.addView(label, gap)
        }
    }

    private fun styleLabel() {
        label?.apply {
            setTextColor(if (dark) 0xFFECEAF4.toInt() else 0xFF1C1B22.toInt())
            background = GradientDrawable().apply {
                setColor(if (dark) 0xF02E2C38.toInt() else 0xF5FFFFFF.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), if (dark) 0x33FFFFFF else 0x22000000)
            }
        }
    }

    private fun show() {
        if (shown) return
        if (root == null) build()
        right = prefs.bubbleRight
        arrange()
        params.apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            // Never take focus: the text box must keep it (and your keyboard stays open).
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            format = PixelFormat.TRANSLUCENT
            x = dp(8)
            if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
        }
        computePosition()
        try {
            wm.addView(root, params)
            shown = true
        } catch (e: Exception) {
            shown = false
        }
    }

    private fun hide() {
        if (!shown) return
        runCatching { wm.removeView(root) }
        shown = false
    }

    private fun screen(): Point =
        if (Build.VERSION.SDK_INT >= 30) {
            wm.currentWindowMetrics.bounds.let { Point(it.width(), it.height()) }
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            Point(dm.widthPixels, dm.heightPixels)
        }

    /** Default spot: just above the keyboard, high enough not to cover the app's send button. */
    private fun defaultY(): Int {
        val base = if (keyboardTop > 0) keyboardTop else (screen().y * 0.62f).toInt()
        return base - micSize - dp(72)
    }

    private fun computePosition() {
        val h = screen().y
        params.gravity = Gravity.TOP or if (right) Gravity.END else Gravity.START
        params.y = (defaultY() - dp(prefs.bubbleLiftDp)).coerceIn(dp(48), h - micSize - dp(8))
    }

    private fun reposition() {
        if (!shown) return
        computePosition()
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun say(text: String, error: Boolean = false, sticky: Boolean = false) {
        val l = label ?: return
        main.removeCallbacks(hideLabel)
        l.text = text
        l.setTextColor(if (error) 0xFFE5484D.toInt() else if (dark) 0xFFECEAF4.toInt() else 0xFF1C1B22.toInt())
        l.visibility = android.view.View.VISIBLE
        if (!sticky) main.postDelayed(hideLabel, if (error) 6000 else 3500)
    }

    // ------------------------------------------------------------------ dictation

    private fun onTap() {
        val e = engine
        if (e != null && e.isListening) { e.stop(); return }
        if (busy) { say("Still writing… one moment"); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            say("Open Utter and allow the microphone first", error = true)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        target = focusedEditable()
        targetPackage = target?.packageName?.toString()
        phrases.clear()
        val c = Engines.choose(this, prefs, this, dictation, whisper)
        c.whisper?.let { whisper = it }
        notice = c.notice
        engine = c.engine
        c.engine.start(prefs.activeLanguage, prefs.preferOffline, prefs.autoPunctuation)
    }

    override fun onListeningChanged(listening: Boolean) {
        mic?.setListening(listening)
        if (listening) {
            say(notice ?: "Listening… tap the bubble when you're done", sticky = true)
            notice = null
        } else {
            busySince = SystemClock.elapsedRealtime()
            if (phrases.isEmpty()) say("✍️  Writing…", sticky = true)
        }
    }

    override fun onPartial(text: String) {
        say((phrases + text).joinToString(" "), sticky = true)
    }

    override fun onPhrase(text: String) {
        if (TextCleaner.isScratchCommand(text)) {
            if (phrases.isNotEmpty()) phrases.removeAt(phrases.lastIndex)
            say(phrases.joinToString(" ").ifEmpty { "Removed." }, sticky = engine?.isListening == true)
            return
        }
        phrases += text
        say(phrases.joinToString(" "), sticky = true)
    }

    override fun onLevel(rmsDb: Float) {
        mic?.setLevel(rmsDb)
    }

    override fun onInfo(message: String) {
        say(message, sticky = engine?.isListening == true)
    }

    override fun onError(message: String) {
        say(message, error = true)
        if (engine?.isListening != true) finish()
    }

    override fun onFinished() = finish()

    private fun finish() {
        busySince = 0L
        val raw = phrases.joinToString(" ")
        phrases.clear()
        if (raw.isBlank()) return
        val before = currentTarget()?.let { fieldState(it) }?.let { it.text.substring(0, it.start) }
        var local = TextCleaner.clean(raw, before, prefs.cleanerOptions())
        if (local.isBlank()) return
        val useAi = prefs.aiEnabled && prefs.aiBaseUrl.isNotBlank() &&
            !(prefs.effectiveAiKey.isBlank() && prefs.aiBaseUrl.contains("groq.com"))
        if (!useAi) {
            if (prefs.autoPunctuation) local += TextCleaner.sentenceEnd(local) ?: ""
            insert(local)
            return
        }
        busySince = SystemClock.elapsedRealtime()
        say("✨ Polishing…", sticky = true)
        AiPolisher.polish(local, prefs, targetPackage) { result ->
            busySince = 0L
            insert(result.getOrNull() ?: local)
            if (result.isFailure) {
                say("AI polish failed (${result.exceptionOrNull()?.message?.take(80)}). Typed without AI.", error = true)
            }
        }
    }

    // ------------------------------------------------------------------ putting the text in

    /** [sure] = false when the cursor position can't be trusted (paste instead of rewriting). */
    private class FieldState(val text: String, val start: Int, val end: Int, val sure: Boolean = true)

    /** The focused text box, or the one dictation started in. */
    private fun currentTarget(): AccessibilityNodeInfo? {
        focusedEditable()?.let { return it }
        val t = target ?: return null
        return t.takeIf { runCatching { it.refresh() }.getOrDefault(false) }
    }

    /** The box's text and cursor, or null if it can't be read (e.g. passwords). */
    private fun fieldState(node: AccessibilityNodeInfo): FieldState? {
        if (node.isPassword) return null
        var text = node.text?.toString() ?: ""
        // Empty boxes often report their placeholder ("Message", "Type a message"...) as text.
        if (Build.VERSION.SDK_INT >= 26) {
            if (node.isShowingHintText || (text.isNotEmpty() && text == node.hintText?.toString())) text = ""
        }
        if (text.isNotEmpty() && text == node.contentDescription?.toString()) text = ""
        if (text.isEmpty()) return FieldState("", 0, 0)
        val s = node.textSelectionStart
        val e = node.textSelectionEnd
        // No cursor info, or the cursor at 0 (which is also how an empty box showing a
        // placeholder looks): we can't tell if the text is real, so paste at the cursor.
        if (s < 0 || e < 0 || s > text.length || e > text.length || (s == 0 && e == 0)) {
            return FieldState("", 0, 0, sure = false)
        }
        return FieldState(text, minOf(s, e), maxOf(s, e))
    }

    private fun insert(text: String) {
        val node = currentTarget()
        if (node == null) {
            copy(text.trim())
            say("Copied — tap a text box and paste it")
            prefs.addHistory(text)
            return
        }
        val st = fieldState(node)
        if (st != null && st.sure) {
            val before = st.text.substring(0, st.start)
            val after = st.text.substring(st.end)
            val piece = TextCleaner.fitToContext(text, before)
            val ins = piece + if (after.isNotEmpty() && after.first().isLetterOrDigit()) " " else ""
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, before + ins + after)
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) && landed(node, piece)) {
                val cursor = before.length + ins.length
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                })
                done(piece)
                return
            }
        }
        // Some apps don't allow setting text directly: paste it instead.
        val piece = TextCleaner.fitToContext(text, st?.let { it.text.substring(0, it.start) })
        copy(piece)
        if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) done(piece)
        else {
            say("Copied — long-press the text box and tap Paste")
            prefs.addHistory(piece)
        }
    }

    /** Did the app really take the text? (Some say yes and ignore it.) */
    private fun landed(node: AccessibilityNodeInfo, piece: String): Boolean {
        runCatching { node.refresh() }
        val now = node.text?.toString() ?: return true
        return now.contains(piece.trim().take(40))
    }

    private fun done(piece: String) {
        prefs.addHistory(piece)
        main.postDelayed(hideLabel, 2500)
    }

    private fun copy(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Utter", text))
    }
}
