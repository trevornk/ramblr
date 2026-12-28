# Privacy Policy for Ramblr

Ramblr is an Android dictation app that records speech, transcribes it, and inserts the result into text fields across apps.

## Data handling

Ramblr supports two transcription modes.

### Local mode

In local mode, audio is processed on-device using local speech recognition models. Audio does not
leave the device unless you turn on **Fall back to cloud if on-device fails** (Settings → Cloud
providers, off by default), in which case audio is sent to your configured cloud transcription
provider(s) if the on-device model is unavailable or fails. Selecting or using local transcription
also automatically downloads the small Silero VAD model (~644 KB) from `github.com` if it is not
installed yet, so long recordings can be decoded in segments.

If optional cleanup (or translation) is also enabled while local mode is selected, the transcribed
*text* (not audio) is sent from the device to the cleanup provider(s) you configure (see "Cleanup
providers" below) to fix grammar, punctuation, and clarity — unless cleanup is configured as
fully on-device, in which case neither audio nor text leaves the device (translation always needs a
cloud provider). The app shows a one-time confirmation before local transcription is first combined
with off-device cleanup (no confirmation is needed for on-device-only cleanup); that dialog names
the first cloud host in your chain. **Settings → AI cleanup** shows the active provider label and
model, and **Settings → Advanced → Cloud provider chain** shows every configured provider and
custom base URL.

### Cloud mode

In cloud mode, recorded audio is sent directly from the device to the transcription-capable
provider(s) *you configure* in your provider chain (**Settings → Cloud providers**), tried in
order, falling through to the next configured provider on failure. The possible destinations are:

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
    experimental; requires cloud transcription and a Gemini key) streams 16 kHz PCM audio over
    WebSocket (`wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent`).
    If the live stream fails, the recording still finishes over the normal batch path.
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

- **Personal vocabulary** (if you added terms): sent as `keywords[]` on `gpt-transcribe*` models
  or as a comma-joined `prompt` on other OpenAI-compatible models; as `custom_vocabulary` (up to
  1,000 terms) on Gemini Interactions; inside the prompt text on Gemini `generateContent`; and as
  `customVocabulary` (up to 1,000 terms) on Gemini Cloud Live.
- **Dictation language** (if set instead of auto-detect): sent as `languages[]` on OpenAI's
  default endpoint with `gpt-transcribe*` models; as `language` on Groq, OpenRouter, custom
  endpoints, or older OpenAI models; as `language_codes` on Gemini Interactions; inside the prompt
  text on Gemini `generateContent`; and as `languageCodes` on Gemini Cloud Live.

If optional cleanup (or translation) is enabled, the transcribed text is also sent from the device
to the cleanup provider(s) you configure (see "Cleanup providers" below).

## Cleanup providers

Cleanup sends the transcribed *text* (never audio) to the provider steps *you configure* in
Settings, tried in order, falling through to the next configured step when one fails. That
fallthrough is the point of the feature — so if you configure more than one provider, a failure
at your first choice means the text **is** sent to your next configured provider. Text is only
ever sent to steps you added yourself; there are no built-in silent fallbacks to providers you
didn't configure.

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
  configuration whose only step(s) are on-device sends nothing off the device, ever: combined
  with local transcription mode (and with cloud fallback off), neither audio nor text leaves the
  phone.

Alongside the transcribed text, cloud cleanup requests send the selected cleanup style's system
prompt (built-in or custom) and, for built-in prompts and translation (or custom prompts containing
`{{vocabulary}}`), your **personal vocabulary** terms. On-device cleanup never puts your personal
vocabulary into the model prompt; it applies vocabulary locally after generation. Your **confirmed
phrase corrections** and **snippets** are applied locally on device and are never sent to
providers. Per-app style mappings store app package names locally only to pick which style to use;
the package name is not sent to providers.

Translation (for dictation or selected text) uses the same configured cloud cleanup providers only
— never an on-device model.

The one-time off-device consent dialog names the first cloud host in your chain, **Settings → AI
cleanup** shows the active provider label and model, and **Settings → Cloud providers** /
**Settings → Advanced → Cloud provider chain** shows every configured provider and custom base URL.
If **Fall back to on-device if cloud fails** (on by default) is enabled and a local cleanup model
is installed, an on-device floor is tried after cloud steps fail. If every configured step fails,
the raw transcript is used (with spoken-number normalization when the chain includes an on-device
step) — no request is sent to any provider you did not configure.

