# Vocabulary transfer

In **Behavior → Words and snippets**, choose **Import & export vocabulary**. Export writes a JSON file through Android’s document picker. Import shows additions, duplicate counts and competing replacements before you choose **Apply import**. **Cancel** leaves both stores untouched. The file contains personal vocabulary and confirmed corrections, including any app package scopes, so treat it as personal data.

## Ramblr JSON v1

```json
{
  "version": 1,
  "terms": ["FastHTML", "São Paulo"],
  "corrections": [
    {"heard": "fast html", "intended": "FastHTML", "targetPackage": null},
    {"heard": "n b dev", "intended": "nbdev", "targetPackage": "com.example.chat"}
  ]
}
```

- Exactly one strict UTF-8 JSON object, without a BOM. Every displayed key is required. Object key order is immaterial. Unknown or duplicate keys, trailing data, malformed escapes, invalid UTF-8 and unpaired surrogates are rejected. The only supported version is the JSON integer `1`.
- `terms` is an array of strings. `corrections` is an array of objects with string `heard` and `intended` values. `targetPackage` must be JSON `null` for all apps or an exact Android package name, including packages absent from this device. A package must match `[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+` and may contain up to 128 UTF-16 code units. Blank and padded packages are rejected. Internal IDs stay on the device.
- Terms and phrases may contain up to 120 UTF-16 code units each, counted before outer whitespace is trimmed. They must be nonblank, single-line and free of ISO control characters and Unicode line and paragraph separators. Heard phrases must pass Ramblr’s matcher validation and contain one to eight matcher tokens. A correction with identical trimmed heard and intended strings is rejected.
- A file may contain up to 512 KiB (524,288 bytes), 1,000 terms and 200 corrections. The trimmed term strings joined by single LF characters may occupy up to 128 KiB (131,072 UTF-8 bytes). Corrections may occupy up to 512 KiB in the local JSON Lines representation, including the 36-character local IDs. Import counts repeated entries toward the source limits. The merged result also has to fit the format and the local correction store limits before any write.

## Merge and undo

Vocabulary keeps the first spelling for a case-insensitive term. An absent terms preference uses the built-in defaults. For corrections, the key is the heard phrase’s case-insensitive matcher tokens plus the exact app scope. An app-scoped key and the global key are distinct. Identical replacements for a key are deduplicated. Conflicting replacements for an existing key leave that rule intact. If an incoming group has more than one intended value, all candidates in the group are skipped. The existing matcher continues to prefer the app-scoped rule when both scopes match.

Apply checks that the raw terms preference and correction snapshot still match the preview. Undo is available for the most recent successful import while the transfer screen is open. It checks the post-import snapshot before restoring the exact prior terms preference, including an absent value, and the prior correction entries. The picker, preview and undo survive configuration changes in memory. After process death, open the picker again for a fresh preview.

The correction file uses atomic replacement and terms use a synchronous preference commit. If an ordinary write fails, Ramblr attempts to restore any affected stores and reports when it cannot confirm restoration. The two stores have no shared transaction journal. If the process dies or the device loses power between writes, one store may contain the merge while the other still contains its previous state.

## FluidVoice reference

FluidVoice’s pinned transfer service serializes custom words with optional weights, accepting plain strings and supplying a default weight on import. Ramblr terms are unweighted strings. FluidVoice groups multiple triggers into a single replacement and supports case-sensitive entries. Ramblr stores one heard phrase per rule and matches it case-insensitively. Splitting trigger groups or dropping their case setting would change the behavior of an import.

The FluidVoice service trims words and triggers and passes replacement strings through its own `sanitizedReplacement` function. Ramblr validates single-line strings and trims their outer whitespace, and the matcher uses the stored intended text verbatim. The FluidVoice transfer replacement schema has no package field corresponding to Ramblr’s per-app scope. These differences leave weight, trigger grouping, case handling, formatting and app scope without a direct mapping. Ramblr imports the Ramblr v1 format described above. [FluidVoice DictionaryTransferService.swift at abbf499](https://github.com/altic-dev/FluidVoice/blob/abbf49907fdbb2a04173c98d86f46d0e6d6b4884/Sources/Fluid/Services/DictionaryTransferService.swift)
