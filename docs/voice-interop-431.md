# Android voice-input interoperability (#431)

Question: can another keyboard hand voice input to Ramblr, beyond the existing voice IME from #143?

**Verdict: no-go on any new exported component.** `ACTION_RECOGNIZE_SPEECH` and `RecognitionService` are both buildable, but neither is reached by Gboard, and by third-party documentation not by Samsung Keyboard either. The one route that works, the IME `voice` subtype, already ships and needs no code. It is hidden by default because the subtype is not enabled. That is a setup and documentation gap, listed under follow-ups.

Device results come from a Pixel 10a (`google/stallion/stallion:17/CP4A.261205.008.B4`) with Ramblr 1.1.3 installed and Gboard 18.8.4 beta. Test data was synthetic: a probe app returned the fixed string `hello from probe`, and no recordings were made. The Samsung Fold was inventoried read-only and **not exercised**. It is the daily phone, and a test means switching its keyboard.

## The three mechanisms

| | `ACTION_RECOGNIZE_SPEECH` activity | `RecognitionService` | IME `voice` subtype (shipped in #143) |
| --- | --- | --- | --- |
| Who calls it | Any app or keyboard via `startActivityForResult` | The framework `SpeechRecognizer`, toward `Settings.Secure.voice_recognition_service`, or a component an app names explicitly | A keyboard that calls `InputMethodManager.getShortcutInputMethodsAndSubtypes()` or scans subtypes for mode `voice`, then switches IME |
| Result path | `RESULT_OK` plus `EXTRA_RESULTS`, or a `PendingIntent` | `RecognitionListener` callbacks | Ramblr commits text through the input connection itself |
| Mic permission | Handler needs `RECORD_AUDIO`; caller needs none | Framework checks `RECORD_AUDIO` against the **caller's** attribution and returns `ERROR_INSUFFICIENT_PERMISSIONS` if missing; service also needs it | Ramblr holds it today |
| Selection | Chooser or default | One system-wide default, set by the user in OEM-dependent Settings; an app cannot set it | User enables the IME |
| New exported surface | Yes (activity) | Yes (service) | None |

## What actually calls what

Verified by test on the Pixel or by reading source (marked):

- **Gboard** uses neither public interface. Its mic opens Gboard's own in-keyboard voice typing. A probe activity registered for `RECOGNIZE_SPEECH` and a probe `RecognitionService` were both installed. **No probe event fired**: no activity start, no service start, no chooser. Audio source was `VOICE_RECOGNITION` from `com.google.android.inputmethod.latin`.
- **HeliBoard 4.2** (source `RichInputMethodManager.switchToShortcutIme`, commit 1063863) uses the IME route. Its mic toolbar key appears only when `getShortcutInputMethodsAndSubtypes()` is non-empty. With Google's voice IME as the shortcut, the key opened Google's panel. With Ramblr as the shortcut, it switched the active IME to `com.trevornk.ramblr/.RamblrImeService` and showed "Ready to dictate".
- **FlorisBoard** (source `FlorisImeService.switchToVoiceInputMethod`, commit d92cf48) scans every enabled IME's declared subtypes for mode `voice`. It does not use the enabled-subtype list, so it should find Ramblr by default. Source only.
- **AnySoftKeyboard** (source `IntentApiTrigger`) calls `ACTION_RECOGNIZE_SPEECH` and gates on `queryIntentActivities`. It is the one inspected keyboard on the intent route. Source only.
- **Samsung Keyboard** (`com.samsung.android.honeyboard`): not tested. FUTO's compatibility README says it only allows Samsung Voice Input or Google Voice Input; that is a third-party claim. Inventory of the Fold: One UI 9.0, default IME is Gboard, voice recognition service is Google's, Samsung Keyboard enabled but not default.

Not done: Samsung Keyboard on the Fold, SwiftKey, FUTO Keyboard, Gboard on a second device.

## Finding: the shipped voice subtype is hidden by default

`RamblrImeService` declares one subtype, `mode=voice`, with no locale (`res/xml/method.xml`). On the Pixel the framework's enabled-subtype list for Ramblr was **empty**, so `getShortcutInputMethodsAndSubtypes()` returned nothing and HeliBoard hid its mic key.

After adding the subtype to `enabled_input_methods` (`com.trevornk.ramblr/.RamblrImeService;-1943950131`), the same API returned Ramblr and the HeliBoard mic key switched to it.

Two framework limits remain even then:

- `getShortcutInputMethodsAndSubtypes()` returns **one** IME, system IMEs first (AOSP `InputMethodManager.java`). With Google's voice IME enabled, as on this Pixel by default, Google's wins. Ramblr is offered only if Google's voice IME is disabled.
- Keyboards that scan subtypes themselves (FlorisBoard) are not affected by either limit.

## Acceptance cases against the real framework

A throwaway probe app implemented both interfaces plus a caller and logged JSON events. It was not shipped; the source is in `~/.hermes/reports/ramblr-431/voice-interop-probe`.

| Case | Interface | Observed |
| --- | --- | --- |
| Happy path | Intent, explicit | One `RESULT_OK` with results; exactly one terminal |
| Happy path | `RecognitionService` | `onBeginningOfSpeech`, one `onResults`; attribution package was the caller's |
| Permission denied (caller) | `SpeechRecognizer` | Framework returned `onError(9)` (`ERROR_INSUFFICIENT_PERMISSIONS`) and never called the service's `onStartListening` |
| Permission denied (handler) | Intent | Handler without `RECORD_AUDIO` returned `RESULT_CLIENT_ERROR`. That is our choice; the intent API does not force it |
| Cancel | `SpeechRecognizer.cancel()` | Service got `onCancel`; the caller got **no** `onResults` or `onError`. A cancelled session is silent |
| Stop | `stopListening()` | Service got `onStopListening`, returned the result; one terminal |
| Capacity | Two recognizers, one service | Second got `onError(8)` (`ERROR_RECOGNIZER_BUSY`) immediately; first finished. This is the framework's session capacity of 1, **not** mic contention |
| Duplicate terminal | `RecognitionService`, guard off | Framework forwarded both `onResults` and a later `onError(5)`: **two terminals**. The framework does not deduplicate; a service must guard its own |
| Mic contention | Probe `AudioRecord` while Gboard voice typing held the mic | Probe read 16000 bytes (0.5 s at 16 kHz PCM16) normally. Gboard's capture went `silenced` and stopped. The foreground app wins; no busy error |

The contention result matters for Ramblr independently of #431: an in-IME dictation can be silenced by another foreground recorder with no signal to the user.

## Privacy assessment

- A `RecognitionService` becomes selectable as the system recognizer. Every app using the default `SpeechRecognizer` would hand audio to Ramblr, including a cloud provider if the user has one configured. That audience is far wider than a keyboard, and the user cannot limit it per app. It conflicts with the roadmap rule against silent cloud enablement.
- An `ACTION_RECOGNIZE_SPEECH` activity is reachable by any installed app, so a hostile caller could start capture without a keyboard involved. It would need its own visible UI and user-initiated stop, a second recording surface to keep consistent with the IME's.
- The IME route adds nothing: it is bound only by the system through `BIND_INPUT_METHOD`, the user enables it, and the recording UI is already the keyboard.

## Go / no-go

| Route | Decision | Reason |
| --- | --- | --- |
| `RecognitionService` | **No-go** | No inspected keyboard calls it; system-wide selection is a privacy risk; the service must enforce one-terminal itself |
| `ACTION_RECOGNIZE_SPEECH` activity | **No-go** | Only AnySoftKeyboard calls it among those inspected; Gboard does not; it exposes a capture start to any app |
| IME `voice` subtype (existing) | **Keep, document** | Works with HeliBoard once enabled and with FlorisBoard by source; no new exported surface |

No component was enabled and no app code changed, so no ADR, rollback plan or two-flavor CI applies.

## Follow-ups (not done here)

1. Document voice-subtype setup for HeliBoard and FlorisBoard: enable Ramblr's voice subtype, and disable Google's voice IME if Ramblr should sit behind the mic key. Docs only.
2. Decide whether Ramblr should add a locale to its voice subtype or a setup step so the shortcut lookup finds it by default. Untested; a fixed locale conflicts with the "follows the configured language" comment in `method.xml`.
3. Samsung Keyboard on the Fold: needs a deliberate session where Trevor accepts a temporary keyboard switch on his daily phone.
