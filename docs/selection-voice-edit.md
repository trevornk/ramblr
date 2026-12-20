# Edit a selection by voice

Select up to 1,000 characters in an editable field and open Ramblr from Android’s selection menu. Choose **Edit by voice**, tap **Start mic**, and say what to change—for example, “Make this friendlier” or “Shorten this, but keep both dates”. Recording ends when you tap **Done speaking** or after eight seconds.

## What is sent where

- **Speech recognition stays on-device.** Ramblr transcribes your spoken instruction locally with your selected installed on-device speech model (or the first installed model if none is selected). No audio is ever uploaded.
- **Rewriting uses your configured cloud cleanup provider chain.** After the instruction is recognized, Ramblr sends the selected text and the recognized instruction text to your enabled, cleanup-capable cloud providers (OpenAI, Anthropic, Gemini, or OmniRoute) in chain order, failing over through the existing cleanup waterfall. On-device (`LOCAL`) cleanup entries are never used by this flow.
- **Separate, revocable one-time consent.** Before any selected text can leave the device, Ramblr asks once with the destination host name (separate from dictation and translation consent). You can grant or revoke this consent at any time in **Settings → Cloud providers → Mix and match → Edit selected text by voice (sends text to your cloud provider)** (off by default).
- **Nothing is stored.** Ramblr writes no History rows, no benchmark or quality logs, and no logcat entries containing the selection, spoken instruction, or model output. Nothing is replaced or copied to the clipboard unless you explicitly tap **Apply**, which returns the edit to the host and places a backup copy on the clipboard marked as sensitive (`android.content.extra.IS_SENSITIVE`).
- **Prompt and tag format.** Output framing uses prompt instructions and `<rewrite>...</rewrite>` XML-style tags (with closing tags escaped inside `<instruction>` and `<selection>` blocks). Provider JSON-schema structured-output mode is out of scope; existing provider request builders are unchanged.

## Prerequisites and failure behavior

- Microphone permission must already be granted in Android Settings (`ProcessTextActivity` uses `noHistory` and cannot receive runtime permission prompts).
- Cloud cleanup must be enabled in **Settings → Cloud providers**, with at least one enabled cloud cleanup provider and an API key configured.
- If you are offline, cloud cleanup is disabled, no cloud provider or API key is configured, or every configured cloud provider fails, Ramblr shows a clear message and changes nothing.
- Microphone ownership is shared with live dictation; starting a voice edit while Ramblr is already using the mic fails cleanly without disturbing the active recording.

## Rewrite-aware fidelity guard

Cloud dictation’s verbatim fidelity guard is disabled for voice edits because legitimate instructions (such as shortening or rephrasing) intentionally change length and wording. Instead, Ramblr checks every cloud proposal with a rewrite-aware guard before showing the preview:

- **Blocked (nothing changed):**
  - Empty reply or unparseable markup.
  - Output identical to the selection (“Nothing to change”).
  - Assistant meta-replies (“I’m sorry”, “I can’t”, “Sure”, “Here’s”, “Certainly”, “As an AI”, “Of course”, etc.) unless the selection itself begins with that phrase.
  - Runaway expansion (longer than 4× the selection length plus 200 characters).
  - Invented numbers, dates, months, or weekdays that appear in neither the selection nor the instruction.
  - Dropped numbers, dates, months, or weekdays when the instruction does not ask to remove them.
  - Changed negation polarity unless the instruction asks for an opposite or negative edit.
- **Warnings shown in the preview (user can still review and Apply):**
  - **Removed numbers or dates:** shown when a number or date was dropped and the instruction contained a removal word (such as “remove”, “delete”, “drop”, “cut”, “omit”, “without”, “take out”, “leave out”, or “get rid”).
  - **Missing name:** shown when a capitalized mid-sentence word from the selection does not appear in the proposed edit.

## Review and Apply semantics

The voice option requires an Android result caller and an explicit editable declaration (`EXTRA_PROCESS_TEXT_READONLY == false`); Android omits its text-processing menu for password fields. Read-only hosts are never offered **Edit by voice**, and if one is somehow reached it falls back to clipboard-only (`RESULT_CANCELED`).

- The preview shows **Original**, **Proposed**, and any warnings inside a `FLAG_SECURE` window.
- **Apply** replaces the selection in place via the host’s standard text-processing result (`RESULT_OK` with `EXTRA_PROCESS_TEXT`), matching the cleanup-style path, and also places a backup copy on the system clipboard marked as sensitive (`android.content.extra.IS_SENSITIVE`). Use the host editor’s Undo to restore the original selection.
- **Cancel**, declining consent, any capture or cloud failure, timeout, configuration change (such as rotation), backgrounding (`onPause`), or a locked device cancels any in-flight capture or cloud request, drops late results, and returns `RESULT_CANCELED` with no replacement and without changing the clipboard or editor.

## Dedicated emulator proof

Offline UI, eligibility, mic-lease, and rotation checks can run on **emulator-5576** with AVD name **Ramblr429_ISOLATED**. Build and install the GitHub debug app and its `androidTest` APK on that emulator, grant Ramblr microphone access, and stage an installed offline ASR model. Set airplane mode and disable Wi-Fi. The script checks the AVD identity and network state before every run.

```sh
bash docs/selection-voice-emulator.sh --check
bash docs/selection-voice-emulator.sh
```

The standard run exercises read-only and unknown declarations, missing local speech model, shared microphone ownership, and rotation (temporarily staging a synthetic provider entry and consent for pre-network checks without touching the network).

Because live voice edits now rewrite through your configured cloud provider chain, the end-to-end cloud proof (`realAsrPreviewCancelAndApply`) requires network access, a configured cloud provider with an API key on the device, and both `-e feedMic true` and `-e cloudRewrite true`; run cloud-dependent proof on the spare Pixel 10a rather than the airplane-mode emulator.

For cross-app proof, launch the owner’s `local.ramblr429.proof/.ProofHost` with `--es targetPackage com.trevornk.ramblr`, open an editable selection, run a voice edit, and confirm **Apply** replaces the selection in place (`RESULT_OK` with `EXTRA_PROCESS_TEXT`) and also leaves a sensitive clipboard backup. Verify the host’s native Undo restores the original text, and confirm Cancel, declined consent, failures, and rotation return no replacement and leave the editor and clipboard untouched. Read-only selections do not offer **Edit by voice** at all. Repeat with the password editor’s actual Android selection menu. The production preview stays under Android’s screenshot protection.

### Offline PCM replay

After the dedicated emulator check, select an installed Parakeet model and stage a synthetic spoken-instruction fixture as raw signed 16-bit little-endian mono PCM at 16 kHz in the target app’s `filesDir/selection-voice-fixture.pcm`. Strip the WAV container when staging the fixture. Grant microphone permission so the production dialog can open.

Run `com.trevornk.ramblr.SelectionVoiceDeviceTest#offlinePcmReplayPreviewCancelAndApply` with the instrumentation argument `-e replayPcm true`. The test decodes the staged bytes with `LocalTranscriber` and injects a synthetic proposal at the production dialog’s preview boundary (`showPreview`) using debug instrumentation reflection—exercising Cancel, in-place replacement via the `androidTest` `ResultHostActivity` host (`RESULT_OK` with `EXTRA_PROCESS_TEXT`) and sensitive clipboard backup on Apply (including when the editor text and selection change while the preview is open), and native Undo without making a network call. Look for `OFFLINE_PCM_REPLAY` in the logs.

The test saves `selection-voice-offline-original.png` and `selection-voice-offline-undone.png` in the target app’s `filesDir`. Both screenshots show the synthetic host editor.
