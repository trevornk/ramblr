<p align="center">
  <img src="docs/logo.svg" width="128" height="128" alt="Ramblr Logo">
</p>

# Ramblr

**Speak it. Tap once, ramble, tap again — clean text lands wherever your cursor is.**

Ramblr is an Android dictation app that puts a small floating mic on your screen. Tap it in any
app, talk however you actually talk, tap again — and polished text appears in the field you were
already typing in. No keyboard swap, no separate transcript window, no copy-paste.

<p align="center">
  <img src="docs/screenshots/hero.png" width="260" alt="Dictating into a Google Keep note with the Ramblr Voice keyboard showing Ready to dictate and the floating mic ring tucked at the screen edge">
</p>

- **Tap, ramble, tap.** One button, everywhere. No mode switching, no transcript to copy-paste.
- **On-device dictation if you want it.** On-device transcription *and* on-device cleanup — once
  models are installed and with cloud fallback off, your audio, dictated text, and recording-time
  pre-warming are not sent anywhere (even if cloud keys are saved).
- **Or route it through the best cloud models.** OpenAI, Gemini, Groq, OpenRouter, or any
  OpenAI-compatible endpoint for transcription; those plus Anthropic for cleanup — chained in
  whatever fallback order you configure, with your own API keys and no relay server in between.
- **Fastest of both worlds.** Instant on-device transcription plus cloud-grade cleanup, so
  dictation feels immediate and still reads like you meant to write it.
- **Cleanup styles that match how you talk.** Natural, Formal, Casual, Notes & lists, Email, Concise — or
  write your own. Ramblr strips the "ums," collapses your self-corrections, and keeps your meaning.
- **It learns your vocabulary.** Feed it your project names and jargon once; cleanup stops mangling
  them. It can even notice the words it keeps fixing and offer to remember them.

---

## Five ways to start dictating

Ramblr isn't just the floating button. Pick whichever fits the moment — most can be active at once.

<p align="center">
  <img src="docs/screenshots/invocation.png" width="230" alt="Other ways to start settings: Floating icon or System controls mode, system accessibility button, volume-keys hold, Quick Settings tile, and direct shortcut control">
  <img src="docs/screenshots/overlay-idle.png" width="230" alt="The floating mic ring expanded and idle at the edge of a Google Keep note">
  <img src="docs/screenshots/overlay-recording.png" width="230" alt="The floating ring recording in a Google Keep note, with Android's green microphone indicator in the status bar">
</p>

| # | Method | Needs Accessibility? | Best for |
|---|---|---|---|
| 1 | **Floating icon** (default) | Yes | Everyday use in any app. Tap the ring, talk, tap again. |
| 2 | **Ramblr Voice keyboard** | **No** | Apps where accessibility insertion is blocked, and anywhere you'd rather use a normal IME. |
| 3 | **System controls** (accessibility button / volume-key hold) | Yes | Hands-on-screen triggering without a visible ring. |
| 4 | **Quick Settings tile** | Yes | Starting dictation from the notification shade, ring or no ring. |
| 5 | **Select text → "Ramblr"** | **No** | Cleaning up, translating, or voice-editing text that's *already written*, in any app. |

**Floating icon**, **Voice keyboard**, and **Other ways to start** on the main settings screen are
where you choose between them.

### 1. Floating icon (default)

A draggable mic ring floats above other apps. Tap to record, tap to stop; the cleaned text is
inserted into whatever field had focus. Long-press does something useful depending on state — cancel
while transcribing, undo a just-inserted result, or open the style quick-menu when idle. Holding
while recording opens a **Continue recording** / **Pause recording** / **Stop and transcribe** /
**Discard recording** menu (**Long-press opens recording menu**, on by default). **Pause recording**
turns the microphone off and turns the icon yellow with a pause symbol; tap the icon to resume, or
hold it for **Resume recording**, **Stop and transcribe**, or **Discard recording**. **Pause
recording** isn't offered with live preview or cloud live transcription. If you'd rather an
accidental hold never throw away a dictation, turn off **Long-press cancels and undoes** in
Settings → Floating icon: holding then only opens the style menu (and does nothing while
transcribing).

It auto-hides ("peeks") to the screen edge when idle so it isn't in your way, and both the delay and
the look — size, border, fill, glyph color, or a fully custom icon image — are configurable.
**Show the icon** (Settings → Floating icon) can keep it always visible, or show it only while the
keyboard is open or a text field is selected.

### 2. Ramblr Voice keyboard — no Accessibility required

<p align="center">
  <img src="docs/screenshots/voice-keyboard.png" width="230" alt="The Ramblr Voice keyboard in an empty Google Keep note: Ready to dictate, cleanup style menu, and mic button">
