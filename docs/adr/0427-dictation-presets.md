# ADR-0427 — Guided dictation presets

Status — Proposed

## Matrix

| Routing preference | Verbatim | Natural | Structured |
| --- | --- | --- | --- |
| Fast | On-device transcription, AI cleanup off | On-device transcription, cloud cleanup with Natural | On-device transcription, cloud cleanup with Notes |
| Best quality | Cloud transcription, AI cleanup off | Cloud transcription and Natural cleanup | Cloud transcription and Notes cleanup |
| Private | Unsupported | Unsupported | Unsupported, including fixed on-device cleanup prompts |

Fast and Best quality select existing routes. They express preferences and make no measured speed, accuracy, or formatting claim. Applying Verbatim explicitly selects the raw dictation style and turns AI cleanup off. Where Verbatim is the effective style, dictated translation and deterministic text edits are skipped. Explicit per-app styles take precedence. One-off selected-text translation is available independently through the configured cloud cleanup route and consent gate. Cloud audio transcription can still apply.

All Private cells are blocked. A Private claim needs evidence across batch and live audio, cleanup and retries, translation, context and diagnostics, and work already in flight. The preset layer only evaluates preference-driven routes. It has no runtime egress switch or caller-supplied bypass. On-device cleanup also uses its own prompt and cannot provide the Structured persona through the cloud-style prompt setting.

## Existing preferences

Fast and Best quality change the transcription selection and AI cleanup toggle. Styled presets enable cloud cleanup and write both the built-in style key and prompt where the saved selection is built-in. The runtime uses the prompt text and can replace it per app. A saved custom or mismatched prompt, an unknown style, or an active differing per-app choice can yield a Custom projection. Applying Verbatim saves the Verbatim style key and preserves the existing prompt and provider gate. Restore reinstates the original style key, including its absence. Local or mixed configurations with cloud cleanup switched off display as Custom.

The raw provider chain, model choices, disabled steps, fallback and live toggles, custom prompts, and per-app choices are preserved. The settings model reads the existing defaults and uses the provider-chain normalization and routing helpers without rewriting legacy or restored data. There is no stored preset ID.

Setup and availability use caller-supplied model, network, and cloud-step readiness. Missing setup blocks apply. Offline cloud, a downloading local model, and a failed model load remain visible as temporary reasons. A temporarily unavailable preference can be consciously selected. The potential egress summary is independent of current readiness. It considers cloud live audio when switching to cloud transcription with live enabled. It lists dictation translation when an effective style can translate, and lists one-off selected-text translation separately. Both routes depend on the cleanup chain and local-transcript consent.

## Transaction and #435 handoff

1. On the settings main thread, construct `DictationPresetStore(context)` and render `read(readiness)`. Use the nine options and their support reasons, the current matched or Custom choice, and the current potential routes. Supply setup status already available to the settings host. The preset API accepts readiness and provider identifiers and never fetches credential material or contacts providers.
2. Call `previewApply(preset, readiness)`. For a ready preview, show its option status, redacted diff, projected choice, and added or removed routes. Before confirmation, show any added route explicitly and request the existing local-to-cloud cleanup consent separately when required. That consent can also enable keyboard translation. Call `cancel()` on dismissal or `confirm(allowDisclosure, grantLocalCleanupConsent)` with the decisions from this preview.
3. Keep the returned restore point in memory. Call `restorePoint.preview()` and present the restore diff and any new disclosure for explicit confirmation. Restore reinstates the exact affected preference values, including absent keys. If the saved preimage would re-enable local-to-cloud cleanup without its required consent, the restore is blocked with a reason. This can occur with legacy or backup-restored preferences.
4. Refresh after a stale result. The store compares the relevant raw preferences at confirmation and checks the expected post-apply state before showing a restore preview. Each confirmed change uses one editor operation. SharedPreferences supplies no cross-process compare-and-swap, so applications of this API belong on the settings main thread and previews are short-lived. Route readiness may change independently, and applying preferences does not fence or restart an active session.
