package com.trevornk.ramblr

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import java.time.LocalDate
import java.time.ZoneId

/**
 * Whether saving an edit to a chain entry must clear its stored per-entry key: true only when an
 * existing OPENAI entry moves from a legacy-eligible (default OpenAI) endpoint to a non-eligible
 * custom endpoint and the user did not paste a new key.
 */
internal fun shouldClearKeyOnBaseUrlChange(
    existing: ProviderChainEntry?,
    newBaseUrlOverride: String?,
    enteredKey: String,
): Boolean =
    existing != null &&
        existing.kind == ProviderKind.OPENAI &&
        enteredKey.isBlank() &&
        ProviderCredentialStore.canUseLegacyKey(existing.kind, existing.baseUrlOverride) &&
        !ProviderCredentialStore.canUseLegacyKey(existing.kind, newBaseUrlOverride)

/**
 * The unified "Cloud" provider-chain screen (#95 Phase 3): the single surface that replaces the
 * scattered credential UI previously spread across CleanupActivity's Cloud radio + contextual
 * OpenAI key row, TranscriptionActivity's cloud switch + contextual OpenAI key row, and
 * AdvancedActivity's separate waterfall editor (3 hardcoded credential rows + step list).
 *
 * Architecture (Opus-authored, approved by Trevor): one ordered [ProviderChain], shared across
 * transcription + cleanup, resolved by capability (see [ProviderChain.capableEntriesFor] /
 * [ProviderChainRuntime]). A normal user's chain has one entry and it just works for both
 * features; a power user adds/reorders more entries and that ordering IS the failover waterfall
 * -- there is no separate editor. [ProviderKind.LOCAL] is the undeletable floor, never a row a
 * user can add/remove here.
 *
 * Registered as its own Activity (not folded into CleanupActivity/TranscriptionActivity) because
 * the whole point of this phase is that credential/chain management is no longer a per-feature
 * concern -- giving it a dedicated top-level MainActivity category row matches the #94 restructure's
 * existing Activity-per-category convention and is the most direct expression of "one Cloud
 * screen, not scattered per-feature bits".
 */
class CloudProviderActivity : BaseSettingsActivity() {

    private lateinit var chainContainer: LinearLayout
    private lateinit var emptyStateView: View
    private lateinit var cloudTranscriptionSwitch: MaterialSwitch
    private lateinit var cloudTranscriptionRowSub: TextView
    private lateinit var cloudCleanupSwitch: MaterialSwitch
    private lateinit var cloudCleanupRowSub: TextView
    private lateinit var selectionVoiceCloudSwitch: MaterialSwitch
    private lateinit var selectionVoiceCloudRowSub: TextView
    private lateinit var localFallbackSwitch: MaterialSwitch
    private lateinit var localFallbackRowSub: TextView
    private lateinit var cloudFallbackSwitch: MaterialSwitch
    private lateinit var cloudFallbackRowSub: TextView

