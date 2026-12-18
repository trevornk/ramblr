package com.trevornk.ramblr

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Dedicated internal Settings screen for #436 vocabulary import/export.
 *
 * Security & lifecycle invariants:
 * - Internal only (android:exported="false"), never reads external Intent URIs unasked.
 * - Uses SAF OpenDocument / CreateDocument with lifecycle-safe ActivityResultLauncher callbacks.
 * - Runs all untrusted provider IO, codec decode/encode, and storage mutations off the main thread.
 * - Never logs document content, terms, rules, URIs, or raw provider exception details.
 */
class VocabularyTransferActivity : BaseSettingsActivity() {

    private lateinit var model: VocabularyTransferViewModel

    private lateinit var importRow: LinearLayout
    private lateinit var exportRow: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var statusCard: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var undoButton: Button
    private lateinit var previewContainer: LinearLayout
    private lateinit var previewCountsView: TextView
    private lateinit var previewDetailsView: TextView
    private lateinit var footerBar: LinearLayout
    private lateinit var cancelButton: Button
    private lateinit var applyButton: Button

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            model.onPicked(TransferPicker.IMPORT, uri)
        }

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument(EXPORT_MIME_TYPE)) { uri ->
            model.onPicked(TransferPicker.EXPORT, uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val factory = ViewModelProvider.AndroidViewModelFactory(application)
        model = ViewModelProvider(this, factory)[VocabularyTransferViewModel::class.java]

        title = getString(R.string.vocab_transfer_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        // Intentionally ignore intent.data / intent.clipData / EXTRA_STREAM:
        // external URIs are never read unasked.
        setContentView(buildContentView())
        model.state.observe(this, ::renderState)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun buildContentView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_MATCH)
        }

        val scrollContent = vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP)
        }

        scrollContent.addView(explainer(getString(R.string.vocab_transfer_explainer)))

        importRow = settingsRow(
            title = getString(R.string.vocab_transfer_import_title),
            subtitle = getString(R.string.vocab_transfer_import_subtitle),
            onClick = { pick(TransferPicker.IMPORT) },
        ).apply { tag = TAG_IMPORT_ROW }
        scrollContent.addView(importRow)

        exportRow = settingsRow(
            title = getString(R.string.vocab_transfer_export_title),
            subtitle = getString(R.string.vocab_transfer_export_subtitle),
            onClick = { pick(TransferPicker.EXPORT) },
        ).apply { tag = TAG_EXPORT_ROW }
        scrollContent.addView(exportRow)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                setMargins(dp(24), dp(8), dp(24), dp(4))
            }
        }
        scrollContent.addView(progressBar)

        statusText = TextView(this).apply {
            tag = TAG_STATUS_TEXT
            textSize = 14f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(attrColor(android.R.attr.textColorPrimary))
        }
        undoButton = Button(this).apply {
            tag = TAG_UNDO_BUTTON
            text = getString(R.string.vocab_transfer_undo)
            visibility = View.GONE
            setOnClickListener { model.undo() }
            layoutParams = LinearLayout.LayoutParams(LP_WRAP, LP_WRAP).apply {
                topMargin = dp(8)
            }
        }
        statusCard = vertical(dp(16), dp(12)).apply {
            tag = TAG_STATUS_CARD
            visibility = View.GONE
            background = cardBackground()
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                setMargins(dp(24), dp(12), dp(24), dp(4))
            }
            addView(statusText)
            addView(undoButton)
        }
        scrollContent.addView(statusCard)

        previewCountsView = TextView(this).apply {
            tag = TAG_PREVIEW_COUNTS
            textSize = 14f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        previewDetailsView = TextView(this).apply {
            tag = TAG_PREVIEW_DETAILS
            textSize = 14f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(attrColor(android.R.attr.textColorPrimary))
            setTextIsSelectable(true)
            background = cardBackground()
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                setMargins(dp(24), dp(4), dp(24), dp(12))
            }
        }

        previewContainer = vertical(0).apply {
            tag = TAG_PREVIEW_CONTAINER
            visibility = View.GONE
            addView(sectionHeader(getString(R.string.vocab_transfer_preview_header)))
            addView(previewCountsView)
            addView(previewDetailsView)
        }
        scrollContent.addView(previewContainer)

        val scrollView = ScrollView(this).apply {
            tag = TAG_SCROLL_VIEW
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, 0, 1f)
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(scrollContent)
        }
        root.addView(scrollView)

        // Pinned footer bar: always stays visible below the ScrollView while reviewing a preview.
        val footerDivider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, 1)
            setBackgroundColor(withAlpha(attrColor(android.R.attr.textColorPrimary), 0x33))
        }
        cancelButton = Button(this).apply {
            tag = TAG_CANCEL_BUTTON
            text = getString(R.string.vocab_transfer_cancel)
            setOnClickListener { model.cancelPreview() }
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f).apply {
                marginEnd = dp(8)
            }
        }
        applyButton = Button(this).apply {
            tag = TAG_APPLY_BUTTON
            text = getString(R.string.vocab_transfer_apply)
            setOnClickListener { model.apply() }
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f)
        }
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(cancelButton)
            addView(applyButton)
        }
        footerBar = LinearLayout(this).apply {
            tag = TAG_FOOTER_BAR
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP)
            addView(footerDivider)
            addView(buttonRow)
        }
        root.addView(footerBar)

        return root
    }

    private fun cardBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(withAlpha(attrColor(android.R.attr.textColorPrimary), 0x0C))
        setStroke(1, withAlpha(attrColor(android.R.attr.textColorPrimary), 0x26))
    }

    private fun pick(picker: TransferPicker) {
        if (!model.beginPicker(picker)) return
        try {
            when (picker) {
                TransferPicker.IMPORT -> openDocumentLauncher.launch(
                    arrayOf("application/json", "text/plain", "application/octet-stream"),
                )
                TransferPicker.EXPORT -> createDocumentLauncher.launch("ramblr-vocabulary.json")
            }
        } catch (_: RuntimeException) {
            model.pickerUnavailable()
        }
    }

    private fun renderState(state: VocabularyTransferState) {
        val preview = state.preview
        val reviewing = preview != null
        val available = !state.busy && state.picker == null && !reviewing
        setRowEnabled(importRow, available)
        setRowEnabled(exportRow, available)
        progressBar.visibility = if (state.busy) View.VISIBLE else View.GONE
        statusCard.visibility = if (state.message != null || state.undo != null) View.VISIBLE else View.GONE
        statusText.text = state.message?.let(::formatMessage).orEmpty()
        undoButton.visibility = if (state.undo != null) View.VISIBLE else View.GONE
        undoButton.isEnabled = available
        previewContainer.visibility = if (reviewing) View.VISIBLE else View.GONE
        footerBar.visibility = previewContainer.visibility
        cancelButton.isEnabled = !state.busy
        applyButton.isEnabled = preview?.hasChanges == true && !state.busy

        if (preview != null) {
            previewCountsView.text = buildString {
                appendLine(formatTermAndRuleCounts(
                    R.string.vocab_transfer_preview_counts_add, preview.addedTermCount, preview.addedCorrectionCount,
                ))
                append(getString(
                    R.string.vocab_transfer_preview_counts_skipped,
                    quantity(R.plurals.vocab_transfer_count_terms, preview.skippedDuplicateTerms),
                    quantity(R.plurals.vocab_transfer_count_rules, preview.skippedDuplicateCorrections),
                    quantity(R.plurals.vocab_transfer_count_conflicting_rules, preview.skippedConflictingRules),
                    quantity(R.plurals.vocab_transfer_count_existing_conflict_groups, preview.existingConflictCount),
                    quantity(R.plurals.vocab_transfer_count_inbound_conflict_groups, preview.inboundConflictCount),
                ))
                if (!preview.hasChanges) appendLine().append(getString(R.string.vocab_transfer_preview_nothing_new))
            }
            previewDetailsView.text = formatPlanDetails(preview)
        }
    }

    private fun formatMessage(message: TransferMessage): String = when (message) {
        is TransferMessage.Text -> getString(message.resource)
        is TransferMessage.TermAndRuleSummary ->
            formatTermAndRuleCounts(message.template, message.termCount, message.correctionCount)
    }

    private fun formatTermAndRuleCounts(@StringRes template: Int, termCount: Int, correctionCount: Int): String =
        getString(
            template,
            quantity(R.plurals.vocab_transfer_count_terms, termCount),
            quantity(R.plurals.vocab_transfer_count_correction_rules, correctionCount),
        )

    private fun quantity(@PluralsRes resource: Int, count: Int): String =
        resources.getQuantityString(resource, count, count)

    private fun formatPlanDetails(plan: ImportPreview): String = buildString {
        appendLine(getString(R.string.vocab_transfer_preview_terms_heading, plan.addedTermCount))
        if (plan.termsToAdd.isEmpty()) appendLine(getString(R.string.vocab_transfer_preview_none))
        plan.termsToAdd.forEach { appendLine("+ $it") }
        appendLine()
        appendLine(getString(R.string.vocab_transfer_preview_rules_heading, plan.addedCorrectionCount))
        if (plan.correctionsToAdd.isEmpty()) appendLine(getString(R.string.vocab_transfer_preview_none))
        plan.correctionsToAdd.forEach {
            appendLine("+ " + getString(R.string.vocab_transfer_rule, it.heard, it.intended, scope(it.targetPackage)))
        }
        if (plan.conflicts.isNotEmpty()) {
            appendLine()
            appendLine(getString(R.string.vocab_transfer_preview_skipped_heading))
        }
        plan.conflicts.forEach { conflict ->
            val reason = when (conflict.reason) {
                ConflictReason.EXISTING_RULE_WINS -> R.string.vocab_transfer_skip_existing_protected
                ConflictReason.INBOUND_DIVERGENT -> R.string.vocab_transfer_skip_ambiguous_key
            }
            val incoming = conflict.inboundIntendedValues.joinToString(getString(R.string.vocab_transfer_alternative_separator))
            val rule = getString(R.string.vocab_transfer_rule, conflict.heard, incoming, scope(conflict.targetPackage))
            appendLine(getString(R.string.vocab_transfer_skipped_rule, rule, getString(reason), conflict.candidateCount))
            conflict.existingIntended?.let { appendLine(getString(R.string.vocab_transfer_keep_rule, it)) }
        }
    }.trimEnd()

    private fun scope(targetPackage: String?): String = targetPackage ?: getString(R.string.vocab_transfer_scope_global)

    companion object {
        private const val EXPORT_MIME_TYPE = "application/json"
        internal const val TAG_IMPORT_ROW = "vocab_transfer_import_row"
        internal const val TAG_EXPORT_ROW = "vocab_transfer_export_row"
        internal const val TAG_STATUS_CARD = "vocab_transfer_status_card"
        internal const val TAG_STATUS_TEXT = "vocab_transfer_status_text"
        internal const val TAG_UNDO_BUTTON = "vocab_transfer_undo_button"
        internal const val TAG_PREVIEW_CONTAINER = "vocab_transfer_preview_container"
        internal const val TAG_PREVIEW_COUNTS = "vocab_transfer_preview_counts"
        internal const val TAG_PREVIEW_DETAILS = "vocab_transfer_preview_details"
        internal const val TAG_SCROLL_VIEW = "vocab_transfer_scroll_view"
        internal const val TAG_FOOTER_BAR = "vocab_transfer_footer_bar"
        internal const val TAG_CANCEL_BUTTON = "vocab_transfer_cancel_button"
        internal const val TAG_APPLY_BUTTON = "vocab_transfer_apply_button"

        fun start(context: Context) {
            context.startActivity(Intent(context, VocabularyTransferActivity::class.java))
        }
    }
}

