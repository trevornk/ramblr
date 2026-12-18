# Edit a selection by voice

Select up to 1,000 characters in an editable field and open Ramblr from Android’s selection menu. Choose **Edit by voice**, tap **Start mic**, and say “Shorten this” or “Shorten this, but keep both dates”. A recording ends when you tap **Done speaking** or after eight seconds.

Ramblr uses the selected installed on-device speech model. With no selection in its speech settings, Ramblr uses the first installed model, as local dictation does. Microphone permission must already be granted in Android Settings. The selection activity uses Android’s `noHistory` mode, which cannot receive runtime permission results. Model installation and microphone setup are explicit actions outside this flow.

This edit supports a small set of English commands and leading phrases. It changes “Please note that” or “I am writing to let you know that” to “Note that” and preserves the remaining text exactly, including date spelling, order, and repeated dates. A different instruction or selection gets a message explaining the supported edit. Ramblr does not download a model or route any selection, audio, or command to a cloud provider. It does not save a recording, transcript, or edit history.

The voice option requires an Android result caller and a typed, explicit editable declaration. Android omits its text-processing menu for password fields. The launch still carries no stable field or selection identity. The voice session shows the original and proposal on a secure window. **Apply (copy)** writes the reviewed proposal to the system clipboard as sensitive and returns a canceled activity result. Paste manually and use the editor’s undo if needed. **Cancel**, leaving the activity, and a configuration change discard the session without changing the clipboard or editor.

## Dedicated emulator proof

Run on **emulator-5576** with AVD name **Ramblr429_ISOLATED**. Build and install the GitHub debug app and its androidTest APK on that emulator. Grant Ramblr microphone access and stage an installed offline ASR model. Set airplane mode and disable Wi-Fi. The script checks the AVD identity and network state before every run.

```sh
bash docs/selection-voice-emulator.sh --check
bash docs/selection-voice-emulator.sh
bash docs/selection-voice-emulator.sh --fixture
```

The standard run exercises read-only and unknown declarations, missing local model, shared microphone ownership, and rotation. The fixture run needs a driver connected to the dedicated emulator’s virtual microphone. Feed the synthetic recording of “Shorten this” immediately on each `SelectionVoiceDeviceTest` log marker, `FEED_CANCEL` and `FEED_APPLY`. Let the eight-second recording finish. The test inspects the real preview through instrumentation, checks that both exact dates survive, verifies Cancel and Apply against a synthetic clipboard value, and pastes and undoes the copy in a native editor.

For cross-app proof, launch the owner’s `local.ramblr429.proof/.ProofHost` with `--es targetPackage com.trevornk.ramblr` after the same emulator check. Open an editable selection, feed the same utterance, and confirm Apply reports **No replacement returned** with the original editor text still present. Verify manual paste and host Undo. Repeat with read-only and with the password editor’s actual Android selection menu. Use the test’s preview text and the host’s status as evidence. The production preview stays under Android’s screenshot protection.

### Offline PCM replay

After the dedicated emulator check, select an installed Parakeet model and stage the synthetic “Shorten this” fixture as raw signed 16-bit little-endian mono PCM at 16 kHz in the target app’s `filesDir/selection-voice-fixture.pcm`. Strip the WAV container when staging the fixture. Grant microphone permission so the production dialog can open.

Run `com.trevornk.ramblr.SelectionVoiceDeviceTest#offlinePcmReplayPreviewCancelAndApply` with the instrumentation argument `-e replayPcm true`. The test decodes the staged bytes with `LocalTranscriber` and passes the recognized instruction to the production dialog’s preview method using debug instrumentation reflection. It verifies Cancel, sensitive copy on Apply, a changed editor and selection, manual paste, and native Undo. Look for `OFFLINE_PCM_REPLAY` in the logs. This run leaves **Start mic** untouched. Live capture uses the separate `feedMic` test and its `FEED_CANCEL` and `FEED_APPLY` markers.

The test saves `selection-voice-offline-original.png` and `selection-voice-offline-undone.png` in the target app’s `filesDir`. Both screenshots show the synthetic host editor.
