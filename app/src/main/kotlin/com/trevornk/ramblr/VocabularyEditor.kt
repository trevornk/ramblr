package com.trevornk.ramblr

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.util.TypedValue
import android.view.MotionEvent
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.IOException

/**
 * The Personal Vocabulary editor dialog and its row summary, shared by both Settings entry
 * points (#217): the top-level "Personal vocabulary" row on [MainActivity] and the original
 * Vocabulary section on [BehaviorActivity].
 *
 * Extracted verbatim from BehaviorActivity's private `promptVocabulary`/`vocabularySummary`/
 * `vocabularyLocalOnlyNote` (#26/#185) when #140's discoverability complaint got the feature
 * promoted to the main screen -- one implementation, two callers, so the two rows can never
 * drift apart in behavior or copy. Same prefs key, same dialog, same inert-setting note.
 */
object VocabularyEditor {

    fun terms(context: Context): List<String> = VocabularyTerms.parse(
        prefs(context).getString(PREF_KEY, VocabularyTerms.DEFAULT_SERIALIZED)
    )

    /** Appends [term] to the vocabulary exactly as if typed into the editor dialog (#216: the
     *  suggestion UI's Add action) — same prefs key, same parse/serialize normalization, so a
     *  duplicate (case-insensitive) is a no-op just as it would be in the dialog. */
    fun addTerm(context: Context, term: String) {
        transferTermStore(context).withLock {
            val updated = VocabularyTerms.parse(VocabularyTerms.serialize(terms(context) + term))
            prefs(context).edit().putString(PREF_KEY, VocabularyTerms.serialize(updated)).apply()
        }
    }

    /** The Behavior row's subtitle: the term list itself, prefixed with the #185 inert-setting
     *  warning when nothing in the current configuration applies the terms. */
    fun rowSummary(context: Context): String =
        vocabularyRowSummaryText(terms(context), inert = localOnlyNote(context) != null)

    /** Non-null when the user's current configuration ignores the vocabulary entirely (#185):
     *  cloud transcription off AND no active cleanup path of any kind. Mirrors the real runtime
     *  gates: transcription's `use_local` pref, cleanup's master toggle, [CloudFeatureToggle]'s
     *  cloud gate, the chain's cleanup-capable entries, and -- for the local path, which applies
     *  terms via [VocabularyPostCorrector]'s output post-pass since #182 -- an actually
     *  installed local cleanup model ([ModelDownloader.localCleanupModelFile] non-null, the same
     *  check the executor's LOCAL_LLM branch fails on). */
    fun localOnlyNote(context: Context): String? {
        val cloudTranscription = !prefs(context).getBoolean("use_local", true)
        val cleanupOn = PostProcessingToggle.isEnabled(context)
        val cleanupEntries = ProviderChainStore.load(context).capableEntriesFor(needsTranscription = false)
        val cloudCleanup = cleanupOn &&
            CloudFeatureToggle.cleanupEnabled(context) &&
            cleanupEntries.any { it.kind != ProviderKind.LOCAL }
        val localCleanup = cleanupOn &&
            cleanupEntries.any { it.kind == ProviderKind.LOCAL } &&
            ModelDownloader.localCleanupModelFile(context, LocalCleanupProvider.selectedModel(context)) != null
        return VocabularyTerms.localOnlyNote(
            cloudTranscriptionActive = cloudTranscription,
            cloudCleanupActive = cloudCleanup,
            localCleanupActive = localCleanup,
        )
    }