internal enum class TransferPicker { IMPORT, EXPORT }

internal sealed interface TransferMessage {
    data class Text(@StringRes val resource: Int) : TransferMessage
    data class TermAndRuleSummary(
        @StringRes val template: Int,
        val termCount: Int,
        val correctionCount: Int,
    ) : TransferMessage
}

internal data class VocabularyTransferState(
    val picker: TransferPicker? = null,
    val busy: Boolean = false,
    val preview: ImportPreview? = null,
    val undo: TransferUndoReceipt? = null,
    val message: TransferMessage? = null,
)

/** Keeps an in-flight picker, preview and undo in memory across configuration changes. */
internal class VocabularyTransferViewModel(private val app: Application) : AndroidViewModel(app) {
    private val coordinator = VocabularyTransferCoordinator(
        VocabularyEditor.transferTermStore(app), CorrectionMemoryStore.forContext(app),
    )
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    val state = MutableLiveData(VocabularyTransferState())
    private val current get() = checkNotNull(state.value)

    fun beginPicker(picker: TransferPicker): Boolean {
        if (current.busy || current.picker != null || current.preview != null) return false
        state.value = current.copy(picker = picker)
        return true
    }

    fun pickerUnavailable() {
        state.value = current.copy(
            picker = null, message = TransferMessage.Text(R.string.vocab_transfer_error_picker_unavailable),
        )
    }