</p>

A voice-only input method: mic, live status, a cleanup-style picker, three quick edit keys,
keyboard switcher, settings shortcut. It inserts text through Android's standard `InputConnection`,
so it works **with the accessibility service turned off entirely**.

- **Cleanup style chip** (beside the mic): shows the current style, or "Cleanup off". Tap it to
  switch cleanup on/off or pick a style without leaving the app — the same choices as the floating
  ring's long-press menu, and they stay in sync with it and with Settings. A change applies to the
  *next* dictation; the chip is disabled while one is recording or being processed.
- **Edit keys** for small corrections: **Backspace** (deletes the selection, or one character;
  hold to repeat), **Space**, and **Enter**. Enter inserts a new line in multi-line fields and runs
  the field's action (Search / Go / Done / Next …) in single-line ones. It never submits a
  multi-line field (e.g. a chat box), and while a dictation is in flight an Enter that would leave
  the field is held back so the form can't be sent before the dictated text arrives.

It is deliberately **not a full keyboard** — no letter, number, or symbol rows (the edit keys are only for fixing dictation), no swipe typing,
autocorrect, suggestions, clipboard, or emoji UI. Switch back to your usual keyboard to type.
The panel follows your system light/dark theme.

Password, PIN, and web-password fields disable the mic completely. Editors requesting Android's
"no personalized learning" flag still work, but those sessions are excluded from history, quality
logging, and vocabulary suggestions.

The floating icon follows the same rule: it won't start recording while a password field has focus
(it shows "Ramblr doesn't dictate into password fields"), and a dictation whose field turns out to
be a password field is discarded rather than inserted, copied, or saved to history.

### 3. System controls (accessibility button / volume keys)

Instead of an on-screen ring, trigger dictation from Android's own accessibility button/gesture, or
by holding both volume keys.

This mode uses a second service component, and there's a real trade-off worth knowing: turning off
the last bound Ramblr shortcut in system Settings **also disables the service itself** (an Android
`INVISIBLE_TOGGLE` behavior, not a Ramblr bug). Ramblr detects that state and shows a recovery
banner. Volume-key hold is restricted to this mode on purpose — binding it in floating-icon mode
would make your volume keys toggle the *service* instead of dictation.

*Power-user option:* granting `WRITE_SECURE_SETTINGS` via ADB lets Ramblr flip these bindings
in-app instantly and sidestep that trap. It's entirely optional — without it you get a one-tap
deep link into system Settings.

```bash
adb shell pm grant com.trevornk.ramblr android.permission.WRITE_SECURE_SETTINGS
```

### 4. Quick Settings tile

<p align="center">
  <img src="docs/screenshots/quick-settings-tile.png" width="230" alt="Android's add-tile dialog for the Ramblr Quick Settings tile">
</p>

Swipe down and tap the Ramblr tile to start or stop dictation. On Android 13+ the app asks the
system to add the tile for you; below that you'll get instructions to add it by hand. Android never
tells an app whether its tile was actually placed, so that settings row is a "how to add it" helper,
not a live status readout.

### 5. Select text → "Ramblr" (clean up or edit existing text)

Select text in *any* app, tap **Ramblr** in Android's selection menu, pick a style, and the cleaned
text replaces it (or lands on your clipboard if the field is read-only). Great for tightening a
message you already typed. Any translation languages you've configured also appear in the list as
**Translate → <language>** (a one-off translation of just that selection; it needs a cloud AI
provider).

In editable fields there's also **Edit by voice**: tap **Start mic**, say what to change ("make this
friendlier", "shorten this but keep both dates"), and review an Original / Proposed preview.
**Apply** attempts to copy the proposal to your clipboard and returns it to the host app to replace
the selection; Cancel changes nothing. Your instruction is transcribed
on-device, but the selected text and the recognized instruction are sent to your cloud cleanup
providers to write the edit, so it is off until you allow it under Settings → Cloud providers →
Mix and match, and it needs a configured cloud cleanup provider. Nothing is saved to History. Details:
[`docs/selection-voice-edit.md`](docs/selection-voice-edit.md).

This path touches the accessibility service **not at all** — it doesn't need to be enabled, and
Ramblr never reads your screen to make it work.

---

## Getting started

