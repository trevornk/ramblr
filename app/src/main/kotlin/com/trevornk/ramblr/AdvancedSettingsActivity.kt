package com.trevornk.ramblr

import android.content.Intent
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat

/** Entry points to the existing editors for manual dictation settings. */
class AdvancedSettingsActivity : BaseSettingsActivity() {
    private lateinit var chainSub: TextView
    private lateinit var fallbackSub: TextView
    private lateinit var recognitionSub: TextView
    private lateinit var livePreviewSub: TextView
    private lateinit var cloudLiveSub: TextView
    private lateinit var cleanupSub: TextView
    private lateinit var promptsSub: TextView
    private lateinit var perAppSub: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = vertical(0, 0)

        root.addView(TextView(this).apply {
            text = getString(R.string.dictation_advanced_title)
            textSize = 32f
            setPadding(dp(24), dp(64), dp(24), dp(16))
            ViewCompat.setAccessibilityHeading(this, true)
        })

        root.addView(settingsRow(
            getString(R.string.dictation_guided_title),
            getString(R.string.dictation_guided_subtitle),
        ) {
            startActivity(Intent(this, DictationPresetsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        })

        root.addView(heading("Providers and routing"))
        root.addView(settingsRow("Cloud provider chain", "",
            details = "Edit recognition and cleanup models, endpoints, provider order, and enabled tasks.",
        ) {
            startActivity(Intent(this, CloudProviderActivity::class.java))
        }.also { chainSub = it.findViewWithTag("subtitle") })
        root.addView(settingsRow("Fallback behavior", "") {
            startActivity(CloudProviderActivity.fallbackIntent(this))
        }.also { fallbackSub = it.findViewWithTag("subtitle") })

        root.addView(heading("Speech recognition"))
        root.addView(settingsRow("Speech recognition", "",
            details = "Choose cloud or on-device recognition and manage on-device models.",
        ) {
            startActivity(Intent(this, TranscriptionActivity::class.java))
        }.also { recognitionSub = it.findViewWithTag("subtitle") })
        root.addView(settingsRow("Language and on-device tuning", "Dictation language, local threads, and Canary language") {
            startActivity(TranscriptionActivity.languageIntent(this))
        })
        root.addView(settingsRow("Live preview", "") {
            startActivity(Intent(this, LivePreviewActivity::class.java))
        }.also { livePreviewSub = it.findViewWithTag("subtitle") })
        root.addView(settingsRow("Live cloud transcription", "") {
            startActivity(TranscriptionActivity.cloudLiveIntent(this))
        }.also { cloudLiveSub = it.findViewWithTag("subtitle") })

        root.addView(heading("AI cleanup and styles"))
        root.addView(settingsRow("AI cleanup", "",
            details = "Turn cleanup on or off and choose cloud cleanup or an on-device cleanup model.",
        ) {
            startActivity(Intent(this, CleanupActivity::class.java))
        }.also { cleanupSub = it.findViewWithTag("subtitle") })
        root.addView(settingsRow("Prompts and styles", "") {
            startActivity(Intent(this, StyleManagerActivity::class.java))
        }.also { promptsSub = it.findViewWithTag("subtitle") })
        root.addView(settingsRow("Per-app styles", "") {
            startActivity(CleanupActivity.perAppStylesIntent(this))
        }.also { perAppSub = it.findViewWithTag("subtitle") })

        root.addView(heading("Vocabulary and snippets"))
        root.addView(settingsRow("Words and snippets", "Edit personal vocabulary and manage suggestions") {
            startActivity(BehaviorActivity.intent(this, BehaviorActivity.Section.WORDS))
        })
        root.addView(settingsRow("Snippets", "Manage text expansion snippets") {
            startActivity(Intent(this, SnippetManagerActivity::class.java))
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        val chain = ProviderChainStore.load(this)
        val routes = currentDictationRoutes(this, presetReadiness(this))
        val cleanupOn = PostProcessingToggle.isEnabled(this)
        val cloudCleanup = CloudFeatureToggle.cleanupEnabled(this)

        chainSub.text = chain.entries.filter { it.kind != ProviderKind.LOCAL }
            .joinToString("\n") { entry ->
                val tasks = buildList {
                    if (entry.useForTranscription && entry.kind.supportsTranscription()) add("Recognition")
                    if (entry.useForCleanup && entry.kind.supportsCleanup()) add("Cleanup")
                }
                val status = when {
                    !entry.enabled -> "Disabled"
                    tasks.isEmpty() -> "No tasks enabled"
                    else -> tasks.joinToString(", ")
                }
                "${redactedProviderLabel(entry)} · $status"
            }.ifEmpty { "No cloud providers in the chain" }

        val localFallback = if (DictationModeToggle.allowLocalFallback(this)) "On" else "Off"
        val cloudFallback = if (DictationModeToggle.allowCloudFallback(this)) "On" else "Off"
        fallbackSub.text = "Cloud to on-device · $localFallback\nOn-device to cloud · $cloudFallback"
        recognitionSub.text = routes.recognition
        val useLocal = prefs().getBoolean("use_local", true)
        val cloudLiveOn = CloudLiveToggle.isEnabled(this)
        val hasGemini = cloudLiveOn && ProviderCredentialStore.isConfiguredForKind(this, chain, ProviderKind.GEMINI)
        livePreviewSub.text = LivePreviewActivity.subtitle(this).let {
            if (it == "On · Cloud Live" && (useLocal || !hasGemini)) "On · Cloud Live setup needed" else it
        }
        cloudLiveSub.text = cloudLiveSubtitleText(cloudLiveOn, useLocal, hasGemini)
        cleanupSub.text = routes.cleanup
        promptsSub.text = when {
            !cleanupOn -> "AI cleanup is off. Saved prompts and styles are inactive."
            !cloudCleanup -> "On-device cleanup uses its own prompt."
            else -> "Manage cleanup styles, custom prompts, and the quick menu"
        }
        perAppSub.text = when {
            !cleanupOn -> "AI cleanup is off. Saved per-app styles are inactive."
            !cloudCleanup -> "On-device cleanup uses its own prompt."
            PerAppPersonaToggle.isEnabled(this) -> "On"
            else -> "Off"
        }
    }

    private fun heading(title: String) = sectionHeader(title).apply {
        ViewCompat.setAccessibilityHeading(this, true)
    }
}