## API keys

If you use cloud features, your API keys (for OpenAI, Google Gemini, Anthropic, Groq, OpenRouter,
a custom OpenAI-compatible endpoint, and/or OmniRoute in builds configured with it) are stored per
provider entry locally on your device in Android-Keystore-encrypted app storage
(`ramblr_provider_credentials`). They are sent in HTTP headers (`Authorization: Bearer`,
`x-api-key`, or `x-goog-api-key`, never in URL query strings) directly to the corresponding
provider.

I do not operate a relay server for these requests.

## Other network connections

Beyond the transcription and cleanup providers you configure, Ramblr can make these network
requests:

- **Cloud model list.** When you open the add/edit dialog in **Settings → Cloud providers** (or
  pick a cloud cleanup provider during onboarding), Ramblr refreshes a public JSON list of cloud
  models and prices from `gist.githubusercontent.com` at most once a day, cached in
  `ramblr_model_catalog_cache`. No API key or user data is sent. If the fetch fails, a bundled list
  is used.
- **Model downloads.** Speech, streaming-preview, on-device cleanup, and silence-detection models
  are downloaded from `github.com` (the `sherpa-onnx` release files: Parakeet 110M and Silero VAD)
  or `huggingface.co` (Parakeet 0.6B v3, Parakeet Unified 0.6B, Canary 180M Flash, Streaming
  Zipformer2, Mumble Cleanup 2-Stage, and LFM2.5 350M), and checked against a pinned SHA-256 before
  installation. Speech, streaming-preview, and cleanup models are downloaded only when you pick
  them; local transcription also downloads Silero VAD (~644 KB) automatically if it is missing.
- **Self-update (`github` flavor only).** The sideload build from GitHub Releases checks
  `api.github.com/repos/trevornk/ramblr/releases/latest` every 6 hours by default (notifications
  on by default; optional auto-install off by default, downloads the release APK from GitHub and
  verifies its SHA-256). The `storefront` build used by F-Droid does not contain self-update code.
- **Connection pre-warming.** When a recording starts, Ramblr sends a lightweight HTTPS `HEAD /`
  request (no audio, text, or API key) to configured cloud provider hosts that have an API key
  stored, to reduce handshake delay if a request is made. This check currently runs based on saved
  keys and chain entries even if local transcription, cloud fallback off, or cleanup off would
  prevent a real request to that host.

## Dictation history

Ramblr keeps a local history of your dictations (up to the last 50 entries: the raw transcript
and, when cleanup ran, the cleaned-up version) so a failed injection never loses your words. This
history is stored only on-device, in the app's private storage, and is excluded from Android backups
and from device-to-device transfer. It is never uploaded automatically. If you open a saved entry
and explicitly rerun cleanup or translate it, Ramblr asks before sending the saved raw transcript
and chosen style/translation prompt to a cloud provider (personal vocabulary is not attached to
history reprocessing). You can turn history off in Settings, and you can delete recorded entries
from the history screen.

The optional **Ramblr Voice** keyboard records the final accepted output in this same local
history before attempting its one-shot insertion, when history and editor retention are allowed.
This makes text recoverable after a stale editor, a rejected `InputConnection.commitText()` call,
or a dead connection without retrying into a different field. A failed insertion is never reported
as saved unless the history write succeeded. History remains subject to the user's history toggle,
and is always suppressed for editors that request no personalized learning.

## Audio files and recorded notes

Ramblr can transcribe an audio file you pick or share to it, and can record a note on the device to
transcribe later. A shared or picked file is copied into the app's private storage only for the
duration of the job and deleted when the transcript is saved (a failed job keeps its copy so you can
retry; you can delete it from the Audio files screen). A recorded note stays in private storage until
you delete it or transcribe it. If a finished live dictation fails due to an error, timeout, or
missing local model (with cloud fallback off), Ramblr also saves that recording locally as a WAV in
`files/audio_jobs/` (excluded from Android backups and manual backup zips) so you can retry or
delete it from the Audio files screen. Audio follows the same routing as live dictation: with
on-device transcription it never leaves the device (unless you have turned on the cloud fallback),
and with cloud transcription it is sent, in pieces of at most five minutes, to the provider(s) you
configured (with your dictation language and personal vocabulary, and optional cloud cleanup on the
resulting text). The finished text goes to the same local History as dictation. Notifications for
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

## Android backup and device transfer