    fun onPicked(picker: TransferPicker, uri: Uri?) {
        // A result delivered after process death has no corresponding in-memory request.
        if (current.picker != picker) return
        state.value = current.copy(picker = null)
        if (uri == null) return
        if (uri.scheme != "content") {
            show(if (picker == TransferPicker.IMPORT) R.string.vocab_transfer_error_read_failed else R.string.vocab_transfer_error_export_failed)
            return
        }
        when (picker) {
            TransferPicker.IMPORT -> preview(uri)
            TransferPicker.EXPORT -> export(uri)
        }
    }

    fun cancelPreview() {
        if (current.busy || current.preview == null) return
        state.value = current.copy(
            preview = null, message = TransferMessage.Text(R.string.vocab_transfer_import_cancelled),
        )
    }

    fun apply() {
        val preview = current.preview ?: return
        if (current.busy || !preview.hasChanges) return
        runOperation({ coordinator.apply(preview) }) { result ->
            state.value = current.copy(preview = null)
            when (result) {
                is TransferApplyResult.Applied -> {
                    state.value = current.copy(undo = result.receipt)
                    showSummary(R.string.vocab_transfer_applied_summary, preview.addedTermCount, preview.addedCorrectionCount)
                }
                TransferApplyResult.StalePreview -> show(R.string.vocab_transfer_error_stale_preview)
                TransferApplyResult.InvalidResult -> show(R.string.vocab_transfer_error_invalid_result)
                TransferApplyResult.NoChanges -> show(R.string.vocab_transfer_preview_nothing_new)
                is TransferApplyResult.IoFailure -> {
                    if (!result.compensated) state.value = current.copy(undo = null)
                    show(if (result.compensated) R.string.vocab_transfer_error_apply_failed else R.string.vocab_transfer_error_uncertain)
                }
            }
        }
    }

