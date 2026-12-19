# Stop-to-insertion latency report (#426)

Public hardware measurement report for Ramblr issue #426. Schema, stage semantics, and verification protocols are documented in [pipeline-timing-426.md](pipeline-timing-426.md) and [local-dictation-bench-440.md](local-dictation-bench-440.md).

Across six route/condition cells (`n = 30` per cell, `180/180` total scored trials) on a single Pixel 10a, every scored attempt completed as `DELIVERED` / `DIRECT` / `USER` with zero failures or accounting anomalies. Warm `1.1.1` vs `1.1.0` stop-to-mutation nearest-rank `p50` deltas were `+19 ms` (`422` vs `403 ms`) on IME and `+45 ms` (`490` vs `445 ms`) on Overlay.

## Six-cell summary

Percentiles use nearest-rank `p50` / `p95` and `max` in milliseconds, verified from raw rows and `scripts/summarize-pipeline-timing.py`. Mutation (`destinationChangedMs`), ACK (`transportDoneMs`), and pre-draw (`destinationPreDrawMs`) use on-device monotonic `SystemClock.elapsedRealtime()` offsets anchored at user Stop (`stopOrigin=USER`); local decode (`localDecodeMs`) is a cumulative duration of completed native stream-to-result calls including stream release, not a Stop-relative offset.

| Build | Route | Condition | n | Mutation p50/p95/max (ms) | ACK p50/p95/max (ms) | Pre-draw p50/p95/max (ms) | Local decode p50/p95/max (ms) | Failures |
| --- | --- | --- | ---: | --- | --- | --- | --- | ---: |
| 1.1.0 (64) | IME | warm | 30 | 403 / 456 / 466 | 404 / 457 / 466 | 409 / 462 / 471 | 158 / 175 / 189 | 0 |
| 1.1.0 (64) | Overlay | warm | 30 | 445 / 502 / 506 | 458 / 507 / 512 | 459 / 509 / 514 | 156 / 179 / 183 | 0 |
| 1.1.1 (65) | IME | warm | 30 | 422 / 467 / 471 | 422 / 468 / 471 | 427 / 474 / 475 | 175 / 197 / 203 | 0 |
| 1.1.1 (65) | Overlay | warm | 30 | 490 / 546 / 563 | 494 / 550 / 569 | 495 / 551 / 571 | 188 / 216 / 238 | 0 |
| 1.1.1 (65) | IME | cold (fresh process, first use under normal preload) | 30 | 503 / 560 / 566 | 504 / 561 / 567 | 509 / 565 / 571 | 221 / 249 / 268 | 0 |
| 1.1.1 (65) | Overlay | cold (fresh process, first use under normal preload) | 30 | 499 / 574 / 584 | 511 / 580 / 589 | 514 / 582 / 591 | 208 / 230 / 235 | 0 |

## Warm delta (`1.1.1` vs `1.1.0`)

Primary stop-to-mutation (`destinationChangedMs`) warm differences (`1.1.1` minus `1.1.0`):

| Route | Nearest-rank p50 delta |
| --- | --- |
| IME | +19 ms (422 vs 403) |
| Overlay | +45 ms (490 vs 445) |

These warm cohorts are not paired and do not isolate individual `1.1.1` changes (`#440` gain vs 900 ms lead-in).

## Environment, builds, and trial design

- **Device & OS:** Single Pixel 10a / Tensor G4 (`arm64`), Android 17 (API 37), OS build `CP4A.261205.008.B4`.
- **Build variant:** Isolated GitHub debug benchmark APK built with `-PramblrLocalBench440=true` (see [local-dictation-bench-440.md](local-dictation-bench-440.md)).
- **Workload & configuration:** Identical synthetic short `"Shorten this"` acoustic playback into the device microphone; local Parakeet int8 (`sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8`) with hardware-auto threads and cleanup off; same owned `BenchmarkEditorActivity` and test configuration across all cells.

| Build | Source commit | APK SHA-256 | Notes |
| --- | --- | --- | --- |
| 1.1.0 (64) | `635390774db60b6adc59d8a6c4a6e83329ba2a3d` | `ff792b38fa0f1f542457554313588feeda3f0ba9d343e21d693fd4d2b24ee085` | Baseline |
| 1.1.1 (65) | `4054bc185a109147ffc3f0c23a5967431cb36f57` | `45ff50ea74fef5c13575c2dd8cc99dd16bf8855c348c624637384b69c8e956f1` | Includes #440 gain and 900 ms lead-in |

