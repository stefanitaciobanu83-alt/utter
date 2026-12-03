package com.utter.voice

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/** Setup + settings, in four tabs. Built in code to keep the project small. */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_HOME = 0
        const val TAB_LANGUAGES = 1
        const val TAB_SETTINGS = 2
        const val TAB_HISTORY = 3
        private const val REQ_MIC = 1
        private val TABS = listOf("🏠" to "Home", "🌐" to "Languages", "⚙" to "Settings", "🕘" to "History")
    }

    private lateinit var prefs: Prefs
    private lateinit var header: TextView
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var tabBar: LinearLayout
    private var tab = TAB_HOME
    private var crashMode = false

    // Update state
    private var update: Updater.Available? = null
    private var updateStatus: String? = null
    private var updateBusy = false
    private var updateFailed = false

    // Languages tab state
    private var langStatus: LanguageSupport.Status? = null
    private var langStatusLoaded = false
    private val downloading = mutableMapOf<String, String>()
    private var addListBox: LinearLayout? = null
    private var langFilter = ""

    // ---- colours
    private val dark get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val pageBg get() = if (dark) 0xFF141318.toInt() else 0xFFF4F2FA.toInt()
    private val cardBg get() = if (dark) 0xFF221F2A.toInt() else 0xFFFFFFFF.toInt()
    private val fg get() = if (dark) 0xFFEDEAF6.toInt() else 0xFF1C1B22.toInt()
    private val muted get() = if (dark) 0xFFA29DB4.toInt() else 0xFF676279.toInt()
    private val accent get() = if (dark) 0xFF7A6BF0.toInt() else 0xFF5B4BDB.toInt()
    private val accentSoft get() = if (dark) 0xFF2F2A4A.toInt() else 0xFFE9E6FB.toInt()
    private val good = 0xFF2E9E5B.toInt()
    private val ripple get() = if (dark) 0x33FFFFFF else 0x22000000

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (showLastCrash()) return
        prefs = Prefs(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
            fitsSystemWindows = true
        }
        header = TextView(this).apply {
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(18), dp(20), dp(6))
        }
        root.addView(header)

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        scroll = ScrollView(this).apply { addView(content); isFillViewport = true }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        tabBar = LinearLayout(this).apply {
            setBackgroundColor(cardBg)
            elevation = dp(8).toFloat()
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        root.addView(tabBar, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        styleSystemBars()

        showTab(intent?.getIntExtra(EXTRA_TAB, TAB_HOME) ?: TAB_HOME)
        checkForUpdate(quiet = true)
        WhisperModels.onChange = { if (tab == TAB_SETTINGS && !isFinishing) render() }
        Updater.onInstallFailed = { msg ->
            updateBusy = false
            updateFailed = true
            updateStatus = "Update failed: $msg"
            if (!isFinishing) render()
        }
    }

    /** If the app crashed last time, show the error (with a copy button) instead of the normal screen. */
    private fun showLastCrash(): Boolean {
        val file = UtterApp.crashFile(this)
        if (!file.exists()) return false
        val report = runCatching { file.readText() }.getOrDefault("")
        file.delete()
        if (report.isBlank()) return false
        crashMode = true
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(20))
            fitsSystemWindows = true
        }
        box.addView(TextView(this).apply {
            text = "Sorry — Utter crashed last time"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            text = "Tap Copy and paste this into your chat with Claude so it can be fixed."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(8), 0, dp(12))
        })
        box.addView(android.widget.Button(this).apply {
            text = "Copy error details"
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Utter crash", report))
                Toast.makeText(this@MainActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(android.widget.Button(this).apply {
            text = "Continue to the app"
            setOnClickListener { recreate() }
        })
        box.addView(ScrollView(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = report
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextIsSelectable(true)
                typeface = Typeface.MONOSPACE
            })
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(box)
        return true
    }

    /** Must run after setContentView: the window's decor view doesn't exist before that. */
    private fun styleSystemBars() {
        runCatching {
            window.statusBarColor = pageBg
            window.navigationBarColor = cardBg
            if (!dark && android.os.Build.VERSION.SDK_INT >= 30) {
                val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(flags, flags)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (crashMode) return
        if (intent.hasExtra(EXTRA_TAB)) showTab(intent.getIntExtra(EXTRA_TAB, TAB_HOME))
    }

    override fun onResume() {
        super.onResume()
        if (crashMode) return
        // Back from Android's install prompt (e.g. cancelled): let the user try again.
        if (updateStatus?.startsWith("Installing") == true) { updateBusy = false; updateStatus = null }
        if (tab == TAB_LANGUAGES) loadLanguageStatus()
        render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (crashMode) return
        // The keyboard picker is a dialog; refresh setup once it closes.
        if (hasFocus && tab == TAB_HOME) render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED &&
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        ) {
            Toast.makeText(this, "Allow the microphone under Permissions", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        render()
    }

    // ------------------------------------------------------------------ tabs

    private fun showTab(t: Int) {
        tab = t.coerceIn(0, TABS.lastIndex)
        if (tab == TAB_LANGUAGES) loadLanguageStatus()
        buildTabBar()
        render()
        scroll.scrollTo(0, 0)
    }

    private fun buildTabBar() {
        tabBar.removeAllViews()
        TABS.forEachIndexed { i, (icon, label) ->
            val selected = i == tab
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
                background = rippleBg(if (selected) accentSoft else cardBg, dp(16).toFloat())
                setOnClickListener { showTab(i) }
                contentDescription = label
            }
            item.addView(TextView(this).apply {
                text = icon
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            })
            item.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (selected) accent else muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            })
            tabBar.addView(item, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
    }

    private fun render() {
        content.removeAllViews()
        addListBox = null
        header.text = TABS[tab].second.let { if (tab == TAB_HOME) "Utter" else it }
        when (tab) {
            TAB_HOME -> renderHome()
            TAB_LANGUAGES -> renderLanguages()
            TAB_SETTINGS -> renderSettings()
            TAB_HISTORY -> renderHistory()
        }
    }

    // ------------------------------------------------------------------ Home

    private fun renderHome() {
        subtitle("Free voice typing for every app. Speak naturally — Utter types clean text.")

        update?.let { u ->
            val c = card()
            row(c, "Update available", updateStatus ?: "Version ${u.versionName} is ready to install",
                leading = badge("↑", accent))
            if (!updateBusy) primaryButton(c, "Update now") { startUpdate() }
            if (updateFailed) secondaryButton(c, "Download in browser instead") { openUpdateInBrowser() }
        }

        val mic = hasMic()
        val enabled = isEnabled()
        val selected = isSelected()

        val bubbleOn = BubbleService.isEnabled(this)

        val setup = card()
        if (mic && enabled && selected) {
            row(setup, "Utter is ready", "Open any app, tap a text box, then tap the purple mic.",
                leading = badge("✓", good))
        } else if (mic && bubbleOn) {
            row(setup, "Utter is ready", "Open any app, tap a text box, then tap the purple bubble next to your keyboard.",
                leading = badge("✓", good))
        } else {
            cardTitle(setup, "Get started")
            stepRow(setup, 1, "Allow the microphone", "So Utter can hear you", mic)
            stepRow(setup, 2, "Turn on the Utter keyboard", "Switch on \"Utter Voice Keyboard\" in the list", enabled)
            stepRow(setup, 3, "Switch to Utter", "Pick Utter as your keyboard", selected)
            when {
                !mic -> primaryButton(setup, "Allow microphone") {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                }
                !enabled -> primaryButton(setup, "Open keyboard settings") {
                    startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                }
                else -> primaryButton(setup, "Choose keyboard") { showKeyboardPicker() }
            }
        }

        val bubble = card()
        if (bubbleOn) {
            row(bubble, "Floating bubble is on",
                "Keep your usual keyboard. Tap the purple bubble next to it, speak, then tap it again. Drag it to move it.",
                leading = badge("🫧", good))
            switchRow(bubble, "Show the bubble", "Turn off to hide it for now", prefs.bubbleEnabled) { prefs.bubbleEnabled = it }
            secondaryButton(bubble, "Accessibility settings") { openAccessibility() }
        } else {
            cardTitle(bubble, "Keep your own keyboard")
            hint(bubble, "Turn on the floating bubble to dictate with Utter while you type with Samsung Keyboard " +
                "(or any other keyboard). A small mic appears next to your keyboard: tap it, speak, tap it again.")
            tip(bubble, "1️⃣", "Tap \"Turn on the bubble\", then Installed apps (or Downloaded apps) → " +
                "Utter dictation bubble → turn it on → Allow.")
            tip(bubble, "🔒", "Greyed out or \"Restricted setting\"? Android blocks this for apps not from the Play Store. " +
                "Tap \"Open App info\" → ⋮ (top right) → Allow restricted settings, then try again.")
            tip(bubble, "👀", "Utter only looks at which text box you're in, to put your words there. Nothing else on your screen is read.")
            primaryButton(bubble, "Turn on the bubble") { openAccessibility() }
            secondaryButton(bubble, "Open App info") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
            }
        }

        val tryIt = card()
        cardTitle(tryIt, "Try it here")
        tryIt.addView(EditText(this).apply {
            hint = "Tap here, then tap the mic on the keyboard…"
            minLines = 3
            gravity = Gravity.TOP
            setTextColor(fg)
            setHintTextColor(muted)
            background = roundedBg(pageBg, dp(12).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })
        if (selected) secondaryButton(tryIt, "Switch keyboard") { showKeyboardPicker() }

        val tips = card()
        cardTitle(tips, "How to use it")
        tip(tips, "🎤", "Tap the mic to start, tap again to stop. Or hold it while you talk.")
        tip(tips, "✍️", "Say \"comma\", \"period\", \"question mark\", \"new line\" or \"new paragraph\".")
        tip(tips, "🇷🇴", "În română: \"virgulă\", \"punct\", \"semnul întrebării\", \"două puncte\", \"rând nou\", \"paragraf nou\".")
        tip(tips, "↩️", "Say \"scratch that\" (or \"șterge asta\") to delete what you just said.")
        tip(tips, "🌐", "The language key (e.g. EN) switches language. Hold it to manage languages.")
        tip(tips, "⌨️", "Tap 🌐 at the top left to go back to your normal keyboard.")
    }

    private fun stepRow(parent: LinearLayout, n: Int, title: String, sub: String, done: Boolean) {
        row(parent, title, if (done) "Done" else sub,
            leading = if (done) badge("✓", good) else badge(n.toString(), accent),
            titleColor = if (done) muted else fg)
    }

    private fun tip(parent: LinearLayout, icon: String, text: String) {
        val r = LinearLayout(this).apply {
            gravity = Gravity.TOP
            setPadding(0, dp(8), 0, dp(8))
        }
        r.addView(TextView(this).apply {
            this.text = icon
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(0, 0, dp(12), 0)
        })
        r.addView(TextView(this).apply {
            this.text = text
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(r)
    }

    // ------------------------------------------------------------------ Languages

    private fun loadLanguageStatus() {
        LanguageSupport.query(this) { s ->
            langStatus = s
            langStatusLoaded = true
            if (tab == TAB_LANGUAGES && !isFinishing) render()
        }
    }

    private fun renderLanguages() {
        subtitle("Choose the languages you speak. On the keyboard, tap the language key to switch between them.")

        val mine = prefs.languages
        val active = prefs.activeLanguage
        val my = card()
        cardTitle(my, "Your languages")
        if (mine.isEmpty()) {
            row(my, "Phone default", "${LanguageSupport.displayName(Locale.getDefault().toLanguageTag())} · add languages below",
                leading = badge("✓", accent))
        }
        for (tag in mine) {
            val isActive = tag == active
            val trailing = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            if (canDownload(tag)) trailing.addView(pill("Download", filled = true) { startDownload(tag) })
            trailing.addView(pill("✕", filled = false) {
                prefs.languages = prefs.languages - tag
                render()
            }.apply { contentDescription = "Remove ${LanguageSupport.displayName(tag)}" },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
            row(my, LanguageSupport.displayName(tag),
                (if (isActive) "In use · " else "") + statusText(tag),
                leading = badge(LanguageSupport.shortLabel(tag), if (isActive) accent else muted),
                trailing = trailing) {
                prefs.activeLanguage = tag
                render()
            }
        }
        if (mine.size > 1) hint(my, "Tap a language to use it now.")

        val offline = card()
        cardTitle(offline, "Offline")
        switchRow(offline, "Prefer offline recognition",
            "Private and works without internet, once a language is downloaded", prefs.preferOffline) {
            prefs.preferOffline = it
        }
        if (!LanguageSupport.canDownloadInApp(this)) {
            hint(offline, "This phone downloads offline languages in the Google app.")
            secondaryButton(offline, "Manage offline languages") {
                if (!LanguageSupport.openOfflineSettings(this)) toast("Couldn't open offline settings")
                else toast("Choose a language to download")
            }
        }

        val add = card()
        cardTitle(add, "Add a language")
        val search = EditText(this).apply {
            hint = "🔍  Search languages"
            setText(langFilter)
            setSingleLine()
            setTextColor(fg)
            setHintTextColor(muted)
            background = roundedBg(pageBg, dp(12).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    langFilter = s?.toString().orEmpty()
                    fillAddList()
                }
            })
        }
        add.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        addListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add.addView(addListBox)
        fillAddList()
    }

    private fun fillAddList() {
        val box = addListBox ?: return
        box.removeAllViews()
        if (LanguageSupport.canQuery() && !langStatusLoaded) {
            hint(box, "Checking which languages your phone supports…")
            return
        }
        val mine = prefs.languages.toSet()
        // What the phone reports, plus common languages it may not list (they can still work online).
        val reported = langStatus?.all().orEmpty()
        val reportedLangs = reported.map { Locale.forLanguageTag(it).language }.toSet()
        val source = reported + LanguageSupport.COMMON.filter { Locale.forLanguageTag(it).language !in reportedLangs || it in reported }
        val q = langFilter.trim().lowercase()
        val list = source.filter { it !in mine }
            .map { it to LanguageSupport.displayName(it) }
            .filter { (tag, name) ->
                q.isEmpty() || name.lowercase().contains(q) || tag.lowercase().contains(q) ||
                    Locale.forLanguageTag(tag).displayName.lowercase().contains(q) ||
                    Locale.forLanguageTag(tag).getDisplayName(Locale.ENGLISH).lowercase().contains(q)
            }
            .sortedWith(compareByDescending<Pair<String, String>> { isOfflineReady(it.first) }.thenBy { it.second })
        if (list.isEmpty()) {
            hint(box, if (q.isEmpty()) "All available languages are already added." else "No language matches \"$langFilter\".")
            return
        }
        for ((tag, name) in list) {
            row(box, name, statusText(tag),
                leading = badge(LanguageSupport.shortLabel(tag), muted),
                trailing = pill("Add", filled = false) { addLanguage(tag) }) { addLanguage(tag) }
        }
    }

    private fun addLanguage(tag: String) {
        prefs.languages = prefs.languages + tag
        if (prefs.languages.size == 1) prefs.activeLanguage = tag
        toast("${LanguageSupport.displayName(tag)} added")
        if (canDownload(tag)) startDownload(tag) else render()
        scroll.post { scroll.smoothScrollTo(0, 0) }
    }

    private fun isOfflineReady(tag: String) = langStatus?.installed?.contains(tag) == true

    private fun canDownload(tag: String): Boolean {
        val s = langStatus ?: return false
        return LanguageSupport.canDownloadInApp(this) && tag in s.offlineCapable &&
            tag !in s.installed && tag !in s.pending && tag !in downloading
    }

    private fun statusText(tag: String): String {
        downloading[tag]?.let { return it }
        val s = langStatus ?: return if (LanguageSupport.canQuery()) "" else "Offline download: use \"Manage offline languages\""
        return when (tag) {
            in s.installed -> "✓ Works offline"
            in s.pending -> "Downloading…"
            in s.offlineCapable -> if (tag in s.online) "Online · can be downloaded for offline" else "Can be downloaded for offline"
            in s.online -> "Online only"
            else -> "Not listed by your phone · try it, it may work online"
        }
    }

    private fun startDownload(tag: String) {
        downloading[tag] = "Starting download…"
        render()
        LanguageSupport.download(this, tag, object : LanguageSupport.DownloadListener {
            override fun onProgress(percent: Int) {
                downloading[tag] = "Downloading… $percent%"
                if (tab == TAB_LANGUAGES) render()
            }
            override fun onDone(message: String) {
                downloading.remove(tag)
                toast("${LanguageSupport.displayName(tag)}: $message")
                loadLanguageStatus()
            }
            override fun onFailed(message: String) {
                downloading.remove(tag)
                toast("${LanguageSupport.displayName(tag)}: $message")
                loadLanguageStatus()
            }
        })
    }

    // ------------------------------------------------------------------ Settings

    private fun renderSettings() {
        renderEngineCard()

        val clean = card()
        cardTitle(clean, "Cleanup")
        switchRow(clean, "Remove filler words", "um, uh, hmm… / ăă, îî…", prefs.removeFillers) { prefs.removeFillers = it }
        switchRow(clean, "Remove stutters", "\"I I want\" → \"I want\"", prefs.removeRepeats) { prefs.removeRepeats = it }
        switchRow(clean, "Automatic punctuation", "Adds commas, periods and question marks for you",
            prefs.autoPunctuation) { prefs.autoPunctuation = it }
        switchRow(clean, "Spoken punctuation", "\"comma\", \"new line\"… / \"virgulă\", \"rând nou\"…", prefs.spokenPunctuation) { prefs.spokenPunctuation = it }
        switchRow(clean, "Auto-capitalise", "Capital letter at the start of sentences", prefs.autoCapitalize) { prefs.autoCapitalize = it }

        val kb = card()
        cardTitle(kb, "Keyboard")
        switchRow(kb, "Start listening right away", "The mic turns on when the keyboard opens", prefs.autoStart) { prefs.autoStart = it }

        val dict = card()
        cardTitle(dict, "Personal dictionary")
        val count = TextCleaner.parseDictionary(prefs.dictionary).size
        row(dict, "Words & shortcuts", "$count ${if (count == 1) "entry" else "entries"} · fix names, expand shortcuts",
            trailing = pill("Edit", filled = false) { editDictionary() }) { editDictionary() }

        val ai = card()
        cardTitle(ai, "AI polish (optional)")
        switchRow(ai, "Use AI polish", "Smarter grammar and fixes \"no wait, I mean…\"", prefs.aiEnabled) {
            prefs.aiEnabled = it
            render()
        }
        if (prefs.aiEnabled) {
            hint(ai, "Free options: a Groq key from console.groq.com, or Ollama on your computer " +
                "(e.g. http://192.168.1.10:11434/v1, no key needed).")
            field(ai, "API address", prefs.aiBaseUrl) { prefs.aiBaseUrl = it }
            field(ai, "API key", prefs.aiKey, password = true,
                hintText = if (prefs.groqKey.isNotBlank()) "Blank = use your Groq key" else null) { prefs.aiKey = it }
            field(ai, "Model", prefs.aiModel, hintText = "Blank = choose automatically") { prefs.aiModel = it }
            field(ai, "Style (optional)", prefs.aiStyle, hintText = "e.g. casual tone, British spelling") { prefs.aiStyle = it }
        } else {
            hint(ai, "Off: nothing you say is sent anywhere by Utter.")
        }

        val upd = card()
        cardTitle(upd, "Updates")
        val sub = updateStatus ?: update?.let { "Version ${it.versionName} is available" } ?: "Tap to check for a newer version"
        row(upd, "Utter ${Updater.installedVersionName(this)}", sub, leading = badge("↑", if (update != null) accent else muted))
        if (!updateBusy) {
            if (update != null) primaryButton(upd, "Update now") { startUpdate() }
            else secondaryButton(upd, "Check for updates") { checkForUpdate(quiet = false) }
            if (updateFailed) secondaryButton(upd, "Download in browser instead") { openUpdateInBrowser() }
        }

        val about = card()
        row(about, "Utter 1.0", "Free, no account, no ads. Your settings and history stay on this phone.")
    }

    private fun renderEngineCard() {
        val c = card()
        cardTitle(c, "Speech engine")
        val choice = prefs.engine
        fun engineRow(id: String, title: String, sub: String, onPick: () -> Unit = {}) {
            val on = choice == id
            row(c, title, sub, leading = badge(if (on) "✓" else "", if (on) accent else muted)) {
                prefs.engine = id
                onPick()
                render()
            }
        }
        engineRow("android", "Android", "Live — words appear as you speak. Uses Google's speech service.")
        engineRow("groq", "Whisper Cloud (Groq)",
            "Fastest and most accurate, any language. Needs internet and a free Groq key; audio is sent to Groq.")
        engineRow("whisper", "Whisper on phone",
            "Private and offline. Slower; text appears a few seconds after you stop.") {
            if (WhisperModels.ALL.none { WhisperModels.isDownloaded(this, it) || WhisperModels.isDownloading(it) }) {
                toast("Download a Whisper model below")
            }
        }
        if (choice == "android") return

        if (choice == "groq") {
            hint(c, "Get a free key: console.groq.com → API Keys → Create API Key. Paste it here (it stays on this phone). " +
                "The same key also powers AI polish.")
            field(c, "Groq API key", prefs.groqKey, password = true) { prefs.groqKey = it; groqCheck = null }
            groqCheck?.let { hint(c, it) }
            secondaryButton(c, "Test key") { testGroqKey() }
            hint(c, "Optional: download an on-phone model below. Utter uses it automatically when you're " +
                "offline or Groq's free limit is reached.")
        } else {
            hint(c, "Choose a model. Bigger = more accurate but slower. Downloads once; Wi-Fi recommended.")
        }
        val selected = prefs.whisperModel
        for (m in WhisperModels.ALL) {
            val downloaded = WhisperModels.isDownloaded(this, m)
            val pct = WhisperModels.progress[m.id]
            val err = WhisperModels.errors[m.id]
            val isSelected = m.id == selected
            val status = when {
                pct != null -> "Downloading… $pct%"
                err != null -> "Download failed: $err"
                downloaded && isSelected -> "✓ In use · ${m.description}"
                downloaded -> "Downloaded · ${m.description}"
                else -> "~${m.sizeMb} MB · ${m.description}"
            }
            val trailing: View? = when {
                pct != null -> null
                !downloaded -> pill("Download", filled = isSelected) {
                    prefs.whisperModel = m.id
                    WhisperModels.download(this, m)
                    render()
                }
                else -> pill("Delete", filled = false) {
                    AlertDialog.Builder(this)
                        .setMessage("Delete the ${m.title} model (${m.sizeMb} MB)?")
                        .setPositiveButton("Delete") { _, _ -> WhisperModels.delete(this, m); render() }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            row(c, m.title + if (m.id == WhisperModels.DEFAULT_ID) " (recommended)" else "", status,
                leading = badge(if (isSelected) "✓" else "", if (isSelected) accent else muted),
                trailing = trailing) {
                prefs.whisperModel = m.id
                render()
            }
        }
        val chosen = WhisperModels.byId(selected)
        if (choice == "whisper" && chosen != null && !WhisperModels.isDownloaded(this, chosen) &&
            !WhisperModels.isDownloading(chosen)
        ) {
            hint(c, "Until a model is downloaded, Utter uses Android speech.")
        }
    }

    private var groqCheck: String? = null

    private fun testGroqKey() {
        val key = prefs.groqKey
        if (key.isBlank()) { groqCheck = "Paste your key first."; render(); return }
        groqCheck = "Checking…"
        render()
        kotlin.concurrent.thread(name = "utter-groq-check") {
            val problem = GroqWhisper.checkKey(key)
            runOnUiThread {
                groqCheck = problem ?: "✓ Key works. Whisper Cloud is ready."
                if (!isFinishing) render()
            }
        }
    }

    private fun editDictionary() {
        val edit = EditText(this).apply {
            setText(prefs.dictionary)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 6
            gravity = Gravity.TOP
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        val wrap = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(edit, LinearLayout.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(this)
            .setTitle("Personal dictionary")
            .setMessage("One per line:  what you say = what gets typed")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ -> prefs.dictionary = edit.text.toString(); render() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ History

    private fun renderHistory() {
        val items = prefs.history()
        if (items.isEmpty()) {
            val c = card()
            row(c, "Nothing yet", "Your last 50 dictations will show up here. They're stored only on this phone.")
            return
        }
        subtitle("Tap one to copy it.")
        for (item in items) {
            val c = card()
            c.background = rippleBg(cardBg, dp(16).toFloat())
            c.addView(TextView(this).apply {
                text = item
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 6
            })
            c.setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Utter", item))
                toast("Copied")
            }
        }
        secondaryButton(content, "Clear history") {
            AlertDialog.Builder(this)
                .setMessage("Delete all dictation history?")
                .setPositiveButton("Delete") { _, _ -> prefs.clearHistory(); render() }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    // ------------------------------------------------------------------ updates

    private fun checkForUpdate(quiet: Boolean) {
        if (updateBusy) return
        if (!quiet) { updateStatus = "Checking…"; updateBusy = true; render() }
        Updater.check(this) { result ->
            if (isFinishing || isDestroyed) return@check
            updateBusy = false
            result.onSuccess { found ->
                update = found
                updateStatus = if (found == null && !quiet) "You have the latest version" else null
            }.onFailure {
                updateStatus = if (quiet) null else "Couldn't check: ${it.message}"
            }
            if (!quiet || update != null) render()
        }
    }

    private fun openUpdateInBrowser() {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updater.APK_URL)))
        toast("When it finishes downloading, tap Utter.apk and choose Update")
    }

    override fun onDestroy() {
        if (!crashMode && Updater.onInstallFailed != null) Updater.onInstallFailed = null
        if (!crashMode) WhisperModels.onChange = null
        super.onDestroy()
    }

    private fun startUpdate() {
        if (!Updater.canInstall(this)) {
            AlertDialog.Builder(this)
                .setTitle("Allow updates")
                .setMessage("Android needs your OK once for Utter to install its own updates.\n\n" +
                    "On the next screen, switch on \"Allow from this source\", then come back and tap Update again.")
                .setPositiveButton("Open settings") { _, _ -> Updater.openInstallPermission(this) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        updateBusy = true
        updateStatus = "Downloading…"
        render()
        var lastShown = -1
        Updater.downloadAndInstall(this,
            onProgress = { pct ->
                if (pct / 5 != lastShown) {
                    lastShown = pct / 5
                    updateStatus = if (pct >= 100) "Installing… confirm on the next screen" else "Downloading… $pct%"
                    if (!isFinishing) render()
                }
            },
            onError = { msg ->
                updateBusy = false
                updateFailed = true
                updateStatus = "Update failed: $msg"
                if (!isFinishing) render()
            })
    }

    // ------------------------------------------------------------------ setup checks

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun isEnabled(): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun isSelected(): Boolean {
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
        return current.startsWith("$packageName/")
    }

    private fun openAccessibility() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { toast("Open Settings → Accessibility") }
    }

    private fun showKeyboardPicker() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    // ------------------------------------------------------------------ view helpers

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(color: Int, radius: Float) =
        GradientDrawable().apply { setColor(color); cornerRadius = radius }

    private fun rippleBg(color: Int, radius: Float) =
        RippleDrawable(ColorStateList.valueOf(ripple), roundedBg(color, radius), roundedBg(0xFFFFFFFF.toInt(), radius))

    private fun subtitle(text: String) {
        content.addView(TextView(this).apply {
            this.text = text
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(4), 0, dp(4), dp(12))
        })
    }

    private fun card(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBg(cardBg, dp(16).toFloat())
            isClickable = false
        }
        content.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        return c
    }

    private fun cardTitle(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        })
    }

    private fun hint(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, dp(6))
        })
    }

    private fun badge(text: String, color: Int): TextView = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (text.length > 2) 11f else 14f)
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
    }

    /** A tappable list row: [leading] title/subtitle [trailing]. */
    private fun row(
        parent: LinearLayout, title: String, sub: String?,
        leading: View? = null, trailing: View? = null, titleColor: Int = fg,
        onClick: (() -> Unit)? = null,
    ): LinearLayout {
        val r = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            if (onClick != null) {
                background = rippleBg(0x00000000, dp(12).toFloat())
                setOnClickListener { onClick() }
            }
        }
        if (leading != null) {
            r.addView(leading, (leading.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-2, -2))
                .apply { rightMargin = dp(14) })
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        })
        if (!sub.isNullOrBlank()) {
            texts.addView(TextView(this).apply {
                text = sub
                setTextColor(muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(0, dp(2), 0, 0)
            })
        }
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        if (trailing != null) {
            (trailing.parent as? ViewGroup)?.removeView(trailing)
            r.addView(trailing, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) })
        }
        parent.addView(r, LinearLayout.LayoutParams(-1, -2))
        return r
    }

    private fun switchRow(parent: LinearLayout, title: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit) {
        val sw = Switch(this).apply {
            isChecked = value
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        row(parent, title, sub, trailing = sw) { sw.toggle() }
    }

    private fun pill(text: String, filled: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        minWidth = dp(44)
        minHeight = dp(40)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (filled) 0xFFFFFFFF.toInt() else accent)
        background = rippleBg(if (filled) accent else accentSoft, dp(20).toFloat())
        setOnClickListener { onClick() }
    }

    private fun primaryButton(parent: LinearLayout, text: String, onClick: () -> Unit) {
        parent.addView(pill(text, filled = true, onClick).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(10) })
    }

    private fun secondaryButton(parent: LinearLayout, text: String, onClick: () -> Unit) {
        parent.addView(pill(text, filled = false, onClick).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
    }

    private fun field(
        parent: LinearLayout, label: String, value: String,
        password: Boolean = false, hintText: String? = null, onChange: (String) -> Unit,
    ) {
        parent.addView(TextView(this).apply {
            text = label
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(4), dp(10), 0, dp(4))
        })
        parent.addView(EditText(this).apply {
            setText(value)
            hint = hintText
            setSingleLine()
            setTextColor(fg)
            setHintTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = roundedBg(pageBg, dp(12).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
            })
        }, LinearLayout.LayoutParams(-1, -2))
    }
}
