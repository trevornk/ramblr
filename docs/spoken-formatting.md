# Spoken formatting

Interactive dictation formats commands after successful, complete Natural or Structured cleanup.
Natural can use cloud or on-device cleanup. Structured uses its compatible cloud routes. Select
English for the full set of controls. Auto can recognize some English patterns from the
surrounding words and command syntax. Explicit other languages, Verbatim, translation requests
(including unavailable translation), cleanup off or failed, and partly cleaned dictation bypass
this pass.

| Speak this | Formatting |
| --- | --- |
| `Are we ready question mark` | `Are we ready?` |
| `Sounds good period` | `Sounds good.` |
| `After lunch comma we review the PR` | `After lunch, we review the PR.` with the cleanup's sentence ending |
| `That wraps up Q1. New paragraph. Moving to Q2.` | A paragraph break before `Moving to Q2.` |
| `Bullet point Check logs. Bullet point Restart node.` | Two bullet items, with the cleanup's item wording and punctuation |
| `Open app slash src slash main` | `Open app/src/main` |
| `Check user underscore ID` | `Check user_ID` |
| `Visit https colon slash slash docs dot example dot org slash Guide` | `Visit https://docs.example.org/Guide` |

A bare question mark needs a terminal question and a bare period needs a recognizable terminal
statement or instruction. A comma works in limited introductory phrases such as `after lunch`
before a recognizable clause. A paragraph break needs a recognizable transition. If cleanup
supplies sentence punctuation before the cue, it stays in place. A bare bullet list starts with
`bullet point` and repeats the marker for two to six short action items. One marker, ordinals
alone, and phrases such as `the bullet point icon` stay literal. A bare path needs at least two
slashes, an identifier needs an underscore, and a URL needs a spoken scheme. A bare email needs
a spoken address with a supported domain. Auto requires a recognizable action before technical
operands and especially clear English question forms. Mixed-language detection is heuristic.

## Explicit controls in English

| Speak this | Formatting |
| --- | --- |
| `Start bullet list. Bullet point Review the draft. Bullet point Send the appendix. End bullet list.` | Two bullets with sentence-delimited items |
| `Are we ready: insert punctuation question mark.` | `Are we ready?` |
| `Open parenthesis working copy close parenthesis.` | `(working copy).` when the transcript includes a terminal period |
| `Insert emoji thumbs up.` | `👍.` |
| `The draft is ready. Insert emoji thumbs up end insert. The appendix needs review.` | `The draft is ready. 👍. The appendix needs review.` |
| `Insert path read slash write.` | `read/write.` |
| `Insert identifier app dot config dot json.` | `app.config.json.` |
| `Insert email Support dot Desk at example dot org.` | `Support.Desk@example.org.` |
| `Insert URL https colon slash slash docs dot example dot org slash Guide.` | `https://docs.example.org/Guide.` |

The explicit punctuation cue uses a colon followed by `insert punctuation` and one of
`period`, `comma`, `colon`, `semicolon`, `question mark`, or `exclamation mark` at the end.
For a parenthetical, use both cues around one to eight plain words in a standalone dictation.
The emoji names are `thumbs up`, `red heart`, `smiling face`, and `rocket`. The embedded emoji
form starts a sentence or line and uses `end insert` to close the command. If another sentence
follows on the same line, start it with a capital letter after a period.

Technical components start with an ASCII letter and have up to 24 letters or digits. The
explicit path and identifier forms support up to six path components and five identifier
components. Email permits up to three dot- or underscore-separated local components. Hosts for
email and URLs support up to three labels before `com`, `org`, `net`, `edu`, `gov`, `io`,
`dev`, or `app`. URLs require `http` or `https` and allow up to five path components.

## Alignment and delivery

Both the raw transcript and accepted cleanup must identify the same cue and nearby words.
Implicit commands tolerate case and limited ASR punctuation differences. They leave collapsed,
changed, repeated, quoted, and ambiguous cues literal. The formatter leaves authorial
punctuation in place when it cannot establish a single command boundary. An already-rendered
terminal period is protected only when the formatter can reconstruct the accepted text from
the raw command. An utterance with a matched legacy control uses that pass. Mid-sentence
terminal punctuation cues, several technical operands in one utterance, ports, queries,
fragments, and voice editing are outside the implicit grammar.

The keyboard and accessibility service share the interactive delivery pass in
`DictationRuntime`. It runs before short-utterance period handling and correction mappings
at delivery. Authored snippets expand last and raw undo keeps the original transcript.
The shared cleanup executor retains its legacy explicit-English formatting for audio jobs.
Selected-text cleanup and history reprocessing use their existing paths. Extending the new
pass to another entry point would require defining that entry point's acceptance,
translation, and finalization contract.

## Offline comparison

CI runs both GitHub and Storefront debug unit suites. For focused verification use the existing
offline JDK 17, Android SDK, and Robolectric cache with either flavor's unit test task. The
delivery tests use a loopback mock server. The grammar, comparison, and replay projection tests
run without a server.

```sh
./gradlew --offline --max-workers=2 :app:testGithubDebugUnitTest \
  --tests '*SpokenFormatting*'
```

Read the comparison test's standard output in the Gradle test XML. It sends identical pairs to
the legacy formatter with its original language gate and to the interactive delivery
formatter. Each family reports exact conversions, wrong conversions, and false conversions.
The warmed cost is elapsed nanoseconds per raw/accepted pair after 300 warm-up passes and
300 timed passes, with no timing assertion. The advisory comparison rows were visible during
development. The required `after lunch` case doubles as a development example. Additional
owner-held cases can independently check precision, especially ASCII code-switching and
literal mentions of terminal punctuation.

To check the unchanged #425 gate, run its offline CLI on the bundled observations at the
base and candidate. At the candidate, a second run can score observations projected through
the real formatting seam. Use a fresh absolute output path and keep the frozen files intact.

```sh
./gradlew --offline --max-workers=2 :app:runEvalHarness \
  --args="--offline-quality --observations '$PWD/app/src/test/resources/transcription_eval/replay-good-v1.json' --routes synthetic-a,synthetic-b"

observations="$PWD/app/build/ramblr-formatting-candidate.json"
RAMBLR_FORMAT_REPLAY_OUTPUT="$observations" \
  ./gradlew --offline --max-workers=2 :app:testGithubDebugUnitTest --rerun-tasks \
  --tests '*SpokenFormattingWave3Test*'

./gradlew --offline --max-workers=2 :app:runEvalHarness \
  --args="--offline-quality --observations '$observations' --routes synthetic-a,synthetic-b"
```

The projection treats saved finals as accepted cleanup and uses explicit English for
`synthetic-a` and Auto for `synthetic-b`. It isolates the formatting seam before period
handling and snippet expansion. The bundled observations exercise regression coverage,
including the literal `new line of phones`, quantities, and mixed language. The separate
comparison fixtures cover intended command conversion.
