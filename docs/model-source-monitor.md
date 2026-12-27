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

## Release-owner catalog freshness gate

Run this handoff when the GitHub release first publishes its GitHub-flavor APK and repeat it when F-Droid actually publishes its build. At each checkpoint, record both channels in the release handoff. For each channel record the publication evidence, version name and version code, source tag if applicable, full peeled source commit, catalog blob ID, and coverage disposition. Record the reviewed monitor commit and scheduler job ID, workdir and observed file blob used for the decision. This repository is public, so keep deployment details, including the job ID and absolute workdir, in a private handoff.

- On GitHub, use the published release and its APK, and verify the exact release tag against the source recorded for the published artifact.
- On F-Droid, use the published repository index or the official package page and its downloadable APK to establish the published version and version code. Match that build to its source revision using F-Droid build metadata or provenance. At the GitHub checkpoint, use the version F-Droid is already serving. Evidence of publication takes precedence over repository `CurrentVersion` metadata or a suggested version label alone. Track pending builds separately until publication. If the published version cannot be tied to a source revision, record the unresolved coverage and leave the handoff open.
- Verify any authoritative tag with `git rev-parse --verify "refs/tags/${release_tag}^{commit}"` and compare the result with the publication's source evidence. Use the full source commit directly when the published build names a commit. Branch tips, dates and inferred tags are never release inputs.

### Tie the GitHub APK to its source

Release APKs embed no commit (`vcsInfo.include = false`), and a tag alone does not show what was built.

- Direct cut: `scripts/cut-release.sh` records neither the build commit nor the APK digest, and it tags `HEAD` after building. Use a clean checkout that nothing else changes during the run. Before running the script, save `git rev-parse HEAD` as `source_sha`. After it succeeds, confirm that `HEAD` and `refs/tags/${release_tag}^{commit}` both equal `source_sha`. Record `source_sha` and the output of `shasum -a 256 "app/build/outputs/apk/github/release/Ramblr-${version_name}-github-release.apk"` before another build replaces the file.
- CI artifact: keep `verification.txt` from `scripts/prepare-release-from-ci-artifact.sh`. Its `source_sha` must equal the peeled tag commit, and its GitHub APK line gives the expected digest.

For both paths, download the published asset into a new directory and hash it.

```sh
download=$(mktemp -d) &&
gh release download "$release_tag" --repo trevornk/ramblr \
  --pattern "Ramblr-${version_name}-github-release.apk" --dir "$download" &&
shasum -a 256 "$download/Ramblr-${version_name}-github-release.apk"
```

The digest must equal the recorded one. If it differs, or the build-time evidence was not captured, record the source as unresolved and leave the handoff open.

### Check the catalog

Run the following from the Ramblr Git checkout. `catalog_blob` resolves the catalog for a full source commit. `check_catalog` checks a snapshot against the recorded shipping blob. For the live check, set `job_workdir` to the absolute workdir read from the exact job in the deployed Hermes profile. Read it from the scheduler even if a newer snapshot directory is already present. Confirm that the configured script still resolves its catalog relative to that workdir. The check reads raw file bytes and leaves Git and Hermes state untouched.

```sh
catalog_path=app/src/main/kotlin/com/trevornk/ramblr/ModelDownloader.kt

catalog_blob() (
  commit=${1-}
  peeled=$(git --no-replace-objects rev-parse --verify --end-of-options "$commit^{commit}") || exit 1
  if [ "$commit" != "$peeled" ]; then
    printf 'Use the full peeled source commit: %s\n' "$peeled" >&2
    exit 1
  fi
  blob=$(git --no-replace-objects rev-parse --verify "${commit}:$catalog_path") || exit 1
  [ "$(git --no-replace-objects cat-file -t "$blob")" = blob ] || exit 1
  printf '%s\n' "$blob"
)

check_catalog() (
  [ "$#" -eq 3 ] || { printf 'Usage: check_catalog COMMIT BLOB WORKDIR\n' >&2; exit 2; }
  commit=$1 expected=$2 workdir=$3
  recorded=$(catalog_blob "$commit") || exit 1
  if [ "$recorded" != "$expected" ]; then
    printf 'Catalog record mismatch for %s: Git has %s, record has %s\n' \
      "$commit" "$recorded" "$expected" >&2
    exit 1
  fi
  case "$workdir" in
    /*) ;;
    *) printf 'An absolute scheduler workdir is required\n' >&2; exit 1 ;;
  esac
  file="$workdir/$catalog_path"
  if [ ! -f "$file" ] || [ ! -r "$file" ]; then
    printf 'Catalog snapshot missing or unreadable: %s\n' "$file" >&2
    exit 1
  fi
  actual=$(git hash-object --no-filters -- "$file") || exit 1
  if [ "$actual" != "$expected" ]; then
    printf 'Stale or wrong catalog at %s: found %s, expected %s (%s)\n' \
      "$file" "$actual" "$expected" "$commit" >&2
    exit 1
  fi
  printf 'Catalog verified at %s: %s (%s)\n' "$file" "$actual" "$commit"
)

# Set shipped_commit and shipped_blob from one channel's verified release record.
check_catalog "$shipped_commit" "$shipped_blob" "$job_workdir"
```