    fun undo() {
        val receipt = current.undo ?: return
        if (current.busy || current.preview != null || current.picker != null) return
        runOperation({ coordinator.undo(receipt) }) { result ->
            if (result !is TransferUndoResult.IoFailure || !result.compensated) {
                state.value = current.copy(undo = null)
            }
            when (result) {
                TransferUndoResult.Undone -> show(R.string.vocab_transfer_undone)
                TransferUndoResult.StaleState -> show(R.string.vocab_transfer_error_stale_undo)
                is TransferUndoResult.IoFailure -> show(
                    if (result.compensated) R.string.vocab_transfer_error_undo_failed else R.string.vocab_transfer_error_uncertain,
                )
            }
        }
    }

    private fun preview(uri: Uri) {
        runOperation({
            try {
                coordinator.previewImport(readBoundedBytes(uri))
            } catch (_: PayloadTooLarge) {
                TransferPreviewResult.Malformed(TransferCodecError.PAYLOAD_TOO_LARGE)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }) { result ->
            when (result) {
                is TransferPreviewResult.Ready -> state.value = current.copy(preview = result.preview, message = null)
                is TransferPreviewResult.Malformed -> show(codecError(result.error))
                is TransferPreviewResult.Rejected -> show(R.string.vocab_transfer_error_invalid_result)
                TransferPreviewResult.IoFailure -> show(R.string.vocab_transfer_error_read_local)
                null -> show(R.string.vocab_transfer_error_read_failed)
            }
        }
    }

    private fun export(uri: Uri) {
        runOperation({
            val result = coordinator.exportBytes()
            if (result is TransferExportResult.Exported && !writeBytes(uri, result.bytes)) {
                TransferExportResult.IoFailure
            } else {
                result
            }
        }) { result ->
            when (result) {
                is TransferExportResult.Exported ->
                    showSummary(R.string.vocab_transfer_export_success, result.termCount, result.correctionCount)
                is TransferExportResult.CodecFailure -> show(R.string.vocab_transfer_error_invalid_result)
                TransferExportResult.IoFailure -> show(R.string.vocab_transfer_error_export_failed)
            }
        }
    }

    private fun codecError(error: TransferCodecError): Int = when (error) {
        TransferCodecError.PAYLOAD_TOO_LARGE -> R.string.vocab_transfer_error_limit_file_size
        TransferCodecError.UNSUPPORTED_VERSION -> R.string.vocab_transfer_error_unsupported_version
        TransferCodecError.INVALID_TERM, TransferCodecError.INVALID_SCOPE, TransferCodecError.INVALID_CORRECTION ->
            R.string.vocab_transfer_error_invalid_entries
        TransferCodecError.OVER_LIMIT -> R.string.vocab_transfer_error_limit_entries
        else -> R.string.vocab_transfer_error_invalid_file
    }

    private fun show(@StringRes resource: Int) {
        state.value = current.copy(message = TransferMessage.Text(resource))
    }

    private fun showSummary(@StringRes template: Int, termCount: Int, correctionCount: Int) {
        state.value = current.copy(message = TransferMessage.TermAndRuleSummary(template, termCount, correctionCount))
    }

    private fun <T> runOperation(action: () -> T, done: (T) -> Unit) {
        state.value = current.copy(busy = true, message = null)
        worker.execute {
            val result = action()
            main.post {
                done(result)
                state.value = current.copy(busy = false)
            }
        }
    }

    private fun readBoundedBytes(uri: Uri): ByteArray {
        val limit = TransferLimits.DEFAULT.maxPayloadBytes
        val stream = app.contentResolver.openInputStream(uri) ?: throw IOException("Missing document stream")
        return stream.use { input ->
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            while (true) {
                // Read at most one byte past the limit, including for a dishonest document provider.
                val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size() + 1))
                if (read < 0) break
                if (read == 0) throw IOException("Document stream made no progress")
                if (out.size() + read > limit) throw PayloadTooLarge()
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun writeBytes(uri: Uri, bytes: ByteArray): Boolean = try {
        val stream = app.contentResolver.openOutputStream(uri, "wt")
        stream?.use { it.write(bytes) }
        stream != null
    } catch (_: IOException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    override fun onCleared() {
        // Allow an already-confirmed apply/undo to finish its transaction.
        worker.shutdown()
    }

    private class PayloadTooLarge : IOException()
}
