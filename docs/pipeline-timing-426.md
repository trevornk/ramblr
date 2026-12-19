# Stop-to-editor timing (#426)

## Reading a row

`pipeline` is a terminal record for one correlation ID. Provider and cleanup rows can share the ID. New offsets use Android `elapsedRealtime()`. The top-level `timestamp` is wall-clock metadata. Existing provider and Cloud Live timing fields retain their own definitions.

| Field | Meaning |
| --- | --- |
| `stopOrigin` | `USER` anchors at the stop request. `SILENCE` anchors at the queued automatic stop. `DURATION_CAP_DRAIN` and `RECORDER_ERROR` use the reader's finish callback as their proxy origin. `DEBUG_REPLAY` anchors at synthetic delivery setup. |
| `lastAudioOffsetMs` | Last positive PCM read handed to the upstream chunk callback relative to stop. It can be negative. It measures the app handoff, with no claim about mic HAL capture time or provider receipt. |
| `stopToDrainMs` | Entry to the reader's finish callback after capture release and PCM file handoff. On a cap or recorder error it is zero by definition. |
| `recognitionDoneMs`, `cleanupDoneMs` | Runtime receipt of a usable recognition result and completion of an executed cleanup waterfall, respectively. Cleanup completion can precede raw-text fallback. |
| `previewDwellMs` | Time between showing the cleaned candidate and resolving or leaving preview. Confirm uses the cleaned candidate. Skip or preview expiry preserves the existing raw-text delivery path. If teardown ends the preview before dispatch, the outcome is `PREVIEW_DWELL`. |
| `injectionAttemptMs`, `transportDoneMs` | Entry into the delivery transport and resolution of the host's transport path. For overlay this can include the existing writer's retries and fallback. |
| `destinationChangedMs`, `destinationPreDrawMs` | Exact mutation inside the tagged owned-editor write and the first eligible editor pre-draw with that result intact. Mutation can precede transport resolution. Pre-draw measures the Android view traversal, with compositor presentation outside the measurement. |
| `totalMs` | Legacy #115 overlay injection resolution, including clipboard fallback. |
| `terminalMs` | Stop through terminal outcome accounting. |

Optional fields serialize as JSON null when the stage is unavailable. A successful IME commit return or overlay insertion action resolves uninstrumented editors as `UNKNOWN`. An accepted owned-editor action needs exact mutation and same-epoch pre-draw to resolve as `DELIVERED`. An accepted owned write without proof expires after 1,500 ms. Editor deactivation cancels a pending proof. `CLIPBOARD` means manual clipboard handoff completed. Overlay `FROM_CLIPBOARD` indicates an accepted paste route, with visibility still unknown. Rejected transport, unsuccessful clipboard copy, and a stopped pipeline with no usable result can produce `FAILED`. Runtime watchdog and missing owned proof both produce `TIMEOUT`; phase offsets distinguish them. Explicit stop-processing cancellation and policy or lifecycle suppression produce `CANCELLED`. A recording discarded before stop has no stop-to-editor row.

