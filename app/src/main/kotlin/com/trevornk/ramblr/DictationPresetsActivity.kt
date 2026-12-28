package com.trevornk.ramblr

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager

/**
 * Settings host for the guided choices and transactions in [DictationPresetStore].
 */
class DictationPresetsActivity internal constructor(
    private val readReadiness: (Context, Boolean) -> PresetReadiness,
) : BaseSettingsActivity() {
    constructor() : this(::presetReadiness)

    private lateinit var store: DictationPresetStore
    private lateinit var viewModel: DictationPresetsViewModel

    private lateinit var currentChoiceSub: TextView
    private lateinit var recognitionSub: TextView
    private lateinit var cleanupSub: TextView
    private lateinit var currentRouteSub: TextView
    private lateinit var restoreRow: View
    private lateinit var optionRows: Map<DictationPreset, View>

    private var observedDownload: LiveData<List<WorkInfo>>? = null
    private var observedArchive: String? = null
    private var downloading = false

    private var activePreview: PresetChange<*>? = null
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DictationPresetStore(applicationContext)
        viewModel = ViewModelProvider(this)[DictationPresetsViewModel::class.java]

        val root = vertical(0, 0)

        root.addView(TextView(this).apply {
            text = "Dictation presets"
            textSize = 32f
            setPadding(dp(24), dp(64), dp(24), dp(16))
            ViewCompat.setAccessibilityHeading(this, true)
        })

        root.addView(heading("Current setup"))
        val currentChoiceRow = settingsRow("Active choice", "")
        currentChoiceSub = currentChoiceRow.findViewWithTag("subtitle")
        root.addView(currentChoiceRow)

        val recognitionRow = settingsRow("Speech recognition", "")
        recognitionSub = recognitionRow.findViewWithTag("subtitle")
        root.addView(recognitionRow)

        val cleanupRow = settingsRow("AI cleanup", "")
        cleanupSub = cleanupRow.findViewWithTag("subtitle")
        root.addView(cleanupRow)

        val currentRouteRow = settingsRow(
            "Potential cloud routes",
            "",
            details = "A route can appear here even if its provider needs setup or is offline.",
        )
        currentRouteSub = currentRouteRow.findViewWithTag("subtitle")
        root.addView(currentRouteRow)

        restoreRow = settingsRow(
            title = "Restore previous settings",
            subtitle = "Undo the last guided change",
        ) { onRestoreTapped() }.apply {
            visibility = View.GONE
        }
        root.addView(restoreRow)

        root.addView(settingsRow(
            "Advanced",
            "Providers, models, endpoints, prompts, and tuning",
        ) {
            startActivity(Intent(this, AdvancedSettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        })

        val rows = linkedMapOf<DictationPreset, View>()
        for ((routing, options) in store.read(PresetReadiness()).options.groupBy { it.preset.routing }) {
            root.addView(heading(DictationPresetCopy.routingLabel(routing)))
            for (option in options) {
                val preset = option.preset
                val description = DictationPresetCopy.presetDescription(preset)
                val row = settingsRow(
                    DictationPresetCopy.presetTitle(preset),
                    "",
                    details = description.takeIf { it.isNotEmpty() },
                    onClick = if (option.support == PresetSupport.UNSUPPORTED) null else ({ onPresetTapped(preset) }),
                )
                rows[preset] = row
                root.addView(row)
            }
        }
        optionRows = rows

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        observeLocalDownload()
        refresh()
    }

    override fun onPause() {
        cancelActivePreview()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        cancelActivePreview()
        super.onSaveInstanceState(outState)
    }

    private fun observeLocalDownload() {
        val archive = prefs().getString("model_name", "").orEmpty()
        val model = ModelDownloader.resolveActiveModel(MODEL_CATALOG, archive)
        if (observedArchive == model.archive) return
        observedDownload?.removeObservers(this)
        observedArchive = model.archive
        downloading = false
        observedDownload = WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(ModelDownloadWorker.workName(model.archive))
            .also { work ->
                work.observe(this) { infos ->
                    downloading = infos.any { ModelDownloadWorker.isInFlight(it.state) }
                    refresh()
                }
            }
    }

    private fun readiness() = readReadiness(this, downloading)

    private fun heading(title: String): TextView = sectionHeader(title).apply {
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun refresh() {
        val readiness = readiness()
        val model = store.read(readiness)
        currentChoiceSub.text = DictationPresetCopy.choiceSummary(model.current)
        val routes = currentDictationRoutes(this, readiness)
        recognitionSub.text = routes.recognition
        cleanupSub.text = routes.cleanup
        currentRouteSub.text = DictationPresetCopy.routeSummary(model.egress)
        restoreRow.visibility = if (viewModel.restorePoint != null) View.VISIBLE else View.GONE

        for (option in model.options) {
            val row = optionRows.getValue(option.preset)
            val isCurrent = model.current.matched == option.preset
            val status = DictationPresetCopy.supportLabel(option.support)
            row.findViewWithTag<TextView>("subtitle").text = buildString {
                if (isCurrent) append("Current · ")
                append(status)
                for (reason in option.reasons) {
                    append("\n")
                    append(DictationPresetCopy.reasonLabel(reason))
                }
            }
            row.isEnabled = option.support != PresetSupport.UNSUPPORTED
            ViewCompat.setStateDescription(row, if (isCurrent) "Selected, $status" else status)
        }
    }

    private fun onPresetTapped(preset: DictationPreset) {
        cancelActivePreview()
        when (val preview = store.previewApply(preset, readiness())) {
            is PresetPreview.Blocked -> showBlockedDialog(
                title = "${DictationPresetCopy.presetTitle(preset)} unavailable",
                reasons = preview.reasons,
            )
            PresetPreview.Stale -> {
                toast("Settings changed. Review the preset again.")
                refresh()
            }
            is PresetPreview.Ready -> showChangeDialog(
                title = "Apply ${DictationPresetCopy.presetTitle(preset)}?",
                confirmLabel = "Apply",
                change = preview.change,
                onCompleted = { restorePoint ->
                    if (preview.change.diff.isNotEmpty()) viewModel.restorePoint = restorePoint
                    refresh()
                },
            )
        }
    }

    private fun onRestoreTapped() {
        val restorePoint = viewModel.restorePoint ?: return
        cancelActivePreview()
        when (val preview = restorePoint.preview()) {
            PresetPreview.Stale -> {
                viewModel.restorePoint = null
                toast("Settings changed since this preset was applied")
                refresh()
            }
            is PresetPreview.Blocked -> showBlockedDialog(
                title = "Cannot restore previous settings",
                reasons = preview.reasons,
            )
            is PresetPreview.Ready -> showChangeDialog(
                title = "Restore previous settings?",
                confirmLabel = "Restore",
                change = preview.change,
                onCompleted = {
                    viewModel.restorePoint = null
                    refresh()
                },
            )
        }
    }

    private fun showBlockedDialog(title: String, reasons: Set<PresetReason>) {
        val message = reasons.joinToString("\n\n") { "• ${DictationPresetCopy.reasonLabel(it)}" }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Close", null)

        when {
            PresetReason.LOCAL_MODEL_MISSING in reasons -> {
                builder.setPositiveButton("Open Speech recognition") { _, _ ->
                    startActivity(Intent(this, TranscriptionActivity::class.java))
                }
            }
            PresetReason.CLOUD_TRANSCRIPTION_SETUP_REQUIRED in reasons ||
                PresetReason.CLOUD_CLEANUP_SETUP_REQUIRED in reasons -> {
                builder.setPositiveButton("Open Cloud providers") { _, _ ->
                    startActivity(Intent(this, CloudProviderActivity::class.java))
                }
            }
        }
        activeDialog = builder.show()
    }

    private fun <T> showChangeDialog(
        title: String,
        confirmLabel: String,
        change: PresetChange<T>,
        onCompleted: (T) -> Unit,
    ) {
        activePreview = change

        val body = vertical(24, 12)

        if (change.option?.support == PresetSupport.TEMPORARILY_UNAVAILABLE) {
            val warn = change.option.reasons.joinToString(" ") { DictationPresetCopy.reasonLabel(it) }
            body.addView(dialogParagraph("Temporarily unavailable\n$warn"))
        }

        body.addView(dialogParagraph("Result · ${DictationPresetCopy.choiceSummary(change.projected)}"))
        body.addView(dialogParagraph("Changes\n${DictationPresetCopy.formatDiff(change.diff)}"))

        if (change.removedEgress.isNotEmpty()) {
            val removed = change.removedEgress.joinToString("\n") { "• ${DictationPresetCopy.egressLabel(it)}" }
            body.addView(dialogParagraph("Removed cloud routes\n$removed"))
        }

        var disclosureBox: CheckBox? = null
        if (change.addedEgress.isNotEmpty()) {
            val added = change.addedEgress.joinToString("\n") { "• ${DictationPresetCopy.egressLabel(it)}" }
            body.addView(dialogParagraph("Added cloud routes\n$added"))
            disclosureBox = CheckBox(this).apply {
                text = "I understand these routes may send data to configured cloud providers"
                isChecked = false
                setPadding(paddingLeft, dp(8), paddingRight, dp(8))
            }
            body.addView(disclosureBox)
        }

        var consentBox: CheckBox? = null
        if (change.requiresLocalCleanupConsent) {
            val hosts = CleanupDestination.consentHostsSummary(ProviderChainStore.load(this))
            body.addView(dialogParagraph(
                "AI cleanup may send on-device transcripts to $hosts. " +
                    "This consent also covers cloud translation of eligible dictation and selected text."
            ))
            consentBox = CheckBox(this).apply {
                text = "Allow sending on-device transcripts to cloud cleanup"
                isChecked = false
                setPadding(paddingLeft, dp(8), paddingRight, dp(8))
            }
            body.addView(consentBox)
        }

        val scroll = ScrollView(this).apply { addView(body) }

        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(confirmLabel, null)
            .setNegativeButton("Cancel") { _, _ -> change.cancel() }
            .setOnCancelListener { change.cancel() }
            .create()

        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                activePreview = null
            }
            change.cancel()
        }

        activeDialog = dialog
        dialog.show()
        val confirmButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun updateConfirmEnabled() {
            confirmButton.isEnabled = (disclosureBox?.isChecked != false) && (consentBox?.isChecked != false)
        }
        disclosureBox?.setOnCheckedChangeListener { _, _ -> updateConfirmEnabled() }
        consentBox?.setOnCheckedChangeListener { _, _ -> updateConfirmEnabled() }
        updateConfirmEnabled()

        confirmButton.setOnClickListener {
            when (val result = change.confirm(
                allowDisclosure = disclosureBox?.isChecked == true,
                grantLocalCleanupConsent = consentBox?.isChecked == true,
            )) {
                is PresetResult.Completed -> {
                    dialog.dismiss()
                    onCompleted(result.value)
                }
                PresetResult.ConfirmationRequired -> updateConfirmEnabled()
                PresetResult.Stale -> {
                    dialog.dismiss()
                    toast("Settings changed. Review the preset again.")
                    refresh()
                }
                PresetResult.Cancelled -> dialog.dismiss()
            }
        }
    }

    private fun dialogParagraph(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setLineSpacing(dp(2).toFloat(), 1f)
        setTextColor(attrColor(android.R.attr.textColorPrimary))
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun cancelActivePreview() {
        activePreview?.cancel()
        activePreview = null
        activeDialog?.dismiss()
        activeDialog = null
    }
}

// The restore point may hold raw preference values. Never use saved instance state for it.
internal class DictationPresetsViewModel : ViewModel() {
    var restorePoint: PresetRestorePoint? = null
}