1. **Install** — from [F-Droid](https://f-droid.org/packages/com.trevornk.ramblr/), from the APK on
   [Releases](https://github.com/trevornk/ramblr/releases), or [build from source](#build-from-source).
   F-Droid builds the `storefront` flavor (no self-update; updates come through F-Droid) and
   usually lags GitHub releases.
2. **Open Ramblr and follow the setup walkthrough.** It starts offline-friendly: you pick the
   floating button (needs the Accessibility service) or **Ramblr Voice** (enable it in Android's
   keyboard settings), grant microphone permission (every mode needs it), and can download an
   on-device model or skip it — no provider account or API key is required to get through it. It also
   offers a guided example, and you can rerun it any time from Settings → Setup.
3. **Choose where transcription and cleanup run.** **Dictation mode** on the main settings screen
   has guided presets, each paired with a cleanup style (Verbatim, Natural, or Structured):
   - **Fast** — prefers on-device transcription, with cloud cleanup
   - **Best quality** — prefers cloud transcription, with cloud cleanup

   A **Private** (fully offline) row is shown but unavailable as a preset. You can still
   run fully offline by hand under **Advanced**: turn off cloud transcription in Speech
   recognition, turn off **Fall back to cloud if on-device fails** and **Mix and match → Cleanup**
   under Cloud providers, and choose **Local** (or turn cleanup off) under AI cleanup. Anything the
   presets don't cover is a manual setting under **Advanced**.
4. **Download a model** (Settings → Speech recognition) if you want on-device transcription, **or
   add an API key** (Settings → Cloud providers) for cloud transcription or cleanup.

<p align="center">
  <img src="docs/screenshots/main.png" width="230" alt="Ramblr main settings screen: Status, Advanced, Dictation mode, Speech recognition, AI cleanup, Words and snippets, Cloud providers, Floating icon, Voice keyboard">
  <img src="docs/screenshots/transcription.png" width="230" alt="Speech recognition settings: Use cloud transcription switch, local models (Parakeet, Canary), language, and on-device tuning">
  <img src="docs/screenshots/cloud-providers.png" width="230" alt="Cloud providers settings: ordered provider chain, Add provider, and fallback behavior toggles">
</p>

### How a dictation actually flows

1. You tap the ring (or tile, or keyboard mic) and talk.
2. Audio is transcribed — on-device or in the cloud, your choice.
3. Optional cleanup fixes grammar, punctuation, filler words, and self-corrections.
4. The text is inserted into the focused field.
5. If insertion fails with the floating icon, it's copied to your clipboard and the feedback
   bubble stays up longer and stays tappable, so a failed insert is hard to miss. On the voice
   keyboard, if the original editor is still bound and rejects the commit, Ramblr reports the
   failure instead of copying it, and the result is recoverable only if the history write
   succeeded.

---

## Offline or cloud — your call

Transcription and cleanup are chosen **independently**, so "local transcription + cloud cleanup" is
a perfectly normal setup.

| Provider | Transcription | Cleanup | Notes |
|---|:---:|:---:|---|
| **Local (on-device)** | ✅ | ✅ | sherpa-onnx STT + llama.cpp cleanup. No key, no network; acts as the fallback floor when the chain includes an on-device entry. |
| **OpenAI** | ✅ | ✅ | `gpt-transcribe` for audio (older `whisper-1` and `gpt-4o-*-transcribe` entries on OpenAI's own endpoint are migrated to it, since OpenAI retires them on 2027-02-26); GPT-5.6 Luna by default for cleanup. |
| **Gemini** | ✅ | ✅ | `gemini-transcribe-1` (Google's dedicated transcription model, via the Interactions API) by default for batch transcription; Gemini 3.5 Flash-Lite for cleanup. |
| **Anthropic** | — | ✅ | Cleanup only; the API has no audio-input capability. |
| **Groq** | ✅ | ✅ | Preset: Whisper Large v3 Turbo for transcription, GPT-OSS for cleanup. |
| **OpenRouter** | ✅ | ✅ | Preset: `openai/gpt-transcribe` for transcription, GPT-OSS 120B for cleanup. Ramblr warns on a saved `openai/whisper-1` selection, which OpenRouter retires on 2027-02-26. |
| **Any OpenAI-compatible endpoint** | ✅ | ✅ | Add an OpenAI provider with a base URL override (Open WebUI, a local Whisper server, …) and your own model ids. |
| **Self-hosted OpenAI-compatible gateway** | — | ✅ | Opt-in, off by default ([see below](#optional-your-own-self-hosted-gateway)). |

Each provider entry keeps its own API key and its own "use for transcription" / "use for cleanup"
switches, so one chain can send audio to one provider and text to another (Settings → Advanced →
Cloud provider chain). You can also type a custom model id there; those are untested.

Once models are installed, pair local transcription with local cleanup (with cloud fallback off)
and dictation audio, text, and recording-time pre-warming are not sent anywhere, even if cloud keys
are saved. Other connections and Android backup are covered in [PRIVACY.md](PRIVACY.md). In every cloud
mode, requests go straight from your phone to the provider with your own key — there is no relay
server in the middle. I don't run a backend for this app.

Full policy: [PRIVACY.md](PRIVACY.md)

### The cleanup waterfall

Cleanup isn't one provider. **Settings → Advanced → Cloud provider chain** builds an ordered
chain (starting with an OpenAI entry by default) — "try Gemini Flash, fall back to OpenAI, fall back
to Anthropic, fall back to on-device" — and Ramblr can resume at a recently successful step before
falling through on timeout, non-2xx, or network error. If every step fails, you get the raw
transcript; your words are never silently dropped. **Fallback behavior** (same place) controls
whether a failed cloud step may fall back to on-device (and, for transcription only, whether an
unavailable on-device recognizer may fall back to the cloud).

- Consecutive steps on the **same host fail together** as one unit, instead of retrying a dead host.
- The whole chain is capped at **8 seconds**, tuned from 34 days of field data (p99 3828 ms) so it
  kills no observed real successes.
- Per-step timeouts are clamped to the remaining budget, and the local step gets its own sub-budget
  so a slow on-device attempt can't starve the cloud fallback.

Design rationale: [`docs/adr/0001-cleanup-waterfall.md`](docs/adr/0001-cleanup-waterfall.md).

### Local models

Downloaded on demand, checksum-verified, stored in app-private storage. Nothing is bundled into the
APK.

| Model | Size | Notes |
|---|---:|---|
| Parakeet 0.6B (v3) | 488 MB | **Recommended default** · 2.38% WER · CC-BY-4.0 · 25 languages |
| Parakeet Unified 0.6B | 501 MB | Best quality (1.67% WER) · non-free NVIDIA license, consent-gated |
| Canary 180M Flash | 153 MB | Multilingual (en/es/de/fr), punctuated · 2.44% WER |
| Parakeet 110M | 104 MB | Smallest and fastest · 3.02% WER · occasional garbage tokens |

On-device cleanup uses **Mumble Cleanup 2-Stage** (352 MB, Apache-2.0, a Qwen2.5-0.5B fine-tune
trained specifically for transcript cleanup) by default; LFM2.5 350M (219 MB) is available as an
alternative. A separate 57 MB streaming model powers Live Preview.

### Languages

Ramblr is not English-only, but "language" means three different things here:

- **App interface: English only.** Menus, settings, and messages have no translations yet. Only
  your *speech* and *output* can be another language.
- **Dictating in another language.** Set **Settings → Advanced → Language and on-device tuning →
  Dictation language** (default: auto-detect). Cloud transcription sends it to OpenAI, Gemini, Groq, OpenRouter, and other
  OpenAI-compatible servers as a language hint, which stops short or accented clips from being
  mistaken for English; it also stops cleanup from translating your text. The picker offers 57
  languages, limited to ones those models transcribe well. Accuracy is whatever your chosen
  model delivers in that language. On-device, Parakeet 0.6B (v3) covers 25 European languages and
  Canary 180M Flash covers English, Spanish, German, and French (it follows Dictation language).
  Parakeet Unified and Parakeet 110M are English-only. A server-side language setting (for
  example Open WebUI's) overrides the hint Ramblr sends.
- **Translating what you say.** Pick from about 30 target languages under **Settings → AI
  cleanup → Translation**. They appear under **Translate to** on the keyboard and in the floating
  ring's long-press menu; the next dictation comes out translated, and the choice sticks until you
  pick Original. Select text and tap Ramblr for a one-off **Translate → <language>**. Translation
  needs a cloud AI provider; with none, text is inserted untranslated and Ramblr says why.

<p align="center">
  <img src="docs/screenshots/transcription-language.png" width="230" alt="Language and on-device tuning settings: Dictation language, local transcription threads, Canary language, and cloud transcription options">
  <img src="docs/screenshots/dictation-language-picker.png" width="230" alt="Dictation language picker with Auto-detect selected">
  <img src="docs/screenshots/translation-languages-picker.png" width="230" alt="Translate into picker: checklist of languages to offer for translation">
</p>

---

## Cleanup styles, vocabulary, and per-app behavior

<p align="center">
  <img src="docs/screenshots/cleanup.png" width="230" alt="AI cleanup settings: Improve my dictation with AI, cleanup options, Translation languages, and effective routing">
  <img src="docs/screenshots/styles.png" width="230" alt="Manage styles screen listing the built-in cleanup styles (Natural, Formal, Casual, Notes & lists, Email, Concise, Diplomatic) with a New style option">
  <img src="docs/screenshots/vocabulary.png" width="230" alt="Words and snippets settings: Personal vocabulary, Import & export vocabulary, Smart vocabulary suggestions, and Snippets">
</p>

| Built-in style | Behavior |
|---|---|
| **Natural** (default) | Reads like you typed it yourself: rejoins sentences the transcriber cut at your pauses, drops fillers, resolves self-corrections, and keeps your voice, names, and numbers exactly. |
| **Formal** | Fixes spelling, grammar, and punctuation, corrects known project/technical names, preserves sentence structure 1:1. Best for coding and short technical notes. |
| **Casual** | Minimal edit: punctuation, capitalization, and obvious speech-to-text errors only. |
| **Notes & lists** | Strips filler and false starts, collapses self-corrections down to your final intended meaning, and reorganizes rambling into paragraphs or lists when you're clearly enumerating. |
| **Email** | Rewrites as a polished email body. Won't invent a greeting or sign-off you didn't say. |
| **Concise** | Tightens rambling into the shortest version that keeps every fact. |

Beyond the six built-ins you can **write custom styles**, **fork a built-in** (editing one creates
a copy rather than mutating the preset), **choose which styles appear in the long-press quick
menu** (Settings → Advanced → Prompts and styles), and **set a per-app style** — Email in Gmail,
Notes & lists in your scratchpad (Settings → Advanced → Per-app styles). Ramblr remembers the
style you pick in a given app and reuses it there next time (**Remember cleanup style per app**
under Settings → AI cleanup, on by default).

You can also list apps where Ramblr won't record or insert (Settings → Privacy → App exclusions) —
a convenience, not a security boundary.

Natural, Formal, and Casual are meant to keep your wording, so for cloud cleanup Ramblr checks the
model's answer against what you said (numbers, names, length, no invented phrases, no chatty
replies). If the answer fails the check, it inserts your raw transcript and tells you cleanup was
skipped instead of typing words you didn't say.

When Natural or Structured cleanup finishes cleanly, spoken formatting commands are applied too
(English, or auto-detected English patterns):
"question mark", "new paragraph", "bullet point …", "slash", "underscore", and spoken URLs, plus
explicit English controls such as "start bullet list" and "insert emoji thumbs up". It's skipped
for Verbatim, translation, or when cleanup is off or failed. Full list:
[`docs/spoken-formatting.md`](docs/spoken-formatting.md).

**Personal vocabulary** (Settings → Words and snippets) teaches cleanup your project names and
jargon, and you can export or import vocabulary and confirmed correction rules as a JSON file (**Import & export vocabulary**; see
[`docs/vocabulary-transfer.md`](docs/vocabulary-transfer.md)). **Snippets** on the same screen
expand short phrases into canned text. On the local cleanup path a
deterministic post-pass fixes near-misses ("clawed code" → "Claude Code") — done *after* the model
rather than by prompting it, because interpolating a long term list into a small local model made it
echo the list back as output. Cloud cleanup inserts the list into built-in prompts, and into
custom prompts only when they contain `{{vocabulary}}`. Cloud transcription also receives the list
as spelling hints.

**Smart vocabulary suggestions** (on by default) notice words cleanup keeps correcting, or unusual
names that recur, and offer them as one-tap additions. A term must appear in at least 3 dictations
across 2 different days before it's suggested. Only the candidate word is ever stored — never
transcript text — and turning the feature off erases every accumulated candidate.

---

## Live preview while you speak

<p align="center">
  <img src="docs/screenshots/live-preview.png" width="230" alt="Live Preview settings: Streaming live preview switch and Streaming Zipformer2 (EN) model download">
</p>

There are **two different "live" behaviors** in Ramblr, and they are not the same thing:

**Local streaming preview** (Settings → Speech recognition → Live preview, off by default) shows partial text updating as
you talk, using a small on-device streaming model. It works with the **floating icon / accessibility
mode** as well as the keyboard. The final inserted text still comes from the regular transcription
pipeline — streaming only changes what you *see* while speaking. It's always local, never cloud. If
"Preview before inserting" (Settings → AI cleanup) is on, partials render in the floating bubble
instead of your real field. Sending or clearing the text box while recording stops the dictation
instead of typing it again, with the words kept in History when History is on.

**Live cloud transcription**, a.k.a. Gemini Cloud Live (Settings → Speech recognition, off by
default) is an **experimental** cloud streaming path. It needs cloud transcription and a Gemini key,
costs roughly 1.8× the batch price, and hasn't completed real-device validation. If a stream fails,
the recording still finishes over the normal batch path. Interim text is rendered by both the
Ramblr Voice keyboard and the floating icon
([#233](https://github.com/trevornk/ramblr/issues/233),
[#245](https://github.com/trevornk/ramblr/issues/245)).

---

## Everything else you can tune

<p align="center">
  <img src="docs/screenshots/floating-icon.png" width="230" alt="Floating icon settings: floating ring, size and colors, auto-hide when idle, long-press cancel and undo">
  <img src="docs/screenshots/overlay-appearance.png" width="230" alt="Size and colors settings for the floating icon: icon size, border, fill and microphone colors, custom icon image">
  <img src="docs/screenshots/recording.png" width="230" alt="Recording settings: auto-stop after silence, silence threshold, vibrate on start and stop">
</p>

<p align="center">
  <img src="docs/screenshots/privacy.png" width="230" alt="Privacy settings: App exclusions, Turn Ramblr off, Let automation apps turn Ramblr off">
  <img src="docs/screenshots/diagnostics.png" width="230" alt="Diagnostics settings: Debug / visibility, benchmark log and quality log sharing">
</p>

**Recording** — auto-stop after silence (off by default, on-device VAD, 2.0 s threshold by default;
1.5 and 2.5 s presets); start/stop vibration tick (off by default, adjustable strength and length,
with a Test button).

**Floating icon** — auto-hide/peek delay and sliver size; single-tap restore-and-record (off by
default); long-press behavior; an optional long-press shortcut that launches an app you choose; and
"Allow hiding the floating icon" (adds **Hide icon** to the long-press menu, with a notification to
bring it back).

**AI cleanup** — the "tap to use raw text" undo bubble (on by default); preview-before-inserting;
per-app style memory.

**Speech recognition** — compressed audio uploads for cloud transcription (off by default — quality
impact hasn't been measured yet, so it's opt-in), dictation language, local transcription threads.

**Overlay appearance** (Floating icon → Size and colors) — ring size (small 44 / medium 56 / large 76
dp, or custom), border, idle fill, glyph color with an opacity slider, or a fully custom icon image.
Recording and transcribing colors stay fixed because they convey real state.

**History** — your last 50 dictations are kept locally so a failed insertion is recoverable (on by
default, tap to open, long-press to delete). Open an entry to copy the saved raw or cleaned text,
rerun cleanup on it with another style or provider (including on-device), translate it, or add a
vocabulary correction from it; cloud actions ask before sending anything
([`docs/HistoryReprocess.md`](docs/HistoryReprocess.md)).

**Audio files** — transcribe an audio file from your phone, share one to Ramblr from another app
(**Transcribe with Ramblr**), or record a note now and transcribe it later. It runs in the
background, notifies you, and saves the result to History using your speech recognition, cleanup,
and language settings.

**Diagnostics** — a benchmark log records provider and model names, timings, outcomes, and text
lengths, but **never transcript text**. A
separate quality log *does* store your actual words for A/B review, so it's **off by default** and
excluded from backups.

**Backup & restore** — exports history, benchmark log (error fields redacted), and plain settings
as a zip (excluding the quality log and confirmed corrections). API keys are deliberately excluded
because their encryption is bound to the device keystore and couldn't be decrypted elsewhere anyway.

Numbers spoken aloud get normalized on the local cleanup path ("four thirty" → "4:30"), and it
stays conservative on purpose — ambiguous quantifiers like "half" or "a dozen" are left alone.

---

## Compatibility and limits

Ramblr works best in apps using standard Android text fields. Some apps use custom or terminal-style
surfaces where direct insertion doesn't work; there, Ramblr falls back to the clipboard and keeps
the bubble up and tappable.

- The floating icon needs Accessibility permission. **The Ramblr Voice keyboard and the
  select-text integration don't.**
- Some apps block paste or text injection outright.
- Local models are sizable downloads (57–501 MB).
- Cloud modes require your own API key.
- Ramblr Voice is not a replacement keyboard — no letters, numbers, symbols, swipe, or emoji.
- Recording is capped at 10 minutes; clips under 300 ms are discarded rather than uploaded.
- Ramblr is distributed on [F-Droid](https://f-droid.org/packages/com.trevornk.ramblr/) (a
  `storefront` build with no self-update, usually a little behind) and as APKs on
  [GitHub Releases](https://github.com/trevornk/ramblr/releases). It is not on Google Play, and I
  don't plan to put it there — Accessibility apps face real policy scrutiny; see
  [#99](https://github.com/trevornk/ramblr/issues/99). Or build from source.
- If another app takes the microphone (or Android blocks it) mid-recording, dictation stops and
  tells you.

There's no table of tested apps here, because building one honestly means exercising each app on a
real device — tracked in [#5](https://github.com/trevornk/ramblr/issues/5). Don't read a missing app
as either supported or unsupported.

**Requires Android 11 (API 30) or newer.**

### Termux

Termux's terminal area isn't a standard text field. Swipe the extra-keys row (`ESC`, `CTRL`, arrows)
left or right to reach Termux's native input box, dictate there, and Termux forwards it to the
terminal normally.

### Why does it need Accessibility?

The accessibility service handles the floating control and enabled Android shortcuts. When
delivering dictation, Ramblr may read the target field and current clipboard locally to insert text,
preserve existing content, or restore the clipboard after a paste. Ramblr's `onAccessibilityEvent`
handler does nothing by default and does not run background automation. The keyboard and select-text
paths don't use the service at all.

Optional **Settings → Floating icon → Show the icon** modes (**Only while the keyboard is open** or
**While a text field is selected**) watch window and focus changes to know when a text field or
keyboard is showing, without reading screen text. With the default (**Always**) it listens for
nothing extra, and switching back to **Always** stops it right away.

---

## Build from source

Requires JDK 17 and the Android SDK.

```bash
git clone --recursive https://github.com/trevornk/ramblr.git && cd ramblr
make build
```

`--recursive` matters — `llama.cpp` is a submodule the on-device cleanup build needs. If you already
cloned without it: `git submodule update --init --recursive`. The sherpa-onnx native libs download
automatically.

```bash
make build        # debug APK -> app/build/outputs/apk/github/debug/
make test         # JVM unit tests, no device needed
make adb-install  # build + install over ADB
make clean
```

### Distribution flavors

- **`github`** (default) — the sideload build on
  [Releases](https://github.com/trevornk/ramblr/releases). The only flavor with self-update.
- **`storefront`** — what F-Droid builds, and the flavor to use for any app store. Self-update code
  is **physically absent** from the compiled classes, not runtime-disabled:
  `make build FLAVOR=storefront`.

That split exists because store policies (Play's, F-Droid's) assume the store, not the app, controls
updates. Keeping self-update in its own source set means it
can't violate that policy in a storefront build at all.

### Self-update (github flavor only)

Checks Releases every 6 h. **Notifies** by default; can **optionally auto-install** (off by default)
after verifying the release asset's SHA-256, gated on quiet hours (default 1–5 am) and the service
being genuinely idle — checked twice, ~30 s apart, so an install can't land mid-dictation.

Real releases must include a `versionCode: <int>` line in the notes, since GitHub Releases don't
carry an Android versionCode natively.

### Architecture at a glance

- **`DictationRuntime.kt`** — shared recording/transcription/cleanup state machine used by both
  dictation surfaces.
- **`WhisperAccessibilityService.kt`** — floating overlay + accessibility-backed insertion.
  `SystemControlsAccessibilityService` is an empty subclass of it; the two exist only because
  `flagRequestAccessibilityButton` is static-XML-only and can't be toggled at runtime.
- **`RamblrImeService.kt`** — the voice-only IME, committing via `InputConnection`.
- **`ProcessTextActivity.kt`** — the select-text-in-any-app cleanup path.
- **`ProviderChain.kt` / `ProviderChainRuntime.kt` / `ProviderChainStore.kt`** — the ordered
  provider list each feature walks for its first capable, configured entry.
- **`CleanupWaterfallExecutor.kt`** — host-grouped fast-fail chain execution with deadline clamping.
- **`PostProcessor.kt`** — OpenAI-compatible chat-completions client + built-in style prompts.
- **`CleanupPersona.kt` / `PersonaRegistry.kt` / `CustomPersonaStore.kt` / `QuickMenuPersonaStore.kt`**
  — the Style system.
- **`ModelDownloader.kt` / `ModelCatalogStore.kt`** — model catalog, download, checksum verification.
- **`LocalTranscriber.kt` / `LlamaCppInference.kt`** — sherpa-onnx and llama.cpp JNI bindings.
- **`docs/adr/`** — architecture decision records.

See `AndroidManifest.xml` for all Settings activities.

### Tests

```bash
make test
```

Runs the full JVM unit test suite — no emulator or device required — covering the provider chain,
cleanup waterfall, model catalog, persona system, and dictation state machine. CI
(`.github/workflows/ci.yml`) runs the unit tests for both flavors plus a debug assemble of each on
every push and PR against `main`.

### Prompt eval harness

`PostProcessorTest.kt` checks JSON parsing, not output *quality*. To compare cleanup prompts
side by side there's a manual harness at
`app/src/test/kotlin/com/trevornk/ramblr/tools/EvalHarness.kt` — a standalone `main()`, not a JUnit
test. It compiles during `make test` but is never run by it.

Samples live in `app/src/test/resources/eval_samples/` (23 synthetic dictation samples plus a
human-reference `NOTES.md`).

**It calls real provider APIs and spends real credits.** Run it manually with your own keys:

```bash
export OPENAI_API_KEY=sk-...        # never commit this; no .env is read
export ANTHROPIC_API_KEY=sk-ant-... # optional — omit to skip
export GEMINI_API_KEY=AIza...       # optional — omit to skip
./gradlew runEvalHarness
./gradlew runEvalHarness --args="DEV_PROMPT,SIMPLE_PROMPT,STRUCTURED_PROMPT"
```

Per-provider model lists are overridable (`OPENAI_EVAL_MODELS`, `ANTHROPIC_EVAL_MODELS`,
`GEMINI_EVAL_MODELS`). Each run writes a markdown report to the gitignored `eval-reports/` for
manual side-by-side review — the harness does not score output automatically. Add new variants to
`PROMPT_REGISTRY` in `EvalHarness.kt`.

### Transcription benchmark

A separate manual benchmark measures the *transcription* stage — how accurately Gemini turns audio
into text — via `app/src/test/kotlin/com/trevornk/ramblr/tools/GeminiTranscriptionBenchmark.kt`
(also a standalone `main()`). Scoring, manifest validation, and WAV→PCM conversion
(`TranscriptionMetrics.kt`, `TranscriptionEvalManifest.kt`, `WavPcm.kt`) *are* covered by real unit
tests that run in CI.

The fixture corpus `app/src/test/resources/transcription_eval/` **ships empty** — read its
`README.md` before adding fixtures.

⚠️ **Cost:** calls the real Gemini API once per fixture × target × repetition. Cost is deliberately
not estimated, since the client contracts don't expose usage metadata.

⚠️ **Privacy:** this **uploads audio to Google**. Recorded speech is biometric data — never commit
it here, and never benchmark a recording you lack consent to use. Prefer synthetic TTS fixtures.

```bash
export GEMINI_API_KEY=AIza...
./gradlew runGeminiTranscriptionBenchmark
GEMINI_TRANSCRIPTION_ENGINES=generateContent,interactions ./gradlew runGeminiTranscriptionBenchmark
GEMINI_TRANSCRIPTION_DELAY_MS=7500 ./gradlew runGeminiTranscriptionBenchmark  # pace under quota
GEMINI_TRANSCRIPTION_REPETITIONS=3 ./gradlew runGeminiTranscriptionBenchmark  # expose variance
```

`GEMINI_TRANSCRIBE_MODES` accepts `verbatim` and `smart`. Use **verbatim** for raw-ASR A/B results —
`smart` removes fillers and formats prose, so it's reported as a separate axis and must not be
compared as though it were raw ASR.

The benchmark matches production fidelity where it can: it sends the same prompt real dictation
sends (including your default vocabulary, unless `GEMINI_TRANSCRIPTION_VOCABULARY` overrides it) and
applies the same inline-audio size gate. Known divergences: it runs on the JVM from `.wav` fixtures
rather than on-device, doesn't exercise the compressed-upload path, and doesn't report cost. Reports
(Markdown + JSON) land in the gitignored `eval-reports/` with commit SHA, timestamps, WER/CER,
success rates, and latency percentiles. The run refuses to start on a missing key, empty model list,
or invalid fixture rather than quietly substituting a default.

### Optional: your own self-hosted gateway

Ramblr can route cleanup through a self-hosted OpenAI-compatible gateway. Entirely opt-in, with no
bundled endpoint in this repo:

```properties
# local.properties (never committed)
OMNIROUTE_BASE_URL=https://your-gateway.example/v1
```

Leave it unset and the option doesn't appear in the provider picker. See
`app/src/main/kotlin/com/trevornk/ramblr/OmniRoute.kt`.

## Contributing

Issues and PRs welcome. Before opening one:

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew testGithubDebugUnitTest
./gradlew assembleGithubDebug
```

Keep diffs focused and add or update tests for new logic — see `app/src/test/kotlin/com/trevornk/ramblr/`
for conventions (small, well-named `@Test` functions, one behavior each, pure logic factored out of
Android classes so it's testable without Robolectric).

## Attribution

Transcription by [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0), on-device
cleanup by [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT), both used as git submodules.
See [NOTICE](NOTICE) for full third-party attribution.

## License

GPLv3. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
