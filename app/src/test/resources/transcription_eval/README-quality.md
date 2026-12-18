# Offline dictation quality replay (#425)

The replay checks saved raw and final text across 15 synthetic dictation cases.
`quality-v1.json` contains the references and accepted finals.
`quality-v1.sha256` pins the exact UTF-8 file bytes.
`replay-good-v1.json` contains two complete synthetic routes.

Run from the repository root with the local Gradle dependencies already available.

```sh
./gradlew --offline :app:runEvalHarness \
  --args="--offline-quality --observations '$PWD/app/src/test/resources/transcription_eval/replay-good-v1.json' --routes synthetic-a,synthetic-b"

./gradlew --offline :app:testGithubDebugUnitTest \
  --tests 'com.trevornk.ramblr.tools.DictationQualityReplayTest'
./gradlew --offline :app:testStorefrontDebugUnitTest \
  --tests 'com.trevornk.ramblr.tools.DictationQualityReplayTest'
```

The harness takes `--offline-quality --observations <file> --routes <route[,route...]>`
in that order. Use an absolute path or resolve relative paths from `app/`. Route
names are case-sensitive and use ASCII letters, digits, dots, underscores, slashes,
and hyphens, starting with a letter or digit. The CLI uses the GitHub host test
classpath. It dispatches before provider and credential handling, and writes the
report to stdout. The Java process exits with status 0 for pass, 1 for a quality
failure, or 2 for an input error. Gradle reports either nonzero exit as task failure.

## Observation format

Provide one row per case per declared route. The following illustrates a single row
from the bundled example. A replay file needs the complete matrix.

```json
{
  "version": 1,
  "fixtureSha256": "FIXTURE_SHA256_FROM_QUALITY_V1_SHA256",
  "observations": [
    {
      "route": "synthetic-a",
      "id": "correction",
      "raw": "Meet at four no wait four thirty by the west door",
      "final": "Meet at 4:30 by the west door.",
      "editSeconds": null
    }
  ]
}
```

Use strings or explicit JSON `null` for `raw` and `final`. Use `null` for a missing
stage and `""` for a stage that returned empty text. A missing raw stage on a
speech case scores as a deletion. A missing final on a speech case is critical.
Any nonempty raw or final on the silence case is critical. Every row must have
`editSeconds`. Time the manual correction session from the reviewer’s first edit
of the final until they finish the corrections needed to accept it. Use 0 when
the reviewer confirms no edits were needed and `null` when timing
was unavailable or no review was performed. The report sums measured values per route
in fixture order and gives their count. Decode and provider latencies are captured separately.

The gate requires all final texts to be usable and every case to be free of critical
changes. A speech final must exactly match an accepted string. When no critical
check fires, a final that differs from an accepted string only in trailing full
stops or ellipses is reported as `format-only`. Other unaccepted finals without
critical changes are reported as `unapproved-wording`. Both diagnostics fail
usability. Required matches preserve case and punctuation. Whole hours such as
`2:00 PM` and `2 PM` match the same required phrase. Forbidden matches ignore case.
Raw WER and CER use the normalized micro-averages from `TranscriptionMetrics` over
the 14 speech cases.
The golden example yields 15 usable cases per route, zero critical changes and
zero timed edits. Route `synthetic-a` has zero raw edits. Route `synthetic-b` has
one raw word edit out of 132 and one raw character edit out of 681.

## Mapping saved capture artifacts

Prepare observation files locally from already captured artifacts. Use a stable
case-ID mapping for inputs and a route name for each pipeline configuration.
Replay diagnostics include case IDs, route names, reason codes and metrics.
The source artifacts and observation JSON contain plaintext transcripts.

- **EvalHarness Markdown.** Map each sample filename under `##` to a case ID.
  Copy the fenced text under **Before (raw transcript)** to `raw` and the fenced
  text under the chosen persona/prompt and **After — provider/model** to `final`.
  Use one route per provider, model and prompt combination, such as
  `openai/gpt-5.4-nano/DEV_PROMPT`. Leave failed stages as null. Keep the latency
  values in the source artifact.
- **AsrDecodeBenchmark `bench_results.json`.** Pick a run index consistently
  (for example `run: 0`). For each `models[].model`, map
  `decodes[].wav` to the fixture ID and use `decodes[].text` as `raw`.
  Use the final from the same case and pipeline when cleanup was separately
  captured. For an explicit decode-only route, use the same output as `final`.
  Use a separate route per configuration, including model and thread count.
  `audioMs`, `decodeMs` and `rtf` stay in the benchmark artifact.

Use explicit mappings for filenames, since a capture can contain multiple attempts
or skip inputs. Keep rows with missing stage outputs when the attempt was captured.
Coverage errors identify cases for which the replay has no observation row.

## Seed mapping

| Candidate seed | Replay ID |
|---|---|
| dq-01-correction | correction |
| dq-02-uncertainty | uncertainty |
| dq-03-negation | negation |
| dq-05-amount | amount |
| dq-06-partial-omission | partial-omission |
| dq-07-units | units |
| dq-08-identity | identity |
| dq-14-question | question |
| dq-15-literal-instruction | literal-instruction |
| dq-20-list | list |
| dq-22-literal-newline | literal-newline |
| dq-27-silence | silence |
| dq-28-noise | noise |
| dq-29-mixed | mixed |
| dq-36-long-pause | long-pause |

The synthetic replay verifies the scorer, coverage, and reporting. Real audio,
microphone and device behavior, and provider quality and latency still require
separate capture evidence.
