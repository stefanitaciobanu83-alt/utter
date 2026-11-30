# Utter — free voice keyboard for Android

Tap the mic in any app, talk naturally, and Utter types clean text:

- **Filler words removed** (um, uh, hmm) and **stutters fixed** ("I I want" → "I want")
- **Spoken punctuation**: "comma", "period", "question mark", "new line", "new paragraph"…
- **"Scratch that"** deletes the last thing you said
- **Smart spacing and capitals** based on the text already in the field
- **Personal dictionary**: fix names it mishears, or add shortcuts (`my email = me@example.com`)
- **Hold to talk** (release to finish) or **tap to start / tap to stop**; keeps listening through pauses
- **Offline & private** by default, using your phone's built-in speech engine
- **Optional AI polish**: better grammar and handling of "no wait, I mean…" corrections, using any
  OpenAI-compatible API (Groq free tier, or Ollama on your own computer). Off by default.
- History of your last 50 dictations, stored only on the phone

No account, no subscription, no ads, no tracking.

## Get the APK

**Direct download:** https://github.com/stefanitaciobanu83-alt/utter/releases/latest/download/Utter.apk

### Option A: build it free on GitHub (no software needed)
1. Create a new repository on github.com and upload this folder's contents (or `git push` it).
2. Open the **Actions** tab. The "Build APK" workflow runs automatically.
3. When it finishes (about 3–5 minutes), open the run and download **Utter-apk** under *Artifacts*.
4. Unzip it, copy `app-release.apk` to your phone and open it. Allow "install unknown apps" when asked.

### Option B: Android Studio
Open the folder in Android Studio and press **Run**, or run `./gradlew assembleRelease`.
The APK ends up in `app/build/outputs/apk/release/`.

## Set up on the phone
1. Open **Utter** and tap **1. Allow microphone**.
2. Tap **2. Turn on the Utter keyboard** and switch on "Utter Voice Keyboard".
3. Tap **3. Switch to Utter**.
4. For offline use, tap **Download offline voice packs** and download your language.

Keep your normal keyboard too. The 🌐 key on Utter switches back and forth.

## Notes
- Speech recognition comes from your phone's speech service (usually the Google app). If dictation
  says "no speech recognition service", install or enable the Google app.
- How accurate it is depends on that engine. The AI polish option closes most of the gap with paid apps.

## Project layout
| File | What it does |
|---|---|
| `UtterKeyboard.kt` | The keyboard (mic button, keys, inserting text) |
| `Dictation.kt` | Continuous listening on top of Android's `SpeechRecognizer` |
| `TextCleaner.kt` | Fillers, punctuation, capitals, spacing, dictionary (unit-tested) |
| `AiPolisher.kt` | Optional LLM cleanup |
| `MainActivity.kt` | Setup and settings screen |
| `Prefs.kt` | Settings and history storage |
