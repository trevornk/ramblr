# Ramblr model source monitor

The monitor checks the local model download pins compiled into Ramblr. The Kotlin catalog supplies the model inventory, URLs and SHA-256 pins. The parser rejects unsupported catalog expressions and unreferenced model constructors. GitHub byte counts come from exact compressed sizes documented alongside the relevant Kotlin pins. The monitor records the observed size when the catalog only supplies an estimate in `sizeMb`. A GitHub asset's `updated_at` is validated and reported as evidence. An old timestamp is normal when the asset still matches.

- GitHub uses the release tag's asset metadata and compares the SHA-256 and any exact size pin. An asset absent from the embedded release response is only declared missing after a complete published asset listing.
- Moving Hugging Face files use the original resolve endpoint's linked ETag and byte count. The report includes the revision the moving URL resolved to. Immutable files use the tree at a full revision, comparing each file's LFS SHA-256 and size. Small plain Git blobs are fetched and hashed against the SHA-256, with their byte count checked against the tree.
- A valid conflicting digest or exact size is a mismatch. Authoritative asset-list absence or a specific Hugging Face missing-entry or missing-revision response is missing. Ambiguous 404s, API failures, partial listings, and malformed or unavailable metadata are unknown. Unresolved metadata checks get at most two attempts within the run budget.
- The Sunday run streams and hashes one full download, rotating weekly through the catalog's sources. The timer uses Chicago time, and the rotation is deterministic for a fixed source inventory. A skipped Sunday advances the rotation on the following Sunday. The canary's verdict comes from the downloaded bytes. Data streams through memory and is discarded.
- Requests use direct anonymous HTTPS and fixed headers. The monitor generates API paths from the catalog, ignores remote pagination URLs, and allows only specific download redirects. Responses and signed redirect URLs are excluded from alert text. Caps include 64 catalog sources, 3 MiB per JSON response, up to 10 GitHub asset pages, 8 seconds per metadata request within a 120-second metadata budget, and one 768 MiB canary with a 180-second deadline. A plain Git blob checked during metadata has a 256 KiB cap. The two network phases total at most 300 seconds plus local parsing, hashing and output overhead. Keep the deployed Hermes profile's effective script timeout above 310 seconds.

A healthy scheduled run is silent. Confirmed source issues and exhausted verifications produce stdout for the normal Hermes delivery lane. An unreadable or rejected catalog exits with code 2 and goes through Hermes' failure lane. Manual `--report` mode prints every verdict and exits 1 if any source or canary is adverse. A successful metadata check establishes what the upstream advertised at the time. Only a successful canary establishes that this client fetched the pinned bytes for the selected file. Server-side metadata, future availability, throughput for larger files, and delivery through a real Matrix gateway remain separate checks.

## Phase 3 source migration

Parakeet v3, Parakeet Unified, Canary Flash and Streaming Kroko use immutable Hugging Face revisions. The owner streamed the archives pinned in v1.0.60, checked their exact SHA-256 and byte counts, and matched each runtime member against the streamed Hugging Face bytes. The catalog pins 15 companions and installs them directly under the existing archive-based directories. Completed v1.0.60 installs still use their original files and completion marker.

An old partial `.tar.bz2` contains bytes from the compressed archive stream. Its offsets have no correspondence to Range offsets within an individual ONNX file or `tokens.txt`. Companion downloads resume from private per-model staging on the install filesystem. Canceling keeps staged bytes, and deleting the model clears its workspace. Legacy archive caches remain separate.

Two mutable GitHub release URLs remain. Both retain their shipping checksum and monitor coverage because Phase 3 has no verified immutable replacement with byte parity.

| Model | Mutable asset under `k2-fsa/sherpa-onnx` release tag `asr-models` | Install path |
| --- | --- | --- |
| Parakeet 110M | `sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2` | Archive extraction |
| Silero VAD | `silero_vad.onnx` | Direct single-file install |

The two cleanup GGUFs retain their Phase 2 immutable URLs and single-file installer.

## Offline verification