- **Warm protocol:** `2 × 15` (`n = 30`) per cell. Each batch followed one successful unscored primer in the same process. Build order: `1.1.0` (baseline), `1.1.1`, `1.1.0` (baseline).
- **Cold protocol (fresh process, first use under normal preload):** `2 × 15` (`n = 30`) per route on `1.1.1` in `IME → Overlay → Overlay → IME` order, with no primer. Before each trial, the app was force-stopped, PID absence was confirmed, a new PID was verified, and logged successful exact model constructor completions (`sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8`) were checked in the new PID.
- **Exclusions & harness note:** Eight warm primers and two verified cold qualification runs were excluded by design. One earlier unscored IME qualification run delivered, but the harness initially rejected its two valid constructor-load records due to an "exactly one" assumption; that check was corrected before scoring began. No scored attempts were excluded or replaced.

### Cold constructor-completion snapshots (`1.1.1`)

Across all 60 cold trials, every observed `sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8` constructor completion was already present by the recording-start snapshot (both first and last load events), with zero events first seen at pre-stop or post-delivery snapshots and zero ambiguity relative to the actual stop tap:

| Route | Trials | Present by recording-start snapshot | First seen at pre-stop snapshot | First seen at post-delivery snapshot | Ambiguous vs stop tap | Total load events | Events/trial (min–max) | Single-load trials | Multi-load trials |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: |
| IME | 30 | 30 (all loads) | 0 | 0 | 0 | 60 | 2–2 | 0 | 30 |
| Overlay | 30 | 30 (all loads) | 0 | 0 | 0 | 30 | 1–1 | 30 | 0 |

## Definitions and limits

- **Primary metric (`destinationChangedMs`):** On-device monotonic `SystemClock.elapsedRealtime()` from user Stop to the exact nonce-correlated text mutation observed inside the owned `BenchmarkEditorActivity` (via IME `commitText` or Overlay accessibility `SET_TEXT`).
- **Pre-draw (`destinationPreDrawMs`):** First eligible editor pre-draw verifying the expected text in the same focus epoch. Measures Android view traversal only, not compositor presentation or display photons.
- **Transport ACK (`transportDoneMs`):** Recorded separately from editor mutation; transport acknowledgment is not proof of insertion.
- **Privacy & planned nulls:** No unrelated apps are monitored, and timing JSON contains no transcript text. In this direct cleanup-off path, `cleanupStartMs`, `cleanupDoneMs`, and `previewDwellMs` are planned `null`.
- **Automated coverage:** `PipelineMeasurementTest`, `PipelineTimingSlotTest`, `BenchmarkEditorMutationTest`, and `BenchmarkLoggerTest` verify clock-jump immunity, stale and duplicate callback handling, exact mutation/pre-draw checks, and distinct terminal outcomes.
- **Cold definition & snapshot limits:** Here, **cold** means the model is initially absent due to process death (force-stop) and the trial is the first dictation in a new process under normal preload. It does **not** mean the model is unloaded at Stop, does **not** imply OS disk-cache eviction, and does **not** measure constructor duration. Host log snapshots add setup overhead and do not prove which active recognizer handle served the decode or the exact load start time.
- **Scope limits:** Measurements come from one device, one OS build, one short synthetic utterance (`"Shorten this"`), local Parakeet int8 with cleanup off, and the owned benchmark editor. Results are not paired across builds, do not isolate individual `1.1.1` components, and do not support broader latency generalization.

## Outcome taxonomy and failure accounting

All terminal outcomes and log-integrity counters are tracked separately across all six cells (see [pipeline-timing-426.md](pipeline-timing-426.md) for full state definitions):

| Category | Meaning in this protocol | Count (of 180) |
| --- | --- | ---: |
| `DELIVERED` (`DIRECT`, `USER`) | Accepted write with exact nonce-correlated mutation and same-epoch pre-draw | 180 |
| `CANCELLED` (canceled) | Explicit cancellation or lifecycle/policy suppression after Stop | 0 |
| `FAILED` (failed) | Rejected transport, failed handoff, or no usable result | 0 |
| `CLIPBOARD` (clipboard) | Manual clipboard handoff completed | 0 |
| `PREVIEW_DWELL` (preview) | Teardown ended cleanup preview before dispatch | 0 |
| `TIMEOUT` (timeout) | Runtime watchdog or missing owned-editor proof within timeout | 0 |
| `UNKNOWN` (unknown) | Accepted transport without owned-editor confirmation | 0 |
| `missing` | Attempted trial lacking a terminal log row | 0 |
| `invalid` | Malformed or schema-invalid terminal record | 0 |
| `duplicate` | Duplicate terminal record for a correlation ID | 0 |
