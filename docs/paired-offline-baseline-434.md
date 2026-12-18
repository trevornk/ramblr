# Paired offline file baseline (#434)

Run `8dc2a935-3bf9-4e1e-9a92-4dcfd6932f0b` completed 108 routine and 15 stress pairs, for 246 actual decoder attempts, on an isolated API 36 ARM64 emulator. The Github debug app was 1.0.60 (63). Both arms used the same APK-backed sherpa CPU recognizer and pinned Parakeet TDT 0.6B v3 int8 model. Arm A used the hardware-auto thread calculation (4 threads with 6 reported processors). Arm B used 2 configured threads. The benchmark exercised raw file recognition only, with no live/default dictation pipeline, cleanup, editor delivery, microphone, physical device, cloud route, or external comparator or control. Android reported no active network at start, before each prime and all 123 pairs, and at finish. This baseline carries no promotion or default-change decision.

## Routine recognition and timing

All **123 paired transcripts were identical**, including blanks. Each routine arm returned 101 nonempty results and 7 unexpected blanks. Both arms returned blank on `r434-003`, `r434-023`, `r434-039`, `r434-046`, `r434-058`, `r434-096`, and `r434-107`. The staged PCM bytes for each contain nonzero samples, consistent with the capture's `inputAllZero: false`. Across both cohorts there were **zero decoder failures and zero absent results** in either arm. The capture's `silence` status denotes returned blank text.

Strict send-ready means that the returned text exactly matches the routine reference, including punctuation and case. Both arms matched on **39/108 (36.1%)**. There were 39 joint matches, 69 joint misses, and zero discordant pairs. The per-arm Wilson 95% interval is 27.7–45.5%. The paired difference was 0 percentage points with a conditional bootstrap interval of [0, 0] percentage points.

| Routine file timing | Samples per arm | A, 4 auto p50 / p95 | B, 2 configured p50 / p95 |
| --- | ---: | ---: | ---: |
| Any returned result, including blanks | 108 | 73.78 / 89.27 ms | 93.73 / 117.45 ms |
| Strict send-ready only | 39 | 75.57 / 92.09 ms | 95.32 / 122.04 ms |

Both rows use nearest-rank percentiles of `startToResultNs`, from stream creation through waveform submission, decoding, and result retrieval on preloaded PCM and a primed recognizer. Disk read, PCM conversion, native initialization, model load, and stream release are outside that timer. `final-score/summary.json` reports `file_result_ns` for any returned result, including blanks, and `send_ready_file_ns` for nonempty exact-reference matches. The latter is null on the other 69 routine trials per arm, where time to usable text is unknown or unattained. Human edit time and time to usable text in an editor were unmeasured.

The paired mean B minus A for `paired_file_result_ns` was +20.58 ms over 108 routine pairs (95% bootstrap interval +19.29 to +21.89 ms) and +20.79 ms over 15 stress pairs (+13.33 to +30.82 ms). `paired_send_ready_file_ns` requires an exact nonempty match in both arms. For the 39 routine pairs that met that criterion, the mean difference was +21.45 ms (+19.40 to +23.53 ms). The scorer resamples within each cohort by clip pair with seed 434 and 10,000 draws. These intervals are conditional on this synthetic corpus, emulator, and run.

## Stress quality gate (#425)

Each arm returned 13 nonempty results and 2 blanks. The `silence` case was expected blank on digital-zero PCM. The blank `negation` case was unexpected on verified nonzero speech PCM.

The intentionally exercised stress gate returned **FAIL, 4/15 usable in each arm**, against a requirement of 15/15 usable and zero critical cases. The usable cases were `uncertainty`, `literal-instruction`, `silence`, and `noise`. There were **10 distinct critical cases per arm**, the same 10 fixture IDs in both arms:

- `correction`, `negation`, `amount`, `partial-omission`, `units`
- `identity`, `question`, `literal-newline`, `mixed`, `long-pause`

`correction` and `long-pause` each emitted two diagnostics, making 12 critical diagnostics per arm. The eleventh unusable case, `list`, was flagged as unapproved wording. Raw micro WER was 0.234848 and CER was 0.161527 per arm across 14 scored raw references. The replay used captured raw text as final text and had zero timed edits. `final-score/summary.json` leaves stress quality to the separate replay. `stress-replay.log` records the gate failure independently of the successful instrumentation run.

## Model lifetime and RSS

The test initialized the native library once (5.88 ms), opened A, primed A with an uncounted two-second 440 Hz tone, then opened and primed B the same way with A still resident. Each clip was run sequentially on both retained sessions. A and B load times were 1,197.04 and 974.89 ms. Prime stream-to-result times were 63.07 and 67.87 ms. Load order was fixed.