    /** Shows the editor dialog. [onSaved] runs after a save so the caller can refresh its own
     *  row subtitle -- each entry point words that subtitle differently (term count on the main
     *  screen, term list on Behavior), which is why the dialog doesn't refresh anything itself. */
    fun prompt(activity: Activity, onSaved: () -> Unit) {
        val store = transferTermStore(activity)
        val original = try {
            store.withLock { store.readRaw() }
        } catch (_: IOException) {
            Toast.makeText(activity, R.string.vocab_transfer_error_read_local, Toast.LENGTH_SHORT).show()
            return
        }
        val input = BoundedEditText(activity).apply {
            hint = "One term per line, e.g. FastHTML"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setText(VocabularyTerms.serialize(VocabularyTerms.parse(original ?: VocabularyTerms.DEFAULT_SERIALIZED)))
            // Height is capped in BoundedEditText, so a long list scrolls inside the field.
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(dp(activity, 24), dp(activity, 8), dp(activity, 24), dp(activity, 8))
        }
        // #185/#182: the terms reach cloud transcription, cloud cleanup (prompt interpolation),
        // and -- since #182's option-2 post-pass -- local cleanup, where they are applied as a
        // deterministic correction over the model's output rather than in its prompt. Only
        // local transcription ignores them (#131), so the inert-setting note now fires only
        // when cleanup is off entirely on a local-transcription setup.
        val message = buildString {
            append(
                "Project names or jargon that speech-to-text often mishears. One per line.\n\n" +
                    "Applies to cloud transcription and to cleanup (cloud and local)."
            )
            localOnlyNote(activity)?.let { append("\n\n").append(it) }
        }
        // The message lives in the custom view rather than setMessage(): the framework gives its
        // message panel a greedy ScrollView that, in landscape / large fonts, starved the custom
        // panel and the button panel (#409). One bounded scrollable view keeps title + buttons.
        val messageView = TextView(activity).apply {
            val tv = TypedValue()
            if (activity.theme.resolveAttribute(android.R.attr.textAppearanceMedium, tv, true)) {
                setTextAppearance(tv.resourceId)
            }
            text = message
            setPadding(dp(activity, 24), dp(activity, 8), dp(activity, 24), dp(activity, 8))
        }
        val content = BoundedScrollView(activity).apply {
            addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(messageView)
                    addView(input)
                }
            )
        }
        val dialog = android.app.AlertDialog.Builder(activity)
            .setTitle("Personal vocabulary")
            .setView(content)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val saved = try {
                store.withLock {
                    if (store.readRaw() != original) return@withLock false
                    val terms = VocabularyTerms.parse(input.text.toString())
                    prefs(activity).edit().putString(PREF_KEY, VocabularyTerms.serialize(terms)).apply()
                    true
                }
            } catch (_: IOException) {
                false
            }
            if (saved) {
                dialog.dismiss()
                onSaved()
            } else {
                android.app.AlertDialog.Builder(activity)
                    .setMessage(R.string.vocab_editor_stale)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    /** Same "custom_vocabulary_terms" key every reader uses ([WhisperAccessibilityService],
     *  [ProcessTextActivity], [BackupManager]'s backup set) -- literal here because
     *  ProcessTextActivity's mirror constant lives in its private companion. */
    private const val PREF_KEY = "custom_vocabulary_terms"

    internal fun transferTermStore(context: Context) = SharedPrefsVocabularyTermStore(prefs(context), PREF_KEY)

    private fun prefs(context: Context) = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)

    /** Height currently visible to [view]'s window (re-read per measure, so landscape, font scale
     *  and the IME are all accounted for). */
    private fun visibleHeight(view: View): Int {
        val visible = Rect().also { view.getWindowVisibleDisplayFrame(it) }.height()
        return if (visible > 0) visible else view.resources.displayMetrics.heightPixels
    }

    /** Applies [fraction] of the visible height as an AT_MOST bound on [heightMeasureSpec]. */
    private fun capped(view: View, heightMeasureSpec: Int, fraction: Float): Int {
        val cap = (visibleHeight(view) * fraction).toInt()
        val limit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) cap
        else minOf(cap, View.MeasureSpec.getSize(heightMeasureSpec))
        return View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
    }

    /** The dialog's whole custom view (message + field): scrolls, and never takes more than
     *  [CONTENT_FRACTION] of the window so the title and Save/Cancel always keep their space. */
    private class BoundedScrollView(context: Context) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, capped(this, heightMeasureSpec, CONTENT_FRACTION))
        }
    }

    /** Caps the field at [FIELD_FRACTION] of the window; a longer list scrolls inside it. Inside
     *  the outer ScrollView the field is measured UNSPECIFIED, hence the explicit cap. */
    private class BoundedEditText(context: Context) : EditText(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, capped(this, heightMeasureSpec, FIELD_FRACTION))
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Keep the outer ScrollView from stealing a drag the field can scroll itself.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                parent?.requestDisallowInterceptTouchEvent(canScrollVertically(-1) || canScrollVertically(1))
            }
            return super.dispatchTouchEvent(event)
        }
    }

    private const val CONTENT_FRACTION = 0.6f
    private const val FIELD_FRACTION = 0.45f

    private fun dp(context: Context, n: Int) = (n * context.resources.displayMetrics.density).toInt()
}
