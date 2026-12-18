package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Rect
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.IOException

/** Editor and manager for the correction rules. Entry points belong with delivery integration. */
internal object VocabularyCorrectionDialog {
    const val TAG_HEARD = "correction_heard"
    const val TAG_INTENDED = "correction_intended"
    const val TAG_PACKAGE = "correction_package"
    const val TAG_PREVIEW = "correction_preview"

    fun showEditor(
        activity: Activity,
        store: CorrectionMemoryStore,
        selectedHeard: String? = null,
        existing: CorrectionMapping? = null,
        onChanged: () -> Unit = {},
    ): AlertDialog {
        val heard = field(activity, TAG_HEARD, R.string.correction_heard,
            existing?.heard ?: CorrectionMappingValidation.selectedPhrase(selectedHeard))
        val intended = field(activity, TAG_INTENDED, R.string.correction_intended, existing?.intended.orEmpty())
        val scope = field(activity, TAG_PACKAGE, R.string.correction_package, existing?.targetPackage.orEmpty())
        val scopeHelp = TextView(activity).apply {
            setText(R.string.correction_package_help)
        }
        val preview = TextView(activity).apply {
            tag = TAG_PREVIEW
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val error = TextView(activity).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val content = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val visible = Rect().also(::getWindowVisibleDisplayFrame).height()
                val available = if (visible > 0) visible else resources.displayMetrics.heightPixels
                val cap = (available * 0.6f).toInt()
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            val sidePadding = (24 * resources.displayMetrics.density).toInt()
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(sidePadding, 0, sidePadding, 0)
                addView(heard)
                addView(intended)
                addView(scope)
                addView(scopeHelp)
                addView(preview)
                addView(error)
            })
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (existing == null) R.string.correction_add else R.string.correction_edit)
            .setView(content)
            .setPositiveButton(R.string.correction_save, null)
            .setNegativeButton(R.string.correction_reject, null)
            .apply { if (existing != null) setNeutralButton(R.string.correction_delete, null) }
            .show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun validate() = CorrectionMappingValidation.validate(
            heard.text.toString(), intended.text.toString(), scope.text.toString(),
        )
        fun showError(message: Int?) {
            error.visibility = if (message == null) View.GONE else View.VISIBLE
            error.text = message?.let(activity::getString).orEmpty()
        }
        fun refresh() {
            when (val check = validate()) {
                is CorrectionValidationResult.Valid -> {
                    preview.text = activity.getString(R.string.correction_preview,
                        ruleLabel(activity, check.heard, check.intended, check.targetPackage))
                    save.isEnabled = true
                    showError(null)
                }
                is CorrectionValidationResult.Invalid -> {
                    preview.text = ""
                    save.isEnabled = false
                    showError(if (check.error == CorrectionValidationError.HEARD_BLANK ||
                        check.error == CorrectionValidationError.INTENDED_BLANK) null else messageFor(check.error))
                }
            }
        }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh()
        }
        listOf(heard, intended, scope).forEach { it.addTextChangedListener(watcher) }
        refresh()
        save.setOnClickListener {
            val check = validate()
            if (check !is CorrectionValidationResult.Valid) return@setOnClickListener
            val result = try {
                if (existing == null) store.confirm(check.heard, check.intended, check.targetPackage)
                else store.update(existing.id, check.heard, check.intended, check.targetPackage)
            } catch (_: IOException) {
                showError(R.string.correction_store_error)
                return@setOnClickListener
            }
            when (result) {
                is CorrectionSaveResult.Saved -> {
                    dialog.dismiss()
                    onChanged()
                }
                is CorrectionSaveResult.Rejected -> showError(messageFor(result.error))
            }
        }
        if (existing != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.correction_delete_title)
                    .setMessage(ruleLabel(activity, existing.heard, existing.intended, existing.targetPackage))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.correction_delete) { _, _ ->
                        try {
                            if (store.delete(existing.id)) {
                                dialog.dismiss()
                                onChanged()
                            } else {
                                showError(R.string.correction_missing)
                            }
                        } catch (_: IOException) {
                            showError(R.string.correction_store_error)
                        }
                    }
                    .show()
            }
        }
        return dialog
    }

    fun showManager(activity: Activity, store: CorrectionMemoryStore): AlertDialog {
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.correction_manager)
            .setNegativeButton(R.string.correction_close, null)
        val rules = try {
            store.all()
        } catch (_: IOException) {
            return builder.setMessage(R.string.correction_store_error).show()
        }
        builder.setPositiveButton(R.string.correction_add) { _, _ ->
            showEditor(activity, store, onChanged = { showManager(activity, store) })
        }
        if (rules.isEmpty()) {
            builder.setMessage(R.string.correction_empty)
        } else {
            builder.setItems(rules.map { ruleLabel(activity, it.heard, it.intended, it.targetPackage) }.toTypedArray()) { _, index ->
                showEditor(activity, store, existing = rules[index], onChanged = { showManager(activity, store) })
            }
        }
        return builder.show()
    }

    private fun field(activity: Activity, key: String, hintId: Int, initial: String) = EditText(activity).apply {
        tag = key
        setHint(hintId)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        isSingleLine = true
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        setText(initial)
    }

    private fun ruleLabel(activity: Activity, heard: String, intended: String, scope: String?): String =
        activity.getString(R.string.correction_rule_label, heard, intended, scope ?: activity.getString(R.string.correction_all_apps))

    private fun messageFor(error: CorrectionValidationError): Int = when (error) {
        CorrectionValidationError.INVALID_TARGET_PACKAGE -> R.string.correction_invalid_package
        CorrectionValidationError.NO_OP_MAPPING -> R.string.correction_no_op
        CorrectionValidationError.DUPLICATE_MAPPING -> R.string.correction_duplicate
        CorrectionValidationError.CAPACITY_REACHED -> R.string.correction_capacity
        CorrectionValidationError.NOT_FOUND -> R.string.correction_missing
        CorrectionValidationError.INTENDED_INVALID_CHARS,
        CorrectionValidationError.INTENDED_TOO_LONG,
        CorrectionValidationError.INTENDED_BLANK -> R.string.correction_invalid_intended
        else -> R.string.correction_invalid_heard
    }
}