All RSS samples are `VmRSS` from `/proc/self/status` for the instrumented app process, in KiB.

| Checkpoint | RSS (KiB) |
| --- | ---: |
| Before native initialization | 180,004 |
| After native initialization | 191,684 |
| A loaded / primed | 929,208 / 948,584 |
| B loaded / primed, A still resident | 1,636,400 / 1,654,164 |
| After both sessions closed | 299,916 |

The B checkpoints include both resident model sessions. These are process-wide snapshots and do not measure per-arm standalone or peak memory.

## Separate editor smoke (#426)

`editor-smoke.jsonl` contains fixed-text `DEBUG_REPLAY` attempts through the owned editor. Destination offsets are milliseconds from replay setup to confirmed mutation and eligible pre-draw. The replay has no audio capture, recognition, or cleanup stages and supplies no end-to-end audio or audio-to-editor measurement.

| Route | Total attempts | Terminal outcomes |
| --- | ---: | --- |
| IME | 6 | 4 `CANCELLED` setup misses, 1 `DELIVERED` at 8 / 16 ms, 1 ACK-only `TIMEOUT` at 1,502 ms terminal |
| Overlay | 2 | 1 `DELIVERED` at 6 / 9 ms, 1 ACK-only `FAILED` at 2,209 ms terminal |