    /** Provider kinds a user can manually add here. LOCAL is the implicit floor (never a
     *  manually-added row). OMNIROUTE only appears once a base URL has been supplied via
     *  local.properties (see OmniRoute.kt) -- on a public/unconfigured build there's nothing
     *  useful to add it as, so it's simply not offered rather than shown as a dead option. An
     *  already-existing (e.g. migrated) OMNIROUTE entry can still be edited even when hidden
     *  from "Add provider", since [existing] bypasses this list entirely for edit dialogs. */
    private val addableKinds = listOfNotNull(
        ProviderKind.OPENAI,
        ProviderKind.ANTHROPIC,
        ProviderKind.GEMINI,
        ProviderKind.OMNIROUTE.takeIf { OmniRoute.isConfigured },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = vertical(0, 0)

        root.addView(TextView(this).apply {
            text = "Cloud providers"
            textSize = 32f
            setPadding(dp(24), dp(64), dp(24), dp(24))
        })

        root.addView(explainer(
            "Your cloud providers, in order. Transcription and cleanup each use the first " +
                "one that can do the job. On-device always works as a base, no setup needed."
        ))

        root.addView(sectionHeader("Cloud provider chain"))

        chainContainer = vertical(0)
        root.addView(chainContainer)

        emptyStateView = TextView(this).apply {
            text = "No cloud providers configured yet. On-device transcription and cleanup are used instead."
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(dp(24), dp(4), dp(24), dp(12))
        }
        root.addView(emptyStateView)

        root.addView(settingsRow("Add provider", addableKindsSummary(), indent = 0) {
            promptAddOrEditEntry(null) { newEntry -> saveChain(ProviderChainEditing.addCloud(currentChain().entries, newEntry)) }
        })

        val fallbackHeading = sectionHeader("Fallback behavior").also { root.addView(it) }
        root.addView(explainer("What happens when the chosen provider fails."))

        localFallbackSwitch = MaterialSwitch(this).apply { isClickable = false }
        val localFallbackRow = settingsRow(
            "Fall back to on-device if cloud fails", localFallbackSubtitle(), localFallbackSwitch
        ) { onToggleLocalFallback(!localFallbackSwitch.isChecked) }
        localFallbackRowSub = localFallbackRow.findViewWithTag("subtitle")
        root.addView(localFallbackRow)

        cloudFallbackSwitch = MaterialSwitch(this).apply { isClickable = false }
        val cloudFallbackRow = settingsRow(
            "Fall back to cloud if on-device fails", cloudFallbackSubtitle(), cloudFallbackSwitch
        ) { onToggleCloudFallback(!cloudFallbackSwitch.isChecked) }
        cloudFallbackRowSub = cloudFallbackRow.findViewWithTag("subtitle")
        root.addView(cloudFallbackRow)

        root.addView(settingsRow(
            getString(R.string.dictation_guided_title),
            getString(R.string.dictation_guided_subtitle),
        ) {
            startActivity(Intent(this, DictationPresetsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        })

        root.addView(sectionHeader("Mix and match"))
        root.addView(explainer("Choose where transcription and cleanup run independently."))

        cloudTranscriptionSwitch = MaterialSwitch(this).apply { isClickable = false }
        val transcriptionRow = settingsRow(
            "Transcription", cloudTranscriptionSubtitle(), cloudTranscriptionSwitch
        ) { onToggleCloudTranscription(!cloudTranscriptionSwitch.isChecked) }
        cloudTranscriptionRowSub = transcriptionRow.findViewWithTag("subtitle")
        root.addView(transcriptionRow)

        cloudCleanupSwitch = MaterialSwitch(this).apply { isClickable = false }
        val cleanupRow = settingsRow(
            "Cleanup", cloudCleanupSubtitle(), cloudCleanupSwitch
        ) { onToggleCloudCleanup(!cloudCleanupSwitch.isChecked) }
        cloudCleanupRowSub = cleanupRow.findViewWithTag("subtitle")
        root.addView(cleanupRow)

        selectionVoiceCloudSwitch = MaterialSwitch(this).apply { isClickable = false }
        val selectionVoiceRow = settingsRow(
            "Edit selected text by voice (sends text to your cloud providers)",
            selectionVoiceCloudSubtitle(),
            selectionVoiceCloudSwitch,
        ) { onToggleSelectionVoiceCloud(!selectionVoiceCloudSwitch.isChecked) }
        selectionVoiceCloudRowSub = selectionVoiceRow.findViewWithTag("subtitle")
        root.addView(selectionVoiceRow)

        root.addView(sectionHeader("Live Preview"))
        root.addView(settingsRow(
            "Live Preview",
            "The streaming model is always on-device. With Live cloud transcription on (under Speech recognition), Cloud Live supplies the live text instead"
        ).apply {
            isEnabled = false
            alpha = 0.6f
        })

        // "Live cloud transcription" (#233) moved to the Recognition screen, next to the other
        // cloud transcription options; it still reads the Gemini key from the chain above.

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
            if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_SHOW_FALLBACK, false)) {
                post { scrollTo(0, fallbackHeading.top) }
            }
        })

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun currentChain(): ProviderChain = ProviderChainStore.load(this)

    private fun saveChain(entries: List<ProviderChainEntry>) {
        ProviderChainStore.save(this, ProviderChain(entries))
        refresh()
    }

    private fun refresh() {
        val chain = currentChain()
        refreshChainRows(chain)

        cloudTranscriptionSwitch.isChecked = !prefs().getBoolean("use_local", true)
        cloudTranscriptionRowSub.text = cloudTranscriptionSubtitle()

        cloudCleanupSwitch.isChecked = CloudFeatureToggle.cleanupEnabled(this)
        cloudCleanupRowSub.text = cloudCleanupSubtitle()

        selectionVoiceCloudSwitch.isChecked = SelectionVoiceCloudConsent.isGranted(this)
        selectionVoiceCloudRowSub.text = selectionVoiceCloudSubtitle()

        localFallbackSwitch.isChecked = DictationModeToggle.allowLocalFallback(this)
        localFallbackRowSub.text = localFallbackSubtitle()
        cloudFallbackSwitch.isChecked = DictationModeToggle.allowCloudFallback(this)
        cloudFallbackRowSub.text = cloudFallbackSubtitle()
    }

    /** Only cloud-capable entries are ever shown as rows here: LOCAL is the undeletable floor
     *  (see kdoc above and [ProviderChain.withLocalFloor]) and this screen is specifically titled
     *  "Cloud provider chain" -- rendering it alongside real cloud entries with the same
     *  edit/reorder/remove controls previously let it be deleted here by mistake (Trevor hit this
     *  live: removing "Local" from this list broke on-device cleanup, since the LOCAL entry *is*
     *  what makes Local cleanup/transcription work, not a redundant display of it). Local's
     *  presence is instead communicated by the always-visible explainer text above
     *  ("On-device always works underneath, with no setup needed.") -- no separate row needed. */
    private fun refreshChainRows(chain: ProviderChain) {
        chainContainer.removeAllViews()
        // Pair each cloud entry with its real index in the full (unfiltered) chain -- edit/move/
        // remove all operate on ProviderChainEditing against currentChain().entries, so they need
        // the true index, not cloudEntries' own filtered position.
        val cloudEntries = chain.entries.withIndex().filter { it.value.kind != ProviderKind.LOCAL }
        if (cloudEntries.isEmpty()) {
            emptyStateView.visibility = View.VISIBLE
            return
        }
        emptyStateView.visibility = View.GONE
        cloudEntries.forEachIndexed { displayPosition, (realIndex, entry) ->
            chainContainer.addView(buildChainEntryRow(entry, realIndex, displayPosition, cloudEntries.size))
        }
    }

    private fun buildChainEntryRow(entry: ProviderChainEntry, index: Int, displayPosition: Int, total: Int): View {
        val row = vertical(0).apply { setPadding(dp(24), dp(10), dp(24), dp(10)) }

        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topLine.addView(TextView(this).apply {
            text = "${displayPosition + 1}. ${entryLabel(entry)} \u00b7 ${entry.model}" +
                if (entry.kind.supportsTranscription()) " \u00b7 STT: ${entry.transcriptionModel ?: transcriptionDefaultFor(entry.kind)}" else ""
            textSize = 16f
            setTextColor(attrColor(android.R.attr.textColorPrimary))
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f)
            setOnClickListener {
                promptAddOrEditEntry(entry) { updated ->
                    saveChain(ProviderChainEditing.replace(currentChain().entries, index, updated))
                }
            }
        })
        row.addView(topLine)

        row.addView(TextView(this).apply {
            text = "key: ${credentialSummary(entry)}"
            textSize = 13f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(0, dp(2), 0, dp(2))
        })

        RetiringModels.noticeFor(entry, LocalDate.now(ZoneId.of("America/Chicago")))?.let { notice ->
            row.addView(TextView(this).apply {
                text = notice
                textSize = 13f
                setTextColor(attrColor(androidx.appcompat.R.attr.colorError))
                setPadding(0, dp(2), 0, dp(4))
            })
        }

        row.addView(TextView(this).apply {
            text = ProviderChainEditing.capabilityBadgeText(entry)
            textSize = 13f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(0, 0, 0, dp(4))
        })

        // #274: per-row enable switch. LOCAL never appears as a row here (see refreshChainRows'
        // kdoc), so this can never disable the undeletable floor -- the invariant the fallback
        // toggles above already guarantee stays intact.
        val enabledRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        enabledRow.addView(TextView(this).apply {
            text = "Enabled"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f)
        })
        enabledRow.addView(MaterialSwitch(this).apply {
            isChecked = entry.enabled
            setOnCheckedChangeListener { _, checked ->
                saveChain(ProviderChainEditing.replace(currentChain().entries, index, entry.copy(enabled = checked)))
            }
        })
        row.addView(enabledRow)

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttonRow.addView(chainButton("edit") {
            promptAddOrEditEntry(entry) { updated ->
                saveChain(ProviderChainEditing.replace(currentChain().entries, index, updated))
            }
        })
        buttonRow.addView(chainButton("\u25b2") {
            saveChain(ProviderChainEditing.moveCloudUp(currentChain().entries, index))
        }.apply { isEnabled = displayPosition > 0 })
        buttonRow.addView(chainButton("\u25bc") {
            saveChain(ProviderChainEditing.moveCloudDown(currentChain().entries, index))
        }.apply { isEnabled = displayPosition < total - 1 })
        buttonRow.addView(chainButton("\u2715") {
            confirmRemoveEntry(entry, index)
        })
        row.addView(buttonRow)

        return row
    }

    private fun chainButton(label: String, onClick: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
            text = label
            textSize = 12f
            insetTop = 0
            insetBottom = 0
            setOnClickListener { onClick() }
        }

    private fun confirmRemoveEntry(entry: ProviderChainEntry, index: Int) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Remove ${entryLabel(entry)}?")
            .setMessage("This removes it from the provider chain and clears its saved key.")
            .setPositiveButton("Remove") { _, _ ->
                // #274: an entry's key now lives in its own per-entry slot, so "keep the key in
                // case you add it back" (the old per-kind-slot behavior) is no longer a
                // meaningful safety net -- a NEW entry gets a fresh id/slot regardless, so the
                // old key would just become permanently orphaned, encrypted storage nobody can
                // ever reach again. Clearing it here is the honest behavior the dialog now states.
                ProviderCredentialStore.clear(this, entry)
                saveChain(ProviderChainEditing.remove(currentChain().entries, index))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun credentialSummary(entry: ProviderChainEntry): String {
        val value = ProviderCredentialStore.getOrLegacy(this, entry)
        return if (value.isBlank()) "not set" else ProviderCredentialStore.maskForDisplay(value)
    }

    /** Human-readable summary of [addableKinds] for the "Add provider" row subtitle, so it
     *  reflects whichever kinds are actually offered (e.g. omits OmniRoute when unconfigured)
     *  instead of a hardcoded string that could drift out of sync. */
    private fun addableKindsSummary(): String = addableKinds.joinToString(" / ", transform = ::providerLabel)

    private fun providerLabel(kind: ProviderKind): String = when (kind) {
        ProviderKind.OPENAI -> "OpenAI"
        ProviderKind.ANTHROPIC -> "Anthropic"
        ProviderKind.GEMINI -> "Gemini"
        ProviderKind.OMNIROUTE -> "OmniRoute"
        ProviderKind.LOCAL -> "Local (on-device)"
    }

    /** Display label for a chain row/dialog title (#275): a preset entry (Groq/OpenRouter) shows
     *  its preset label instead of the generic kind label its [ProviderChainEntry.kind] would
     *  otherwise give (both presets are plain OPENAI-kind entries under the hood). */
    private fun entryLabel(entry: ProviderChainEntry): String = ProviderPresets.displayLabel(entry, ::providerLabel)

    /** Shipped transcription default for [kind], for display when an entry's
     *  [ProviderChainEntry.transcriptionModel] is null (#101/#102: mirrors
     *  [CleanupDestination]'s private `defaultTranscriptionModelFor` -- duplicated rather than
     *  exposed there since this is a display-only concern local to this row/dialog, not a
     *  cross-file API). Only meaningful for [ProviderKind.supportsTranscription] kinds. */
    private fun transcriptionDefaultFor(kind: ProviderKind): String = when (kind) {
        ProviderKind.GEMINI -> GeminiTranscriberClient.DEFAULT_MODEL
        else -> TranscriberClient.DEFAULT_MODEL
    }

    // --- Add / edit provider dialog ---

    /** The catalog backing the model picker (#98): bundled/cached immediately, refreshed in the
     *  background by [ModelCatalogStore.currentCatalog] if stale. Loaded once per dialog open
     *  rather than per-kind-change so switching the provider radio in "Add provider" doesn't
     *  re-hit the cache repeatedly. */
    private fun loadCatalogForDialog(): List<ModelCatalogEntry> = ModelCatalogStore.currentCatalog(this)

    /** One model in the add/edit dialog: the name in bold with its tier, then the price and the
     *  curated description on their own smaller, lighter lines, instead of one run-on block. */
    private fun modelOption(entry: ModelCatalogEntry) = MaterialRadioButton(this).apply {
        val secondary = attrColor(android.R.attr.textColorSecondary)
        val primary = attrColor(com.google.android.material.R.attr.colorPrimary)
        val span = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        text = android.text.SpannableStringBuilder().apply {
            append(entry.displayName, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), span)
            append("  ")
            append(ModelCatalogResolver.tierBadge(entry.tier), android.text.style.ForegroundColorSpan(primary), span)
            ModelCatalogResolver.priceLabel(entry)?.let { price ->
                append("\n")
                val start = length
                append(price)
                setSpan(android.text.style.RelativeSizeSpan(0.85f), start, length, span)
                setSpan(android.text.style.ForegroundColorSpan(secondary), start, length, span)
            }
            append("\n")
            val start = length
            append(entry.description)
            setSpan(android.text.style.RelativeSizeSpan(0.85f), start, length, span)
            setSpan(android.text.style.ForegroundColorSpan(secondary), start, length, span)
        }
        id = View.generateViewId()
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(paddingLeft + dp(4), dp(10), paddingRight, dp(10))
        buttonTintList = ColorStateList.valueOf(primary)
    }

    private fun promptAddOrEditEntry(existing: ProviderChainEntry?, onSave: (ProviderChainEntry) -> Unit) {
        val catalog = loadCatalogForDialog()
        val container = vertical(dp(24), dp(8))

        val radioGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        // #275: "Add provider" offers plain kinds AND curated presets (Groq/OpenRouter) in one
        // mutually-exclusive list. A preset selection is still a plain ProviderKind.OPENAI entry
        // under the hood (see ProviderPresets' kdoc) -- it's distinguished by presetId, not kind,
        // so both plain-OpenAI and preset options share addableKinds[0]'s existing OPENAI slot
        // without duplicating it.
        data class DialogSelection(val label: String, val kind: ProviderKind, val presetId: String?)
        val selections = addableKinds.map { kind -> DialogSelection(providerLabel(kind), kind, null) } +
            ProviderPresets.ALL.map { preset -> DialogSelection(preset.displayLabel, preset.kind, preset.id) }
        val initialSelectionIndex = existing?.let { e -> selections.indexOfFirst { it.kind == e.kind && it.presetId == e.presetId } }
            ?.takeIf { it >= 0 } ?: 0
        val radioButtons = selections.mapIndexed { i, selection ->
            MaterialRadioButton(this).apply {
                text = selection.label
                id = View.generateViewId()
                isChecked = i == initialSelectionIndex
                buttonTintList = ColorStateList.valueOf(attrColor(com.google.android.material.R.attr.colorPrimary))
            }
        }
        radioButtons.forEach { radioGroup.addView(it) }
        // Editing an existing entry can't change its kind -- capability facts (which task
        // checkboxes are even offered) and the model catalog are both kind-specific; only "Add
        // provider" offers a live picker. (#274: credentials are now per-entry, not per-kind, so
        // that particular old reason no longer applies, but changing an existing entry's kind
        // out from under its already-chosen models/participation would need a bigger redesign
        // than this dialog does today.)
        if (existing != null) radioButtons.forEach { it.isEnabled = false }
        container.addView(radioGroup)

        fun selectedIndex() = radioButtons.indexOfFirst { it.isChecked }.takeIf { it >= 0 } ?: 0
        fun selectedKind() = selections.getOrElse(selectedIndex()) { selections[0] }.kind
        fun selectedPresetId() = selections.getOrElse(selectedIndex()) { selections[0] }.presetId

        // --- Model picker (#98): replaces the old free-text model EditText with catalog radio
        // options (tier badge + description), reusing existing curated data instead of a blind
        // typed string. Rebuilt whenever the selected provider kind changes, since the catalog
        // is keyed by ProviderKind.
        container.addView(TextView(this).apply {
            text = "Cleanup model"
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(4))
        })
        val modelPickerContainer = vertical(0)
        container.addView(modelPickerContainer)

        // Hidden advanced escape hatch (#98): a hand-typed model id, only revealed via the
        // disclosure below. Pre-filled + auto-expanded when the existing entry's model isn't a
        // recognized catalog id for its kind (e.g. a retired id, or a value only reachable
        // through this same escape hatch previously).
        val advancedModelInput = EditText(this).apply {
            hint = "Custom model id (untested, unsupported)"
            setText(existing?.model ?: "")
        }
        val advancedSection = vertical(0).apply {
            visibility = View.GONE
            addView(TextView(this@CloudProviderActivity).apply {
                text = "Unsupported: typos or retired model ids will fail at call time with no extra validation."
                textSize = 12f
                setTextColor(attrColor(android.R.attr.textColorSecondary))
                setPadding(0, 0, 0, dp(4))
            })
            addView(advancedModelInput)
        }
        container.addView(TextView(this).apply {
            text = "Advanced: enter a custom model id"
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(0, dp(8), 0, dp(4))
            setOnClickListener { advancedSection.visibility = View.VISIBLE }
        })
        container.addView(advancedSection)

        // Radio-selected catalog model id, or null if none picked yet (fresh "Add provider"
        // dialog before the group is first built, or the advanced field is in control instead).
        var pickedModelId: String? = null
        val modelRadioGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }

        fun rebuildModelPicker(kind: ProviderKind, presetId: String?) {
            modelPickerContainer.removeAllViews()
            modelRadioGroup.removeAllViews()
            // ModelUseCase.CLEANUP filter (#104): entriesFor(catalog, kind) alone returns EVERY
            // catalog entry for kind regardless of use case, including transcription-only entries
            // like gpt-transcribe -- the mirror-image of the #101/#102 bug this same
            // provider-chain rework fixed on the transcription side. Without this filter, picking
            // an ASR-only model here saves it as entry.model (the cleanup model), which then gets
            // POSTed to /v1/chat/completions and fails at call time. Matches the same
            // ModelUseCase.TRANSCRIPTION filtering already applied to the transcription picker
            // below (rebuildTranscriptionPicker). [presetId] (#275) scopes to a preset's own
            // curated models (Groq/OpenRouter), never direct OpenAI's, when set.
            val entries = ModelCatalogResolver.entriesFor(catalog, kind, ModelUseCase.CLEANUP, presetId)
            val existingModel = existing?.model
            val existingIsCatalogModel = existingModel != null && entries.any { it.modelId == existingModel }
            pickedModelId = existingModel?.takeIf { existingIsCatalogModel }
                ?: entries.firstOrNull()?.modelId

            entries.forEach { entry ->
                val row = modelOption(entry).apply {
                    isChecked = entry.modelId == pickedModelId
                    setOnClickListener {
                        pickedModelId = entry.modelId
                        advancedSection.visibility = View.GONE
                    }
                }
                modelRadioGroup.addView(row)
            }
            modelPickerContainer.addView(modelRadioGroup)

            // Existing entry with an off-catalog model: nothing in the picker matches, so open
            // the advanced field pre-filled instead of silently defaulting to a different model.
            if (existingModel != null && !existingIsCatalogModel) {
                advancedSection.visibility = View.VISIBLE
                pickedModelId = null
            }
        }

        rebuildModelPicker(existing?.kind ?: selectedKind(), existing?.presetId ?: selectedPresetId())

        // --- Transcription model picker (#101/#102): a SEPARATE model choice from the cleanup
        // picker above, only shown for kinds where ProviderKind.supportsTranscription() is
        // true. Cleanup and transcription are disjoint model namespaces on the same provider --
        // sharing one picker/field for both was the actual root cause of #102 (a cleanup model
        // id like "gpt-5.4-nano" silently sent to /v1/audio/transcriptions, which needs
        // "gpt-transcribe"). Container starts empty; rebuiltTranscriptionPicker
        // fills it in only when the currently-selected kind actually supports transcription.
        val transcriptionSectionHeader = TextView(this).apply {
            text = "Transcription model"
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(4))
            visibility = View.GONE
        }
        container.addView(transcriptionSectionHeader)
        val transcriptionPickerContainer = vertical(0)
        container.addView(transcriptionPickerContainer)
        var pickedTranscriptionModelId: String? = null
        val transcriptionRadioGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }

        val advancedTranscriptionModelInput = EditText(this).apply {
            hint = "Custom transcription model id (untested, unsupported)"
            setText(existing?.transcriptionModel ?: "")
        }
        val advancedTranscriptionSection = vertical(0).apply {
            visibility = View.GONE
            addView(TextView(this@CloudProviderActivity).apply {
                text = "Unsupported: typos or retired model ids will fail at call time with no extra validation."
                textSize = 12f
                setTextColor(attrColor(android.R.attr.textColorSecondary))
                setPadding(0, 0, 0, dp(4))
            })
            addView(advancedTranscriptionModelInput)
        }
        val advancedTranscriptionToggle = TextView(this).apply {
            text = "Advanced: enter a custom transcription model id"
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(0, dp(8), 0, dp(4))
            visibility = View.GONE
            setOnClickListener { advancedTranscriptionSection.visibility = View.VISIBLE }
        }
        container.addView(advancedTranscriptionToggle)
        container.addView(advancedTranscriptionSection)

        fun rebuildTranscriptionPicker(kind: ProviderKind, presetId: String?) {
            transcriptionPickerContainer.removeAllViews()
            transcriptionRadioGroup.removeAllViews()
            val supportsTranscription = kind.supportsTranscription() && kind != ProviderKind.LOCAL
            transcriptionSectionHeader.visibility = if (supportsTranscription) View.VISIBLE else View.GONE
            advancedTranscriptionToggle.visibility = if (supportsTranscription) View.VISIBLE else View.GONE
            if (!supportsTranscription) {
                advancedTranscriptionSection.visibility = View.GONE
                pickedTranscriptionModelId = null
                return
            }

            val entries = ModelCatalogResolver.entriesFor(catalog, kind, ModelUseCase.TRANSCRIPTION, presetId)
            val existingModel = existing?.takeIf { it.kind == kind }?.transcriptionModel
            val existingIsCatalogModel = existingModel != null && entries.any { it.modelId == existingModel }
            pickedTranscriptionModelId = existingModel?.takeIf { existingIsCatalogModel }
                ?: entries.firstOrNull()?.modelId

            entries.forEach { entry ->
                val row = modelOption(entry).apply {
                    isChecked = entry.modelId == pickedTranscriptionModelId
                    setOnClickListener {
                        pickedTranscriptionModelId = entry.modelId
                        advancedTranscriptionSection.visibility = View.GONE
                    }
                }
                transcriptionRadioGroup.addView(row)
            }
            transcriptionPickerContainer.addView(transcriptionRadioGroup)

            if (existingModel != null && !existingIsCatalogModel) {
                advancedTranscriptionSection.visibility = View.VISIBLE
                pickedTranscriptionModelId = null
            }
        }

        rebuildTranscriptionPicker(existing?.kind ?: selectedKind(), existing?.presetId ?: selectedPresetId())

        // #275: a preset selection prefills its base URL. The field stays visible/editable so a
        // user can still override it (e.g. a self-hosted OpenRouter-compatible mirror), but the
        // common case (adding Groq/OpenRouter) needs no manual typing at all -- the actual #273
        // reporter's complaint was having to discover and hand-type this through the hidden
        // advanced field on a plain OpenAI entry.
        val initialPreset = ProviderPresets.forId(existing?.presetId ?: selectedPresetId())
        val baseUrlInput = EditText(this).apply {
            hint = "Base URL override (optional)"
            setText(existing?.baseUrlOverride ?: initialPreset?.baseUrl ?: "")
            visibility = if ((existing?.baseUrlOverride ?: initialPreset?.baseUrl).isNullOrBlank()) View.GONE else View.VISIBLE
        }
        container.addView(TextView(this).apply {
            text = "Advanced: base URL override"
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(0, dp(8), 0, dp(4))
            setOnClickListener { baseUrlInput.visibility = View.VISIBLE }
        })
        container.addView(baseUrlInput)

        // --- Per-task participation (#274): lets the user say "this account is for
        // transcription only" / "cleanup only" instead of every kind-capable account always
        // participating in both chains. The transcription checkbox is force-unchecked and
        // disabled for a kind that cannot transcribe at all (ANTHROPIC, OMNIROUTE) -- a hard
        // capability ceiling, validation rather than a user override (see
        // ProviderChainEntry.useForTranscription's kdoc). Cleanup has no such ceiling today
        // (every ProviderKind.supportsCleanup()), so its checkbox is always enabled.
        container.addView(TextView(this).apply {
            text = "Use for"
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(4))
        })
        val useForTranscriptionCheckbox = android.widget.CheckBox(this).apply {
            text = "Transcription"
        }
        val useForCleanupCheckbox = android.widget.CheckBox(this).apply {
            text = "Cleanup"
            isChecked = existing?.useForCleanup ?: true
        }
        container.addView(useForTranscriptionCheckbox)
        container.addView(useForCleanupCheckbox)

        fun refreshParticipationCheckboxes(kind: ProviderKind) {
            if (kind.supportsTranscription()) {
                useForTranscriptionCheckbox.isEnabled = true
                useForTranscriptionCheckbox.isChecked =
                    existing?.takeIf { it.kind == kind }?.useForTranscription ?: true
            } else {
                useForTranscriptionCheckbox.isEnabled = false
                useForTranscriptionCheckbox.isChecked = false
            }
        }
        refreshParticipationCheckboxes(existing?.kind ?: selectedKind())
        if (existing == null) {
            radioButtons.forEachIndexed { i, rb ->
                rb.setOnClickListener {
                    val selection = selections[i]
                    advancedModelInput.setText("")
                    advancedSection.visibility = View.GONE
                    rebuildModelPicker(selection.kind, selection.presetId)
                    advancedTranscriptionModelInput.setText("")
                    advancedTranscriptionSection.visibility = View.GONE
                    rebuildTranscriptionPicker(selection.kind, selection.presetId)
                    refreshParticipationCheckboxes(selection.kind)
                    // #275: switching to a preset prefills its base URL and reveals the field;
                    // switching to a plain kind clears any preset URL that was showing so a user
                    // who tried a preset and switched away doesn't silently keep pointing at it.
                    val preset = ProviderPresets.forId(selection.presetId)
                    baseUrlInput.setText(preset?.baseUrl ?: "")
                    baseUrlInput.visibility = if (preset != null) View.VISIBLE else View.GONE
                }
            }
        }

        container.addView(TextView(this).apply {
            text = "Credential"
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(4))
        })
        val keyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            val existingKey = existing?.let { ProviderCredentialStore.getOrLegacy(this@CloudProviderActivity, it) } ?: ""
            hint = if (existingKey.isBlank()) "Paste key" else ProviderCredentialStore.maskForDisplay(existingKey)
        }
        container.addView(keyInput)

        val builder = android.app.AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add provider" else "Edit ${entryLabel(existing)}")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Save", null) // real handler wired below so a validation failure doesn't dismiss (#125)
            .setNegativeButton("Cancel", null)
        // Give the user a way to actually delete a stored key from the device (M10): a blank Save
        // deliberately keeps the old key. Removing a chain entry now clears its credential too
        // (#274, see confirmRemoveEntry), so this remains the only way to clear a key while
        // KEEPING the entry. Only offered when editing an entry whose key is actually set.
        if (existing != null && ProviderCredentialStore.isConfiguredOrLegacy(this, existing)) {
            builder.setNeutralButton("Remove key") { _, _ ->
                confirmRemoveSecret("${entryLabel(existing)} API key") {
                    ProviderCredentialStore.clear(this, existing)
                    // Also clear the legacy per-kind slot if that's where this credential was
                    // actually still living (a blank-id entry, or one whose migration copy hasn't
                    // run yet) -- otherwise "Remove key" would appear to work but the value would
                    // reappear from the legacy slot on the next getOrLegacy() read.
                    if (ProviderCredentialStore.canUseLegacyKey(existing.kind, existing.baseUrlOverride)) {
                        ProviderCredentialStore.clearLegacyByKind(this, existing.kind)
                    }
                    toast("${entryLabel(existing)} key removed")
                    refresh()
                }
            }
        }
        val dialog = builder.create()
        // Override Save so a validation failure (no model picked/entered) shows an inline error
        // and keeps the dialog open with all edits intact -- including a pasted API key, which is
        // only persisted after validation succeeds (#125).
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val kind = existing?.kind ?: selectedKind()
                val presetId = existing?.presetId ?: selectedPresetId()
                val customModel = advancedModelInput.text.toString().trim()
                val model = if (advancedSection.visibility == View.VISIBLE && customModel.isNotBlank()) {
                    customModel
                } else {
                    pickedModelId ?: ""
                }
                if (model.isBlank()) {
                    toast("Pick a model or enter a custom model id")
                } else {
                    // Transcription model (#101/#102): only meaningful for transcription-capable
                    // kinds; null for everything else (Anthropic, OmniRoute, and any kind where the
                    // section was never shown). A blank custom field with the advanced section open
                    // is treated as "no explicit choice" (null), not an empty string -- consistent
                    // with the null-means-unset convention documented on the field itself.
                    val customTranscriptionModel = advancedTranscriptionModelInput.text.toString().trim()
                    val transcriptionModel = if (!kind.supportsTranscription() || kind == ProviderKind.LOCAL) {
                        null
                    } else if (advancedTranscriptionSection.visibility == View.VISIBLE && customTranscriptionModel.isNotBlank()) {
                        customTranscriptionModel
                    } else {
                        pickedTranscriptionModelId
                    }
                    val baseUrlOverride = baseUrlInput.text.toString().trim().takeIf { it.isNotBlank() }
                    // #274: a new entry gets a stable id immediately, not deferred to the next
                    // ProviderAccountMigration pass, so its just-entered key can be written to a
                    // real per-entry slot right now instead of the legacy per-kind one.
                    val entryId = existing?.id?.takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString()
                    val enteredKey = keyInput.text.toString().trim()
                    if (enteredKey.isNotBlank()) {
                        ProviderCredentialStore.set(this, entryId, enteredKey)
                    } else if (shouldClearKeyOnBaseUrlChange(existing, baseUrlOverride, enteredKey)) {
                        val hadKey = ProviderCredentialStore.isConfigured(this, entryId)
                        ProviderCredentialStore.clear(this, entryId)
                        if (hadKey) toast("Base URL changed. Paste a key for the new server.")
                    }
                    val useForTranscription = kind.supportsTranscription() && useForTranscriptionCheckbox.isChecked
                    onSave(
                        ProviderChainEntry(
                            kind = kind,
                            model = model,
                            baseUrlOverride = baseUrlOverride,
                            transcriptionModel = transcriptionModel,
                            id = entryId,
                            enabled = existing?.enabled ?: true,
                            useForTranscription = useForTranscription,
                            useForCleanup = useForCleanupCheckbox.isChecked,
                            presetId = presetId,
                        )
                    )
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    // --- Use cloud for Transcription / Cleanup ---

    private fun cloudTranscriptionSubtitle(): String {
        val useLocal = prefs().getBoolean("use_local", true)
        if (useLocal) return "Off — transcription runs on-device"
        val chain = currentChain()
        val hasCandidate = ProviderChainRuntime.transcriptionCandidates(chain).any { it.kind != ProviderKind.LOCAL }
        // Capability alone isn't enough -- a provider with no key set won't actually work (L17).
        val hasConfigured = hasConfiguredCloudTranscription(chain) { ProviderCredentialStore.isConfiguredOrLegacy(this, it) }
        return when {
            hasConfigured -> "On — uses the chain above"
            hasCandidate -> "On, but no key is set for a transcription provider yet — falls back to on-device"
            else -> "On, but no configured provider supports transcription yet — falls back to on-device"
        }
    }

    private fun cloudCleanupSubtitle(): String {
        if (!CloudFeatureToggle.cleanupEnabled(this)) return "Off — cleanup runs on-device (or is skipped if no local model is set)"
        val chain = currentChain()
        val cloudEntries = chain.capableEntriesFor(needsTranscription = false).filter { it.kind != ProviderKind.LOCAL }
        // Capability alone isn't enough -- a provider with no key set won't actually work (L17).
        val hasConfigured = cloudEntries.any { ProviderCredentialStore.isConfiguredOrLegacy(this, it) }
        return when {
            hasConfigured -> "On — uses the chain above"
            cloudEntries.isNotEmpty() -> "On, but no key is set for a cloud cleanup provider yet"
            else -> "On, but no cloud provider is configured yet"
        }
    }

    private fun onToggleCloudTranscription(newCloud: Boolean) {
        if (!newCloud && LocalCleanupConsent.shouldPrompt(
                useLocal = true,
                usePostProcessing = PostProcessingToggle.isEnabled(this),
                hasConsented = prefs().getBoolean(KEY_LOCAL_CLEANUP_CONSENT, false),
                cleanupIsLocalOnly = !CloudFeatureToggle.cleanupEnabled(this),
            )
        ) {
            showLocalCleanupConsentDialog(
                context = this,
                chain = currentChain(),
                actionQuestion = "Switch to local transcription anyway?",
                positiveLabel = "Switch anyway",
                negativeLabel = "Cancel",
                onConfirm = {
                    prefs().edit()
                        .putBoolean("use_local", true)
                        .putBoolean(KEY_LOCAL_CLEANUP_CONSENT, true)
                        .apply()
                    refresh()
                },
                onDecline = { refresh() },
            )
            return
        }
        prefs().edit().putBoolean("use_local", !newCloud).apply()
        refresh()
    }

    private fun onToggleCloudCleanup(enabled: Boolean) {
        if (enabled && LocalCleanupConsent.shouldPrompt(
                useLocal = prefs().getBoolean("use_local", true),
                usePostProcessing = PostProcessingToggle.isEnabled(this),
                hasConsented = prefs().getBoolean(KEY_LOCAL_CLEANUP_CONSENT, false),
                cleanupIsLocalOnly = false,
            )
        ) {
            showLocalCleanupConsentDialog(
                context = this,
                chain = currentChain(),
                actionQuestion = "Enable cloud cleanup anyway?",
                positiveLabel = "Enable cloud cleanup",
                negativeLabel = "Cancel",
                onConfirm = {
                    prefs().edit().putBoolean(KEY_LOCAL_CLEANUP_CONSENT, true).apply()
                    CloudFeatureToggle.setCleanupEnabled(this, true)
                    refresh()
                },
                onDecline = { refresh() },
            )
            return
        }
        CloudFeatureToggle.setCleanupEnabled(this, enabled)
        refresh()
    }

    private fun selectionVoiceCloudSubtitle(): String =
        selectionVoiceCloudSubtitleFor(
            consentGranted = SelectionVoiceCloudConsent.isGranted(this),
            plan = SelectionVoiceCloudRewriter.plan(this),
        )

    private fun onToggleSelectionVoiceCloud(enabled: Boolean) {
        if (enabled) SelectionVoiceCloudConsent.grant(this) else SelectionVoiceCloudConsent.revoke(this)
        refresh()
    }

    // --- Fallback toggles (#100) ---

    private fun localFallbackSubtitle(): String =
        if (DictationModeToggle.allowLocalFallback(this))
            "On — if every cloud provider fails, dictation falls back to on-device"
        else
            "Off — if cloud fails, you'll see an error instead of a silent on-device retry"

    private fun cloudFallbackSubtitle(): String =
        if (DictationModeToggle.allowCloudFallback(this))
            "On — if on-device isn't ready or fails, dictation retries in the cloud"
        else
            "Off — if on-device isn't ready or fails, you'll see an error instead of a silent cloud retry"

    private fun onToggleLocalFallback(enabled: Boolean) {
        DictationModeToggle.setAllowLocalFallback(this, enabled)
        refresh()
    }

    private fun onToggleCloudFallback(enabled: Boolean) {
        DictationModeToggle.setAllowCloudFallback(this, enabled)
        refresh()
    }

    companion object {
        private const val EXTRA_SHOW_FALLBACK = "show_fallback"
        private const val KEY_LOCAL_CLEANUP_CONSENT = "local_cleanup_consent_seen"

        internal fun fallbackIntent(context: android.content.Context) =
            Intent(context, CloudProviderActivity::class.java).putExtra(EXTRA_SHOW_FALLBACK, true)

        private const val LP_WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

        /** Category subtitle for MainActivity's Cloud row (#95 Phase 3), e.g. "1 provider
         *  configured" or "Not configured". Counts only cloud-capable entries -- the same LOCAL-
         *  is-not-a-cloud-provider filtering as [refreshChainRows] -- so a chain holding only the
         *  undeletable LOCAL floor entry (the common/default state) correctly reads as "Not
         *  configured" instead of misreporting "1 provider configured" for a provider that isn't
         *  really configurable/removable here at all. */
        fun subtitle(context: android.content.Context): String =
            subtitleFor(ProviderChainStore.load(context))

        /** Pure half of [selectionVoiceCloudSubtitle], naming every distinct cloud host in [plan]
         *  when ready so fallback providers are disclosed alongside the primary provider. */
        internal fun selectionVoiceCloudSubtitleFor(
            consentGranted: Boolean,
            plan: SelectionVoiceCloudPlan,
        ): String {
            if (!consentGranted) {
                return when (plan) {
                    is SelectionVoiceCloudPlan.Ready ->
                        "Off — Ramblr will ask before sending selected text to ${CleanupDestination.consentHostsSummary(plan.chain)}"
                    is SelectionVoiceCloudPlan.Unavailable ->
                        "Off — Ramblr will ask before sending selected text to your cloud providers"
                }
            }
            return when (plan) {
                is SelectionVoiceCloudPlan.Ready -> {
                    val hosts = CleanupDestination.cloudHosts(plan.chain)
                    if (hosts.size > 1) {
                        "On — may send selected text and your spoken edit to ${hosts.joinToString(", ")} (in fallback order)"
                    } else {
                        "On — sends selected text and your spoken edit to ${CleanupDestination.consentHostsSummary(plan.chain)}"
                    }
                }
                is SelectionVoiceCloudPlan.Unavailable -> when (plan.reason) {
                    SelectionVoiceCloudUnavailableReason.CLOUD_DISABLED ->
                        "On, but cloud cleanup above is turned off"
                    SelectionVoiceCloudUnavailableReason.NO_CLOUD_PROVIDER ->
                        "On, but no cloud cleanup provider is configured yet"
                    SelectionVoiceCloudUnavailableReason.NO_KEY ->
                        "On, but no key is set for a cloud cleanup provider yet"
                }
            }
        }

        /** Pure half of [subtitle], split out so the LOCAL-filtering logic is unit-testable
         *  without a [android.content.Context]/SharedPreferences. */
        fun subtitleFor(chain: ProviderChain): String {
            val count = chain.entries.count { it.kind != ProviderKind.LOCAL }
            return when (count) {
                0 -> "Not configured — using on-device"
                1 -> "1 provider configured"
                else -> "$count providers configured"
            }
        }
    }
}
