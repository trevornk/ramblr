# Privacy Policy for Ramblr

Ramblr is an Android dictation app that records speech, transcribes it, and inserts the result into text fields across apps.

## Data handling

Ramblr supports two transcription modes.

### Local mode

In local mode, audio is processed on-device using local speech recognition models. Audio does not
leave the device unless you turn on **Fall back to cloud if on-device fails** (Settings → Cloud
providers, off by default), in which case audio is sent to your configured cloud transcription
provider(s) if the on-device model is unavailable (if an already-loaded recognizer throws during
direct local dictation, Ramblr keeps the recording for explicit retry). Selecting or using local
transcription
also automatically downloads the small Silero VAD model (~644 KB) from `github.com` if it is not
installed yet, so long recordings can be decoded in segments.

If optional cleanup (or translation) is also enabled while local mode is selected, the transcribed
*text* (not audio) is sent from the device to the cleanup provider(s) you configure (see "Cleanup
providers" below) to fix grammar, punctuation, and clarity — unless cleanup is configured as
fully on-device, in which case cleanup does not send text off the device — though audio can still
go to the cloud if cloud fallback is on and the local recognizer is unavailable (translation always
needs a cloud provider). The Speech recognition, AI cleanup, and Cloud providers (Mix and match)
settings show a one-time confirmation naming all configured cloud host(s) before combining on-device
transcription with cloud cleanup (when AI cleanup is on). Ramblr also enforces that confirmation at send time and during connection pre-warming (including
for older setups configured before the prompt existed): while local mode is selected, a cloud
cleanup step has a saved key, and consent is not recorded, cloud cleanup never receives the
transcript (even if local speech fell back to cloud transcription). Any on-device cleanup step in
the chain still runs; if there is none or it cannot handle the selected style, the transcript is
kept without cloud cleanup (for live dictation, on-device delivery formatting and replacements —
such as short-utterance trailing-period trimming, snippets, and confirmed phrase corrections — can
still apply), with a notice pointing to **Settings → AI cleanup**. (In file jobs with History off,
the notification and status report only that the text was copied.) Opening **Settings → AI
cleanup** while consent is pending shows the confirmation dialog again: allowing records consent,
while declining or dismissing turns off cloud cleanup and leaves on-device cleanup and the AI
cleanup switch unchanged. **Settings → AI cleanup** shows the active provider label and model, and
**Settings → Advanced → Cloud provider chain** shows every configured provider and custom base URL.

### Cloud mode

In cloud mode, recorded audio is sent directly from the device to the transcription-capable
provider(s) *you configure* in your provider chain (**Settings → Cloud providers**), falling
through on failure. (When Live cloud transcription is enabled, Gemini is tried first; see below.)
The possible destinations are:

- **OpenAI** (`api.openai.com`) — `/v1/audio/transcriptions`.
- **Google Gemini** (`generativelanguage.googleapis.com`):
  - Dedicated batch transcription models (`gemini-transcribe-*`, including the default
    `gemini-transcribe-1`) upload the audio temporarily through the resumable Gemini Files API
    (`/upload/v1beta/files`) and call the stateless Interactions API (`/v1beta/interactions` with
    `store: false`). Ramblr sends a best-effort `DELETE` request to `/v1beta/files/<id>` after the
    interaction completes, errors, or is cancelled after upload. Deletion is not retried if it
    fails, and cannot run if the upload response is lost before a file ID is returned.
  - Other multimodal Gemini models (e.g. `gemini-3.1-flash-lite`) send the audio inline as base64
    in a `generateContent` request (`/v1beta/models/<model>:generateContent`).
  - Optional **Live cloud transcription** (Settings → Speech recognition, off by default,
    experimental) streams audio to Gemini (`wss://generativelanguage.googleapis.com`) first when
    enabled in cloud mode using an available Gemini key, which may be from an older setup. If Live
    fails, the normal batch chain handles the recording.
- **Groq** (`api.groq.com/openai/v1`) — curated preset using the OpenAI-compatible transcription
  API.
- **OpenRouter** (`openrouter.ai/api/v1`) — curated preset using the OpenAI-compatible
  transcription API.
- **A self-hosted or third-party OpenAI-compatible endpoint** — any custom base URL you set on an
  OpenAI entry. This app has no way to vouch for the privacy practices of a custom endpoint; that
  responsibility is yours.

Anthropic and OmniRoute do not support transcription and never receive audio. By default audio is
uploaded as uncompressed WAV; the optional compressed-upload toggle (Settings → Speech recognition,
off by default) sends AAC/M4A instead. **Fall back to on-device if cloud fails** (on by default)
lets a failed cloud transcription retry on-device if a local model is installed; turning it off
stops that fallback.

Cloud transcription requests also include:

- **Personal vocabulary** (including Ramblr's bundled default terms unless you clear them): sent as `keywords[]` on `gpt-transcribe*` models
  or as a comma-joined `prompt` on other OpenAI-compatible models; as `custom_vocabulary` (up to
  1,000 terms) on Gemini Interactions; inside the prompt text on Gemini `generateContent`; and as
  `customVocabulary` (up to 1,000 terms) on Gemini Cloud Live.
- **Dictation language** (if set instead of auto-detect): sent as `languages[]` on OpenAI's
  default endpoint with `gpt-transcribe*` models; as `language` on Groq, OpenRouter, custom
  endpoints, or older OpenAI models; as `language_codes` on Gemini Interactions; inside the prompt
  text on Gemini `generateContent`; and as `languageCodes` on Gemini Cloud Live.

If optional cleanup is enabled with cloud cleanup on (or translation is requested), the transcribed
text is also sent from the device to the cleanup provider(s) you configure (see "Cleanup providers"
below). With cloud cleanup off, cleanup can run entirely on-device, including after cloud
transcription. If you select cloud transcription and speech ends up recognized on-device (for
example, because cloud transcription failed with **Fall back to on-device if cloud fails** on, the
cloud entry's transcription switch is off, or only a cleanup-capable cloud entry is configured), the
resulting transcript still goes to cloud cleanup without the one-time on-device-speech confirmation
when AI cleanup and cloud cleanup are on, the style is not Verbatim, and a keyed cloud provider
exists (or when a non-Verbatim translation is requested with cloud cleanup on and a keyed cloud
provider). To prevent that, turn off **Fall back to on-device if cloud fails** (**Settings → Cloud
providers**) or turn off cloud cleanup (**Settings → Cloud providers → Mix and match → Cleanup**, or
switch to **Local** under **Settings → AI cleanup**).

## Cleanup providers

Cleanup sends the transcribed *text* (never audio) to the eligible steps in your cleanup chain,
which starts with an OpenAI entry by default. Cleanup can resume at a recently successful step and
fall through to later eligible steps. There are no built-in fallbacks to providers outside your
chain.

The possible destinations are:

- **OpenAI** (`api.openai.com`) — the default simple "Cloud" choice, and/or a direct-OpenAI
  waterfall step.
- **Google Gemini** (`generativelanguage.googleapis.com`) — a direct-Gemini waterfall step.
- **Anthropic** (`api.anthropic.com`) — a direct-Anthropic waterfall step (cleanup only; never
  receives audio).
- **Groq** (`api.groq.com`) — curated preset using the OpenAI-compatible chat-completions API.
- **OpenRouter** (`openrouter.ai`) — curated preset using the OpenAI-compatible chat-completions
  API.
- **A self-hosted or third-party OpenAI-compatible endpoint** — any custom base URL you set on an
  OpenAI entry. Builds configured via `local.properties` also support an optional self-hosted
  **OmniRoute** gateway (absent in standard builds). This app has no way to vouch for the privacy
  practices of a custom endpoint; that responsibility is yours as the person who configured it.
- **Fully on-device** — cleanup runs against a small language model downloaded to the phone. A
  configuration whose only step(s) are on-device sends no audio or transcript text off the device
  when combined with local transcription and cloud fallback off (see "Other network connections"
  for model downloads and connection pre-warming).

Alongside the transcribed text, cloud cleanup and translation requests send the selected style's
system prompt (built-in or custom) and include your **personal vocabulary** when the prompt contains
`{{vocabulary}}`. Built-in cleanup and translate-only prompts include that placeholder. On-device
cleanup never puts your personal vocabulary into the model prompt; it applies vocabulary locally
after generation. Your **confirmed phrase corrections** and **snippets** are applied locally on
device and are never sent to providers. You can export vocabulary and confirmed correction rules as
JSON to a location you choose in Android's file picker, which can be cloud-backed. Per-app style
mappings store app package names locally only to pick which style to use; the package name is not
sent to providers.

Translation (for dictation or selected text) uses the same configured cloud cleanup providers only
— never an on-device model.

The Speech recognition, AI cleanup, and Cloud providers (Mix and match) settings show a one-time
confirmation naming all configured cloud host(s) in your chain before combining on-device
transcription with cloud cleanup (when AI cleanup is on), and Ramblr enforces that confirmation at
send time and pre-warm time (including for older setups without recorded consent) whenever a cloud
cleanup step has a saved key. While on-device transcription is selected without consent, cloud
cleanup is skipped: any on-device cleanup step in the chain still runs, and otherwise the
transcript is kept without cloud cleanup (live-dictation delivery formatting and local replacements
such as short-utterance trailing-period trimming, snippets, and confirmed phrase corrections can
still apply), with a notice pointing to **Settings → AI cleanup** (where opening the screen offers
the confirmation again; declining or dismissing turns off cloud cleanup without turning off AI
cleanup or on-device cleanup; file jobs with History off report only that the text was copied).
With cloud transcription selected instead, if speech is recognized on-device (failed, disabled, or
absent cloud speech with on-device fallback on), the transcript still goes to cloud cleanup without
that one-time confirmation when AI cleanup and cloud cleanup are on, the style is not Verbatim, and a
keyed cloud provider exists (or a non-Verbatim translation is requested with cloud cleanup on and a
keyed cloud provider); turn off **Fall back to on-device if cloud fails** or cloud cleanup to
prevent it.
**Settings → AI cleanup** shows the active provider label and model, and **Settings → Cloud
providers** / **Settings → Advanced → Cloud provider chain** shows every configured provider and
custom base URL.
If **Fall back to on-device if cloud fails** (on by default) is enabled, the chain includes an
on-device entry, and a local cleanup model is installed, that on-device step is tried after cloud
steps fail. If every configured step fails,
the raw transcript is used (with spoken-number normalization when the chain includes an on-device
step) — no request is sent to any provider you did not configure.

## API keys

If you use cloud features, your API keys (for OpenAI, Google Gemini, Anthropic, Groq, OpenRouter,
a custom OpenAI-compatible endpoint, and/or OmniRoute in builds configured with it) are normally
stored in Keystore-encrypted app storage. Current entries have individual slots, and older
per-provider slots may remain. If encrypted storage is unavailable, keys entered during that session
may be kept only in memory. Keys are sent in HTTP headers directly to the corresponding provider.

I do not operate a relay server for these requests.

## Other network connections

Beyond the transcription and cleanup providers you configure, Ramblr can make these network
requests:

- **Cloud model list.** When the catalog is opened, Ramblr refreshes a public JSON list of cloud
  models and prices from `gist.githubusercontent.com` if the last successful fetch is at least a day
  old or there is no cache. Failed attempts can retry after five minutes. Ramblr uses the cached
  list when available and the bundled list otherwise. The GET includes no API key or app-supplied
  user data.
- **Model downloads.** Model downloads start at `github.com` or `huggingface.co` and can follow
  redirects to their asset or CDN hosts. Files are verified against pinned SHA-256 hashes before
  installation. Speech, streaming-preview, and cleanup models are downloaded only when you pick
  them; local transcription also downloads Silero VAD (~644 KB) automatically if it is missing.
- **Self-update (`github` flavor only).** The sideload build from GitHub Releases checks
  `api.github.com/repos/trevornk/ramblr/releases/latest` every 6 hours by default (notifications
  on by default; optional auto-install off by default, downloads the release APK from GitHub and
  verifies its SHA-256). The `storefront` build used by F-Droid does not contain self-update code.
- **Connection pre-warming.** At recording start, Ramblr uses the settings at that moment to send
  an HTTPS `HEAD /` only to enabled, configured cloud hosts with saved keys that the dictation can
  actually call: batch transcription hosts when cloud transcription is on (or when on-device
  transcription has cloud fallback enabled), `generativelanguage.googleapis.com` when Gemini Cloud
  Live is allowed (enabled, cloud transcription on, and a Gemini key present), cleanup hosts when AI
  cleanup and cloud cleanup are on with a non-Verbatim style (and, when speech is on-device, only
  after one-time consent is granted), and eligible cloud translation hosts
  when a translation target is set with a non-Verbatim style (even if AI cleanup is off; when speech
  is on-device, only after one-time consent is granted). Fully on-device dictation with cloud
  fallback off and cloud cleanup off does not pre-warm cloud hosts, even if cloud keys are saved.
  These requests carry no audio, transcript, or API key, and Ramblr does not follow redirects. The
  hosts can see the connection's IP address.

## Dictation history

Ramblr keeps a local history of your dictations (up to the last 50 entries: the raw transcript
and, when cleanup ran, the cleaned-up version) so a failed injection never loses your words. This
history is stored only on-device, in the app's private storage, and is excluded from Android backups
and from device-to-device transfer. It is never uploaded automatically. If you open a saved entry
and explicitly rerun cleanup or translate it, Ramblr asks before sending the saved raw transcript
and chosen style/translation prompt to a cloud provider (personal vocabulary is not attached to
history reprocessing). You can turn history off in Settings, and you can delete recorded entries
from the history screen. You can also share a manual backup ZIP containing history, the redacted
benchmark log, and plain settings through Android's share sheet (see "Android backup and device
transfer" below).

The optional **Ramblr Voice** keyboard records the final accepted output in this same local
history before attempting its one-shot insertion, when history and editor retention are allowed.
This makes text recoverable after a stale editor, a rejected `InputConnection.commitText()` call,
or a dead connection without retrying into a different field. A failed insertion is never reported
as saved unless the history write succeeded. History remains subject to the user's history toggle,
and is always suppressed for editors that request no personalized learning.

## Audio files and recorded notes

Ramblr can transcribe an audio file you pick or share to it, and can record a note on the device to
transcribe later. Live recordings and file jobs use temporary app-private audio files. Audio jobs also keep a local
job record with the file name, status, timestamps, and source URI until import succeeds. Completed
jobs save their text to History when enabled and otherwise copy it to the clipboard, then delete the
source copy. A failed job keeps its copy so you can retry, and recorded notes stay in private
storage until you delete or transcribe them. Failed live dictations can retain a local recording
for retry, including from keyboard sessions that suppress transcript history (excluded from Android
backups and manual backup ZIPs). Audio follows the same routing as live dictation: with
on-device transcription it never leaves the device (unless you have turned on the cloud fallback),
and with cloud transcription it is sent, in pieces of at most five minutes, to the provider(s) you
configured (with your dictation language and personal vocabulary, and optional cloud cleanup on the
resulting text, using the same on-device-speech cleanup consent gate as live dictation). The finished text goes to the same local History as dictation. Notifications for
these jobs never contain transcript text. These features use the system file picker and share sheet,
so Ramblr needs no storage or media permission for them; recording uses the microphone permission
you already grant for dictation.

## Bubble shortcut (off by default)

Settings → Floating icon → "Bubble shortcut: open an app" lets you pick an app that the floating
icon's long-press menu can open. Ramblr stores only that app's component name, and lists launchable and
assistant apps through narrow Android package-visibility queries (it does not hold the
all-packages permission). Opening it is a plain launch: no transcript text, field contents or
app context are passed to it, and it does not start a dictation.

## Quality log (off by default)

Ramblr has an optional diagnostic "quality log" for comparing transcription/cleanup providers. When
— and only when — you enable it in Settings → Diagnostics, each dictation's raw transcript and
cleaned-up text, along with the provider and model that produced them, are appended to a file in
the app's private on-device storage. It is **off by default**: nothing is written unless you turn
it on. The log never leaves the device on its own — it is excluded from Android backups, from
device-to-device transfer, and from the app's own manual backup files; the only way it leaves the
device is if you explicitly share it with the "Share quality log" button. Turning the toggle off
offers to delete the already-saved log, and uninstalling the app removes it.

Separately from the quality log, Ramblr writes a local benchmark log that records provider and model
names, timings, outcomes, and text lengths (never transcript text). You can share a redacted copy
from Diagnostics through Android's share sheet.

## Android backup and device transfer

When Android backup or device transfer is enabled on your device, Ramblr allows Android to include
its plain settings (`ramblr.xml` — overlay appearance, custom styles, provider chain
ordering/URLs/models, per-app style mappings, app exclusion list, bubble shortcut, personal
vocabulary, vocabulary suggestion candidates and dismissed terms, snippets, and advanced toggles)
and your custom overlay icon (`overlay_icon.png`).

Everything else is excluded by omission, notably:

- **Your API keys.** These live in Android-Keystore-encrypted storage whose key never leaves the
  originating device, so restoring their ciphertext elsewhere could not decrypt them anyway. You
  re-enter your key(s) once on a new device, which is the correct behavior.
- **Your dictation history** (`dictation_history.jsonl`).
- **Your quality log** (`quality_log.jsonl`), **confirmed phrase corrections**
  (`confirmed_corrections.jsonl`, in `noBackupFilesDir`), and **saved audio files**
  (`files/audio_jobs/`).
- The downloaded model files and the model-catalog network cache (`ramblr_model_catalog_cache`).

The exact rules are readable in the repository at `app/src/main/res/xml/backup_rules.xml`
(API 30) and `app/src/main/res/xml/data_extraction_rules.xml` (API 31+).

The app's own **manual backup zip** (**Settings → Backup & restore**, kept in `files/backups/`, up
to 5 recent files retained) is separate from Android backups and opens Android's share sheet when
created. It includes `dictation_history.jsonl`, `benchmark_log.jsonl` (with error-message fields
redacted on export), and `ramblr_prefs.xml` (the plain `ramblr.xml` settings listed above). It
excludes API keys, `quality_log.jsonl`, `confirmed_corrections.jsonl`, audio files, and downloaded
models.

## Accessibility Service

The accessibility service handles the floating control and enabled Android shortcuts. When
delivering dictation, Ramblr may read the target field and current clipboard locally to insert
text, preserve existing content, or restore the clipboard after a paste.

Ramblr is not designed to monitor browsing, collect screen content for analytics, or perform background automation.

### "Show the icon" setting

By default the floating icon is always shown, and Ramblr does not handle any accessibility events
(`onAccessibilityEvent` returns immediately without reading events).

Optional icon modes (**Only while the keyboard is open** or **While a text field is selected**)
watch window and focus changes so Ramblr knows when a text field or keyboard is showing. They check
window types, whether the focused item is editable, and its class name — not screen text — and
remove that listening as soon as you switch back to **Always**.

### Password fields

The floating icon (accessibility service) does not dictate into password fields, the same rule the
keyboard applies. It checks the focused field (the field's password flag and its password/PIN input
types) before it starts recording and again before a result is delivered. In a password field no
recording starts; a result whose field turns out to be a password field is discarded: it is not
inserted, copied, saved to dictation history, or counted for vocabulary suggestions.

### Per-app exclusions

Settings → Privacy → App exclusions lets you list specific app packages (banking apps, password
managers, anything you consider sensitive) where Ramblr suppresses its own behavior: no new
recording starts while that app is in the foreground, the floating ring is hidden there once
Ramblr next checks, and a finished dictation's text is never inserted (or copied to the clipboard)
into that app. Stopping or cancelling a dictation that was already running stays available
regardless of exclusion.

**This is a behavioral opt-out, not a security boundary.** The accessibility service stays
enabled and bound exactly as it is for every other app; excluding an app does not detach the
service, does not change what `onAccessibilityEvent` does (still returns immediately unless you
chose a "Show the icon" option other than Always — see above),
and does not bypass or weaken that app's own fraud/security detections in any way. If you want
Ramblr fully disabled before opening a sensitive app, use the in-app "Turn Ramblr off" switch
(Settings → Privacy) or Floating icon mode's off switch — those actually remove Ramblr from the
accessibility services list.

The exclusion check reads the foreground app's package name on demand, at the same few moments
Ramblr already checks it for other reasons (an app switch, screen on/off, unlocking, a tap on the
ring or Quick Settings tile, or a finished dictation about to be delivered) — there is no
continuous tracking of which app is in the foreground, and this feature adds no new
accessibility-event subscription or background polling. In practice that means the floating ring
can take a moment to disappear after you switch into an excluded app (until one of those existing
checks next runs), while blocking a new recording and blocking final insertion are both immediate,
since those are evaluated exactly at the moment they'd otherwise happen.

The **Ramblr Voice keyboard** is a separate Android input-method registration from the
accessibility service, so it checks the same exclusion list independently, against the package of
whatever field it's currently bound to — matching the accessibility-service behavior (no new
recording, no final commit) rather than adding a second, different rule set.

### Finishing a dictation in the background

If you switch apps while Ramblr is still transcribing, Ramblr keeps working (with the keyboard,
it starts a short-lived foreground service, with a notification, only at the moment you leave the
field while a dictation is still in flight; a dictation that stays in its field never does) and does
**not** type the result into whichever app or field you are in now. Instead it copies the text to
the clipboard and keeps it in dictation history, and tells you with a notification. If it fails
while you are elsewhere, you get a notification saying so. These notifications never contain your
dictated text or provider error details. Apps on your exclusion list still never receive the text
or a clipboard copy, and a keyboard field that asked for no retention is neither copied nor saved.
Deciding whether you have left the field uses the same on-demand foreground-app read described
above; no new accessibility-event subscription or polling is added.

## Optional Ramblr Voice keyboard

Ramblr Voice is an opt-in Android input method. Ramblr only opens Android's supported input-method
settings screen after you tap **Enable voice keyboard**; it cannot and does not auto-enable or
auto-select itself. After you enable it, you select it with Android's keyboard switch control.

The keyboard shows streaming partial text locally in its own panel and inserts the final result
through the exact `InputConnection` and editor identity that were present when dictation began.
There is one insertion attempt only. Leaving the editor while recording stops capture. If
transcription is already underway, it can finish in the background. Ramblr never inserts the result
into a replacement field. Clipboard and History delivery follow the retention and exclusion settings.
Destroying the keyboard service tears down the session.

Ramblr Voice uses the same local/cloud transcription and cleanup providers you configured for the
floating-button mode. Local processing stays on device; cloud routing sends audio/text directly to
the same configured provider destinations described above. The keyboard adds no separate provider,
account, relay, or hidden routing path.

Password, PIN, visible-password, and web-password editor variations are blocked before runtime or
capture starts: the mic is disabled and no audio or text is processed. Android's
`IME_FLAG_NO_PERSONALIZED_LEARNING` is different: dictation and insertion remain available, but the
IME session suppresses dictation history, transcript-bearing quality diagnostics, and vocabulary
suggestion collection (failed live dictations can still retain a local recording for retry). This
policy affects only the IME session and does not change the existing accessibility-host behavior.

## Text-selection menu ("Clean up with Ramblr")

Ramblr registers an entry in Android's text-selection menu (the Copy/Paste/Share popup) as an
exported activity handling `ACTION_PROCESS_TEXT`. In normal use you select text yourself and tap
Ramblr in that menu, though another app could also send that intent directly; Ramblr reads the
text extra before showing its picker. This entry point does not use the
Accessibility Service at all and works whether or not the service is enabled — nothing above
changes.

The selected text is then treated like a dictated transcript: cleanup runs through the same
cleanup providers you have configured (including personal vocabulary for built-in prompts, or
custom prompts containing `{{vocabulary}}`), so if that configuration includes a cloud provider, the
selected text is sent to that provider without the on-device-speech confirmation (turn **Settings →
Cloud providers → Mix and match → Cleanup** off to keep cleanup on-device). **Translate →
`<language>`** uses your configured cloud cleanup providers only (with personal vocabulary). With
local transcription selected, it asks for one-time consent before sending text off-device; with
cloud transcription selected, it proceeds without that prompt. **Edit by voice** (editable fields, up to 1,000 characters) transcribes your spoken
instruction on-device, then sends the selected text and recognized instruction (without personal
vocabulary) to your configured cloud cleanup providers only; it requires a separate revocable
toggle under **Settings → Cloud providers → Mix and match** (off by default). Selection actions do
not write to History or Ramblr's benchmark or quality files. Android diagnostic logs can include
provider error messages. The cleaned result is placed on your clipboard
and returned to the app you selected the text in; if that app reports the field as read-only, Ramblr
copies the result to the clipboard and tells you, rather than changing anything.

## Data collection

I do not run a backend for Ramblr and do not collect user accounts, analytics, or uploaded recordings myself.

Third-party services you choose to use, such as OpenAI, Google Gemini, Anthropic, Groq, OpenRouter,
or a custom endpoint you configure, may process data according to their own terms and privacy
policies.