Run these checks from the repository root. The Python suite checks the full Phase 3 inventory by URL, kind, SHA-256 and any exact byte count. It covers two GitHub assets and 17 immutable Hugging Face files, plus the separate staged Parakeet fixture. For the optional scheduler rehearsal, set `hermes_source` to the absolute path of an installed Hermes source checkout and `hermes_python` to its virtual environment's Python executable. The job JSON uses a synthetic Matrix room for this fixture.

```sh
python3 -B -m unittest discover -s tools/model_monitor -v
: "${hermes_source:?Set the absolute Hermes source path}"
: "${hermes_python:?Set the absolute Hermes Python path}"
mkdir -p "$PWD/build"
profile=$(mktemp -d "$PWD/build/ramblr-hermes-fixture.XXXXXX")
env -i HOME="$profile" HERMES_HOME="$profile" PATH=/usr/bin:/bin \
  PYTHONDONTWRITEBYTECODE=1 PYTHONPATH="$hermes_source" \
  "$hermes_python" -B tools/model_monitor/validate_hermes.py
```

The validator stages the script below the disposable profile's `scripts/` directory, runs it through Hermes' installed `no_agent` path, and captures the normal and failure renders at the send boundary. It uses the installed Matrix room-target parser with an adapter fixture. For the checked-out catalog, grouped synthetic Hugging Face trees cover ONNX and GGUF LFS metadata, plain token blobs, healthy silence and confirmed file absence. The rehearsal also checks a GitHub metadata mismatch, two attempts on a persistent HTTP 503, and the Sunday selection of LFM2.5 for a full-body canary that hashes synthetic bytes. The catalog-read failure exercises the staged production entry point in the empty profile.

The validator blocks cron mutations and live adapter use. The synthetic script fails on audited Python socket and process-launch operations. That guard is in-process and covers calls reported by Python's audit hooks. OS-level network isolation requires an external sandbox.

## Public verification from reviewed commits

Run from a checkout at the reviewed monitor commit. The public baseline below pins the shipped v1.0.60 Android catalog, which has two moving Hugging Face URLs. Record that full Git commit and the full reviewed monitor commit that supplied the staged fixture. Change the public baseline explicitly when the shipped build changes. Inspect both inputs before probing. The shell commands below require Git and Python 3.9 or newer.

```sh
shipped_commit=c14b50f36fe04b377986cf4582c19981dd8551a9
monitor_commit=$(git rev-parse HEAD)
shipped_path=app/src/main/kotlin/com/trevornk/ramblr/ModelDownloader.kt
staged_path=tools/model_monitor/fixtures/parakeet-v3.kt
mkdir -p "$PWD/build"
inputs=$(mktemp -d "$PWD/build/ramblr-model-inputs.XXXXXX")
git show "$shipped_commit:$shipped_path" > "$inputs/shipped.kt" &&
git show "$monitor_commit:$staged_path" > "$inputs/staged.kt" &&
test "$(git hash-object "$inputs/shipped.kt")" = "$(git rev-parse "$shipped_commit:$shipped_path")" &&
test "$(git hash-object "$inputs/staged.kt")" = "$(git rev-parse "$monitor_commit:$staged_path")"
```

Proceed after those commands succeed. Invoke the shipped and staged catalogs separately so their provenance and verdicts remain explicit.

```sh
env -i PATH=/usr/bin:/bin /usr/bin/python3 -B tools/model_monitor/monitor.py \
  --catalog "$inputs/shipped.kt" --report --canary silero-vad
env -i PATH=/usr/bin:/bin /usr/bin/python3 -B tools/model_monitor/monitor.py \
  --catalog "$inputs/staged.kt" --report --staged --canary parakeet-v3-staged/joiner.int8.onnx
```

### Phase 1 development observations

Anonymous probes on December 17, 2026 Chicago time found 8 of 8 shipped sources and 4 of 4 staged sources matching metadata on the first attempt. These were development observations. Repeat them from the reviewed commit to establish exact-tip evidence.

