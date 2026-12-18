package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** The detail view owns one session. Results only live in this dialog. */
internal class HistoryReprocessDialog(
    private val activity: Activity,
    private val source: DictationHistoryEntry,
    private val environment: HistoryReprocessEnvironment,
    private val title: String,
    private val savedRoute: String?,
    private val showDeleteConfirmation: (() -> Unit) -> AlertDialog,
    private val onClosed: () -> Unit,
    private val copy: (String) -> Unit,
    private val showCorrection: (() -> AlertDialog)? = null,
    private val run: (HistoryReprocessEnvironment, HistoryReprocessSession, HistoryReprocessSession.Attempt,
        (HistoryReprocessResult) -> Unit) -> Unit = ::runHistoryReprocess,
) {
    private val session = HistoryReprocessSession(source, environment)
    private val content = column()
    private val scroll = ScrollView(activity).apply { addView(content) }
    private val rerun = button("Rerun cleanup", ::chooseStyle)
    private val translate = button("Translate", ::chooseLanguage)
    private val cancel = button("Cancel reprocessing", ::cancelAttempt)
    private val status = TextView(activity).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private val resultViews = column()
    private var child: AlertDialog? = null
    private val dialog = AlertDialog.Builder(activity)
        .setTitle(title)
        .setView(scroll)
        .setPositiveButton("Close", null)
        .create()

    fun show(): Boolean {
        if (!sourceAvailable()) return false
        content.setPadding(dp(24), dp(12), dp(24), dp(12))
        content.addView(textSection("Saved raw", source.rawText, "Raw transcript unavailable.", "Copy raw"))
        content.addView(textSection("Saved cleaned", source.cleanedText, "No saved cleanup.", "Copy cleaned"))
        savedRoute?.let { content.addView(TextView(activity).apply { text = it }) }
        showCorrection?.let { show ->
            content.addView(button(activity.getString(R.string.correction_add)) {
                if (sourceAvailable()) child = show()
            }.apply { tag = "history_correct_action" })
        }
        content.addView(rerun)
        content.addView(translate)
        content.addView(status)
        content.addView(cancel)
        content.addView(resultViews)
        content.addView(button("Delete transcript") {
            if (sourceAvailable()) child = showDeleteConfirmation(::dismiss)
        })
        updateButtons()
        dialog.setOnCancelListener { session.cancel() }
        dialog.setOnDismissListener {
            session.cancel()
            child?.dismiss()
            resultViews.removeAllViews()
            onClosed()
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { dismiss() }
        return true
    }

    fun dismiss() {
        session.cancel()
        child?.dismiss()
        dialog.dismiss()
    }

    private fun sourceAvailable(): Boolean {
        val denial = environment.sourceDenial(source) ?: return true
        dismiss()
        android.widget.Toast.makeText(activity, denial.message, android.widget.Toast.LENGTH_SHORT).show()
        return false
    }

    private fun chooseStyle() {
        if (session.active != null || !processingAvailable()) return
        val styles = PersonaRegistry.all(activity)
        pick("Choose cleanup style", styles.map { it.title }) {
            chooseRoute(HistoryReprocessAction.Cleanup(styles[it]))
        }
    }

    private fun chooseLanguage() {
        if (session.active != null || !processingAvailable()) return
        val languages = KeyboardTranslation.chosen(activity)
        if (languages.isEmpty()) {
            notice("Add translation languages in Cleanup settings.")
            return
        }
        pick("Choose translation language", languages.map { it.englishName }) {
            chooseRoute(HistoryReprocessAction.Translate(languages[it]))
        }
    }

    private fun chooseRoute(action: HistoryReprocessAction) {
        if (session.active != null || !processingAvailable()) return
        val options = environment.options(source, action)
        options.block?.let {
            notice(it.message)
            return
        }
        val routeLabels = options.routes.map { it.label }
        val labels = routeLabels.mapIndexed { index, label ->
            if (routeLabels.count { it == label } == 1) label
            else "$label · Account ${routeLabels.take(index).count { it == label } + 1}"
        }
        pick("Choose one provider", labels) { index ->
            if (!processingAvailable()) return@pick
            val attempt = session.begin(options.routes[index]) ?: return@pick
            updateButtons()
            if (attempt.route.endpoint == null) start(attempt) else askToSend(attempt, labels[index])
        }
    }

    private fun askToSend(attempt: HistoryReprocessSession.Attempt, label: String) {
        val route = attempt.route
        fun decline() {
            cancelAttempt("Send declined.")
        }
        child = AlertDialog.Builder(activity)
            .setTitle("Send saved raw transcript?")
            .setMessage("${route.action.label}\n$label\nDestination ${route.destination}\n\n" +
                "The provider will receive the saved raw transcript. The result stays in this view.")
            .setNegativeButton("Cancel") { _, _ -> decline() }
            .setOnCancelListener { decline() }
            .setPositiveButton("Send and run") { _, _ -> start(attempt) }
            .show()
    }

    private fun start(attempt: HistoryReprocessSession.Attempt) {
        if (!session.confirm(attempt)) {
            if (session.finish(attempt)) {
                notice(session.invalidReason(attempt)?.message ?: HistoryReprocessBlock.ROUTE_CHANGED.message)
                updateButtons()
            }
            return
        }
        resultViews.removeAllViews()
        val route = attempt.route
        notice("Running ${route.action.label} · ${route.label}")
        run(environment, session, attempt) { result ->
            activity.runOnUiThread {
                if (!dialog.isShowing || session.active !== attempt) return@runOnUiThread
                val denial = session.invalidReason(attempt)
                if (!session.finish(attempt)) return@runOnUiThread
                updateButtons()
                if (denial != null) {
                    notice(denial.message)
                    return@runOnUiThread
                }
                when (result) {
                    is HistoryReprocessResult.Failure -> notice("${route.label}\n${result.message}")
                    is HistoryReprocessResult.Candidate -> {
                        status.visibility = View.GONE
                        val heading = result.partial?.let {
                            "Partial result · ${it.cleanedChunks} of ${it.totalChunks} sections processed"
                        } ?: "New result · This session"
                        resultViews.addView(TextView(activity).apply {
                            text = "${route.action.label} · ${route.label}"
                            if (result.partial != null) append("\nUnprocessed sections use saved raw text.")
                        })
                        resultViews.addView(textSection(heading, result.text, "", "Copy result", ::processingAvailable))
                    }
                }
            }
        }
    }

    private fun cancelAttempt(message: String = "Reprocessing cancelled.") {
        session.cancel()
        updateButtons()
        notice(message)
    }

    private fun updateButtons() {
        val idle = session.active == null
        val denial = environment.processingDenial()
            ?: HistoryReprocessBlock.RAW_MISSING.takeIf { source.rawText.isBlank() }
        rerun.isEnabled = idle && denial == null
        translate.isEnabled = rerun.isEnabled
        cancel.visibility = if (idle) View.GONE else View.VISIBLE
        if (denial != null) notice(denial.message)
    }

    private fun processingAvailable(): Boolean {
        if (environment.processingDenial() == null) return sourceAvailable()
        updateButtons()
        return false
    }

    private fun notice(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
    }

    private fun pick(title: String, labels: List<String>, select: (Int) -> Unit) {
        child = AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, position -> select(position) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun textSection(
        title: String,
        text: String?,
        empty: String,
        copyLabel: String,
        available: () -> Boolean = ::sourceAvailable,
    ) = column().apply {
        addView(TextView(activity).apply {
            this.text = title
            textSize = 16f
            setPadding(0, dp(6), 0, dp(4))
            isAccessibilityHeading = true
        })
        addView(TextView(activity).apply { this.text = text?.takeIf { it.isNotBlank() } ?: empty })
        if (!text.isNullOrBlank()) addView(button(copyLabel) { if (available()) copy(text) })
    }

    private fun button(label: String, onClick: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}
