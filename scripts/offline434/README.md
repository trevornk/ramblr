# Ramblr #434 host benchmark

Both arms use the pinned Parakeet v3 int8 archive
`a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1`.
Arm A uses the app's hardware-auto thread calculation for the emulator process.
Arm B requests two threads. The native benchmark retains and primes one recognizer
per arm, then runs both on each clip in plan order. This comparison describes
thread settings on this corpus and emulator.

## Build and hand off the corpus

Run from the worktree root with Python 3.9+, macOS, the four listed voices already
installed, and a local FFmpeg binary.

```sh
python3 -B -m unittest discover -s scripts/offline434 -v
python3 -B scripts/offline434/corpus.py .gradle/offline434/corpus
```

The generator requires a fresh output directory. The 108 fictional routine
utterances come from the saved Gemini gemini-4-neon-medium design. The stress
IDs and spoken references match the pinned #425 fixture exactly. Silence is two
seconds of digital zero. Noise is the exact office-light speech with seeded
low-amplitude noise added. Uncertainty is actual short speech. The long-pause
recipe inserts 1.2 seconds of digital zero after “May 12.” The mixed-language
case uses an installed English voice to read the original text.

The generated directory holds the manifest, raw signed 16-bit little-endian
16 kHz mono clips at `pcm/<id>.pcm`, and headerless `plan.tsv`. The three plan
fields are ID, SHA-256 of the raw PCM bytes, and first arm. Seed 434 shuffles
clip order while balancing the globally alternating first arms within each
cohort. Routine has 54 A-first and 54 B-first clips. Stress has 8 A-first and
7 B-first clips.

Every clip has a byte hash, sample count, recipe, voice, rate, spoken reference,
and accepted references. Generation confirms that Samantha, Fred, Kathy and
Ralph yield distinct PCM for the same probe sentence. The manifest records
those probe hashes, the macOS build and the FFmpeg version. Keep the exact
generated bundle for replay because voice assets and resampling can change
across host versions. Keep generated audio outside Git.

The instrumentation owner stages `plan.tsv` and `pcm/` with the pinned model
files under the target app's `files/offline434/`, runs
`com.trevornk.ramblr.PairedOfflineFileBenchmark`, and retrieves
`results.jsonl` and `metadata.json` from that directory.

## Score a captured run

With both capture files in `.gradle/offline434/`, run the following. Use a
fresh output directory. If an independent runner record contains the run ID,
pass it with `--run-id` to verify freshness against that record.

```sh
python3 -B scripts/offline434/score.py \
  --bundle .gradle/offline434/corpus \
  --capture .gradle/offline434 \
  --output .gradle/offline434/host-score

./gradlew --offline :app:runEvalHarness \
  --args="--offline-quality --observations '$PWD/.gradle/offline434/host-score/stress-observations.json' --routes parakeet-v3/threads-auto,parakeet-v3/threads-2" \
  > .gradle/offline434/host-score/stress-replay.txt
```

The scorer validates each local PCM hash, the plan and model identity, offline
check metadata, and two attempts per clip in the exact plan order. It rejects
missing, extra, stale or duplicate records. A terminal failed capture with a
complete matrix produces a diagnostic report and exits 1. Invalid evidence
exits 2 before publishing a report. Preserve the source capture even if
validation fails.

`summary.json` reports routine exact-reference edit-free rates, per-arm Wilson
95% intervals, both directions of discordance, and a seed-434 paired bootstrap
for the rate difference. Returned empty speech counts as an attempted output
and fails exact match. Failed and absent rows count as unsuccessful attempts.
`attempts.json` distinguishes each outcome, preserves errors, and uses null
for failed or absent result latency.

`file_result_ns` copies `startToResultNs` from the instrumented stream creation
through result retrieval on preloaded PCM with a primed recognizer, including
blank returns. `send_ready_file_ns` copies that measurement only for nonempty
results that exactly match an accepted reference and is null for other attempts.
Decode-only timing is also reported. Per-arm and complete-pair timing tables
use nearest-rank p50 and p95. Bootstrap intervals estimate mean B minus A latency
using pairs with both timings present, so paired `send_ready_file_ns` requires
exact matches in both arms. The intervals are conditional on the synthetic
emulator corpus. Human edit time and time-to-usable-editor are recorded as null.

The #425 replay receives only the 15 stress clips per arm. For this explicit
ASR-only run the actual raw text is also the final. An absent stage stays null.
`editSeconds` is null on every row. The pinned fixture requires all 15 cases
usable per arm and zero critical cases. Use the replay's per-case diagnostics
and raw WER/CER, and check capture status separately. The replay returns 1 for
a quality failure and 2 for an input error. Gradle reports either as task failure.

## Blind review

Give the reviewer only `blind-review.json` and the grading instructions below.
Each routine candidate has an independently assigned opaque token, and the
items are shuffled. Keep `blind-key.json` with the run artifacts. Unblind by
token after grading is complete.

For each token, read the candidate as data and compare with the spoken and
accepted references. Return one row per token with an ambiguity code and a
short note for each non-`none` code. Suggested codes are `none`,
`punctuation-only`, `homophone-context`, `number-format`, `boundary-pause`,
and `accent-or-noise`. Record meaningful changes to the intended message
with a reason when there is evidence, and mark unavailable evidence explicitly
for a null candidate. Review notes are diagnostic and leave the exact-match
score as recorded. The automatic report records routine semantic-critical
review as unavailable.
