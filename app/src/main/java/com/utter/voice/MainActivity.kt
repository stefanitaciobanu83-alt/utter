package com.utter.voice

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Setup + settings screen. Everything is built in code to keep the project small. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout

    private lateinit var micStep: Button
    private lateinit var enableStep: Button
    private lateinit var pickStep: Button
    private lateinit var historyBox: LinearLayout

    private lateinit var language: EditText
    private lateinit var dictionary: EditText
    private lateinit var aiUrl: EditText
    private lateinit var aiKey: EditText
    private lateinit var aiModel: EditText
    private lateinit var aiStyle: EditText

    private val dark get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val fg get() = if (dark) 0xFFECEAF4.toInt() else 0xFF1C1B22.toInt()
    private val muted get() = if (dark) 0xFF9E9AAE.toInt() else 0xFF6B6780.toInt()
    private val card get() = if (dark) 0xFF26242E.toInt() else 0xFFFFFFFF.toInt()
    private val pageBg get() = if (dark) 0xFF1C1B22.toInt() else 0xFFF4F2FA.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        title = getString(R.string.app_name)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(pageBg)
            addView(root)
        }
        setContentView(scroll)

        header("Free voice typing for every app",
            "Tap the mic, speak naturally, and Utter types clean text — fillers removed, punctuation fixed. " +
                "Uses your phone's built-in speech engine. No account, no subscription.")

        // ---- Setup
        val setup = section("Setup")
        micStep = stepButton(setup) { requestMic() }
        enableStep = stepButton(setup) { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        pickStep = stepButton(setup) {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
        note(setup, "Tip: keep your normal keyboard too. Tap 🌐 on Utter to switch back and forth.")

        // ---- Try it
        val tryIt = section("Try it")
        tryIt.addView(EditText(this).apply {
            hint = "Tap here, switch to Utter, and start talking…"
            minLines = 3
            gravity = Gravity.TOP
            setTextColor(fg)
            setHintTextColor(muted)
        }, LinearLayout.LayoutParams(-1, -2))

        // ---- Cleanup
        val clean = section("Cleanup")
        toggle(clean, "Remove filler words (um, uh…)", prefs.removeFillers) { prefs.removeFillers = it }
        toggle(clean, "Remove stutters (\"I I want\")", prefs.removeRepeats) { prefs.removeRepeats = it }
        toggle(clean, "Spoken punctuation (\"comma\", \"new line\"…)", prefs.spokenPunctuation) { prefs.spokenPunctuation = it }
        toggle(clean, "Auto-capitalise sentences", prefs.autoCapitalize) { prefs.autoCapitalize = it }

        // ---- Speech
        val speech = section("Speech")
        toggle(speech, "Prefer offline recognition (private, works without internet)", prefs.preferOffline) { prefs.preferOffline = it }
        toggle(speech, "Start listening as soon as the keyboard opens", prefs.autoStart) { prefs.autoStart = it }
        language = field(speech, "Language (e.g. en-US, ro-RO, es-ES). Blank = phone default", prefs.language)
        speech.addView(Button(this).apply {
            text = "Download offline voice packs"
            setOnClickListener { openVoiceSettings() }
        })

        // ---- Voice commands
        val cmds = section("Voice commands")
        note(cmds,
            "• \"comma\", \"period\" / \"full stop\", \"question mark\", \"exclamation mark\", \"colon\"\n" +
            "• \"new line\", \"new paragraph\"\n" +
            "• \"scratch that\" — removes the last thing you said\n" +
            "• Hold the mic to talk, release to finish. Or tap to start, tap again to stop.")

        // ---- Dictionary
        val dict = section("Personal dictionary & shortcuts")
        note(dict, "Fix names the engine gets wrong, or expand shortcuts. One per line: what you say = what gets typed")
        dictionary = field(dict, "", prefs.dictionary, multiLine = true)

        // ---- AI
        val ai = section("AI polish (optional)")
        note(ai,
            "Rewrites each dictation with an AI model for better grammar, and handles corrections like \"no wait…\". " +
            "Works with any OpenAI-compatible service. Free options: a Groq free-tier key (console.groq.com), " +
            "or Ollama running on your own computer (e.g. http://192.168.1.10:11434/v1, no key). " +
            "When this is off, nothing is sent anywhere by Utter.")
        toggle(ai, "Use AI polish", prefs.aiEnabled) { prefs.aiEnabled = it }
        aiUrl = field(ai, "API base URL", prefs.aiBaseUrl)
        aiKey = field(ai, "API key", prefs.aiKey, password = true)
        aiModel = field(ai, "Model", prefs.aiModel)
        aiStyle = field(ai, "Style instructions (optional), e.g. \"British spelling, casual tone\"", prefs.aiStyle, multiLine = true)

        // ---- History
        val hist = section("Recent dictations (tap to copy)")
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hist.addView(historyBox)
        hist.addView(Button(this).apply {
            text = "Clear history"
            setOnClickListener { prefs.clearHistory(); refreshHistory() }
        })
    }

    override fun onResume() {
        super.onResume()
        refreshSetup()
        refreshHistory()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The keyboard picker is a dialog; refresh once it closes.
        if (hasFocus) refreshSetup()
    }

    override fun onPause() {
        prefs.language = language.text.toString()
        prefs.dictionary = dictionary.text.toString()
        prefs.aiBaseUrl = aiUrl.text.toString()
        prefs.aiKey = aiKey.text.toString()
        prefs.aiModel = aiModel.text.toString()
        prefs.aiStyle = aiStyle.text.toString()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED &&
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        ) {
            // Permanently denied: send the user to the app's settings page.
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        refreshSetup()
    }

    // ------------------------------------------------------------------ setup state

    private fun requestMic() {
        if (!hasMic()) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun isEnabled(): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun isSelected(): Boolean {
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
        return current.startsWith("$packageName/")
    }

    private fun refreshSetup() {
        val mic = hasMic()
        val enabled = isEnabled()
        val selected = isSelected()
        micStep.text = if (mic) "✓  1. Microphone allowed" else "1. Allow microphone"
        enableStep.text = if (enabled) "✓  2. Utter keyboard turned on" else "2. Turn on the Utter keyboard"
        pickStep.text = if (selected) "✓  3. Utter is your current keyboard" else "3. Switch to Utter"
        micStep.isEnabled = !mic
        pickStep.isEnabled = enabled
    }

    private fun refreshHistory() {
        historyBox.removeAllViews()
        val items = prefs.history()
        if (items.isEmpty()) {
            note(historyBox, "Nothing yet. Your last 50 dictations will appear here, stored only on this phone.")
            return
        }
        for (item in items) {
            historyBox.addView(TextView(this).apply {
                text = item
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, dp(8), 0, dp(8))
                maxLines = 4
                setOnClickListener {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Utter", item))
                    Toast.makeText(this@MainActivity, "Copied", Toast.LENGTH_SHORT).show()
                }
            })
        }
    }

    private fun openVoiceSettings() {
        for (action in listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                startActivity(Intent(action))
                Toast.makeText(this, "Look for \"Offline speech recognition\" or \"Languages\"", Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------ view helpers

    private fun header(title: String, subtitle: String) {
        root.addView(TextView(this).apply {
            text = title
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = subtitle
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(6), 0, dp(8))
        })
    }

    private fun section(title: String): LinearLayout {
        root.addView(TextView(this).apply {
            text = title.uppercase()
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setPadding(dp(4), dp(20), 0, dp(8))
        })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply { setColor(card); cornerRadius = dp(14).toFloat() }
        }
        root.addView(box, LinearLayout.LayoutParams(-1, -2))
        return box
    }

    private fun stepButton(parent: LinearLayout, onClick: () -> Unit): Button {
        val b = Button(this).apply {
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { onClick() }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2))
        return b
    }

    private fun note(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, dp(6))
        })
    }

    @Suppress("DEPRECATION")
    private fun toggle(parent: LinearLayout, label: String, value: Boolean, onChange: (Boolean) -> Unit) {
        parent.addView(Switch(this).apply {
            text = label
            isChecked = value
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(10), 0, dp(10))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun field(
        parent: LinearLayout, label: String, value: String,
        multiLine: Boolean = false, password: Boolean = false,
    ): EditText {
        if (label.isNotEmpty()) {
            parent.addView(TextView(this).apply {
                text = label
                setTextColor(muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(10), 0, 0)
            })
        }
        val e = EditText(this).apply {
            setText(value)
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if (multiLine) { minLines = 3; gravity = Gravity.TOP }
        }
        parent.addView(e, LinearLayout.LayoutParams(-1, -2))
        return e
    }

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val REQ_MIC = 1
    }
}