The owned editor records an exact tagged mutation even if pre-draw proof never arrives. Those rows may have `destinationChangedMs` with a null `destinationPreDrawMs`. For real local dictation, use the [side-by-side #440 protocol and local stage definitions](local-dictation-bench-440.md).

The debug editor matches an exact payload and computes the expected full string inside the editor's actual commit or accessibility action. Each write has a one-shot nonce and is bound to the editor's focus epoch from the start of dictation or replay. The strings and nonce are cleared with the attempt. No timing observers are installed on other editors. Existing production delivery checks still control existing insertion, retry, and fallback behavior.

Benchmark rows retain lengths and provider/model identifiers. Durable rows serialize `transcription.error`, `cleanup.error`, and `cloudLive.error` as null. Diagnostics share and new backups strip those fields' prose from historical benchmark rows as well. Existing local raw files and previously created backups can still contain old errors. Use the Diagnostics share path to export historical logs. The separate UX diagnostics and opt-in quality log have their existing behavior.

## Isolated emulator smoke

Use an API 33+ isolated emulator with a fresh Github debug install and an unlocked display. The replay uses fixed text without recording audio, running recognition/cleanup, or contacting a provider. Run from the worktree root. Set `serial` to the isolated emulator's serial and `evidence` to an existing evidence directory.

```sh
pkg=com.trevornk.ramblr
./gradlew --offline --console=plain :app:assembleGithubDebug
version=$(sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
apk="app/build/outputs/apk/github/debug/Ramblr-${version}-github-debug.apk"
adb -s "$serial" install -r "$apk"
adb -s "$serial" shell ime enable "$pkg/.RamblrImeService"
adb -s "$serial" shell ime set "$pkg/.RamblrImeService"
adb -s "$serial" shell am start -W -n "$pkg/.BenchmarkEditorActivity"
```

Tap the benchmark editor to show the Ramblr keyboard. With the editor still foreground and focused, run the following. Allow the terminal row to arrive before the next replay.

```sh
adb -s "$serial" shell am broadcast -n "$pkg/.DebugDeliverReceiver" \
  -a "$pkg.DEBUG_BENCHMARK" --es route IME --es scenario WRITE
sleep 2
adb -s "$serial" shell am broadcast -n "$pkg/.DebugDeliverReceiver" \
  -a "$pkg.DEBUG_BENCHMARK" --es route IME --es scenario ACK_ONLY
```

The first replay should change the editor and produce a `DEBUG_REPLAY`/IME `DELIVERED` row, with both destination offsets present. The second keeps the editor text as it was. Leave the activity focused for at least two seconds. Its row should show transport resolution and `TIMEOUT`, with null destination offsets.

For overlay, hide the keyboard and enable Ramblr's floating-icon accessibility service on the isolated emulator. The following secure setting commands assume the fresh emulator has no other accessibility service enabled. Reopen the same activity while the keyboard is hidden. The editor takes focus at launch.

```sh
adb -s "$serial" shell settings put secure enabled_accessibility_services "$pkg/.WhisperAccessibilityService"
adb -s "$serial" shell settings put secure accessibility_enabled 1
adb -s "$serial" shell am start -W -n "$pkg/.BenchmarkEditorActivity"
adb -s "$serial" shell am broadcast -n "$pkg/.DebugDeliverReceiver" \
  -a "$pkg.DEBUG_BENCHMARK" --es route OVERLAY --es scenario WRITE
sleep 2
adb -s "$serial" exec-out run-as "$pkg" cat files/benchmark_log.jsonl > "$evidence/426-smoke.jsonl"
```

The overlay replay should produce a `DEBUG_REPLAY`/OVERLAY `DELIVERED` row with `DIRECT` and both destination offsets. It goes through the production accessibility write, including writer validation, inside this editor. Replay restricts the writer to the focused owned editor and skips history and clipboard fallback. The two fixtures alternate, so successive writes replace the full selection at the same length. With the benchmark editor closed, replay produces no write. Avoid the separate debug dump action for this test.

## Cold and warm trials protocol

Collect at least 30 attempted trials in each of the four route/cohort cells. Write down the commit, build variant, APK hash, Android version and build fingerprint, device/host CPU and RAM, emulator image and assigned CPU/RAM where relevant, refresh rate, power and thermal conditions, model versions, provider mode, cleanup/preview/streaming settings, and audio source. Keep settings and the utterance fixed within a comparison.

- **Cold** uses a fresh Ramblr process for each attempt. For a live pipeline also start with an unloaded model in that process. Rebind the relevant service and restore the owned editor's focus each time, using the same wait before the trial. Record the reset method and any model prewarming. A fresh process does not imply a cold OS disk cache.
- **Warm** uses one retained service and model configuration and one focused editor for a cohort. Do an uncounted primer, then complete the 30 attempts back-to-back within the model idle-unload window. Wait for each terminal result before starting the next attempt.
- **Emulator delivery replay** exercises the real transport and owned editor without ASR, capture or cleanup. Keep smoke controls and fixture failures in their own file. Measure a real local dictation cohort separately if comparing audio, recognition and cleanup milestones.
- **Hardware** uses local recognition and a fixed utterance or playback fixture. Use the real IME mic or floating ring in the owned editor and stop by hand with silence auto-stop disabled for the main comparison. Log any separate preview cohort and its confirmation rule. Recorded #426 hardware results are reported in [stop-to-insertion-426.md](stop-to-insertion-426.md).

Keep one JSONL file per cohort and preserve every terminal attempt. Save the baseline row count or isolate the file at cohort start so prior rows cannot enter the denominator. Maintain a separate attempted-trial count and keep missing terminal rows visible. Feed each cohort independently to the summarizer.

```sh
python3 scripts/summarize-pipeline-timing.py "$evidence/ime-cold.jsonl" \
  --route IME --cohort cold --origin DEBUG_REPLAY --expected 30
```

Use `--origin USER` for the main live stop-tap protocol and the matching route/cohort options for each file. The report counts each observed non-delivered outcome as a failure and lists missing rows separately against the attempted count. It flags duplicates, malformed records, or a count mismatch with a nonzero exit. Each percentile uses available measurements from delivered trials, displays its own sample size, and uses the nearest rank `ceil(p × n)` in sorted order. Keep missing fields null and show dwell separately from stop-to-pre-draw time. Unit-test fixture values are regression expectations. Emulator measurements are recorded in the emulator run records. Physical hardware trial results for #426 are recorded in [stop-to-insertion-426.md](stop-to-insertion-426.md).