Keep all four setup misses and both ACK-only outcomes in the smoke record. All eight terminal rows have distinct `correlationId` values in the exported file. The duplicate check is scoped to those IDs and that export. Use [the #426 protocol and evidence](pipeline-timing-426.md) separately for stop-to-editor timing.

## Corpus, staging, and replay

1. Exact replay requires the original immutable corpus bundle with `manifest.json`, headerless `plan.tsv`, and all 123 `pcm/<id>.pcm` files. If you have the original archive, verify the archive checksum below, the plan hash, and every PCM hash before use. Retain the original IDs and references and record the input hash on each new result. Fresh TTS creates a new corpus even when the text and recipe agree.
2. For recipe provenance, `python3 -B scripts/offline434/corpus.py NEW_OUTPUT [--ffmpeg LOCAL_FFMPEG]` takes a fresh directory. It uses the routine source TSV and the pinned #425 stress text, local macOS `say` with Samantha, Fred, Kathy, and Ralph at 150, 175, and 195 wpm, and local FFmpeg to produce raw 16 kHz mono s16le. The manifest records per-clip hashes, sample counts, recipes and references, voice probe hashes, macOS build, and FFmpeg version. Stress recipes include two seconds of digital silence, seeded low-amplitude noise on speech, short speech, mixed-language text, and a 1.2-second inserted pause. The seed-434 plan shuffles clips while alternating the first arm globally (routine 54 A-first and 54 B-first, stress 8 A-first and 7 B-first). Each row is clip ID, PCM SHA-256, first arm.
3. For a rerun, use the isolated ARM64 emulator with the matching Github debug and Android-test APKs. Verify the local model archive against the pinned digest before extracting. Stage the preserved plan and PCM under the target app's `files/offline434/`. Stage the four model members under its `model/` subdirectory and place `model-members.sha256` there as `SHA256SUMS`. The test verifies the staged model members and hashes each clip before sharing its converted waveform across the two arms.
4. Run `com.trevornk.ramblr.PairedOfflineFileBenchmark` with AndroidJUnitRunner, selecting that class and supplying no benchmark-specific runner arguments. Retrieve `metadata.json` and `results.jsonl` from `files/offline434/` into one capture directory. Preserve the runner output, crash record, isolation checks, and the APK and model digests with the capture. Keep the new capture separate from this baseline.
5. Validate and score the capture with `score.py`. It checks bundle provenance and hashes, model identity, offline metadata, and exactly two attempts per clip with the expected order, run ID, and input hash. Its outputs are `summary.json`, `attempts.json`, `stress-observations.json`, and the two blind review files. Feed only the stress observations to the offline quality harness, with both route labels.

### Reproducibility check

Run the following host commands from the worktree root with local SDK and Gradle dependencies available. The scorer output directory must be fresh. For byte-for-byte replay, use the original APKs and verify their hashes against the table. Record the hashes of any rebuild separately.

```sh
: "${evidence:?Set evidence to the absolute directory containing the staged artifacts}"
python3 -B -m unittest discover -s scripts/offline434 -v
shasum -a 256 -c "$evidence/apks.sha256"
(cd "$evidence/model" && shasum -a 256 -c ../model-members.sha256)
shasum -a 256 "$evidence/ramblr-434-paired-pcm.zip" \
  "$evidence/corpus/manifest.json" "$evidence/corpus/plan.tsv" \
  app/src/test/resources/transcription_eval/quality-v1.json

python3 -B scripts/offline434/score.py \
  --bundle "$evidence/corpus" --capture "$evidence" \
  --output "$evidence/score-recheck" --run-id 8dc2a935-3bf9-4e1e-9a92-4dcfd6932f0b

./gradlew --offline :app:runEvalHarness \
  --args="--offline-quality --observations '$evidence/score-recheck/stress-observations.json' --routes parakeet-v3/threads-auto,parakeet-v3/threads-2"
```

| Artifact | Expected SHA-256 |
| --- | --- |
| `app/build/outputs/apk/github/debug/Ramblr-1.0.60-github-debug.apk` | `21eda8d196c3c598e29fefe6558df1dc45845a0737ce8ec1e76ae9c2945d6863` |
| `app/build/outputs/apk/androidTest/github/debug/app-github-debug-androidTest.apk` | `044e838be72e5b659835e606ae8cc8e1df7abbef2f9c564374fe2bbb45d5a0c3` |
| Parakeet archive | `a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1` |
| `ramblr-434-paired-pcm.zip` | `547a4847c927097a063ac03d177cc5935e7193c1c654234283a3781d1d664340` |
| Corpus manifest | `20541e0e35c7bf571017f1d31afdbf1f0f37c59e0e1d8e7c0bc40db6e818329f` |
| Corpus plan | `34aa88fcce4469b08ac3c7058b6f2241076bd6da310b0459736f8f559e1e07a1` |
| #425 quality fixture | `25b76d7c1c46fabbc9ed97b2ba5c30d7a1be9a80d3177cb40f9c7dbdbbce77df` |
| `metadata.json` | `b1164913e4dc06f65247a94db0309a1223819bc280f71df47cd4dcfe50a6ba67` |
| `results.jsonl` | `7fedc84fda800956e9428fac43a952f2aaf0f6b6f7da84c971ae8786d2ea7bf8` |
| `paired.runner.txt` | `99adb9f446bea4e07658188f283fa2ea298d3e12e087e5ef82155e93e4a77c17` |
| `stress-replay.log` | `7cd5d02b10a995d8d5dbb780652e94e4b2e66c499ea5a8b5a9eeebd2c598e4e9` |
| `editor-smoke.jsonl` | `9513596b7a766c486c261664265974cd6e12560616e529177a8f88dd21098923` |
| `full-host.log` | `678c9b4692460afe97b59eb6aab259f3f6a233817a971ac6e65a7ac32bfc5cd6` |
| `final-score/summary.json` | `74991c95b7291e4f92854f03b2c5ae0941bc894feb643c4afd33ef2c7c3e6f4a` |
| `blind-summary.json` | `ded81b10e2fcd699519b3747bf2f4f6a138f167f665e63cddac5e6679f756827` |

Both local APK hashes match `apks.sha256` and the installed APK hashes recorded in `guest-apks.sha256`. The four local model members match `model-members.sha256`, the staged checksums in `guest-model.sha256`, and the capture metadata. The archive hash above is the recorded pin. The bundle and capture validate for all 123 PCM files and all 246 attempt rows.

Expected host results are 10 passing Python tests and scorer exit 0 for the complete capture. The scorer exits 1 for a terminal failed capture with a valid complete matrix and 2 for invalid evidence. The stress harness should print `Status: FAIL` with 4/15 usable per arm and exit 1, which Gradle surfaces as a task failure. An input error has harness exit 2. For the baseline run, `paired.runner.txt` recorded `OK (1 test)` and `INSTRUMENT_EXIT=0 META=0 RESULTS=0`, and `metadata.json` recorded `complete`.

The local APK build tasks are `./gradlew --offline :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest`. `apk-build.log` and `assemble-test.log` record successful builds. The independent host unit-test command is `./gradlew --offline :app:testGithubDebugUnitTest :app:testStorefrontDebugUnitTest`. `full-host.log` records both tasks and `GRADLE_EXIT=0`.

## Blind scoring handoff

The scorer shuffles 216 candidates (one per routine attempt), assigns an independent opaque token to each, and supplies only the token, spoken reference, accepted reference, and candidate in `blind-review.json`. Give the reviewer that packet and the grading instructions. Keep the matching `blind-key.json`, which maps tokens to arm and clip for this run, with the local evidence. The review instructions request one row per token with an ambiguity code and a brief reason for nontrivial cases, including any meaningful change in intent. Check token coverage and uniqueness before unblinding.

The verified Gemini model review covered 216 routine rows. Each arm had 47 critical flags (7 on empty candidates), 3 uncertain flags, and 58 unlisted candidates, with zero discordant pairs. Unlisted candidates have no individual verdict in the returned flag lists. The review was automated and diagnostic, with no human grading. The strict exact-match counts are unchanged.