Ramblr participates in Android's backup and "Copy your data" device-transfer flows, but on a
strict opt-in basis: only your plain settings (`ramblr.xml` — overlay appearance, custom styles,
provider chain ordering/URLs/models, per-app style mappings, app exclusion list, bubble shortcut,
personal vocabulary, vocabulary suggestion candidates and dismissed terms, snippets, and advanced
toggles) and your custom overlay icon (`overlay_icon.png`) are included.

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
to 5 recent files retained) is separate from Android backups. It includes
`dictation_history.jsonl`, `benchmark_log.jsonl` (with error-message fields redacted on export),
and `ramblr_prefs.xml` (the plain `ramblr.xml` settings listed above). It excludes API keys,
`quality_log.jsonl`, `confirmed_corrections.jsonl`, audio files, and downloaded models.

## Accessibility Service

Ramblr uses Android Accessibility Service only to identify the currently focused text field and insert dictated text after you explicitly interact with the floating overlay button.

Ramblr is not designed to monitor browsing, collect screen content for analytics, or perform background automation.

### "Show the icon" setting

By default the floating icon is always shown, and Ramblr does not handle any accessibility events
(`onAccessibilityEvent` returns immediately without reading events).

If you choose Settings → Floating icon → **Show the icon** → "Only while the keyboard is open" or
"While a text field is selected", Ramblr listens for window and focus changes so it knows when a
text field or keyboard is showing. That is the only thing it uses them for: it checks window types,
whether the focused item is an editable text field, and its class name. It never reads what's on
screen, and it stores and sends nothing about it. The extra listening is added only while one of those two options is
selected, and is removed again as soon as you switch back to Always. Ramblr doesn't do this for anyone
who hasn't chosen it.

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
There is one insertion attempt only: output is never redirected or retried into a replacement
field. Hiding the keyboard, finishing/restarting input, changing the destination, or destroying the
service invalidates delivery immediately and cancels the runtime; audio-reader/native teardown then
finishes off the main thread while microphone ownership remains held until reader teardown.

Ramblr Voice uses the same local/cloud transcription and cleanup providers you configured for the
floating-button mode. Local processing stays on device; cloud routing sends audio/text directly to
the same configured provider destinations described above. The keyboard adds no separate provider,
account, relay, or hidden routing path.

Password, PIN, visible-password, and web-password editor variations are blocked before runtime or
capture starts: the mic is disabled and no audio or text is processed. Android's
`IME_FLAG_NO_PERSONALIZED_LEARNING` is different: dictation and insertion remain available, but the
IME session suppresses dictation history, transcript-bearing quality diagnostics, and vocabulary
suggestion collection. This policy affects only the IME session and does not change the existing
accessibility-host behavior.

## Text-selection menu ("Clean up with Ramblr")

Ramblr registers an entry in Android's text-selection menu (the Copy/Paste/Share popup). It is
invoked only when you select text yourself and then tap Ramblr in that menu; Android hands the
selected text to Ramblr at that moment and at no other time. This entry point does not use the
Accessibility Service at all and works whether or not the service is enabled — nothing above
changes.

The selected text is then treated like a dictated transcript: cleanup runs through the same
cleanup providers you have configured (including personal vocabulary for built-in prompts, or
custom prompts containing `{{vocabulary}}`), so if that configuration includes a cloud provider, the
selected text is sent to that provider (turn **Settings → Cloud providers → Mix and match → Cleanup**
off to keep cleanup on-device). **Translate → `<language>`** uses your configured cloud cleanup
providers only (with personal vocabulary) and asks for one-time consent before sending text
off-device. **Edit by voice** (editable fields, up to 1,000 characters) transcribes your spoken
instruction on-device, then sends the selected text and recognized instruction (without personal
vocabulary) to your configured cloud cleanup providers only; it requires a separate revocable
toggle under **Settings → Cloud providers → Mix and match** (off by default). Selection actions are
not saved to dictation history or diagnostic logs. The cleaned result is placed on your clipboard
and returned to the app you selected the text in; if that app reports the field as read-only, Ramblr
copies the result to the clipboard and tells you, rather than changing anything.

## Data collection

I do not run a backend for Ramblr and do not collect user accounts, analytics, or uploaded recordings myself.

Third-party services you choose to use, such as OpenAI, Google Gemini, Anthropic, Groq, OpenRouter,
or a custom endpoint you configure, may process data according to their own terms and privacy
policies.