| Shipped source | Verdict | Observed bytes | GitHub update time UTC or HF revision prefix |
| --- | --- | ---: | --- |
| Parakeet Unified 0.6B | OK | 501,350,460 | 2026-04-27 07:49:02 |
| Parakeet 0.6B v3 | OK | 488,251,891 | 2026-12-14 03:57:53 |
| Parakeet 110M | OK | 104,337,827 | 2025-07-08 12:35:44 |
| Canary 180M Flash | OK | 153,692,328 | 2025-07-07 08:05:04 |
| Streaming Kroko EN | OK | 57,267,600 | 2025-08-16 13:03:26 |
| Mumble Cleanup | OK | 352,154,912 | `8df53d19ed25` |
| LFM2.5 350M | OK | 219,309,792 | `657e078c9408` |
| Silero VAD | OK | 643,854 | 2025-07-11 07:04:32 |

The staged Parakeet v3 source at HF revision `47ae16ffe8296c615b38407145d645adf5f9e8c0` matched for encoder (653,312,901 bytes), decoder (11,845,274), joiner (6,355,277), and tokens (93,939). The ONNX pins were obtained from the immutable tree. The tokens pin was verified by hashing the resolved file. The staging fixture has no Android consumer.

| Full-stream canary | Verdict | Bytes hashed | SHA-256 |
| --- | --- | ---: | --- |
| Shipped Silero VAD | OK | 643,854 | `9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6` |
| Staged tokens | OK | 93,939 | `d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d` |
| Staged joiner | OK | 6,355,277 | `cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98` |

The first joiner attempt was correctly reported as unknown because its redirect hostname was outside the allowlist. An anonymous HEAD confirmed the hostname, the regression fixture reproduced the failure, and the stream matched after adding the exact hostname.

## Later activation and rollback

Use this procedure only after deployment approval. Select the existing profile and gateway serving the Matrix room. Verify its configured Matrix route, diagnostic notification policy and script timeout in that profile. The monitor itself needs no credentials, login shell, or `.env`. Set `profile_home` and `operator_home` to their approved absolute paths. Use the verified shipped input and reviewed monitor commit from the preceding commands. Use a new dedicated script directory for initial deployment.

```sh
script_root="$profile_home/scripts/ramblr-model-monitor"
snapshot_root="$script_root/inputs/$shipped_commit"
mkdir -p "$snapshot_root/$(dirname "$shipped_path")"
git show "$monitor_commit:tools/model_monitor/monitor.py" > "$script_root/monitor.py" &&
git show "$monitor_commit:tools/model_monitor/catalog.py" > "$script_root/catalog.py" &&
cp "$inputs/shipped.kt" "$snapshot_root/$shipped_path" &&
test "$(git hash-object "$snapshot_root/$shipped_path")" = "$(git rev-parse "$shipped_commit:$shipped_path")"
```

After installation succeeds, inspect the installed monitor and the local probe output. Create the job paused, then review its job ID, working directory, next occurrence, and both delivery lanes before resuming it. The scheduled workdir points to the verified snapshot. When a new app catalog ships, stage and verify its own commit-addressed snapshot and use `hermes cron edit JOB_ID --workdir NEW_SNAPSHOT_ROOT` while the job is paused. Resume only after checking the reviewed catalog selection.

```sh
: "${hermes_bin:?Set the absolute Hermes executable path}"
: "${room:?Set the approved Matrix delivery target}"
hermes_profile() {
  env -i HOME="$operator_home" HERMES_HOME="$profile_home" PATH=/usr/bin:/bin "$hermes_bin" "$@"
}
hermes_profile cron create '17 3 * * *' --timezone America/Chicago --grace-minutes 15 \
  --name 'Ramblr model source monitor' --no-agent --paused --no-wrap-response \
  --script ramblr-model-monitor/monitor.py --interpreter /usr/bin/python3 \
  --workdir "$snapshot_root" --deliver "$room" --failure-deliver "$room"
hermes_profile cron list --all
# Set job_id to the ID returned by create.
hermes_profile cron resume "$job_id"
hermes_profile cron list --all
```

Rollback is `hermes_profile cron pause "$job_id"` followed by `hermes_profile cron list --all` to confirm the paused state. Check separately for an already-running occurrence. For a catalog rollback, pause, edit the workdir back to the prior reviewed snapshot and verify it before any approved resume. Phase 1 uses the disposable validator only.