Run the check for each distinct shipping blob. If both channels have the same blob, record that verified snapshot as covering both, even when the tags and commits differ. A match needs no workdir update. Record the next natural occurrence and its outcome as described below, including when reusing a snapshot. A missing file, unreadable file, or wrong blob fails the gate for that channel. A snapshot directory name alone carries no coverage evidence.

When the channels differ, explicitly disposition both catalogs. Keep coverage for any still-supported shipped catalog and identify the verified job serving it. If the existing job covers one blob, leave it on that blob while arranging separately approved coverage with the same monitor for any other supported blob. Report any uncovered supported channel, version and blob, who owns the follow-up, and the interim verification plan. A manual `--report` probe is point-in-time evidence only. Keep the gate open for uncovered supported catalogs. Retiring coverage requires a release-owner decision recorded with the affected version and support status.

Only the latest release gets fixes under [SECURITY.md](../SECURITY.md). Older versions may remain downloadable without separate scheduled coverage unless the support policy changes. If users on an older version are affected, offer an upgrade through the same distribution channel.

### December 25, 2026 example (Chicago time)

| Channel status | Version (code) | Source tag | Peeled source commit | Catalog blob |
| --- | --- | --- | --- | --- |
| GitHub shipped | 1.2.2 (70) | `v1.2.2` | `69eb462ace59dfc01712b8184d49265677cb7785` | `5d166e1cebfd65c7982c04bd19f1d7866dde8678` |
| F-Droid published | 1.1.1 (65) | `v1.1.1` | `4054bc185a109147ffc3f0c23a5967431cb36f57` | `5d166e1cebfd65c7982c04bd19f1d7866dde8678` |

