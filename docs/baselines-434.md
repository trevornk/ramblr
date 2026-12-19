# Offline and physical-mic baselines (#434)

Consolidated public baseline report for Ramblr issue #434. Original checked-in reports—[paired-offline-baseline-434.md](paired-offline-baseline-434.md), [stop-to-insertion-426.md](stop-to-insertion-426.md), [pipeline-timing-426.md](pipeline-timing-426.md), and [local-dictation-bench-440.md](local-dictation-bench-440.md)—and public repository references (including [PR #447](https://github.com/trevornk/ramblr/pull/447)) are authoritative for schemas, protocols, and full checksum tables.

All benchmarks below exercised **local Parakeet TDT 0.6B v3 int8** offline (cleanup and preview off) using isolated debug/benchmark APKs—**benchmark builds are not shipping APKs**. File-input emulator timings and physical-microphone on-device timings measure different pipelines and are kept separate. This report documents observed aggregates, uncertainty, and tradeoffs; it makes no sweeping promotion or field-generalization claims.

## Builds, sources, and available hashes

| Cohort | Build / role | Source commit | Available APK SHA-256 | Bench vs. shipping |
| --- | --- | --- | --- | --- |
| Offline file baseline | GitHub debug `1.0.60 (63)` | Not recorded in checked-in report | `21eda8d196c3c598e29fefe6558df1dc45845a0737ce8ec1e76ae9c2945d6863` (test APK `044e838be72e5b659835e606ae8cc8e1df7abbef2f9c564374fe2bbb45d5a0c3`) | Debug bench APK != shipping |
| Short mic & long acoustic baseline | `1.1.0 (64)` local bench (`-PramblrLocalBench440=true`) | `635390774db60b6adc59d8a6c4a6e83329ba2a3d` | `ff792b38fa0f1f542457554313588feeda3f0ba9d343e21d693fd4d2b24ee085` | Local bench APK != shipping |
| Long acoustic pre-`1.1.0` comparator | Pre-`1.1.0` local bench (not literal `1.0.60`) | `6a16f149cac71f6ff6e686933babbb999abab0a1` | `6746e3ac2deeb1eab1fdac854329aaab8e557fcfab20063b74a733e916ff7667` | Local bench APK != shipping |
| Long acoustic Candidate V1 | Pre-PR `#440` candidate (900 ms lead-in + quiet-input gain) | Pre-merge local build atop `635390774db60b6adc59d8a6c4a6e83329ba2a3d` | `62f3bfa4ea61ef29efbf78c612d6bfa527d1b7e7f5069f2b03c0857d40304654` | Candidate bench APK != shipping; distinct from `1.1.1` short-bench APK |
| Long acoustic Candidate V2 (exploratory) | Gain-only ablation (250 ms baseline lead-in; non-shipped) | Pre-merge local ablation atop `635390774db60b6adc59d8a6c4a6e83329ba2a3d` | `34272115d6b9df9a38b4273a6713af86f8aec3fe46a0cd654e8c0c812f5f4f88` | Exploratory bench APK; not shipped |
| Short mic `1.1.1` / shipping reference | `1.1.1 (65)` local bench (PR #447: `#440` gain + 900 ms lead-in) | `4054bc185a109147ffc3f0c23a5967431cb36f57` | `45ff50ea74fef5c13575c2dd8cc99dd16bf8855c348c624637384b69c8e956f1` | Local bench APK != shipping; shipping reference is PR #447 / `4054bc185a109147ffc3f0c23a5967431cb36f57` |

Pinned Parakeet model archive SHA-256 (verified in [paired-offline-baseline-434.md](paired-offline-baseline-434.md)): `a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1`.

## 1. File-input offline baseline (emulator, raw decode only)

Source: [paired-offline-baseline-434.md](paired-offline-baseline-434.md).

- **Method & scope:** Isolated API 36 ARM64 emulator with no active network. Synthetic 16 kHz mono s16le PCM clips were decoded directly via `PairedOfflineFileBenchmark` with preloaded PCM and primed sessions (no microphone, VAD, live capture, cleanup, or editor delivery). Arm A used hardware-auto threads (4 threads on 6 reported CPUs); Arm B used 2 configured threads.
- **Sample size:** `108` routine pairs + `15` stress pairs (`123` pairs, `246` decoder attempts).
- **Transcript agreement & quality proxies (not human edit-free):**
  - All `123/123` paired transcripts were identical between arms (`0` discordant pairs, `0` decoder failures, `0` absent results).
  - **Routine (`n = 108`/arm):** `101` nonempty results and `7` unexpected blanks on verified nonzero PCM per arm. Strict exact-reference match (case and punctuation, automated send-ready proxy) was **39/108 (36.1%)** per arm (per-arm Wilson 95% CI **27.7–45.5%**; paired difference `0` pp, conditional bootstrap 95% CI `[0, 0]` pp). On the remaining `69` routine clips per arm, time to usable text was unknown or unattained. An automated diagnostic blind model review of all `216` routine outputs flagged `47` critical (`7` empty), `3` uncertain, and `58` unlisted per arm (`0` discordant pairs; diagnostic only, not human grading).
  - **Stress quality gate (#425, `n = 15`/arm):** **FAIL**, `4/15` usable per arm (gate requires `15/15` usable, `0` critical), with `10` distinct critical cases (`12` critical diagnostics) plus `1` unapproved-wording failure per arm; `13` nonempty and `2` blanks (`1` expected digital silence, `1` unexpected blank on nonzero speech); raw micro WER `0.234848` and CER `0.161527` across `14` scored raw references.

| Routine file decode (`startToResultNs`, nearest-rank) | n / arm | Arm A (4 auto) p50 / p95 | Arm B (2 threads) p50 / p95 | Paired mean B − A (95% bootstrap CI) |
| --- | ---: | ---: | ---: | ---: |
| Any returned result (including blanks) | 108 | 73.78 / 89.27 ms | 93.73 / 117.45 ms | +20.58 ms (+19.29 to +21.89 ms) |
| Strict exact-match proxy only | 39 | 75.57 / 92.09 ms | 95.32 / 122.04 ms | +21.45 ms (+19.40 to +23.53 ms) |

- **Additional emulator metrics:** Paired stress mean B − A was `+20.79 ms` (`+13.33` to `+30.82 ms`, `n = 15` pairs). Bootstrap intervals used 10,000 draws (seed 434) and are conditional on this synthetic corpus, emulator, and run.

## 2. Physical-mic short-utterance stop-to-insertion latency (#426)

Source: [stop-to-insertion-426.md](stop-to-insertion-426.md).

- **Method & scope:** Single Pixel 10a (Tensor G4, `arm64`, Android 17 / API 37, OS build `CP4A.261205.008.B4`), synthetic short utterance played acoustically into the device microphone, local Parakeet int8 with hardware-auto threads and cleanup off, inserting into the owned `BenchmarkEditorActivity` via IME (`commitText`) or Overlay (`SET_TEXT`). Warm cells ran `2 × 15` (`n = 30`) after one unscored primer per batch (unpaired across `1.1.0` vs. `1.1.1`). Cold cells ran `2 × 15` (`n = 30`) per route on `1.1.1` with no primer after force-stopping the app and verifying a fresh PID.
- **Primary latency metric:** Short-utterance stop-to-insertion latency is defined as user Stop to nonce-correlated editor mutation (`Mutation`), not insertion ACK and not display photons (`Pre-draw` stops at view traversal before compositor presentation).
- **Outcomes & accounting:** `180/180` scored trials completed as `DELIVERED` (`DIRECT`, `USER`) with `0` failures and `0` missing, invalid, or duplicate log records (`8` warm primers and `2` verified cold qualification runs excluded by design).

| Build | Route | Condition | n | Mutation p50 / p95 / max (ms) | ACK p50 / p95 / max (ms) | Pre-draw p50 / p95 / max (ms) | Local decode p50 / p95 / max (ms) |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| `1.1.0 (64)` | IME | warm | 30 | 403 / 456 / 466 | 404 / 457 / 466 | 409 / 462 / 471 | 158 / 175 / 189 |
| `1.1.0 (64)` | Overlay | warm | 30 | 445 / 502 / 506 | 458 / 507 / 512 | 459 / 509 / 514 | 156 / 179 / 183 |
| `1.1.1 (65)` | IME | warm | 30 | 422 / 467 / 471 | 422 / 468 / 471 | 427 / 474 / 475 | 175 / 197 / 203 |
| `1.1.1 (65)` | Overlay | warm | 30 | 490 / 546 / 563 | 494 / 550 / 569 | 495 / 551 / 571 | 188 / 216 / 238 |
| `1.1.1 (65)` | IME | cold (fresh process, normal preload) | 30 | 503 / 560 / 566 | 504 / 561 / 567 | 509 / 565 / 571 | 221 / 249 / 268 |
| `1.1.1 (65)` | Overlay | cold (fresh process, normal preload) | 30 | 499 / 574 / 584 | 511 / 580 / 589 | 514 / 582 / 591 | 208 / 230 / 235 |

- **Warm `1.1.1` vs. `1.1.0` stop-to-mutation p50 deltas:** IME `+19 ms` (`422` vs. `403 ms`), Overlay `+45 ms` (`490` vs. `445 ms`). Because warm cells are unpaired, they do not isolate individual `1.1.1` components (`#440` gain vs. 900 ms lead-in).
- **Cold fresh-process preload snapshots (`1.1.1`):** Here, **cold** means first dictation in a force-stopped fresh process under normal preload—it does **not** mean the model is unloaded at Stop, does **not** imply OS disk-cache eviction, and does **not** measure constructor duration. Across all `60/60` cold trials (`30` IME with `2` logged constructor completions/trial = `60` total; `30` Overlay with `1`/trial = `30` total), **every observed Parakeet constructor completion was already present by the recording-start snapshot**, with `0` first seen at pre-stop or post-delivery snapshots and `0` ambiguity relative to the stop tap.

## 3. Physical-mic long-dictation acoustic cohorts (~93 s, 25 synthetic sentences)

All long-dictation runs used the same Pixel 10a, acoustic speaker-to-mic playback of the 25-sentence synthetic long fixture (~93 s), local Parakeet v3 int8 with Silero VAD, hardware-auto threads, cleanup/preview/cloud off, guarded user-stop tap, and owned `BenchmarkEditorActivity` (route-balanced across IME and Overlay in the V1 and V2 cohorts). Long-dictation stop-to-editor latency is measured from instrumented Stop to editor text. Automated scoring used global word alignment (`<30%` aligned = dropped sentence) and normalized word recall—an automated retention proxy, not human edit-free usability.

### A. Original `1.1.0` vs. pre-`1.1.0` regression check (no regression shown, not equivalence)

- **Design & sample size:** `24` usable takes per build (`12` block-ordered takes in rounds 1–2 plus `12` interleaved ABBA takes in round 3). One additional pre-`1.1.0` round-1 take was excluded because the bench microphone did not start. All `24/24` usable takes per build delivered to the editor.
- **Controlled interleaved ABBA (Round 3, `n = 12`/build):** Dropped sentences were **`16` vs. `16`** (one-sided permutation test `p = 0.60`); normalized word recall was `0.780` (pre-`1.1.0`) vs. `0.775` (`1.1.0`, `p = 0.38`); early-sentence drops (first 4 sentences) `p = 0.95`.
- **All rounds combined (`n = 24`/build, including drift-confounded block rounds 1–2):** Round 1 drops `7` vs. `11`; Round 2 drops `4` vs. `7`; total drops `27` vs. `34` (`p = 0.18`); takes with `≥1` drop `19/24` vs. `19/24`; early drops `5` vs. `7`; normalized word recall `0.791` vs. `0.776` (`p = 0.06`). Median stop-to-editor latency was `9,798 ms` (pre-`1.1.0`) vs. `9,802 ms` (`1.1.0`).
- **Interpretation:** **No regression was shown**—interleaving eliminated the block-order gap, indicating rounds 1–2 were drift-confounded, while confirming a pre-existing whole-sentence drop defect (~1 sentence lost per take in both builds, matching the class of `#440` reports). With `n = 12`/build in the controlled round and acoustic take variance, this is a **no-regression-shown result, not statistical proof of equivalence**.

### B. Matched Candidate V1 ABBA cohort (900 ms lead-in + quiet-input gain)

- **Design & sample size:** `12` route-balanced matched ABBA pairs (`24` verified takes: `6` pairs IME, `6` pairs Overlay) comparing pre-PR Candidate V1 (`62f3bfa4…4654`) directly against `1.1.0` baseline (`ff792b38…e085`) with single-decode local segmented dictation.

| Candidate V1 matched ABBA (`n = 12` pairs) | Baseline `1.1.0` | Candidate V1 | Route split / paired note |
| --- | ---: | ---: | --- |
| Total dropped sentences | 14 | 1 | IME `8 → 1`; Overlay `6 → 0`; exact one-sided paired flip `p = 0.0009765625` |
| Takes with `≥1` drop | 10 / 12 | 1 / 12 | IME `5/6 → 1/6`; Overlay `5/6 → 0/6`; V1 improved `10/12`, tied `2/12`, worse `0/12` |
| Mean word recall | 77.09% | 80.50% | IME `76.86% → 80.63%`; Overlay `77.33% → 80.36%` |
| Stop-to-editor median / max | 9,780.5 / 10,156 ms | 10,618.5 / 10,836 ms | Slower in `12/12` pairs (paired median `+774 ms`, range `+563` to `+993 ms`; difference of arm medians `+838 ms`); IME `9,765.0 → 10,569.0 ms`, Overlay `9,880.5 → 10,673.5 ms` |
| Decode median / max | 8,549.5 / 8,860 ms | 9,342.5 / 9,518 ms | IME `8,532.0 → 9,332.0 ms`; Overlay `8,632.0 → 9,342.5 ms` |
| Peak sampled PSS median / max | 913,878.0 / 991,434 KiB | 944,191.0 / 1,009,028 KiB | IME `952,725.5 → 1,007,498.5 KiB`; Overlay flat (`879,190.0 → 879,231.0 KiB`) |

- **Tradeoff & shipping reference:** Candidate V1 cut whole-sentence drops from `14` to `1` (`p = 0.0009765625`), but increased post-stop latency in all `12/12` pairs (paired median `+774 ms`, range `+563` to `+993 ms`; difference between arm medians `+838 ms`, mostly in decoder duration) and raised sampled IME PSS. The repository subsequently merged `#440` quiet-input gain and 900 ms lead-in in **PR #447** (verified merge source commit `4054bc185a109147ffc3f0c23a5967431cb36f57`, `1.1.1`), with short-utterance latency measured separately in [stop-to-insertion-426.md](stop-to-insertion-426.md); long-dictation matched ABBA was not re-run on the final `1.1.1` APK.

### C. Non-shipped exploratory note: Candidate V2 (gain-only ablation, separate baseline)

A separate `12`-pair route-balanced matched ABBA cohort (`6` IME, `6` Overlay) on the same Pixel 10a evaluated an unshipped gain-only build (`34272115…4f88`, keeping the baseline 250 ms lead-in) against its **own separate paired `1.1.0` baseline** (not pooled with V1; no cross-cohort significance claim). Against its own baseline, V2 reduced drops `14 → 6` (IME `8 → 3`, Overlay `6 → 3`; takes with `≥1` drop `9/12 → 4/12`; exact one-sided paired flip `p = 0.015625`), raised mean word recall `78.21% → 79.22%`, and shifted stop-to-editor median `9,688.0 → 9,828.0 ms` (max `10,116 → 10,075 ms`; `9/12` pairs slower, paired range `-146` to `+334 ms`). Gain alone left prefix-dependent omissions unresolved and was not shipped.

## What was not measured and scope limits

- **Human usability & editing:** Human edit seconds, true human edit-free rate, and end-to-end time to usable text after editing were **not measured** (dropping the human-edit requirement was the maintainers' decision). Strict exact-match, `#425` stress gate, WER/CER, automated blind flags, and word-alignment recall/drop counts are automated proxies only.
- **Unmeasured routes & environments:** Cloud ASR providers, LLM cleanup/post-processing, preview dwell flows, third-party destination apps, other Android devices/SoCs/OS builds, real human voices, and real-world ambient acoustics were not measured.
- **Build & instrumentation boundaries:** All data come from debug or `-PramblrLocalBench440=true` benchmark APKs rather than shipping release APKs; `destinationPreDrawMs` stops at view traversal (not display compositor presentation); cold trials measure fresh-process first use under normal preload rather than unloaded-at-Stop decode or evicted OS cache.
- **No broad claims:** Results are conditional on these synthetic corpora, single emulator, and single Pixel 10a device, and do not establish field equivalence or broad promotion claims.
