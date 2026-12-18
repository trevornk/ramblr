package com.trevornk.ramblr

import android.content.Context
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Licensing metadata for a downloadable model (F-Droid inclusion review, fdroiddata!42401).
 *
 * Exists because a model's license is a real, user-affecting property that the app previously
 * only recorded in source comments: the catalog carried no machine-readable license at all, so
 * nothing could surface it in the UI and nothing could gate a download on it. That gap is what
 * let the non-free [LOCAL_CLEANUP_MODEL] become the *recommended default* cleanup model,
 * downloaded by a single onboarding tap, with the user never told the license differs from the
 * app's own GPLv3.
 *
 * [isFree] means free/libre by the standards F-Droid defers to (DFSG/FSF/OSI), NOT merely
 * "free of charge" -- the distinction this type exists to make. A license that restricts
 * commercial use (LFM Open License's revenue cap), forbids derivatives, or adds a
 * non-commercial clause is `isFree = false` even when it costs nothing to use.
 */
data class ModelLicense(
    /** SPDX identifier where one exists, otherwise the license's published name. */
    val name: String,
    /** Canonical URL for the license text, shown to the user before a non-free download. */
    val url: String,
    /** True only if free/libre per DFSG/FSF/OSI -- see this type's kdoc. */
    val isFree: Boolean,
)

/** CC-BY-4.0: free, attribution only. NVIDIA's NeMo ASR checkpoints. */
val CC_BY_4_0 = ModelLicense("CC-BY-4.0", "https://creativecommons.org/licenses/by/4.0/", isFree = true)

/** CC-BY-SA-4.0: free, attribution + share-alike. Banafo/Kroko streaming model. */
val CC_BY_SA_4_0 = ModelLicense("CC-BY-SA-4.0", "https://creativecommons.org/licenses/by-sa/4.0/", isFree = true)

/** Apache-2.0: free. Silero VAD, and the mumble-cleanup fine-tune + its Qwen2.5 base. */
val APACHE_2_0 = ModelLicense("Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0", isFree = true)

/**
 * LFM Open License v1.0 -- **not** a free/open-source license, despite being free of charge for
 * most users. Section 5 terminates the right to commercial use for any legal entity at or above
 * $10M annual revenue, which discriminates against a field of endeavor and therefore fails
 * DFSG §6 / OSD §6 (verified against Liquid AI's published license text, not inferred from the
 * model card's "open" branding).
 */
val LFM_OPEN_LICENSE_1_0 = ModelLicense("LFM Open License v1.0", "https://www.liquid.ai/lfm-license", isFree = false)

/**
 * NVIDIA Open Model License -- **not** a free/open-source license, despite permitting both
 * redistribution and commercial use. It is not DFSG/FSF/OSI-approved and carries use
 * restrictions a FLOSS license may not (e.g. a litigation-termination clause and
 * product-liability/safety conditions on use), and [ModelLicense]'s own kdoc reserves
 * `isFree = true` for DFSG/FSF/OSI-free licenses -- so this MUST be `isFree = false`, which is
 * also what correctly routes any model under it through the existing
 * [Model.requiresLicenseConsent] opt-in flow the F-Droid inclusion policy requires.
 */
val NVIDIA_OPEN_MODEL_LICENSE = ModelLicense(
    "NVIDIA Open Model License",
    "https://www.nvidia.com/en-us/agreements/enterprise-software/nvidia-open-model-license/",
    isFree = false,
)

data class PinnedFile(val path: String, val url: String, val sha256: String, val size: Long)

data class Model(
    val name: String,
    val archive: String,
    val sizeMb: Int,
    val quality: String,
    val recommended: Boolean = false,
    /**
     * Expected SHA-256 of the archive or direct single file, lowercase hex.
     * Models with [files] carry their checksums in the companion list.
     * Verified against `checksum.txt` published alongside the sherpa-onnx
     * `asr-models` GitHub release (and independently re-hashed from the
     * downloaded assets) on 2026-07-02. For models without [files], the
     * downloader requires this checksum before installing.
     */
    val sha256: String? = null,
    /**
     * True for a streaming (sherpa-onnx OnlineRecognizer) model, as opposed to the batch
     * OfflineRecognizer models above (#29). Installed under a separate `streaming_models/`
     * directory (see [ModelDownloader.modelDir]) so it can never be picked up by
     * [LocalTranscriber.availableModels]'s scan of `models/` and mistaken for an offline model —
     * its encoder/decoder/joiner files match that offline auto-detection's file-name heuristics
     * but aren't compatible with the OfflineRecognizer graph shapes.
     */
    val isStreaming: Boolean = false,
    /**
     * True for the single curated on-device cleanup GGUF model (#37), as opposed to the
     * tar.bz2 ASR archives above. Installed under its own `cleanup_models/` directory (see
     * [ModelDownloader.modelDir]) -- separate from both `models/` and `streaming_models/`, and
     * never scanned by [LocalTranscriber]. Unlike the ASR archives, a local-cleanup model is
     * downloaded from Hugging Face ([sourceUrl]) as a single `.gguf` file rather than extracted
     * from a tar.bz2 -- see [ModelDownloader.download]/[ModelDownloader.installSingleFile].
     */
    val isLocalCleanup: Boolean = false,
    /** Full download URL, overriding the default sherpa-onnx-release URL pattern. Required when
     *  [isLocalCleanup] is true, since those models are hosted on Hugging Face, not GitHub Releases. */
    val sourceUrl: String? = null,
    /** File name the downloaded single file is installed as. Required when [isLocalCleanup] is true. */
    val fileName: String? = null,
    /** sherpa-onnx `OnlineModelConfig.modelType` for a streaming model (#29/#50) -- "zipformer" and
     *  "zipformer2" are distinct architectures with incompatible graphs, so this must match what
     *  the model was actually exported as (see sherpa-onnx's own bundled recognizer configs) rather
     *  than being hardcoded per catalog. Meaningless when [isStreaming] is false. */
    val streamingModelType: String = "zipformer",
    /**
     * Overrides [CleanupWaterfallExecutor]'s default `PostProcessor.SIMPLE_PROMPT` system message
     * for this specific local-cleanup model, when non-null. Only meaningful when [isLocalCleanup]
     * is true.
     *
     * Exists because SIMPLE_PROMPT's "plain-language instruction, no few-shot examples" design
     * (see its own kdoc) assumes a *general-purpose* small instruct model with enough instruction-
     * following margin to tolerate a system prompt it wasn't trained on verbatim. A model
     * *fine-tuned* for this exact task -- like `mumble-cleanup-2stage`, a 0.5B LoRA fine-tune
     * trained with completion-only masking against one fixed system prompt (see its model card at
     * https://huggingface.co/amitashwini/mumble-cleanup-2stage) -- has no such margin: it was never
     * shown any other instruction during training, so an unfamiliar prompt makes it echo/garble
     * instead of clean (confirmed live 2026-07-06: Trevor got the system prompt itself injected as
     * "cleaned" text). This field lets a fine-tuned catalog entry carry its own required prompt so
     * [LocalCleanupProvider.selectedSystemPrompt] can pick it over SIMPLE_PROMPT.
     */
    val localSystemPrompt: String? = null,
    /**
     * True for the Silero VAD ONNX model used by silence-based auto-stop (#108, mode 1) -- like
     * [isLocalCleanup], a single downloaded file with no extraction step, but installed under its
     * own `vad_models/` directory (see [ModelDownloader.kindDir]) rather than `cleanup_models/`
     * so it reads as neither an offline transcription model nor a cleanup model. Shares
     * [ModelDownloader.installSingleFile]'s install path with [isLocalCleanup] models via
     * [isSingleFile] rather than duplicating that logic for a third single-file kind.
     */
    val isVadModel: Boolean = false,
    /**
     * License this model's weights are published under (F-Droid inclusion review). Defaults to
     * [CC_BY_4_0], which is correct for the NeMo ASR entries that make up most of the catalog;
     * every entry states it explicitly anyway rather than leaning on the default, since a silent
     * wrong default here is exactly the failure this field exists to prevent.
     *
     * A `!license.isFree` model must never be downloaded without explicit, informed user consent
     * -- see [requiresLicenseConsent].
     */
    val license: ModelLicense = CC_BY_4_0,
    /** Complete runtime companion set, when provisioned directly into the archive layout. */
    val files: List<PinnedFile>? = null,
) {
    /** True for any catalog entry installed as one file with no extraction step (#37's local-
     *  cleanup GGUFs and #108's VAD ONNX model) -- as opposed to the tar.bz2 ASR archives, which
     *  use [ModelDownloader.extractAndInstall] instead. */
    val isSingleFile: Boolean get() = isLocalCleanup || isVadModel

    /**
     * True when downloading this model requires showing the user its license terms first and
     * getting an explicit opt-in.
     *
     * F-Droid's inclusion policy requires that an app not download additional binaries without
     * consent that is opt-in and clearly explains what the user is agreeing to. A model whose
     * license is more restrictive than the app's own GPLv3 is precisely that case: the user
     * cannot be assumed to have accepted terms they were never shown.
     */
    val requiresLicenseConsent: Boolean get() = !license.isFree
}

// Listed best-quality-first (#54-followup): Trevor asked for models to read in that order at a
// glance rather than requiring a mental sort by the inline quality label. Canary 180M Flash is
// the one non-tiered "alternative architecture" entry (multilingual, punctuated) and is
// interleaved by its own real quality standing, not pinned to the bottom.
val MODEL_CATALOG = listOf(
    // NVIDIA parakeet-unified-en-0.6b (HF release 2026-04-07), int8 non-streaming sherpa-onnx
    // export -- the biggest quality jump available to the local path: 1.67% WER on the #177
    // measured eval (LibriSpeech test-clean, 300 utts, 2026-08-26 -- the same harness scored
    // every local ASR entry, so these figures ARE comparable to each other, unlike the mixed
    // pre-/post-2026-08-21 Open ASR Leaderboard regimes the catalog previously quoted).
    // Aimed squarely at
    // the semantic-substitution error class ('carp'→'car') from the 2026-08-25 audit. Built-in
    // punctuation + capitalization; English-only; non-streaming export. URL/sha256 verified
    // 2026-08-25 by downloading the exact 501,350,460-byte tar.bz2 from the sherpa-onnx
    // asr-models GitHub release and hashing it locally (`shasum -a 256`), same discipline as
    // every other entry -- sizeMb 501 is DECIMAL MB per requiredSpaceBytes' documented contract.
    // Archive layout also verified from that download: encoder.int8.onnx + decoder.int8.onnx +
    // joiner.int8.onnx + tokens.txt, which matches LocalTranscriber.detectModelConfig's
    // NeMo-transducer branch (encoder+decoder+joiner => modelType "nemo_transducer") with zero
    // code changes. NOT `recommended` despite the best measured WER: the NVIDIA Open Model
    // License (see NVIDIA_OPEN_MODEL_LICENSE) is non-free per DFSG/FSF/OSI, so this entry is
    // consent-gated, and per the #134 policy a consent-gated model must never be what onboarding
    // auto-downloads. The recommendation goes to the best *freely-licensed* entry (Parakeet
    // 0.6B v3, below); this stays the opt-in top-quality upgrade. The free v3/110M/Canary tiers
    // remain, keeping core dictation independent of any non-free model. #198 Pixel 10 Pro Fold
    // benchmark (2026-08-26, AsrDecodeBenchmark, int8, median of 3): 0.71s/0.50s decode for a
    // 7.4s clip, 4.03s/2.68s for a 37.2s clip (2/4 threads, RTF ~0.11/0.07) -- fully interactive.
    Model("Parakeet Unified 0.6B", "sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming",
        501, "★★★★★ Best quality (English)",
        files = listOf(
            PinnedFile("encoder.int8.onnx", "https://huggingface.co/csukuangfj2/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming/resolve/8c3a10fb13408c7a7054f6898958bf1c64a8d6c7/encoder.int8.onnx",
                "6716910b7a0833997fec7a410494c995d70124001a0e9b66d6370d6aced577e0", 654040552),
            PinnedFile("decoder.int8.onnx", "https://huggingface.co/csukuangfj2/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming/resolve/8c3a10fb13408c7a7054f6898958bf1c64a8d6c7/decoder.int8.onnx",
                "a5e223392c90e75f8144cdb5eb95af7625db389e39edef2bd1a9c872b3298fe6", 7257753),
            PinnedFile("joiner.int8.onnx", "https://huggingface.co/csukuangfj2/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming/resolve/8c3a10fb13408c7a7054f6898958bf1c64a8d6c7/joiner.int8.onnx",
                "869f43f7d24595c55581ad3bf249a935fb8a71389fbdaa7504b9f46f93140f8a", 1735860),
            PinnedFile("tokens.txt", "https://huggingface.co/csukuangfj2/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming/resolve/8c3a10fb13408c7a7054f6898958bf1c64a8d6c7/tokens.txt",
                "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff", 8952),
        ),
        license = NVIDIA_OPEN_MODEL_LICENSE),
    // Recommended default since #177 (flipped from Parakeet 110M, 2026-08-26): the best
    // freely-licensed model on the measured eval -- 2.38% WER vs. the 110M's 3.02% (LibriSpeech
    // test-clean, 300 utts, 2026-08-26), and the 110M uniquely produced a garbage-error class
    // (sheriff→shheriff, brother→brke, to→def) that no 0.6B-class model showed. Parakeet
    // Unified 0.6B (above, 1.67%) measures better still but is consent-gated (NVIDIA license),
    // and per #134 the default must be free with no consent friction -- CC-BY-4.0 qualifies.
    // 25-language coverage is a bonus differentiator over the English-only alternatives. The
    // flip only moves the `recommended` flag: a user's explicit "model_name" selection and the
    // blank-pref fallback (first *installed* model -- see WhisperAccessibilityService.
    // initLocalModel and TranscriptionActivity) never consult this flag, so existing installs
    // keep whatever model they have; only fresh-install onboarding downloads this instead.
    // sha256 re-pinned 2026-12-14 (#421): upstream re-uploaded the asr-models asset again
    // (sherpa-onnx PR #4510: 29 encoder convs kept FP32 to cut INT8 word deletions; only
    // encoder.int8.onnx changed, plus a bpe.vocab sidecar) -> 488,251,891 bytes. Earlier
    // in-place re-upload: 2026-11-13 (1495e91b...). Verified by a local `shasum -a 256` of the
    // download via the app URL, GitHub's asset digest, and the archive layout (encoder/decoder/
    // joiner .int8.onnx + tokens.txt). Matches HF csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8
    // rev 47ae16ff. The runtime companions below were checked byte-for-byte against v1.0.60.
    Model("Parakeet 0.6B", "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        488, "★★★★ Recommended · Multilingual", recommended = true,
        files = listOf(
            PinnedFile("encoder.int8.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/47ae16ffe8296c615b38407145d645adf5f9e8c0/encoder.int8.onnx",
                "269c3819b33395c9a85b68afa6378d76cb52ccb2f38cb9e657285c23e0a1ebe8", 653312901),
            PinnedFile("decoder.int8.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/47ae16ffe8296c615b38407145d645adf5f9e8c0/decoder.int8.onnx",
                "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5", 11845274),
            PinnedFile("joiner.int8.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/47ae16ffe8296c615b38407145d645adf5f9e8c0/joiner.int8.onnx",
                "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98", 6355277),
            PinnedFile("tokens.txt", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/47ae16ffe8296c615b38407145d645adf5f9e8c0/tokens.txt",
                "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d", 93939),
        ),
        license = CC_BY_4_0),
    // Smallest and fastest entry in the catalog (104MB; #198 on-device benchmark: 0.23s/0.19s
    // decode for a 7.4s clip). No longer `recommended` since #177: the measured eval put it at
    // 3.02% WER vs. Parakeet 0.6B v3's 2.38% (LibriSpeech test-clean, 300 utts, 2026-08-26),
    // and it was the only local model producing garbage-token errors (sheriff→shheriff,
    // brother→brke, to→def) -- kept as the small/fast option for storage-constrained devices.
    Model("Parakeet 110M", "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8",
        104, "★★★ Smallest · Fastest",
        sha256 = "17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b",
        license = CC_BY_4_0),
    // Replaces Whisper Base.en for #98 (Claude Fable 5 STT model consult): Canary-180m-flash is
    // strictly better in the same size class -- 2.44% WER on the #177 measured eval (LibriSpeech
    // test-clean, 300 utts, 2026-08-26), effectively tied with Parakeet 0.6B v3's 2.38% at a
    // third of the size, where Whisper Base.en measured ~10.32% on the old leaderboard scoring,
    // plus real punctuation/capitalization and en/es/de/fr support,
    // where Whisper Base.en also pads every utterance to a fixed 30-second window regardless of
    // actual dictation length. Real attention-decoder architecture (a bit slower per token than
    // Parakeet's CTC/TDT decoders, but batch transcription -- not live-critical the way streaming
    // preview is). CC-BY-4.0 licensed. URL/sha256 verified 2026-07-05 by downloading the exact
    // 153,692,328-byte asset from the real sherpa-onnx GitHub release and hashing it locally
    // (`shasum -a 256`), same discipline as every other entry in this file.
    Model("Canary 180M Flash", "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8",
        153, "★★★★ Multilingual, punctuated",
        files = listOf(
            PinnedFile("encoder.int8.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/resolve/9077164e0d3dd1d5353743e89ceaa1d3a770838c/encoder.int8.onnx",
                "7a75b4e2a5857a6dcc0819503bbe3fad66943db4a3ccf21d3f27c633667d303f", 132678643),
            PinnedFile("decoder.int8.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/resolve/9077164e0d3dd1d5353743e89ceaa1d3a770838c/decoder.int8.onnx",
                "e41a2ab9c0c2fe81a1e8ade5a45fb02a74bc4db7d1f91b89a54a25e2cf79cba2", 74437848),
            PinnedFile("tokens.txt", "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/resolve/9077164e0d3dd1d5353743e89ceaa1d3a770838c/tokens.txt",
                "2dae6fc7815f9640645e0c765522b278ee0cef49b482d91f6913e334628d3e77", 53555),
        ),
        license = CC_BY_4_0),
    // Moonshine Tiny REMOVED (#98, follow-up to Trevor's request to clean up mislabeled/confusing
    // catalog entries): verified against Useful Sensors' own published benchmarks and the Open ASR
    // Leaderboard, "English Tiny" (the non-streaming variant shipped here) has ~12.66% WER --
    // nearly double Parakeet 110M's ~7.5% -- while ALSO being larger on disk (103MB vs. 100MB).
    // It was labeled "Fast alternative" and described in comments as "the smallest genuinely-good
    // English option," neither of which was true: it's strictly dominated by Parakeet 110M on
    // every axis (size, WER, and at the time 110M was the recommended default already installed
    // for most users) with no redeeming tradeoff left to offer. A tier that loses on every axis
    // isn't a real choice, just confusion.
    // NeMo Conformer CTC Small REMOVED for #98 (Claude Fable 5 STT model consult): despite being
    // the smallest entry by raw size (76MB), it outputs lowercase text with no punctuation at
    // all -- disqualifying for a dictation app regardless of WER, since every other model here
    // produces real capitalization and punctuation. Better to have one fewer, genuinely usable
    // tier than a technically-smaller one that silently produces worse-looking output for every
    // single dictation.
)

/**
 * Streaming zipformer2 (English), used only for live preview during recording (#29) -- the final
 * injected transcript always still comes from the batch [MODEL_CATALOG] (or cloud) pipeline
 * above, unchanged. Kept in its own catalog/list rather than appended to [MODEL_CATALOG] so it's
 * never offered as a selectable *offline* model.
 *
 * Collapsed to a single tier for #98 (Claude Fable 5 STT model consult): the prior 3-tier catalog
 * (310MB "best quality" / 128MB "best value" / 57MB "smallest") spread a quality difference of
 * only 0.9-2.0pp LibriSpeech WER across a 5.4x size range -- invisible in a cosmetic live preview
 * whose every word gets replaced by the real batch transcript, while the larger tiers burned
 * proportionally more CPU *during recording*, competing directly with the local cleanup model's
 * record-start pre-warm (see [LocalCleanupModelHolder.warmUpAsync]) for the same performance
 * cores. This is now the Kroko community model (Zipformer2, Aug 2025 release from Banafo) --
 * already the smallest of the three prior tiers, now the only one. `modelType = "zipformer2"`,
 * NOT "zipformer" -- confirmed against sherpa-onnx's own bundled example recognizer config for
 * this exact archive (`OnlineRecognizer.kt` in this repo's vendored sherpa-onnx sources), since
 * the two architectures aren't interchangeable. License is CC-BY-SA (Banafo/Kroko-ASR) --
 * verified against the model card. URL/sha256 verified 2026-07-04 by downloading the exact asset
 * and hashing it locally.
 */
val STREAMING_MODEL = Model("Streaming Zipformer2 (EN)", "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06",
    57, "★★★ Live preview", recommended = true,
    files = listOf(
        PinnedFile("encoder.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06/resolve/572aaf4e2e0c603c3fc2a574d096e755a178faa1/encoder.onnx",
            "d4881c57449d581e0770fd53fa66c2fdc6cd167d92ece7c715e603defc96d9d4", 70092599),
        PinnedFile("decoder.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06/resolve/572aaf4e2e0c603c3fc2a574d096e755a178faa1/decoder.onnx",
            "455ba38466fce8d5a57e7db68a323b684079ca4d9e1dd93a740d9b2429aae3b1", 617488),
        PinnedFile("joiner.onnx", "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06/resolve/572aaf4e2e0c603c3fc2a574d096e755a178faa1/joiner.onnx",
            "d406f616736350e2a7df3e39398b78eb2fc1a2ca6973a19d3853fa3227e25b52", 336817),
        PinnedFile("tokens.txt", "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06/resolve/572aaf4e2e0c603c3fc2a574d096e755a178faa1/tokens.txt",
            "396dbeb5f4858875690716084f54e90d339679d0ba3e6b5b584f3d7589254d2d", 6310),
    ),
    isStreaming = true, streamingModelType = "zipformer2", license = CC_BY_SA_4_0)

val STREAMING_MODEL_CATALOG = listOf(STREAMING_MODEL)

/**
 * The one curated on-device cleanup model shipped for #37 -- no arbitrary user-supplied GGUF
 * support in this pass (see the issue's non-goals).
 *
 * Swapped from Qwen2.5-0.5B-Instruct to LFM2.5-350M for #98, following a dedicated Claude
 * Fable 5 architecture consult after the #92/#95/#96/#97 native-hang investigation: the real
 * problem was never the engine (llama.cpp is still the right choice on this hardware -- no
 * third-party NPU/GPU acceleration exists for ANY engine on a Pixel-class Tensor chip as of this
 * consult) or the timeout plumbing -- it was that Qwen2.5-0.5B is both larger AND measurably
 * worse at instruction-following than newer small models in its size class. LFM2.5-350M is
 * Liquid AI's general-purpose instruction-tuned checkpoint (not a separately-named "-Instruct"
 * variant -- `LiquidAI/LFM2.5-350M` itself is the post-trained model; `-Base` is the separate
 * pre-trained-only checkpoint) with IFEval 71.7 (instruction-following -- precisely the "output
 * ONLY the cleaned text" skill this task lives on) vs. Qwen2.5-0.5B's ~31-42, while being
 * smaller (219MB Q4_0 vs. 492MB Q4_K_M) and reportedly ~2.5x faster to decode on CPU. Uses a
 * ChatML-like template (`<|im_start|>`/`<|im_end|>`, embedded in the GGUF, same as Qwen2.5 --
 * [LlamaCppInference]'s `chatTemplate = ""` already falls back to whatever template is embedded,
 * so no binding change was needed) and [SpecialTokenSanitizer]'s existing ChatML-token sanitizing
 * (#78) applies unchanged. Sourced from the real, verifiable `LiquidAI/LFM2.5-350M-GGUF` Hugging
 * Face repo (LFM Open License v1.0 -- free for commercial use under $10M annual revenue, verified
 * against the license text on 2026-07-05) on 2026-07-05; [sha256] was computed by downloading the
 * exact file and hashing it locally (`shasum -a 256`), the same verification approach used for
 * every other catalog entry -- not copied from a webpage.
 *
 * ([SpecialTokenSanitizer]'s `<|...|>` shape-based stripping (#78) is model-family-agnostic and
 * needed no update for this swap.)
 *
 * Q4_0 (not Q4_K_M) is deliberately used here, also per the Fable consult: Q4_0 is the quantization
 * llama.cpp's ARM i8mm/dotprod kernels are specifically optimized for, making it the faster choice
 * on real Android CPU hardware even though Q4_K_M is nominally higher quality at rest.
 *
 * This is now the ONLY local-cleanup catalog entry (collapsed from 3 tiers for #98, Trevor's
 * direct request after the model swap): the other two tiers were actively misleading rather than
 * genuine choices. Qwen2.5-1.5B ("best quality") is a ~1.1GB download that would only compound
 * the memory-pressure failures the LFM2.5-350M swap was meant to fix -- it was never going to
 * work reliably on a phone already struggling to run the much smaller model. SmolLM2-360M
 * ("smallest, still good") is independently confirmed BROKEN for this exact task in #54: verified
 * via a standalone host probe against the real production prompt, it replies with generic
 * assistant chit-chat ("I'd be happy to help you refine your text...") instead of cleaning the
 * transcript, reproducibly and deterministically. Both tiers also displayed the same "★★★★"
 * rating as this entry despite being either unusable-on-this-hardware or flat-out broken --
 * confusing, not a real choice. One real, working, benchmarked-against-alternatives model beats
 * three options where two don't actually work.
 *
 * No longer the default since #134 (2026-08-26): the 35-transcript cleanup-quality A/B scored
 * [MUMBLE_CLEANUP_Q4_0_MODEL] ahead overall (80.6% vs 66.3% -- see that entry's kdoc for the
 * per-criterion breakdown), so the Apache-2.0 fine-tune is now `recommended`. This entry is
 * deliberately KEPT as a consent-gated alternative rather than dropped: it won the A/B's
 * no-hallucination criterion (80.0 vs 68.6, n=35), a tradeoff some users may prefer, and the
 * license-consent gate it needs already exists ([Model.requiresLicenseConsent] at the
 * [ModelDownloadWorker.enqueue] chokepoint -- that flow is unchanged). Dropping it also wouldn't
 * simplify the F-Droid metadata: Parakeet Unified 0.6B (#197) keeps NonFreeAssets declared
 * regardless.
 */
val LOCAL_CLEANUP_MODEL = Model(
    name = "LFM2.5 350M (Q4_0)",
    archive = "lfm2.5-350m-q4_0",
    sizeMb = 219,
    quality = "On-device cleanup · lowest-hallucination alternative",
    recommended = false,
    sha256 = "85e32858daafad55b7bcd6b97a1343ee0661188e8036f9862d14d6b563142f50",
    isLocalCleanup = true,
    sourceUrl = "https://huggingface.co/LiquidAI/LFM2.5-350M-GGUF/resolve/657e078c94084481950a2d555a941481f715536b/LFM2.5-350M-Q4_0.gguf",
    fileName = "lfm2.5-350m-q4_0.gguf",
    // NOT free/libre -- see LFM_OPEN_LICENSE_1_0. This makes the entry require explicit
    // license consent before it can be downloaded (Model.requiresLicenseConsent).
    license = LFM_OPEN_LICENSE_1_0,
)

/**
 * Exact system prompt `mumble-cleanup-2stage` was fine-tuned against (completion-only masked,
 * see [Model.localSystemPrompt]'s kdoc) -- copied verbatim from the model card's `llama-cli`
 * usage example at https://huggingface.co/amitashwini/mumble-cleanup-2stage, not paraphrased.
 * Deliberately NOT run through [PostProcessor.interpolateVocabulary]: this model was never
 * trained with a vocabulary clause, so splicing one in would itself be an unfamiliar-prompt
 * regression of the exact kind this override exists to avoid.
 */
const val MUMBLE_CLEANUP_SYSTEM_PROMPT = "You are a transcript cleanup tool. You receive raw " +
    "speech to text output and return a cleaned version. Remove filler words and disfluencies " +
    "(um, uh, er, ah, like as filler, you know), remove repeated words and false starts, and " +
    "fix punctuation and capitalization. Do not reword, do not add anything the speaker did " +
    "not say, and do not answer questions in the text. Output only the cleaned text."

/**
 * Q4_0 self-quantized mumble-cleanup catalog entry (Trevor-requested A/B test, following the real
 * on-device failure where LFM2.5-350M + Formal persona's DEV_PROMPT drifted into answering/
 * chatting instead of restyling the transcript -- see CleanupWaterfallExecutor's localPrompt fix).
 * Unlike [LOCAL_CLEANUP_MODEL] (a general-purpose instruct model being *prompted* to do cleanup),
 * `mumble-cleanup-2stage` is a LoRA fine-tune of Qwen2.5-0.5B-Instruct *specifically trained* on
 * this exact task: Stage 1 pretrains on 50,000 synthetic (raw, clean) transcript pairs, Stage 2
 * fine-tunes on 638 hand-curated real-style pairs at a 10x lower learning rate to preserve a
 * "no-reword, no-hallucination" contract -- the same failure mode Trevor hit live. Its own
 * DictationQuality golden-corpus eval claims 10/10 (self-reported, not independently verified
 * here; that's exactly what this A/B test is for).
 *
 * Real prior art found via direct web research (not built from scratch) at Trevor's explicit
 * request to search first: `adikuma/mumble-cleanup` (the original) and
 * `amitashwini/mumble-cleanup-2stage` (source of this entry, the improved two-stage version) are
 * both real, Apache-2.0-licensed Hugging Face models. Apache-2.0 covers both the LoRA fine-tune
 * and the base Qwen2.5-0.5B-Instruct model -- free for any use, no revenue-cap license terms
 * unlike LFM2.5.
 *
 * `recommended = true` since #134 (flipped 2026-08-26): the entry originally shipped with
 * `recommended = false` so installing it was purely additive for Trevor's A/B test, with the
 * winner to be promoted "once real-world testing confirms it". That condition is now met: the
 * 35-transcript blind A/B (scored per-criterion against the real production prompts; corpus,
 * raw outputs, and scores archived in the #134 work log) had this model ahead overall at 80.6%
 * vs. LFM2.5-350M's 66.3% -- fillers 94.3 vs 68.6, punctuation 91.4 vs 51.4, meaning
 * preservation 62.9 vs 48.6, proper nouns 85.7 vs 82.9 -- with fewer catastrophic outputs
 * (7 vs 10). LFM2.5 won exactly one criterion (no-hallucination, 80.0 vs 68.6), which is why it
 * stays in the catalog as a consent-gated alternative rather than being dropped (see
 * [LOCAL_CLEANUP_MODEL]). Promoting the Apache-2.0 entry also makes the *default* on-device
 * cleanup model freely licensed -- the #134 acceptance criterion, pinned in ModelLicenseTest.
 *
 * History: the upstream model only publishes f16 and Q4_K_M GGUFs. The original catalog entry was
 * the prebuilt Q4_K_M asset (URL/sha256 verified 2026-07-06 by downloading the exact asset from
 * the real `amitashwini/mumble-cleanup-2stage` Hugging Face repo and hashing it locally --
 * 397,807,904 bytes, matching the model card's documented ~379 MB Q4_K_M size). That build blew
 * through the then-15s [CLEANUP_WATERFALL_HARD_CAP_MS] and got aborted mid-decode on Trevor's
 * device -- confirmed not usable there at all -- so it was removed from the catalog entirely and
 * replaced with this self-quantized Q4_0 build, which came in at ~2.9s on-device. No prebuilt
 * Q4_0 GGUF exists upstream, so this was produced locally with the *same* llama-quantize tool
 * vendored in this repo (llama.cpp/tools/quantize/quantize.cpp) that any GGUF publisher would use
 * -- not a hand-rolled format, just a different target quant of the same upstream f16 weights,
 * chosen because [LOCAL_CLEANUP_MODEL]'s own kdoc already documents Q4_0 hitting the faster ARM
 * i8mm/dotprod dot-product kernels llama.cpp ships for this legacy quant type, where Q4_K_M does
 * not benefit from the same path.
 *
 * `sourceUrl`: quantized locally from `mumble-cleanup-2stage-f16.gguf` (f16 source hash
 * `7659e5dc4df164b50be3dce70d80b191fe7ac378a9e8e44b92e5e4313ef9ff82`, verified with the same
 * shasum -a 256 discipline before quantizing), then re-hosted at
 * `trevornk/mumble-cleanup-2stage-GGUF` so this entry downloads like every other one instead of
 * requiring a manual `adb push`. The uploaded file was verified by downloading it back
 * anonymously (no auth token, proving the repo is genuinely public) and confirming 352,154,912
 * bytes hashing to the [sha256] below. That repo carries Apache-2.0, attribution to
 * `amitashwini/mumble-cleanup-2stage` and `Qwen/Qwen2.5-0.5B-Instruct`, both source hashes, and
 * the exact llama-quantize command needed to reproduce the file.
 */
val MUMBLE_CLEANUP_Q4_0_MODEL = Model(
    name = "Mumble Cleanup 2-Stage (Q4_0)",
    archive = "mumble-cleanup-2stage-q4_0",
    // Decimal MB (352,154,912 bytes / 1e6), matching [LOCAL_CLEANUP_MODEL]'s 219 and, more
    // importantly, matching how [requiredSpaceBytes] actually consumes this field: it multiplies
    // by 1_000_000, so a MiB-derived number silently under-reserves disk. This previously read
    // 336 (the MiB figure), quietly asking for ~19 MB less headroom than the install really
    // needs and risking a late-stage out-of-space failure on a nearly-full device.
    sizeMb = 352,
    quality = "On-device cleanup · recommended",
    recommended = true,
    sha256 = "000efc700d74636bc3885afe1d8f32dbb3fe813b8198dea79d8fd73efcc2c711",
    isLocalCleanup = true,
    sourceUrl = "https://huggingface.co/trevornk/mumble-cleanup-2stage-GGUF/resolve/8df53d19ed2578c42b5909b9970a288c841d47ee/mumble-cleanup-2stage-q4_0.gguf",
    fileName = "mumble-cleanup-2stage-q4_0.gguf",
    localSystemPrompt = MUMBLE_CLEANUP_SYSTEM_PROMPT,
    // Apache-2.0 covers both the LoRA fine-tune and its Qwen2.5-0.5B-Instruct base.
    license = APACHE_2_0,
)

// Recommended-first, mirroring MODEL_CATALOG's best-first convention: CleanupActivity renders
// picker rows in this list's order, so the recommended (and default-resolved) entry reads first.
val LOCAL_CLEANUP_MODEL_CATALOG = listOf(MUMBLE_CLEANUP_Q4_0_MODEL, LOCAL_CLEANUP_MODEL)

/**
 * The Silero VAD ONNX model used by silence-based auto-stop (#108, mode 1). Not bundled in the
 * APK (would bloat every install for an opt-in feature) -- downloaded on first enabling
 * [SilenceAutoStopToggle], the same "single file, no extraction" shape as the local-cleanup GGUF
 * models above ([Model.isLocalCleanup]'s installer path (installSingleFile) is generic over any
 * single-file download, not cleanup-specific, so it's reused here rather than duplicated).
 * Installed under its own `vad_models/` directory (see [ModelDownloader.kindDir]) so it's never
 * scanned as an offline/streaming/cleanup model.
 *
 * URL is the exact one named in #108 and in [com.k2fsa.sherpa.onnx.Vad]'s own kdoc pointer
 * comment. sha256 verified 2026-07-17 by downloading the real asset and hashing it locally
 * (`shasum -a 256`), same discipline as every other catalog entry -- 643,854 bytes.
 */
val SILERO_VAD_MODEL = Model(
    name = "Silero VAD",
    archive = "silero-vad",
    sizeMb = 1,
    quality = "Silence detection for auto-stop",
    recommended = true,
    sha256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
    isLocalCleanup = false,
    isStreaming = false,
    isVadModel = true,
    sourceUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
    fileName = "silero_vad.onnx",
    // Silero VAD is MIT-licensed upstream (snakers4/silero-vad); Apache-2.0 is not the same
    // license but both are free/libre, and only isFree drives behavior here. Named accurately:
    license = ModelLicense("MIT", "https://github.com/snakers4/silero-vad/blob/master/LICENSE", isFree = true),
)

val VAD_MODEL_CATALOG = listOf(SILERO_VAD_MODEL)

sealed class DownloadState {
    data class Downloading(val progress: Float) : DownloadState()
    object Extracting : DownloadState()
    object Done : DownloadState()
    /** [cause] carries the original exception so [ModelDownloadWorker] can tell transient
     *  network failures (worth a WorkManager retry, #86) from terminal ones. */
    data class Error(val message: String, val cause: Exception? = null) : DownloadState()
}

/** Thrown when there isn't enough free space to safely download and extract a
 *  model. Kept distinct from generic IOException so callers/UI can show a
 *  specific "not enough space" message instead of a generic network error. */
class NotEnoughSpaceException(requiredBytes: Long, availableBytes: Long) : IOException(
    "Not enough free space: need ~${requiredBytes / 1_000_000} MB, " +
        "have ~${availableBytes / 1_000_000} MB available"
)

/** Thrown when the downloaded archive's SHA-256 doesn't match the catalog's pinned hash. A
 *  distinct type (not a bare IOException) because it's a *terminal* failure: the bytes on disk
 *  are complete-but-wrong, so retrying the download can't help until upstream changes (#86). */
class ChecksumMismatchException(expected: String, actual: String) : IOException(
    "Checksum mismatch: expected $expected, got $actual"
)

/** Thrown when a downloaded-and-verified model cannot be moved into place. Terminal for
 *  [ModelDownloadWorker.shouldRetry]: the network is not at fault, and a blind WorkManager retry
 *  used to re-download the entire file from byte 0 only to fail the same way (#368). */
class ModelInstallException(message: String, cause: Throwable?) : IOException(message, cause)

/** Thrown when a download is aborted because the WorkManager job was cancelled (L10). A distinct
 *  type so [ModelDownloadWorker.shouldRetry] classifies it terminal -- a user-cancelled download
 *  must not be retried by WorkManager's backoff. */
class DownloadCancelledException : IOException("Download cancelled")

object ModelDownloader {
    private const val BASE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
    private const val TAG = "ModelDownloader"

    /** Log without ever failing the download: plain-JVM unit tests have no android.util.Log. */
    private fun logI(msg: String) { try { Log.i(TAG, msg) } catch (_: RuntimeException) {} }
    private fun logW(msg: String, e: Throwable) { try { Log.w(TAG, msg, e) } catch (_: RuntimeException) {} }

    internal val client = OkHttpClient.Builder()
        // Race routes so a blackholed IPv6 address cannot delay IPv4 (#363).
        .fastFallback(true)
        .readTimeout(60, TimeUnit.SECONDS).build()

    private val companionClient = client.newBuilder().followSslRedirects(false).build()
    private const val COMPANION_WORK_DIR = ".model-downloads"

    /** Multiplier applied to a model's compressed archive size to estimate the
     *  free space needed to safely download and extract it. We don't track
     *  exact uncompressed sizes per model, so this is a heuristic: 1x covers
     *  the compressed archive sitting in cache, and the remaining headroom
     *  covers the extracted files coexisting with it in staging before the
     *  atomic move to finalDir. These are bzip2-compressed ONNX weights,
     *  which don't expand dramatically, so 3x compressed size is comfortable
     *  headroom without being wasteful. */
    const val SPACE_HEADROOM_MULTIPLIER = 3L

    /** Headroom for single-file (GGUF) installs, in percent (#88): they are renamed in place,
     *  never extracted, so demanding 3x was a false NotEnoughSpaceException on phones that
     *  genuinely had room -- the 1117 MB Qwen 1.5B demanded ~3.35 GB free. 120% covers the file
     *  itself plus filesystem slack. */
    const val SINGLE_FILE_HEADROOM_PERCENT = 120L

    /**
     * Bytes still required to safely finish downloading and installing a model whose compressed
     * size is [sizeMb] megabytes. [singleFile] selects the rename-in-place headroom over the
     * extraction headroom, and [alreadyDownloadedBytes] credits a resumable partial file on disk
     * (previously a 90%-downloaded model still demanded the full multiple, #88).
     *
     * [sizeMb] is DECIMAL megabytes (bytes / 1_000_000), not MiB -- the multiplication below is
     * the contract. Populating a catalog entry from a MiB figure under-reserves disk by ~4.9%
     * per unit, which is how [MUMBLE_CLEANUP_Q4_0_MODEL] ended up asking for ~19 MB too little;
     * [ModelDownloaderTest] pins every catalog entry against its real byte size to keep the two
     * from drifting apart again.
     */
    fun requiredSpaceBytes(sizeMb: Int, singleFile: Boolean = false, alreadyDownloadedBytes: Long = 0L): Long {
        val base = sizeMb.toLong() * 1_000_000L
        val withHeadroom = if (singleFile) base * SINGLE_FILE_HEADROOM_PERCENT / 100L
        else base * SPACE_HEADROOM_MULTIPLIER
        return (withHeadroom - alreadyDownloadedBytes).coerceAtLeast(0L)
    }

    /** True if [availableBytes] covers what [requiredSpaceBytes] says is still needed. */
    fun hasEnoughSpace(
        availableBytes: Long,
        sizeMb: Int,
        singleFile: Boolean = false,
        alreadyDownloadedBytes: Long = 0L,
    ): Boolean = availableBytes >= requiredSpaceBytes(sizeMb, singleFile, alreadyDownloadedBytes)

    /** "models" for a batch/offline model, "streaming_models" for a streaming one (#29),
     *  "cleanup_models" for the on-device cleanup GGUF model (#37), or "vad_models" for the
     *  Silero VAD model (#108) — kept out of files/models/ entirely so it's structurally
     *  impossible for [LocalTranscriber.availableModels]'s directory scan to ever see it. */
    private fun kindDir(model: Model) = when {
        model.isLocalCleanup -> "cleanup_models"
        model.isVadModel -> "vad_models"
        model.isStreaming -> "streaming_models"
        else -> "models"
    }

    /** The installed GGUF file for a local-cleanup [model], or null if it isn't fully installed.
     *  Only meaningful for [Model.isLocalCleanup] models. */
    fun localCleanupModelFile(ctx: Context, model: Model): File? {
        val dir = modelDir(ctx, model)
        if (!isInstalledDir(dir)) return null
        return File(dir, model.fileName ?: model.archive)
    }

    /** The installed single file for a VAD [model] (#108), or null if it isn't fully installed.
     *  Only meaningful for [Model.isVadModel] models. */
    fun vadModelFile(ctx: Context, model: Model): File? {
        val dir = modelDir(ctx, model)
        if (!isInstalledDir(dir)) return null
        return File(dir, model.fileName ?: model.archive)
    }

    /** Pure path computation, exposed separately from [modelDir] so it's testable without a real
     *  Android [Context]. */
    fun modelDirPath(filesDir: File, model: Model): File =
        File(filesDir, "${kindDir(model)}/${model.archive}")

    fun modelDir(ctx: Context, model: Model) = modelDirPath(ctx.filesDir, model)

    /** Staging dir for an in-progress extraction. Lives outside files/models/ (and the streaming
     *  equivalent) so a half-extracted model never shows up as installed. */
    private fun stagingDir(ctx: Context, model: Model) =
        File(ctx.cacheDir, "model-extract/${kindDir(model)}/${model.archive}")

    private fun companionWorkDir(filesDir: File, model: Model) =
        File(filesDir, "$COMPANION_WORK_DIR/${kindDir(model)}/${model.archive}")

    private fun previousInstall(staging: File) = staging.resolveSibling("previous")

    fun hasCompanionStage(ctx: Context, model: Model): Boolean =
        model.files != null && Files.exists(companionWorkDir(ctx.filesDir, model).toPath(), NOFOLLOW_LINKS)

    /** Completion marker in the published directory. */
    fun completeMarker(dir: File): File = File(dir, ".complete")

    /** True only if [dir] is a fully-installed model: present *and* marked complete.
     *  A directory left behind by an interrupted extraction has no marker and
     *  reads as not-installed, so it's never auto-selected and the download
     *  button reappears for it. */
    fun isInstalledDir(dir: File): Boolean = dir.isDirectory && completeMarker(dir).isFile

    fun isInstalled(ctx: Context, model: Model) = isInstalledDir(modelDir(ctx, model))

    /**
     * A local-cleanup [model] with no [Model.sourceUrl] is sideload-only (#H7): it exists on disk
     * only via a manual `adb push` and was never hosted anywhere. Attempting to "download" it would
     * fall through to the sherpa-onnx GitHub-release [BASE_URL] pattern, which 404s (then retries
     * three times). Callers use this to fail such a download fast and to hide the download button
     * for the entry entirely. [Model.sourceUrl]'s own kdoc requires a URL when isLocalCleanup.
     */
    fun isSideloadOnly(model: Model): Boolean = model.isLocalCleanup && model.sourceUrl == null

    /**
     * True when a checksum mismatch should trigger one automatic clean restart rather than failing
     * terminally: only when the failed attempt *resumed* a partial file ([resumedBytes] > 0), whose
     * on-disk bytes can be a mix of an old and a changed-upstream asset -- the checksum correctly
     * rejects that, but the self-heal is a fresh from-scratch download, not a manual re-tap (M16). A
     * from-scratch download that still mismatches is a genuine upstream/catalog mismatch and stays
     * terminal.
     */
    fun shouldCleanRetryAfterChecksumMismatch(resumedBytes: Long): Boolean = resumedBytes > 0

    /**
     * Download and extract model, blocking the calling thread until done (or
     * failed). Callbacks fire synchronously on the calling thread. Callers
     * (currently [ModelDownloadWorker]) run this under the per-model lifetime lock,
     * off the main thread.
     */
    internal fun download(
        ctx: Context,
        model: Model,
        isCancelled: () -> Boolean = { false },
        publish: (() -> Unit) -> Unit = { it() },
        pinnedClient: OkHttpClient = companionClient,
        onState: (DownloadState) -> Unit,
    ) {
        // A sideload-only local-cleanup model (isLocalCleanup && sourceUrl == null) has no host to
        // download from -- the BASE_URL fallback below would 404 and get retried three times before
        // failing (#H7). Fail fast and terminal instead. The Error carries no IOException cause, so
        // ModelDownloadWorker.shouldRetry classifies it terminal (no retries).
        if (model.files == null && isSideloadOnly(model)) {
            onState(DownloadState.Error("${model.name} is sideload-only — no download URL"))
            return
        }
        val url = model.sourceUrl ?: "$BASE_URL/${model.archive}.tar.bz2"
        val tmpFile = File(ctx.cacheDir, model.fileName ?: "${model.archive}.tar.bz2")
        val availableBytes = if (model.files != null) ctx.filesDir.usableSpace
        else minOf(ctx.cacheDir.usableSpace, ctx.filesDir.usableSpace)
        val staging = if (model.files != null) File(companionWorkDir(ctx.filesDir, model), "members")
        else stagingDir(ctx, model)
        runDownload(model, url, tmpFile, staging, modelDir(ctx, model), availableBytes, isCancelled,
            publish, pinnedClient, onState)
    }

    /** Context-free body of [download], split out so the whole download -> verify -> install state
     *  machine is testable against a MockWebServer and temp directories (#368). */
    internal fun runDownload(
        model: Model,
        url: String,
        tmpFile: File,
        staging: File,
        finalDir: File,
        availableBytes: Long,
        isCancelled: () -> Boolean,
        publish: (() -> Unit) -> Unit = { it() },
        pinnedClient: OkHttpClient = companionClient,
        onState: (DownloadState) -> Unit,
    ) {

        // Only cleared once downloadFile() returns successfully, i.e. the
        // archive on disk is complete. If a network error interrupts the
        // download partway, tmpFile is left in place so the next call can
        // resume it via HTTP Range instead of restarting from byte 0.
        var discardTmp = false
        try {
            if (isCancelled()) throw DownloadCancelledException()
            model.files?.let { files ->
                installPinnedFiles(model, files, staging, finalDir, availableBytes, isCancelled, publish,
                    pinnedClient, onState)
                onState(DownloadState.Done)
                return
            }
            val resumedBytes = if (tmpFile.isFile) tmpFile.length() else 0L
            if (!hasEnoughSpace(availableBytes, model.sizeMb, model.isSingleFile, resumedBytes)) {
                throw NotEnoughSpaceException(
                    requiredSpaceBytes(model.sizeMb, model.isSingleFile, resumedBytes),
                    availableBytes,
                )
            }
            // Set when the 416 probe already hashed the file against the pinned checksum, so the
            // verify step below does not hash hundreds of MB a second time.
            var verifiedByProbe = false
            val pinned = model.sha256
            downloadFile(url, tmpFile, isCancelled, onState, isCompleteLocally = { f ->
                (pinned != null && runCatching { verifyChecksum(f, pinned) }.isSuccess)
                    .also { if (it) verifiedByProbe = true }
            })
            logI("download complete for ${model.archive} (${tmpFile.length()} bytes)")
            // From here the file on disk is complete. Whether it is kept for the next attempt
            // depends on how this attempt ends (see the finally block).
            discardTmp = true
            // IllegalStateException, not IOException: a missing pinned hash is a catalog bug,
            // terminal for retry-classification purposes (#86), not a network condition.
            val expected = model.sha256
                ?: throw IllegalStateException("No checksum configured for ${model.archive}; refusing to install unverified")
            // Hashing 200-400 MB takes seconds on a phone; without a phase change the UI sits at
            // "Downloading: 100%" and a failure here looks like the download restarting (#368).
            onState(DownloadState.Extracting)
            try {
                if (!verifiedByProbe) verifyChecksum(tmpFile, expected)
                logI("checksum ok for ${model.archive}")
            } catch (e: ChecksumMismatchException) {
                // A resumed partial can carry a mix of old and changed-upstream bytes; rather than
                // fail terminally and force a manual re-tap, delete the stale partial and retry once
                // cleanly from byte 0 (M16). A from-scratch download that still mismatches is a real
                // upstream/catalog mismatch and propagates as terminal.
                if (!shouldCleanRetryAfterChecksumMismatch(resumedBytes)) throw e
                tmpFile.delete()
                discardTmp = false
                downloadFile(url, tmpFile, isCancelled, onState)
                discardTmp = true
                onState(DownloadState.Extracting)
                verifyChecksum(tmpFile, expected)
                logI("checksum ok for ${model.archive} (after clean restart)")
            }
            // The bytes are verified good from here on. If installing fails (disk full, odd
            // filesystem) keep the file: the next attempt then resumes at 100%, re-verifies and
            // retries only the install instead of re-downloading hundreds of MB (#368).
            discardTmp = false
            if (isCancelled()) throw DownloadCancelledException()
            try {
                if (model.isSingleFile) {
                    installSingleFile(tmpFile, finalDir, model.fileName ?: model.archive)
                } else {
                    extractAndInstall(tmpFile, staging, finalDir, model.archive, isCancelled)
                }
            } catch (e: DownloadCancelledException) {
                throw e
            } catch (e: Exception) {
                throw ModelInstallException("Downloaded ${model.name} but could not install it: ${e.message}", e)
            }
            discardTmp = true
            logI("install ok for ${model.archive}")
            onState(DownloadState.Done)
        } catch (e: Exception) {
            // Class + message only; messages never carry URLs with query strings.
            logW("download failed for ${model.archive} (${e.javaClass.simpleName}: ${e.message})", e)
            onState(DownloadState.Error(e.message ?: "Unknown error", e))
        } finally {
            // Checksum mismatch: fully present but wrong, so resuming cannot help -- delete it so
            // the next attempt starts clean. Success: the file has been moved/consumed.
            if (discardTmp) tmpFile.delete()
        }
    }

    private val safeComponent = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val sha256Pin = Regex("[0-9a-f]{64}")

    private fun installPinnedFiles(
        model: Model,
        pins: List<PinnedFile>,
        staging: File,
        finalDir: File,
        availableBytes: Long,
        isCancelled: () -> Boolean,
        publish: (() -> Unit) -> Unit,
        pinnedClient: OkHttpClient,
        onState: (DownloadState) -> Unit,
    ) {
        check(pins.isNotEmpty() && !model.isSingleFile && model.sha256 == null &&
            model.sourceUrl == null && model.fileName == null) { "Invalid companion source for ${model.archive}" }
        check(safeComponent.matches(model.archive) && !model.archive.endsWith('.')) { "Invalid archive name" }
        val names = mutableSetOf<String>()
        var total = 0L
        for (pin in pins) {
            val url = pin.url.toHttpUrlOrNull()
            check(safeComponent.matches(pin.path) && !pin.path.endsWith('.') &&
                names.add(pin.path.lowercase()) && sha256Pin.matches(pin.sha256) && pin.size > 0 &&
                url != null && url.isHttps && url.pathSegments.last() == pin.path && url.username.isEmpty() &&
                url.password.isEmpty() && url.query == null && url.fragment == null
            ) { "Invalid companion pin for ${model.archive}" }
            total = Math.addExact(total, pin.size)
        }

        if (isCancelled()) throw DownloadCancelledException()
        if (isInstalledDir(finalDir)) {
            cleanCompanionWorkDir(staging)
            return
        }
        recoverPrevious(staging, finalDir)

        // Workspace on the install filesystem, outside the model directories scanned at runtime.
        val stage = staging.toPath()
        Files.createDirectories(stage)
        check(Files.isDirectory(stage, NOFOLLOW_LINKS)) { "Invalid model staging directory" }
        val marker = completeMarker(staging).toPath()
        val markerName = marker.fileName.toString()
        val expectedNames = pins.map { it.path }.toSet()
        val stagedNames = checkNotNull(staging.list()) { "Could not list model staging" }
        check(stagedNames.all { it == markerName || it in expectedNames }) { "Unexpected entries in model staging" }
        if (markerName in stagedNames) {
            val attributes = Files.readAttributes(marker, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attributes.isRegularFile && attributes.size() == 0L) { "Invalid staged completion marker" }
            // An interrupted publish can leave this marker behind. Reverify the members below.
            Files.delete(marker)
        }
        val members = pins.map { it to File(staging, it.path) }
        var cachedBytes = 0L
        for ((pin, member) in members) {
            val path = member.toPath()
            if (!Files.exists(path, NOFOLLOW_LINKS)) continue
            check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid staged companion: ${pin.path}" }
            // A bad or oversized file frees its existing space when discarded before refetch.
            cachedBytes += minOf(member.length(), pin.size)
        }
        val remaining = total - cachedBytes
        // Placement renames the verified set. Reserve only the remaining transfer plus filesystem slack.
        val required = Math.addExact(remaining, maxOf(4096L, remaining / 5))
        if (availableBytes < required) throw NotEnoughSpaceException(required, availableBytes)

        var verifiedBytes = 0L
        for ((pin, member) in members) {
            if (isCancelled()) throw DownloadCancelledException()
            fetchPinnedFile(pin, member, isCancelled, pinnedClient) { downloaded ->
                onState(DownloadState.Downloading((verifiedBytes + downloaded).toFloat() / total))
            }
            verifiedBytes += pin.size
        }
        onState(DownloadState.Extracting)
        if (isCancelled()) throw DownloadCancelledException()
        try {
            check(staging.list()?.toSet() == expectedNames && members.all { (pin, member) ->
                Files.isRegularFile(member.toPath(), NOFOLLOW_LINKS) && member.length() == pin.size
            }) { "Incomplete staged companion set" }
            publishPinnedFiles(staging, finalDir, isCancelled, publish)
        } catch (e: DownloadCancelledException) {
            throw e
        } catch (e: Exception) {
            throw ModelInstallException("Downloaded ${model.name} but could not install it: ${e.message}", e)
        }
    }

    private fun fetchPinnedFile(
        pin: PinnedFile, member: File, isCancelled: () -> Boolean, pinnedClient: OkHttpClient,
        progress: (Long) -> Unit,
    ) {
        if (member.isFile && member.length() == pin.size) {
            try {
                verifyChecksum(member, pin.sha256, isCancelled)
                logI("verified cached companion ${pin.path} (${pin.size} bytes)")
                progress(pin.size)
                return
            } catch (_: ChecksumMismatchException) {
                Files.delete(member.toPath())
            }
        } else if (member.length() > pin.size) {
            Files.delete(member.toPath())
        }

        var resumedBytes = 0L
        fun fetchAndVerify() {
            if (isCancelled()) throw DownloadCancelledException()
            downloadFile(
                pin.url, member, isCancelled, {}, pinnedSize = pin.size, httpClient = pinnedClient,
                onPinnedBytes = { offset, bytes ->
                    resumedBytes = offset
                    progress(bytes)
                },
            )
            verifyChecksum(member, pin.sha256, isCancelled)
            logI("verified companion ${pin.path} (${pin.size} bytes, resumed at $resumedBytes)")
        }

        try {
            try {
                fetchAndVerify()
            } catch (e: ChecksumMismatchException) {
                if (!shouldCleanRetryAfterChecksumMismatch(resumedBytes)) throw e
                Files.delete(member.toPath())
                logI("retrying companion ${pin.path} from byte 0 after resumed verification failure")
                fetchAndVerify()
            }
        } catch (e: ChecksumMismatchException) {
            Files.deleteIfExists(member.toPath())
            throw e
        }
    }

    /**
     * Only an incomplete install is ever moved aside. A crash between the two renames leaves the
     * old directory at a fixed private path. Restore it before retrying, or discard it when the
     * completed replacement is already visible.
     */
    private fun recoverPrevious(staging: File, finalDir: File) {
        val workspace = staging.parentFile!!.toPath()
        if (!Files.exists(workspace, NOFOLLOW_LINKS)) return
        check(Files.isDirectory(workspace, NOFOLLOW_LINKS)) { "Invalid model workspace" }
        val previous = previousInstall(staging).toPath()
        if (!Files.exists(previous, NOFOLLOW_LINKS) || isInstalledDir(finalDir)) return
        check(Files.isDirectory(previous, NOFOLLOW_LINKS)) { "Invalid previous install" }
        val target = finalDir.toPath()
        check(!Files.exists(target, NOFOLLOW_LINKS)) { "Install path is occupied during recovery" }
        Files.createDirectories(target.parent)
        Files.move(previous, target, ATOMIC_MOVE)
    }

    private fun publishPinnedFiles(
        staging: File, finalDir: File, isCancelled: () -> Boolean, publish: (() -> Unit) -> Unit,
    ) {
        val target = finalDir.toPath()
        val previous = previousInstall(staging).toPath()
        val marker = completeMarker(staging).toPath()
        if (isInstalledDir(finalDir)) {
            cleanCompanionWorkDir(staging)
            return
        }
        Files.createDirectories(target.parent)
        var movedPrevious = false
        try {
            Files.createFile(marker)
            if (isCancelled()) throw DownloadCancelledException()
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                check(Files.isDirectory(target, NOFOLLOW_LINKS)) { "Install path is not a directory" }
                Files.move(target, previous, ATOMIC_MOVE)
                movedPrevious = true
            }
            publish {
                if (isCancelled()) throw DownloadCancelledException()
                Files.move(staging.toPath(), target, ATOMIC_MOVE)
            }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(marker) }.exceptionOrNull()?.let(e::addSuppressed)
            if (movedPrevious) {
                runCatching { recoverPrevious(staging, finalDir) }.exceptionOrNull()?.let(e::addSuppressed)
            }
            throw e
        }
        cleanCompanionWorkDir(staging)
    }

    // Files.walk does not follow symlinks, including a bad staging entry or workspace.
    private fun deleteTree(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }

    private fun cleanCompanionWorkDir(staging: File) {
        try {
            val workspace = staging.parentFile!!.toPath()
            if (!Files.isDirectory(workspace, NOFOLLOW_LINKS)) {
                deleteTree(workspace)
                return
            }
            deleteTree(previousInstall(staging).toPath())
            deleteTree(staging.toPath())
            workspace.toFile().delete() // Remove the workspace if empty.
        } catch (e: Exception) {
            logW("could not clean up the companion workspace", e)
        }
    }

    /** Called after durable cancellation, under the model's lifetime lock. */
    internal fun delete(ctx: Context, model: Model) {
        val installed = modelDir(ctx, model)
        deleteTree(companionWorkDir(ctx.filesDir, model).toPath())
        deleteTree(stagingDir(ctx, model).toPath())
        if (Files.isDirectory(installed.toPath(), NOFOLLOW_LINKS) && isInstalledDir(installed)) {
            Files.deleteIfExists(completeMarker(installed).toPath())
        }
        deleteTree(installed.toPath())
    }

    /**
     * Pure helper: given the archive-directory names actually present on disk under one
     * `kindDir()` (e.g. "cleanup_models") and the archive names the current app version's catalog
     * still recognizes for that kind, returns which installed archive names are orphaned -- present
     * on disk but no longer in any catalog, e.g. because a model was removed after being found
     * incompatible (like the Q4_K_M mumble-cleanup build blowing the then-15s deadline on Trevor's
     * device). Split out from the [Context]-based [pruneOrphanedModelDirs] so the actual pruning
     * decision is unit-testable without touching real files.
     */
    fun orphanedArchives(installedArchiveDirNames: List<String>, catalogArchiveNames: Set<String>): List<String> =
        installedArchiveDirNames.filter { it !in catalogArchiveNames }

    /**
     * Deletes any installed model directory under "models", "streaming_models", or
     * "cleanup_models" whose archive name no longer appears in [MODEL_CATALOG],
     * [STREAMING_MODEL_CATALOG], or [LOCAL_CLEANUP_MODEL_CATALOG] respectively -- leftovers from a
     * model that was removed from the catalog after an app update (e.g. found incompatible on some
     * devices), which would otherwise sit on disk forever taking up space with no UI path to
     * discover or remove them. Pure [File]-based core (testable without a real [Context], same
     * split as [modelDirPath] vs [modelDir]). Also prunes companion workspaces for removed models
     * and recovers interrupted swaps for idle models still in the catalogs.
     */
    fun pruneOrphanedModelDirs(filesDir: File) {
        val catalogsByKindDir = mapOf(
            "models" to MODEL_CATALOG.map { it.archive }.toSet(),
            "streaming_models" to STREAMING_MODEL_CATALOG.map { it.archive }.toSet(),
            "cleanup_models" to LOCAL_CLEANUP_MODEL_CATALOG.map { it.archive }.toSet(),
            "vad_models" to VAD_MODEL_CATALOG.map { it.archive }.toSet(),
        )
        for ((kindDirName, catalogArchives) in catalogsByKindDir) {
            val kindDir = File(filesDir, kindDirName)
            val installedDirNames = kindDir.listFiles { f -> f.isDirectory }?.map { it.name }.orEmpty()
            for (orphan in orphanedArchives(installedDirNames, catalogArchives)) {
                try {
                    deleteTree(File(kindDir, orphan).toPath())
                } catch (e: Exception) {
                    logW("Failed to prune orphaned model dir $kindDirName/$orphan", e)
                }
            }
            val workspaces = File(filesDir, "$COMPANION_WORK_DIR/$kindDirName").listFiles().orEmpty()
            for (workspace in workspaces) {
                val archive = workspace.name
                val access = ModelDownloadAccess.forArchive(archive)
                access.tryExclusive {
                    if (access.removing) return@tryExclusive
                    try {
                        if (archive !in catalogArchives) {
                            deleteTree(workspace.toPath())
                        } else {
                            val staging = File(workspace, "members")
                            val installed = File(kindDir, archive)
                            if (isInstalledDir(installed)) cleanCompanionWorkDir(staging)
                            else recoverPrevious(staging, installed)
                        }
                    } catch (e: Exception) {
                        logW("Failed to recover model workspace $kindDirName/$archive", e)
                    }
                }
            }
        }
    }

    /** Safe to call unconditionally on every app/service start: an up-to-date install with
     *  nothing orphaned is a no-op scan. See [pruneOrphanedModelDirs] (File overload) for the
     *  actual logic. */
    fun pruneOrphanedModelDirs(ctx: Context) = pruneOrphanedModelDirs(ctx.filesDir)

    /**
     * What the "model_name" preference (the offline-model selection, #51) should become after
     * [deletedArchive] is uninstalled, given [currentArchive] ("" if nothing was selected) and
     * [remainingInstalled] (archives from [MODEL_CATALOG] still installed after the delete). Left
     * untouched if the deleted model wasn't the selected one. Otherwise falls back to another
     * installed model when one exists, or "" ("no model selected") so a stale reference to
     * now-deleted files is never left behind.
     */
    fun resolveSelectionAfterDelete(
        currentArchive: String,
        deletedArchive: String,
        remainingInstalled: List<String>,
    ): String {
        if (currentArchive != deletedArchive) return currentArchive
        return remainingInstalled.firstOrNull() ?: ""
    }

    /**
     * Resolves the "active" entry of a multi-tier catalog ([STREAMING_MODEL_CATALOG] or
     * [LOCAL_CLEANUP_MODEL_CATALOG], #50) given the archive persisted in that catalog's
     * "*_model_name" preference: the entry whose archive matches, or the catalog's `recommended`
     * entry if nothing matches (preference never set, or names an archive no longer in the
     * catalog) -- mirroring the offline model selection's existing fallback-to-installed/first
     * behavior in MainActivity, just pure and testable here.
     */
    fun resolveActiveModel(catalog: List<Model>, selectedArchive: String): Model =
        catalog.firstOrNull { it.archive == selectedArchive }
            ?: catalog.firstOrNull { it.recommended }
            ?: catalog.first()

    /**
     * Installed-aware [resolveActiveModel] (#134): the resolution every local-cleanup caller
     * (service, ProcessTextActivity, and CleanupActivity's picker/subtitle) must share, so the UI
     * and the running service can never disagree about which model is active.
     *
     * An explicit selection wins whenever the archive is still in the catalog, even if not
     * installed -- the pre-existing semantic above, which keeps a deliberate pick (with its
     * download pending) from silently changing. With NO explicit selection the recommended entry
     * is only preferred when it is actually installed; otherwise ANY installed catalog entry wins
     * before falling back to the recommended one (nothing installed -- a fresh install, where
     * recommended is what onboarding will download).
     *
     * This exists because flipping which entry is `recommended` (#134's LFM2.5 -> mumble-cleanup
     * default change) would otherwise strand existing users: a device with LFM2.5 installed and
     * the "local_cleanup_model_name" preference never written used to resolve to LFM via two
     * *different* code paths (LocalCleanupProvider's constant fallback vs. the recommended
     * fallback above). After the flip those paths diverge, and any path landing on the
     * not-installed recommended entry makes [localCleanupModelFile] return null -- silently
     * disabling local cleanup on a device where it worked yesterday. Installed-ness is a lambda
     * so the selection stays pure and unit-testable without a [Context].
     */
    fun resolveActiveModel(catalog: List<Model>, selectedArchive: String, isInstalled: (Model) -> Boolean): Model {
        catalog.firstOrNull { it.archive == selectedArchive }?.let { return it }
        val recommended = catalog.firstOrNull { it.recommended } ?: catalog.first()
        if (isInstalled(recommended)) return recommended
        return catalog.firstOrNull(isInstalled) ?: recommended
    }

    /** SHA-256 of [file] as lowercase hex. */
    fun sha256(file: File): String = sha256(file) { false }

    private fun sha256(file: File, isCancelled: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { src ->
            val buf = ByteArray(16384)
            var n: Int
            while (src.read(buf).also { n = it } != -1) {
                if (isCancelled()) throw DownloadCancelledException()
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Throws [IOException] if [file]'s SHA-256 doesn't match [expectedSha256]. */
    fun verifyChecksum(file: File, expectedSha256: String) =
        verifyChecksum(file, expectedSha256) { false }

    private fun verifyChecksum(file: File, expectedSha256: String, isCancelled: () -> Boolean) {
        val actual = sha256(file, isCancelled)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw ChecksumMismatchException(expectedSha256, actual)
        }
    }

    /**
     * Extracts [archive] into a fresh [staging] directory, then atomically moves
     * the resulting `<archiveName>` directory into [finalDir] and writes the
     * completion marker last. Any prior contents of [finalDir] (e.g. a corrupt
     * install from before this fix) are replaced only once the new extraction
     * is verified good. On any failure, [staging] is removed and [finalDir] is
     * left untouched (or absent) — never left in a partially-written state.
     */
    fun extractAndInstall(
        archive: File, staging: File, finalDir: File, archiveName: String,
        isCancelled: () -> Boolean = { false },
    ) {
        try {
            staging.deleteRecursively()
            staging.mkdirs()
            extractTarBz2(archive, staging)

            val extractedRoot = File(staging, archiveName)
            if (!extractedRoot.isDirectory) {
                throw IOException("Archive did not produce expected directory: $archiveName")
            }

            if (isCancelled()) throw DownloadCancelledException()
            finalDir.parentFile?.mkdirs()
            installOverPrevious(finalDir) {
                // renameTo is atomic when staging/ and files/models/ share a filesystem
                // (the normal case for app-private storage); fall back to copy+delete
                // for the rare cross-filesystem case.
                if (!extractedRoot.renameTo(finalDir)) {
                    extractedRoot.copyRecursively(finalDir, overwrite = true)
                    extractedRoot.deleteRecursively()
                }
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Swap-preserving install (#88): moves any existing [finalDir] aside (marker removed first
     * so it can never read as installed), runs [placeNewInstall] to put the new content at
     * [finalDir], writes the completion marker, and only then discards the old install. If
     * placing the new install throws (disk full mid-copy, cross-filesystem fallback failure),
     * the previous good install is restored -- previously it had already been deleted, so a
     * failed upgrade destroyed a working model.
     */
    private fun installOverPrevious(finalDir: File, placeNewInstall: () -> Unit) {
        val previous = File(finalDir.parentFile, ".previous-${finalDir.name}")
        previous.deleteRecursively()
        val previousWasComplete = isInstalledDir(finalDir)
        if (finalDir.isDirectory) {
            completeMarker(finalDir).delete()
            if (!finalDir.renameTo(previous)) {
                // Can't move it aside (odd filesystem state) -- fall back to the old
                // delete-first behavior rather than failing the install outright.
                finalDir.deleteRecursively()
            }
        }
        try {
            placeNewInstall()
            if (!completeMarker(finalDir).createNewFile()) {
                throw IOException("Failed to write completion marker")
            }
            previous.deleteRecursively()
        } catch (e: Exception) {
            finalDir.deleteRecursively()
            if (previous.isDirectory && previous.renameTo(finalDir) && previousWasComplete) {
                // Reinstate the marker only for an install that was genuinely complete before --
                // restoring it for a corrupt leftover would upgrade garbage to "installed".
                completeMarker(finalDir).createNewFile()
            }
            throw e
        }
    }

    /**
     * Installs a single downloaded file (e.g. a `.gguf`) directly into [finalDir] under
     * [fileName], with no extraction step -- the local-cleanup-model counterpart to
     * [extractAndInstall] (#37). Same atomic-move-then-mark-complete shape: any prior contents of
     * [finalDir] are replaced only once the new file is in place, and the completion marker is
     * written last so a half-installed model never reads as installed.
     */
    fun installSingleFile(file: File, finalDir: File, fileName: String) {
        finalDir.parentFile?.mkdirs()
        installOverPrevious(finalDir) {
            finalDir.mkdirs()
            val dest = File(finalDir, fileName)
            // renameTo is atomic when cacheDir and filesDir share a filesystem (the normal case
            // for app-private storage); fall back to copy+delete for the rare cross-filesystem
            // case.
            if (!file.renameTo(dest)) {
                file.copyTo(dest, overwrite = true)
            }
        }
    }

    /** HTTP Range header value to resume a download whose partial file already
     *  has [existingLength] bytes on disk, or null if there's nothing to resume. */
    fun rangeHeaderFor(existingLength: Long): String? =
        if (existingLength > 0) "bytes=$existingLength-" else null

    /** Decides how to continue a download given what's already on disk
     *  ([existingLength]) and how the server responded to our Range request
     *  ([responseCode]). Only a 206 (Partial Content) confirms the server
     *  honored the range; any other code (e.g. 200) means it sent the whole
     *  file from scratch, so we must overwrite rather than append. */
    fun planResume(existingLength: Long, responseCode: Int): ResumePlan =
        if (existingLength > 0 && responseCode == 206) ResumePlan(offset = existingLength, append = true)
        else ResumePlan(offset = 0L, append = false)

    /** True when a resume attempt got 416 Range Not Satisfiable for a Range we actually sent:
     *  the partial file on disk is at/past the asset's full length (process death after the
     *  download completed but before checksum/install, or the asset changed upstream). Resuming
     *  that file can never succeed — every retry would 416 forever — so the partial must be
     *  deleted and the download restarted from byte 0 (#68). False when no Range was sent
     *  ([existingLength] == 0): a 416 with no Range is just a broken server response, and
     *  restarting on it would loop. */
    fun shouldRestartAfterRangeNotSatisfiable(existingLength: Long, responseCode: Int): Boolean =
        existingLength > 0 && responseCode == 416

    /** True when a 416 response's unsatisfied-range Content-Range header ("bytes", then star, slash, total) reports a total equal to what is
     *  already on disk -- i.e. the partial file is in fact the complete asset (#368). */
    fun isCompleteFromRangeNotSatisfiable(existingLength: Long, contentRange: String?): Boolean {
        val total = contentRange?.trim()?.takeIf { it.startsWith("bytes */") }
            ?.substringAfter("bytes */")?.toLongOrNull() ?: return false
        return existingLength > 0 && total == existingLength
    }

    data class ResumePlan(val offset: Long, val append: Boolean)

    /** Total size of the full download, combining [offset] (bytes already on
     *  disk when resuming) with what the response reports. Prefers the
     *  authoritative total from a `Content-Range: bytes start-end/total`
     *  header when present, falling back to offset + Content-Length. */
    fun computeTotalBytes(offset: Long, contentLength: Long, contentRange: String?): Long {
        contentRange?.substringAfterLast('/')?.toLongOrNull()?.let { return it }
        return if (contentLength >= 0) offset + contentLength else -1L
    }

    private val pinnedContentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|[*])")

    /**
     * [isCompleteLocally] is consulted only on a 416 for a Range we sent, when the response has no
     * usable unsatisfied-range Content-Range header. Real hosts (Hugging Face -> xet CDN) send NO
     * Content-Range on that 416 (verified with curl, #368), so the file itself has to prove it is
     * complete -- the caller passes a checksum probe.
     */
    private fun downloadFile(
        url: String, dest: File, isCancelled: () -> Boolean, onState: (DownloadState) -> Unit,
        isCompleteLocally: (File) -> Boolean = { false },
        pinnedSize: Long? = null,
        httpClient: OkHttpClient = client,
        onPinnedBytes: (offset: Long, downloaded: Long) -> Unit = { _, _ -> },
    ) {
        if (isCancelled()) throw DownloadCancelledException()
        val existingLength = if (dest.isFile) dest.length() else 0L
        val requestBuilder = Request.Builder().url(url)
        if (pinnedSize != null) requestBuilder.header("Accept-Encoding", "identity")
        rangeHeaderFor(existingLength)?.let { requestBuilder.header("Range", it) }

        // use{} guarantees the response is closed on every exit, including the HTTP-error and
        // empty-body throws below -- those paths leaked the connection before (#88), which
        // combined with the (since-fixed) 416 wedge to leak one connection per retry tap.
        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (isCancelled()) throw DownloadCancelledException()
            if (shouldRestartAfterRangeNotSatisfiable(existingLength, response.code)) {
                // The partial may simply be the whole file: a previous attempt downloaded every
                // byte and was then interrupted (worker stopped / process killed while hashing or
                // installing). Deleting it here made every such interruption restart at 0% --
                // forever if the interruption recurs at the same point (#368). A server MAY say so
                // via `Content-Range: bytes */<total>`, but the real hosts omit it, so otherwise
                // ask the caller whether the bytes on disk already match the pinned checksum.
                if (pinnedSize == null && isCompleteFromRangeNotSatisfiable(existingLength, response.header("Content-Range"))) {
                    logI("416 reports $existingLength bytes already complete; keeping file for verification")
                    onState(DownloadState.Downloading(1f))
                    return
                }
                if (isCompleteLocally(dest)) {
                    logI("416 without Content-Range; $existingLength bytes on disk match the pinned checksum")
                    onState(DownloadState.Downloading(1f))
                    return
                }
                // Without this, download()'s keep-partial-for-resume logic retains the stale file
                // forever and every future attempt fails with "HTTP 416" (#68).
                response.close()
                if (pinnedSize == null) dest.delete() else Files.delete(dest.toPath())
                downloadFile(url, dest, isCancelled, onState, isCompleteLocally, pinnedSize, httpClient, onPinnedBytes)
                // Recurses at most once: no partial -> no Range header.
                return
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body

            val plan = planResume(existingLength, response.code)
            if (pinnedSize != null && response.code == 206) {
                val range = response.header("Content-Range")?.let(pinnedContentRange::matchEntire)
                val start = range?.groupValues?.get(1)?.toLongOrNull()
                val end = range?.groupValues?.get(2)?.toLongOrNull()
                val size = range?.groupValues?.get(3)
                if (start != plan.offset || end == null || end !in plan.offset until pinnedSize ||
                    (size != "*" && size?.toLongOrNull() != pinnedSize)
                ) {
                    if (!plan.append) throw IOException("Unexpected companion Content-Range")
                    response.close()
                    Files.delete(dest.toPath())
                    downloadFile(url, dest, isCancelled, onState, isCompleteLocally, pinnedSize, httpClient, onPinnedBytes)
                    return
                }
            }
            val total = pinnedSize ?: computeTotalBytes(plan.offset, body.contentLength(), response.header("Content-Range"))
            var downloaded = plan.offset
            if (pinnedSize != null) onPinnedBytes(plan.offset, downloaded)

            body.byteStream().use { src ->
                FileOutputStream(dest, plan.append).use { dst ->
                    val buf = ByteArray(16384)
                    while (true) {
                        if (pinnedSize != null && downloaded < pinnedSize && isCancelled()) {
                            throw DownloadCancelledException()
                        }
                        // Read at most one byte past the pin to detect an oversized body.
                        val readLimit = if (pinnedSize == null) buf.size
                        else minOf(buf.size.toLong(), pinnedSize - downloaded + 1).toInt()
                        val n = src.read(buf, 0, readLimit)
                        if (n == -1) break
                        // Abort promptly on cancellation (L10): the partial file is left on disk so a
                        // later re-download resumes it via Range instead of restarting from byte 0.
                        if (isCancelled()) throw DownloadCancelledException()
                        if (pinnedSize != null && n > pinnedSize - downloaded) {
                            throw ChecksumMismatchException("$pinnedSize bytes", "more than $pinnedSize bytes")
                        }
                        dst.write(buf, 0, n)
                        downloaded += n
                        if (pinnedSize != null) onPinnedBytes(plan.offset, downloaded)
                        else if (total > 0)
                            onState(DownloadState.Downloading(downloaded.toFloat() / total))
                    }
                }
            }
            // A stream that ends early without an error would otherwise reach the checksum step
            // as a "complete" file, fail verification and be thrown away. Fail as a plain
            // (retryable) IOException instead and keep the partial for Range resume.
            if (total > 0 && downloaded != total) {
                throw IOException("Download ended early: got $downloaded of $total bytes")
            }
        }
    }

    /** Extract tar.bz2 to outDir. Validates paths to prevent traversal. */
    fun extractTarBz2(archive: File, outDir: File) {
        outDir.mkdirs()
        // The outer FileInputStream is in its own use{} so it still closes if the BZip2
        // constructor throws on a corrupt file (#88) -- previously only `tar` was managed.
        FileInputStream(archive).use { fileIn ->
            TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(fileIn))).use { tar ->
                // Compare against the canonical path *with* a trailing separator: a bare
                // startsWith let an entry canonicalizing to a sibling directory whose name
                // merely starts with outDir's string pass (#88; defense-in-depth -- catalog
                // downloads are SHA-256-pinned before extraction).
                val outRoot = outDir.canonicalPath + File.separator
                generateSequence { tar.nextEntry }.forEach { entry ->
                    val dest = File(outDir, entry.name)
                    val destPath = dest.canonicalPath
                    require(destPath == outDir.canonicalPath || destPath.startsWith(outRoot)) {
                        "Path traversal: ${entry.name}"
                    }
                    if (entry.isDirectory) dest.mkdirs()
                    else {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { tar.copyTo(it) }
                    }
                }
            }
        }
    }
}