The official F-Droid package page explicitly listed Version 1.1.1 (65), and the linked download returned HTTP 200 with the APK. The official `fdroiddata` master metadata pins commit `4054bc185a109147ffc3f0c23a5967431cb36f57` in the build entry for `versionCode: 65`. This publication evidence takes precedence over `CurrentVersion: 1.2.2` or a suggested version label. [F-Droid package page](https://f-droid.org/packages/com.trevornk.ramblr/), [version 65 APK](https://f-droid.org/repo/com.trevornk.ramblr_65.apk), [fdroiddata build metadata](https://gitlab.com/fdroid/fdroiddata/-/blob/master/metadata/com.trevornk.ramblr.yml).

Any verified snapshot with the shared catalog blob covers both published builds. F-Droid also listed v1.0.60 and v1.0.59 as older versions. The archived v1.0.60 catalog at `c14b50f36fe04b377986cf4582c19981dd8551a9` has blob `9448e08982e43c147c1d99a79869236b9be2bd47`. A metadata mismatch for an older pin establishes a discrepancy with the upstream metadata. Establishing new archive byte evidence requires a full download and hash.

### Stage and validate a candidate snapshot

When a snapshot change or additional coverage is needed, stage the intended catalog and reviewed monitor in a scratch directory outside the live profile. Set `shipped_commit` and `shipped_blob` from the release record and `monitor_commit` to the full reviewed monitor commit. Run the commands with Git and Python 3.9 or newer. The `&&` chain stops on a failed extraction, blob check or probe.

```sh
stage=$(mktemp -d "${TMPDIR:-/tmp}/ramblr-model-monitor.XXXXXX") &&
snapshot_root="$stage/inputs/$shipped_commit" &&
mkdir -p "$snapshot_root/$(dirname "$catalog_path")" &&
git --no-replace-objects cat-file blob "${shipped_commit}:$catalog_path" > "$snapshot_root/$catalog_path" &&
git --no-replace-objects cat-file blob "${monitor_commit}:tools/model_monitor/monitor.py" > "$stage/monitor.py" &&
git --no-replace-objects cat-file blob "${monitor_commit}:tools/model_monitor/catalog.py" > "$stage/catalog.py" &&
check_catalog "$shipped_commit" "$shipped_blob" "$snapshot_root" &&
env -i PATH=/usr/bin:/bin /usr/bin/python3 -B "$stage/monitor.py" \
  --catalog "$snapshot_root/$catalog_path" --report --canary silero-vad
```

Review the existing offline checks and capture the manual probe verdicts. Use an explicit canary selector from the candidate catalog if Silero VAD is absent. The staged Parakeet fixture under `tools/model_monitor/fixtures/parakeet-v3.kt` can be extracted from the reviewed monitor commit and probed separately with `--report --staged --canary parakeet-v3-staged/joiner.int8.onnx`.

Only after the candidate checks pass, request scoped live-update approval. Include the channel dispositions and any coverage gap, profile and job ID, actual workdir and blob, candidate commit and blob, staging results, proposed workdir and next occurrence, and the rollback snapshot.

### Historical Phase 1 development observations

Anonymous probes on December 17, 2026 Chicago time found 8 of 8 sources in the then-shipped v1.0.60 catalog and 4 of 4 staged sources matching metadata on the first attempt. These observations describe the archived Phase 1 inputs.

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

## Approved scheduler activation and rollback

Use these steps only within the approved live scope. Select the existing profile and gateway serving the Matrix room. Verify the configured Matrix route, diagnostic notification policy and effective script timeout. The monitor itself needs no credentials, login shell, or `.env`. Set `profile_home` and `operator_home` to their approved absolute paths.

```sh
: "${hermes_bin:?Set the absolute Hermes executable path}"
hermes_profile() {
  env -i HOME="$operator_home" HERMES_HOME="$profile_home" PATH=/usr/bin:/bin "$hermes_bin" "$@"
}
```

`monitor.py` imports the `catalog.py` beside it, and changing a job's workdir updates neither. Staging results apply to the live job only if both deployed files match the reviewed commit. Define this check in the Git checkout.

```sh
check_monitor() (
  commit=$1 dir=$2
  for name in monitor.py catalog.py; do
    expected=$(git --no-replace-objects rev-parse --verify "${commit}:tools/model_monitor/$name") || exit 1
    actual=$(git hash-object --no-filters -- "$dir/$name") || exit 1
    if [ "$actual" != "$expected" ]; then
      printf 'Deployed %s differs from %s\n' "$name" "$commit" >&2
      exit 1
    fi
  done
)
```

Before every resume, including after a rollback, set `script_root` to the directory of the job's configured script. `check_monitor "$monitor_commit" "$script_root"` must pass. If it fails, leave the job paused, install the reviewed pair under approval, and run the check again.

For an existing job, install the validated catalog at a new commit-addressed snapshot path under the dedicated script directory and recheck the installed bytes with `check_catalog`. Keep the previous snapshot intact. Confirm the approved job's current workdir and schedule again. Pause the job, check for an in-flight occurrence, and use `hermes_profile cron edit "$job_id" --workdir "$new_snapshot_root"` after any in-flight occurrence finishes. Re-read the job, check the actual configured workdir with `check_catalog` and the deployed code with `check_monitor`, then resume only if both pass. Confirm the next occurrence and preserve the existing script, interpreter, `no_agent` mode, Matrix delivery and failure routes, response formatting, cadence, time zone, grace window and timeout.

For initial deployment only, use a new dedicated script directory and the verified scratch files from staging.

```sh
script_root="$profile_home/scripts/ramblr-model-monitor"
new_snapshot_root="$script_root/inputs/$shipped_commit"
mkdir "$script_root" &&
mkdir -p "$new_snapshot_root/$(dirname "$catalog_path")" &&
cp "$stage/monitor.py" "$stage/catalog.py" "$script_root/" &&
cp "$snapshot_root/$catalog_path" "$new_snapshot_root/$catalog_path" &&
check_catalog "$shipped_commit" "$shipped_blob" "$new_snapshot_root" &&
check_monitor "$monitor_commit" "$script_root"
```

After installation succeeds, inspect the installed monitor and the local probe output. Create the job paused, then review its job ID, workdir, next occurrence and both delivery lanes before resuming it.

```sh
: "${room:?Set the approved Matrix delivery target}"
hermes_profile cron create '17 3 * * *' --timezone America/Chicago --grace-minutes 15 \
  --name 'Ramblr model source monitor' --no-agent --paused --no-wrap-response \
  --script ramblr-model-monitor/monitor.py --interpreter /usr/bin/python3 \
  --workdir "$new_snapshot_root" --deliver "$room" --failure-deliver "$room"
hermes_profile cron list --all
```

After reviewing the paused job, set `job_id` and resume it.

```sh
check_monitor "$monitor_commit" "$script_root" &&
hermes_profile cron resume "$job_id"
hermes_profile cron list --all
```

Verify the next natural occurrence from the scheduler's execution record. Record the job ID, scheduled time and actual outcome, recheck the configured workdir and blob, and confirm that the next occurrence follows the existing cadence. A healthy run is silent, so use the scheduler's completed-run evidence to verify it. If the run emitted a diagnostic, check delivery through the configured lane and record any failure. Keep verification pending if the occurrence was missed or its outcome is unavailable.

Rollback is `hermes_profile cron pause "$job_id"` followed by `hermes_profile cron list --all` to confirm the paused state. Check separately for an already-running occurrence. For a catalog rollback, pause, edit the workdir back to the prior reviewed snapshot and verify it with `check_catalog`. A workdir change leaves the deployed scripts in place, so `check_monitor` must also pass before any approved resume. Set `monitor_commit` to the reviewed commit for those scripts. If the rollback also restores an earlier monitor pair, use the commit being rolled back to. Update the recorded channel coverage after rollback.
