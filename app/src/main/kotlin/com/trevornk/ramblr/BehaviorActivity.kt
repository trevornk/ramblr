package com.trevornk.ramblr

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * "Behavior" settings screen (#104 restructure), shown one [Section] at a time from the main
 * list: Floating icon (ring on/off, visibility, auto-hide, hide-icon), Recording (silence
 * auto-stop), Words and snippets, and Privacy (exclusions, the off switch, the automation hook).
 * Rows were moved here verbatim -- same prefs keys, same toggle logic, same dialogs -- this is a
 * pure UI reorganization. Since the settings regroup, the debug toggle lives under Diagnostics
 * ([DataLogsActivity]), the per-app style and raw-text rows under AI cleanup, and compressed
 * upload plus the on-device tuning knobs under Speech recognition.
 */
class BehaviorActivity : BaseSettingsActivity() {

    private lateinit var ringSwitch: MaterialSwitch
    private lateinit var ringRowSub: TextView
    private lateinit var serviceOffRowSub: TextView
    private lateinit var hideIconSwitch: MaterialSwitch
    private lateinit var automationOffHookSwitch: MaterialSwitch
    private lateinit var exclusionListRowSub: TextView
    private lateinit var autoPeekSwitch: MaterialSwitch
    private lateinit var ringVisibilityRowSub: TextView
    private lateinit var autoPeekDelayRow: LinearLayout
    private lateinit var peekSizeRow: LinearLayout
    private lateinit var singleTapRestoreSwitch: MaterialSwitch
    private lateinit var longPressCancelUndoSwitch: MaterialSwitch
    private lateinit var longPressRecordingMenuSwitch: MaterialSwitch
    private lateinit var bubbleShortcutRow: LinearLayout
    private lateinit var silenceAutoStopSwitch: MaterialSwitch
    private lateinit var silenceAutoStopRow: LinearLayout
    private lateinit var hapticsSwitch: MaterialSwitch
    private lateinit var hapticsStrengthRow: LinearLayout
    private lateinit var hapticsLengthRow: LinearLayout
    private lateinit var silenceAutoStopThresholdRow: LinearLayout
    /** Latest WorkManager state for the on-demand Silero VAD model download (#108), used to avoid
     *  double-enqueuing while one is already pending/running. */
    private var silenceAutoStopVadDownloadState: WorkInfo.State? = null
    /** True from the moment the user turns the toggle on with no model installed yet, until the
     *  triggered download resolves (success or failure) -- see [onSilenceAutoStopToggled]. Lets
     *  [onSilenceAutoStopVadWorkInfos] tell "a download this toggle triggered just finished" apart
     *  from an unrelated download (or one already in flight before this screen opened). */
    private var silenceAutoStopPendingEnable = false
    private lateinit var vocabularyRowSub: TextView
    private lateinit var snippetsRowSub: TextView
    private lateinit var vocabSuggestionsSwitch: MaterialSwitch
    private lateinit var suggestionsContainer: LinearLayout
    private lateinit var dismissedSuggestionsRow: LinearLayout
    // Built unconditionally and shown/hidden in refresh() (#L16): building it only when hidden at
    // onCreate meant hiding the icon via the overlay while this screen was paused left no way back
    // on resume, and it relied on recreate() as a refresh hammer.
    private lateinit var iconHiddenRow: LinearLayout

    /** The screens this activity's rows are split across (see [EXTRA_SECTION]). Every row is still
     *  built on every launch, so refresh() can keep updating all of them unconditionally; only
     *  the requested section's rows are attached. */
    enum class Section(val title: String) {
        ICON("Floating icon"),
        DICTATION("Recording"),
        WORDS("Words and snippets"),
        PRIVACY("Privacy"),
    }

    private val placed = mutableMapOf<Section, MutableList<Pair<Int, View>>>()

    private fun place(section: Section, order: Int, view: View) {
        placed.getOrPut(section) { mutableListOf() } += order to view
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = vertical(0, 0)
        val shown = intent.getStringExtra(EXTRA_SECTION)?.let { name -> Section.entries.firstOrNull { it.name == name } }

        root.addView(TextView(this).apply {
            text = shown?.title ?: "Behavior"
            textSize = 32f
            setPadding(dp(24), dp(64), dp(24), dp(24))
        })

        // Floating ring on/off (app-owned, works in BOTH invocation modes), moved here from Ways
        // to start dictation: a direct toggle over IconHiddenState, the same flag the long-press
        // "Hide icon" menu and the "Icon is currently hidden" restore row below already share.
        ringSwitch = MaterialSwitch(this).apply { isClickable = false }
        val ringRow = settingsRow("Floating ring", "Checking...", ringSwitch) {
            val nowHidden = !IconHiddenState.isHidden(this)
            IconHiddenState.setHidden(this, nowHidden)
            if (nowHidden) {
                // Same affordance chain as the long-press hide (#135): once the ring is gone
                // the notification is the way back that doesn't require finding this screen.
                IconVisibilityNotifications.postHidden(this)
            } else {
                IconVisibilityNotifications.cancel(this)
            }
            WhisperAccessibilityService.instance?.applyOverlayVisibility()
            refresh()
        }
        ringRowSub = ringRow.findViewWithTag("subtitle")
        place(Section.ICON, 1, ringRow)

        place(Section.ICON, 5, settingsRow("Size and colors", OverlayAppearanceActivity.subtitle(this)) {
            startActivity(android.content.Intent(this, OverlayAppearanceActivity::class.java))
        })

        hideIconSwitch = MaterialSwitch(this).apply {
            isChecked = HideIconToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.ICON, 60, settingsRow(
            "Allow hiding the floating icon",
            "Adds \"Hide icon\" to the long-press menu. You bring the icon back from a notification",
            hideIconSwitch
        ) {
            val newVal = !hideIconSwitch.isChecked
            HideIconToggle.setEnabled(this, newVal)
            hideIconSwitch.isChecked = newVal
        })

        // #257: opt-in automation hook. Placed next to the other invocation-adjacent toggles
        // rather than in a separate settings area, because the people who want it (automation users trying to
        // keep Ramblr out of banking apps) are looking at behavior, not internals.
        automationOffHookSwitch = MaterialSwitch(this).apply {
            isChecked = AutomationOffHookToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.PRIVACY, 20, settingsRow(
            "Let automation apps turn Ramblr off",
            "Lets Tasker or MacroDroid switch Ramblr off. Any app on your phone could use it, " +
                "so leave this off unless you need it",
            automationOffHookSwitch,
            details = "Adds a broadcast that switches the accessibility service off, more reliable " +
                "than having the automation app edit the accessibility setting directly",
        ) {
            val newVal = !automationOffHookSwitch.isChecked
            AutomationOffHookToggle.setEnabled(this, newVal)
            automationOffHookSwitch.isChecked = newVal
            if (newVal) showAutomationOffHookHelp()
        })

        // #256: per-app exclusion list. A settings row that just launches its own picker screen,
        // same pattern as StyleManagerActivity's link from elsewhere in Settings -- the summary
        // states plainly that this is a behavioral suppression, not the off switch, per the
        // issue's own privacy-copy requirement, so a user landing here from a search never reads
        // this as a security boundary before even opening the picker.
        val exclusionListRow = settingsRow(
            "App exclusions",
            exclusionListSummary(),
            indent = 0,
            details = "Only suppresses recording and insertion: it does not detach the service or " +
                "bypass bank fraud detection",
        ) {
            startActivity(android.content.Intent(this, ExclusionListActivity::class.java))
        }
        exclusionListRowSub = exclusionListRow.findViewWithTag("subtitle")
        place(Section.PRIVACY, 10, exclusionListRow)

        // #254 off switch, moved here from Ways to start dictation so every "keep Ramblr out"
        // control sits on one screen. In system-controls mode this is the ONLY off switch that
        // exists anywhere, because the OS hides the master toggle on Ramblr's own Accessibility
        // page for INVISIBLE_TOGGLE services -- so it must stay easy to find.
        val serviceOffRow = settingsRow("Turn Ramblr off", "Checking...") {
            ServiceOffFlow.onRowTapped(this) { refresh() }
        }
        serviceOffRowSub = serviceOffRow.findViewWithTag("subtitle")
        place(Section.PRIVACY, 15, serviceOffRow)

        val ringVisibilityRow = settingsRow(getString(R.string.ring_visibility_title), ringVisibilitySummary()) { promptRingVisibility() }
        ringVisibilityRowSub = ringVisibilityRow.findViewWithTag("subtitle")
        place(Section.ICON, 10, ringVisibilityRow)

        autoPeekSwitch = MaterialSwitch(this).apply {
            isChecked = AutoPeekToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.ICON, 20, settingsRow(
            "Auto-hide icon when idle",
            "Slides the icon to the screen edge after a few seconds without use",
            autoPeekSwitch,
            details = "Turn off to keep it fully visible at all times",
        ) {
            val newVal = !autoPeekSwitch.isChecked
            AutoPeekToggle.setEnabled(this, newVal)
            autoPeekSwitch.isChecked = newVal
            if (!newVal) WhisperAccessibilityService.instance?.restoreFromPeekIfPeeked()
            refresh()
        })

        autoPeekDelayRow = settingsRow(
            "Auto-hide delay",
            autoPeekDelaySummary(),
            indent = 1
        ) { promptAutoPeekDelay() }
        place(Section.ICON, 21, autoPeekDelayRow)

        peekSizeRow = settingsRow(
            "Peeked sliver size",
            peekSizeSummary(),
            indent = 1
        ) { promptPeekSize() }
        place(Section.ICON, 22, peekSizeRow)

        singleTapRestoreSwitch = MaterialSwitch(this).apply {
            isChecked = SingleTapRestoreToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.ICON, 23, settingsRow(
            "Single-tap restore and record",
            "When the icon sits at the edge, one tap brings it back and starts recording. Off: the first tap only brings it back",
            singleTapRestoreSwitch,
            indent = 1,
            details = "Off by default",
        ) {
            val newVal = !singleTapRestoreSwitch.isChecked
            SingleTapRestoreToggle.setEnabled(this, newVal)
            singleTapRestoreSwitch.isChecked = newVal
        })

        // #361: lets a user take the two destructive long-press actions (cancel a transcription,
        // undo the last insertion) off the ring after losing a dictation to an accidental hold.
        // Independent of auto-hide, so unlike the rows above it is never greyed out in refresh().
        longPressCancelUndoSwitch = MaterialSwitch(this).apply {
            isChecked = LongPressCancelUndoToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.ICON, 30, settingsRow(
            "Long-press cancels and undoes",
            "Hold the icon to cancel a dictation in progress or undo the last insertion. Off: holding only opens the style menu",
            longPressCancelUndoSwitch,
        ) {
            val newVal = !longPressCancelUndoSwitch.isChecked
            LongPressCancelUndoToggle.setEnabled(this, newVal)
            longPressCancelUndoSwitch.isChecked = newVal
        })

        // #415: default on -- a hold while recording opens Discard / Continue / Stop and transcribe.
        longPressRecordingMenuSwitch = MaterialSwitch(this).apply {
            isChecked = LongPressRecordingMenuToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.ICON, 32, settingsRow(
            "Long-press opens recording menu",
            "Hold the icon while recording to choose Discard, Continue, or Stop and transcribe. Recording keeps going while the menu is open. Off: a hold just stops, like a tap",
            longPressRecordingMenuSwitch,
        ) {
            val newVal = !longPressRecordingMenuSwitch.isChecked
            LongPressRecordingMenuToggle.setEnabled(this, newVal)
            longPressRecordingMenuSwitch.isChecked = newVal
        })

        // Optional long-press-menu shortcut that launches an app the user picks. Off ("Not set") by default.
        bubbleShortcutRow = settingsRow(
            getString(R.string.bubble_shortcut_title),
            bubbleShortcutSummary(),
        ) { promptBubbleShortcut() }
        place(Section.ICON, 31, bubbleShortcutRow)

        // Silence-based auto-stop (#108, mode 1). Off by default (see SilenceAutoStopToggle's
        // kdoc for why) and a genuine behavior change, so it gets its own paired toggle+threshold
        // rows following autoPeekSwitch/autoPeekDelayRow's existing pattern above.
        silenceAutoStopSwitch = MaterialSwitch(this).apply {
            isChecked = SilenceAutoStopToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        silenceAutoStopRow = settingsRow(
            "Auto-stop after silence",
            silenceAutoStopSummary(),
            silenceAutoStopSwitch
        ) {
            onSilenceAutoStopToggled(!silenceAutoStopSwitch.isChecked)
        }
        place(Section.DICTATION, 10, silenceAutoStopRow)

        silenceAutoStopThresholdRow = settingsRow(
            "Silence threshold",
            silenceAutoStopThresholdSummary(),
            indent = 1
        ) { promptSilenceAutoStopThreshold() }
        place(Section.DICTATION, 11, silenceAutoStopThresholdRow)

        // Haptic tick on dictation start/stop (#385). Off by default; strength/length rows are
        // greyed (not hidden) while off, but "Test" always plays so the user can feel a setting.
        hapticsSwitch = MaterialSwitch(this).apply {
            isChecked = HapticPrefs.load(this@BehaviorActivity).enabled
            isClickable = false
        }
        place(Section.DICTATION, 12, settingsRow(
            "Vibrate on start and stop",
            "A short haptic tick when dictation starts and stops. Follows your system vibration and touch-feedback settings",
            hapticsSwitch,
        ) {
            val newVal = !hapticsSwitch.isChecked
            HapticPrefs.setEnabled(this, newVal)
            hapticsSwitch.isChecked = newVal
            refresh()
        })
        hapticsStrengthRow = settingsRow("Vibration strength", hapticsStrengthSummary(), indent = 1) {
            promptHapticsStrength()
        }
        place(Section.DICTATION, 13, hapticsStrengthRow)
        hapticsLengthRow = settingsRow("Vibration length", hapticsLengthSummary(), indent = 1) {
            promptHapticsLength()
        }
        place(Section.DICTATION, 14, hapticsLengthRow)
        place(Section.DICTATION, 15, settingsRow(
            "Test vibration",
            "Plays once with the strength and length above, even if the switch is off",
            indent = 1,
        ) { DictationHaptics.forContext(this).playTest() })

        // Fallback restore path (#Feature B): if the icon is currently hidden -- including for
        // someone who turns the toggle above off while already hidden -- give them a way back
        // that doesn't depend on the notification still being around.
        iconHiddenRow = settingsRow("Icon is currently hidden", "Tap to show it again") {
            IconHiddenState.setHidden(this, false)
            WhisperAccessibilityService.instance?.applyOverlayVisibility()
            IconVisibilityNotifications.cancel(this)
            refresh()
        }
        place(Section.ICON, 61, iconHiddenRow)

        // Snippets (#248): its own row, not folded into Vocabulary -- the two features solve
        // different problems (spelling correction vs. whole-phrase canned-text insertion) and
        // are deliberately independent (see SnippetExpander's kdoc for why expansion runs after
        // vocabulary correction, never interleaved with it).
        val snippetsRow = settingsRow("Snippets", SnippetManagerActivity.subtitle(this)) {
            startActivity(android.content.Intent(this, SnippetManagerActivity::class.java))
        }
        snippetsRowSub = snippetsRow.findViewWithTag("subtitle")
        place(Section.WORDS, 40, snippetsRow)

        val vocabularyRow = settingsRow("Personal vocabulary", VocabularyEditor.rowSummary(this)) {
            VocabularyEditor.prompt(this) { refresh() }
        }
        vocabularyRowSub = vocabularyRow.findViewWithTag("subtitle")
        place(Section.WORDS, 10, vocabularyRow)
        place(Section.WORDS, 11, settingsRow(
            getString(R.string.vocab_transfer_title),
            getString(R.string.vocab_transfer_settings_subtitle),
        ) { VocabularyTransferActivity.start(this) })

        // Smart vocabulary suggestions (#216): master toggle plus the dynamic Suggested-terms
        // section and the Dismissed-suggestions review row. Turning the toggle off clears all
        // accumulated candidate counters (off = nothing retained -- see
        // VocabularySuggestionsToggle's kdoc); the dismissed list survives it, being user
        // decisions rather than collected counters.
        vocabSuggestionsSwitch = MaterialSwitch(this).apply {
            isChecked = VocabularySuggestionsToggle.isEnabled(this@BehaviorActivity)
            isClickable = false
        }
        place(Section.WORDS, 20, settingsRow(
            "Smart vocabulary suggestions",
            "Suggests words to add when dictation keeps getting them wrong. Stays on this phone; turning it off forgets what it noticed",
            vocabSuggestionsSwitch
        ) {
            val newVal = !vocabSuggestionsSwitch.isChecked
            VocabularySuggestionsToggle.setEnabled(this, newVal)
            vocabSuggestionsSwitch.isChecked = newVal
            refresh()
        })

        // Rebuilt from scratch on every refresh(): suggestions change between resumes (new
        // dictations) and after every Add/Dismiss, and the row count varies, so declarative
        // rebuild beats trying to patch child views in place.
        suggestionsContainer = vertical(0, 0)
        place(Section.WORDS, 21, suggestionsContainer)

        dismissedSuggestionsRow = settingsRow(
            "Dismissed suggestions",
            "Checking...",
            indent = 1
        ) { promptDismissedSuggestions() }
        place(Section.WORDS, 22, dismissedSuggestionsRow)

        // One section per screen when opened from the main list; every section, each under its
        // own header, when opened without one.
        for (section in Section.entries) {
            if (shown != null && section != shown) continue
            val rows = placed[section].orEmpty().sortedBy { it.first }
            if (rows.isEmpty()) continue
            if (shown == null) root.addView(sectionHeader(section.title))
            rows.forEach { root.addView(it.second) }
        }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
        })

        observeSilenceAutoStopVadDownload()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun ringVisibilityLabel(mode: RingVisibilityMode): String = getString(
        when (mode) {
            RingVisibilityMode.ALWAYS -> R.string.ring_visibility_always
            RingVisibilityMode.KEYBOARD -> R.string.ring_visibility_keyboard
            RingVisibilityMode.TEXT_FIELD -> R.string.ring_visibility_text_field
        },
    )

    private fun ringVisibilitySummary(): String {
        val choice = getString(
            when (RingVisibilityMode.read(this)) {
                RingVisibilityMode.ALWAYS -> R.string.ring_visibility_always
                RingVisibilityMode.KEYBOARD -> R.string.ring_visibility_keyboard
                RingVisibilityMode.TEXT_FIELD -> R.string.ring_visibility_text_field_summary
            },
        )
        return getString(R.string.ring_visibility_summary, choice)
    }

    private fun promptRingVisibility() {
        val modes = RingVisibilityMode.entries
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.ring_visibility_title)
            .setSingleChoiceItems(
                modes.map { ringVisibilityLabel(it) }.toTypedArray(),
                modes.indexOf(RingVisibilityMode.read(this)),
            ) { dialog, which ->
                // The running service watches this preference and re-subscribes / re-lays-out the
                // ring itself (WhisperAccessibilityService.startObservingRingMode).
                RingVisibilityMode.write(this, modes[which])
                refresh()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refresh() {
        iconHiddenRow.visibility = if (IconHiddenState.isHidden(this)) View.VISIBLE else View.GONE
        val ringVisible = !IconHiddenState.isHidden(this)
        ringSwitch.isChecked = ringVisible
        ringRowSub.text = invocationRingSubtitleText(ringVisible)
        serviceOffRowSub.text = ServiceOffFlow.subtitle(this)
        hideIconSwitch.isChecked = HideIconToggle.isEnabled(this)
        automationOffHookSwitch.isChecked = AutomationOffHookToggle.isEnabled(this)
        exclusionListRowSub.text = exclusionListSummary()
        ringVisibilityRowSub.text = ringVisibilitySummary()
        autoPeekSwitch.isChecked = AutoPeekToggle.isEnabled(this)
        singleTapRestoreSwitch.isChecked = SingleTapRestoreToggle.isEnabled(this)
        longPressCancelUndoSwitch.isChecked = LongPressCancelUndoToggle.isEnabled(this)
        longPressRecordingMenuSwitch.isChecked = LongPressRecordingMenuToggle.isEnabled(this)
        bubbleShortcutRow.findViewWithTag<TextView>("subtitle").text = bubbleShortcutSummary()
        silenceAutoStopSwitch.isChecked = SilenceAutoStopToggle.isEnabled(this)
        hapticsSwitch.isChecked = HapticPrefs.load(this).enabled
        hapticsStrengthRow.findViewWithTag<TextView>("subtitle").text = hapticsStrengthSummary()
        hapticsLengthRow.findViewWithTag<TextView>("subtitle").text = hapticsLengthSummary()
        setRowEnabled(hapticsStrengthRow, hapticsSwitch.isChecked)
        setRowEnabled(hapticsLengthRow, hapticsSwitch.isChecked)
        silenceAutoStopThresholdRow.findViewWithTag<TextView>("subtitle").text = silenceAutoStopThresholdSummary()
        refreshSilenceAutoStopSummary()
        vocabularyRowSub.text = VocabularyEditor.rowSummary(this)
        snippetsRowSub.text = SnippetManagerActivity.subtitle(this)
        vocabSuggestionsSwitch.isChecked = VocabularySuggestionsToggle.isEnabled(this)
        refreshSuggestionSections()
        autoPeekDelayRow.findViewWithTag<TextView>("subtitle").text = autoPeekDelaySummary()
        peekSizeRow.findViewWithTag<TextView>("subtitle").text = peekSizeSummary()
        // Only meaningful while auto-hide is on: greyed out, still visible, otherwise.
        val autoPeekOn = AutoPeekToggle.isEnabled(this)
        setRowEnabled(autoPeekDelayRow, autoPeekOn)
        setRowEnabled(peekSizeRow, autoPeekOn)
        (singleTapRestoreSwitch.parent as? View)?.let { setRowEnabled(it, autoPeekOn) }
    }

    // --- Smart vocabulary suggestions (#216) ---

    /**
     * Rebuilds the Suggested-terms section and the Dismissed-suggestions row. The section only
     * exists when the toggle is on AND there is at least one over-threshold suggestion; the
     * dismissed row shows whenever the dismissed list is non-empty (even with the toggle off,
     * so the user can always review what they've dismissed).
     */
    private fun refreshSuggestionSections() {
        suggestionsContainer.removeAllViews()
        if (VocabularySuggestionsToggle.isEnabled(this)) {
            val suggestions = VocabularySuggestionStore.pendingSuggestions(this, VocabularyEditor.terms(this))
            if (suggestions.isNotEmpty()) {
                suggestionsContainer.addView(subsectionHeader("Suggested terms"))
                for (suggestion in suggestions) {
                    suggestionsContainer.addView(settingsRow(
                        suggestion.term,
                        suggestion.evidenceLine(),
                        indent = 1
                    ) { promptSuggestion(suggestion) })
                }
            }
        }
        dismissedSuggestionsRow.findViewWithTag<TextView>("subtitle").text =
            dismissedSuggestionsSummary()
        dismissedSuggestionsRow.visibility =
            if (VocabularySuggestionStore.dismissedTerms(this).isEmpty()) View.GONE else View.VISIBLE
    }

    private fun dismissedSuggestionsSummary(): String {
        val count = VocabularySuggestionStore.dismissedTerms(this).size
        return "$count term${if (count == 1) "" else "s"} you chose not to add. Tap to review or restore"
    }

    /**
     * #257: shown once when the user opts in, because a broadcast hook is useless if you don't
     * know the exact intent to send. Copy-to-clipboard rather than prose-only: the command
     * name is long and mistyping it fails silently (an unmatched broadcast is a no-op, not an
     * error), which would look exactly like the feature not working.
     *
     * Targets Ramblr's numeric hosting user to avoid implicit/current-user selection requiring
     * cross-user privileges from an ordinary app caller.
     *
     * Also surfaces the privileged re-enable command ([automationOffHookEnableCommand]) as a
     * SEPARATE copy action from the off command: the two commands need different execution
     * contexts (off runs as an ordinary same-user command; enable needs a process that already
     * holds WRITE_SECURE_SETTINGS), so keeping them as distinct buttons avoids implying either
     * works the same way as the other. The enable command bakes in whichever mode/user is
     * current AT COPY TIME ([InvocationServiceMode.activeComponent], [hostingUserId]); if the
     * mode or hosting user changes afterward, the user must reopen this dialog and copy again.
     */
    private fun showAutomationOffHookHelp() {
        val hostingUserId = userIdForUid(android.os.Process.myUid())
        val offCommand = automationOffHookCommand(packageName, hostingUserId)
        val diagnosticCommand = automationDiagnosticCommand(packageName, hostingUserId)
        val enableComponent = InvocationSecureSettings.serviceComponent(this)
        val enableCommand = automationOffHookEnableCommand(enableComponent, hostingUserId)
        android.app.AlertDialog.Builder(this)
            .setTitle("Automation off-hook enabled")
            .setMessage(
                "Ramblr now responds to this broadcast by turning its accessibility service " +
                    "off:\n\n$offCommand\n\nIn MacroDroid or Tasker, use a \u201CShell\u201D / \u201CRun " +
                    "command\u201D action with that line -- it runs as an ordinary same-user " +
                    "command, no ADB or root needed.\n\nThe broadcast reports back a result " +
                    "code if your automation tool captures one: 0 means the off-hook toggle is " +
                    "off (nothing happened), 1 means Ramblr's service was live and disableSelf " +
                    "was requested, 2 means the toggle is on but no live service was found to " +
                    "disable.\n\n" +
                    "CHECKING RAMBLR'S STATUS\n\nThis companion broadcast reports status without " +
                    "changing anything:\n\n$diagnosticCommand\n\nIt replies with result code 3 " +
                    "and a data line of five true/false fields, the useful one being " +
                    "active_component_enabled.\n\n" + automationReEnableVerifyGuidance() +
                    "\n\nTURNING IT BACK ON\n\nThere is no \u201Cturn on\u201D broadcast: " +
                    "re-enabling an accessibility service needs a permission apps aren't given, " +
                    "so that stays your automation tool's own \u201CAccessibility Service " +
                    "\u2192 Enable\u201D action, or Android's Accessibility settings.\n\nWhere you " +
                    "control a shell that already holds WRITE_SECURE_SETTINGS itself (an adb " +
                    "shell granted it, or root), this command re-adds Ramblr directly:\n\n" +
                    "$enableCommand\n\nIt is written for user $hostingUserId and " +
                    "$enableComponent as of now -- copy it again if the mode or hosting user " +
                    "changes. Granting that permission to Ramblr does NOT give it to an " +
                    "automation tool's shell action; whether a given shell action can run this " +
                    "depends on what that action executes as, and it fails with a permission " +
                    "error anywhere that authority is missing. It preserves other apps' " +
                    "accessibility entries and is safe to re-run, but the read/write isn't " +
                    "atomic -- another writer racing it can still win -- and a successful write " +
                    "is not proof the service actually bound."
            )
            .setPositiveButton("Copy a command\u2026") { _, _ ->
                showAutomationCommandCopyChooser(offCommand, diagnosticCommand, enableCommand)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /**
     * Copy picker for [showAutomationOffHookHelp]'s three commands (#254).
     *
     * A second step rather than three dialog buttons because AlertDialog has exactly three button
     * slots and one is spent on Close -- and dropping Close to free a slot would leave a wall of
     * help text with no visible way out. Mirrors the existing [setItems] chooser this screen
     * already uses for restoring dismissed banners.
     */
    private fun showAutomationCommandCopyChooser(
        offCommand: String,
        diagnosticCommand: String,
        enableCommand: String,
    ) {
        val choices = arrayOf(
            "Off command",
            "Status command",
            "Re-enable command (privileged shell only)",
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Copy which command?")
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> copyToClipboard("Ramblr off-hook", offCommand)
                    1 -> copyToClipboard("Ramblr status check", diagnosticCommand)
                    else -> copyToClipboard("Ramblr re-enable (privileged)", enableCommand)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
        toast("Command copied")
    }

    /** Add/Dismiss decision dialog for one suggestion. Add goes through [VocabularyEditor.addTerm]
     *  so the term lands exactly like a manually typed one; both paths drop the candidate's
     *  counters ([VocabularySuggestionStore.dismiss] / [VocabularySuggestionStore.removeCandidate]). */
    private fun promptSuggestion(suggestion: VocabularySuggestionStore.Suggestion) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Add \u201C${suggestion.term}\u201D to vocabulary?")
            .setMessage(
                suggestion.evidenceLine() + ".\n\nAdding it helps transcription and cleanup " +
                    "get it right. Dismissing stops it from being suggested again."
            )
            .setPositiveButton("Add") { _, _ ->
                VocabularyEditor.addTerm(this, suggestion.term)
                VocabularySuggestionStore.removeCandidate(this, suggestion.term)
                refresh()
            }
            .setNegativeButton("Dismiss") { _, _ ->
                VocabularySuggestionStore.dismiss(this, suggestion.term)
                refresh()
            }
            .setNeutralButton("Cancel", null)
            .show()
    }

    /** The Dismissed-suggestions review list: each entry restorable with one tap (#216). A
     *  restored term becomes an eligible candidate again, counters restarting from zero. */
    private fun promptDismissedSuggestions() {
        val dismissed = VocabularySuggestionStore.dismissedTerms(this)
        if (dismissed.isEmpty()) return
        android.app.AlertDialog.Builder(this)
            .setTitle("Dismissed suggestions")
            .setItems(dismissed.map { "$it \u2014 tap to restore" }.toTypedArray()) { _, which ->
                val term = dismissed[which]
                VocabularySuggestionStore.restore(this, term)
                toastShort("\u201C$term\u201D can be suggested again")
                refresh()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun toastShort(message: String) =
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()

    // --- App exclusions (#256) ---

    /** States plainly, right on the settings row summary, that this suppresses Ramblr's own
     *  behavior without detaching the accessibility service or affecting bank fraud detection --
     *  the exact caveat the issue's body requires, worded so it's visible without opening the
     *  picker screen at all. */
    private fun exclusionListSummary(): String {
        val count = PerAppExclusionStore.exclusions(this).size
        val countText = if (count == 0) "No apps excluded" else "$count app${if (count == 1) "" else "s"} excluded"
        return "$countText. Ramblr won't record or insert text there. Not a full off switch: " +
            "use \"Turn Ramblr off\" for that"
    }

    // --- Auto-hide delay (Feature A follow-up) ---

    private fun autoPeekDelaySummary(): String {
        val seconds = AutoPeekDelay.secondsOrDefault(this)
        return "$seconds second${if (seconds == 1) "" else "s"} of inactivity before it slides to the edge"
    }

    private fun promptAutoPeekDelay() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(AutoPeekDelay.secondsOrDefault(this@BehaviorActivity).toString())
            setSelection(text.length)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Auto-hide delay")
            .setMessage("Seconds of inactivity before the icon slides to the edge (${AutoPeekDelay.MIN_SECONDS}-${AutoPeekDelay.MAX_SECONDS}).")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                val seconds = input.text.toString().toIntOrNull()
                if (seconds != null) AutoPeekDelay.setSeconds(this, seconds)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun peekSizeSummary(): String {
        val dpValue = PeekVisibleSize.dpOrDefault(this)
        return "${dpValue}dp of the icon stays visible/tappable at the edge once peeked. Bigger is easier to hit"
    }

    private fun promptPeekSize() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(PeekVisibleSize.dpOrDefault(this@BehaviorActivity).toString())
            setSelection(text.length)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Peeked sliver size")
            .setMessage("How many dp of the icon stay visible and tappable at the edge once peeked (${PeekVisibleSize.MIN_DP}-${PeekVisibleSize.MAX_DP}). Bigger is easier to tap but shows more of the icon.")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                val dpValue = input.text.toString().toIntOrNull()
                if (dpValue != null) PeekVisibleSize.setDp(this, dpValue)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Bubble shortcut ---

    private fun bubbleShortcutSummary(): String =
        BubbleShortcut.resolve(this)?.let { getString(R.string.bubble_shortcut_summary_set, it.label) }
            ?: getString(R.string.bubble_shortcut_summary_unset)

    private fun promptBubbleShortcut() {
        val candidates = BubbleShortcut.candidates(this)
        val current = BubbleShortcut.resolve(this)?.component
        val labels = (listOf(getString(R.string.bubble_shortcut_none)) + candidates.map { it.label }).toTypedArray()
        val checked = candidates.indexOfFirst { it.component == current } + 1 // 0 = None
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.bubble_shortcut_dialog_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                BubbleShortcut.set(this, if (which == 0) null else candidates[which - 1].component)
                refresh()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Haptics (#385) ---

    private fun hapticsStrengthSummary(): String =
        HapticPrefs.load(this).strength.name.lowercase().replaceFirstChar { it.uppercase() }

    private fun hapticsLengthSummary(): String {
        val ms = HapticPrefs.load(this).lengthMs
        return "$ms ms (only on phones whose vibrator supports custom strength)"
    }

    private fun promptHapticsStrength() {
        val values = HapticStrength.values()
        val labels = values.map { it.name.lowercase().replaceFirstChar { c -> c.uppercase() } }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Vibration strength")
            .setSingleChoiceItems(labels, values.indexOf(HapticPrefs.load(this).strength)) { dialog, which ->
                HapticPrefs.setStrength(this, values[which])
                refresh()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptHapticsLength() {
        val presets = HapticPrefs.PRESET_LENGTHS_MS
        val current = HapticPrefs.load(this).lengthMs
        android.app.AlertDialog.Builder(this)
            .setTitle("Vibration length")
            .setSingleChoiceItems(presets.map { "$it ms" }.toTypedArray(), presets.indexOf(current)) { dialog, which ->
                HapticPrefs.setLengthMs(this, presets[which])
                refresh()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Silence-based auto-stop (#108, mode 1) ---

    private fun silenceAutoStopSummary(): String {
        if (!SilenceAutoStopToggle.isEnabled(this)) {
            return "Off. Stops recording automatically after a pause in speech"
        }
        if (ModelDownloader.vadModelFile(this, SILERO_VAD_MODEL) == null) {
            return if (ModelDownloadWorker.isInFlight(silenceAutoStopVadDownloadState)) {
                "Downloading silence-detection model…"
            } else {
                "Will activate once the silence-detection model finishes downloading"
            }
        }
        return "On. Stops after ${SilenceAutoStopThreshold.formatSeconds(SilenceAutoStopThreshold.decisecondsOrDefault(this))} of silence"
    }

    private fun refreshSilenceAutoStopSummary() {
        silenceAutoStopRow.findViewWithTag<TextView>("subtitle").text = silenceAutoStopSummary()
        // Greyed rather than hidden, so it's visible what turning auto-stop on unlocks.
        setRowEnabled(silenceAutoStopThresholdRow, SilenceAutoStopToggle.isEnabled(this))
    }

    private fun silenceAutoStopThresholdSummary(): String {
        val deciseconds = SilenceAutoStopThreshold.decisecondsOrDefault(this)
        return "Auto-stop after ${SilenceAutoStopThreshold.formatSeconds(deciseconds)} of silence"
    }

    /**
     * Turning ON with no VAD model installed yet triggers the on-demand download (mirroring
     * [CleanupActivity.onCleanupModelAction]'s enqueue pattern) but does NOT flip the toggle
     * true yet -- [SilenceAutoStopToggle] is only set once the model actually finishes
     * downloading, in [onSilenceAutoStopVadWorkInfos]. This is a deliberate choice over silently
     * claiming the feature is on: [WhisperAccessibilityService.startRecording] already checks
     * both the toggle AND [ModelDownloader.vadModelFile] before activating VAD, so leaving the
     * toggle off during the download is the only way the switch's visual state never lies about
     * whether the feature would actually engage on the next recording. The row subtitle
     * ([silenceAutoStopSummary]) tells the user a download is in progress in the meantime.
     *
     * Turning OFF is always immediate -- there's no download or async step to wait on.
     */
    private fun onSilenceAutoStopToggled(newVal: Boolean) {
        if (!newVal) {
            SilenceAutoStopToggle.setEnabled(this, false)
            silenceAutoStopPendingEnable = false
            refresh()
            return
        }
        if (ModelDownloader.vadModelFile(this, SILERO_VAD_MODEL) != null) {
            // Already installed (e.g. a previous enable/disable cycle, or downloaded via another
            // path) -- no download needed, flip on immediately.
            SilenceAutoStopToggle.setEnabled(this, true)
            silenceAutoStopPendingEnable = false
            refresh()
            return
        }
        silenceAutoStopPendingEnable = true
        if (!ModelDownloadWorker.isInFlight(silenceAutoStopVadDownloadState)) {
            ModelDownloadWorker.enqueue(this, SILERO_VAD_MODEL)
        }
        toast("Downloading silence-detection model…")
        refresh()
    }

    private fun observeSilenceAutoStopVadDownload() {
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(ModelDownloadWorker.workName(SILERO_VAD_MODEL.archive))
            .observe(this) { infos -> onSilenceAutoStopVadWorkInfos(infos) }
    }

    private fun onSilenceAutoStopVadWorkInfos(infos: List<WorkInfo>) {
        val info = infos.firstOrNull { !it.state.isFinished } ?: infos.firstOrNull()
        silenceAutoStopVadDownloadState = info?.state
        if (silenceAutoStopPendingEnable && info != null) {
            when (info.state) {
                WorkInfo.State.SUCCEEDED -> {
                    silenceAutoStopPendingEnable = false
                    // Re-check the file, not just the WorkInfo state: SUCCEEDED confirms the
                    // worker returned success, but reading the real installed-file state keeps
                    // this in lockstep with exactly what startRecording() itself checks.
                    if (ModelDownloader.vadModelFile(this, SILERO_VAD_MODEL) != null) {
                        SilenceAutoStopToggle.setEnabled(this, true)
                        toast("Silence detection ready")
                    } else {
                        toast("Silence-detection model download finished but the file is missing — try again")
                    }
                    refresh()
                }
                WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                    // Never claim the feature is on when the model isn't there (see this
                    // function's kdoc): the toggle was never set true, so there's nothing to
                    // revert -- just tell the user it didn't work.
                    silenceAutoStopPendingEnable = false
                    toast("Silence-detection model download failed — auto-stop stays off")
                    refresh()
                }
                else -> {}
            }
        } else if (info == null || info.state.isFinished) {
            refresh()
        }
    }

    private fun promptSilenceAutoStopThreshold() {
        val presets = SilenceAutoStopThreshold.PRESET_DECISECONDS
        val labels = presets.map { SilenceAutoStopThreshold.formatSeconds(it) }.toTypedArray()
        val current = SilenceAutoStopThreshold.decisecondsOrDefault(this)
        val checkedIndex = presets.indexOf(current).let { if (it < 0) presets.size else it }
        val items = labels + "Custom…"
        android.app.AlertDialog.Builder(this)
            .setTitle("Silence threshold")
            .setSingleChoiceItems(items, checkedIndex) { dialog, which ->
                if (which < presets.size) {
                    SilenceAutoStopThreshold.setDeciseconds(this, presets[which])
                    refresh()
                    dialog.dismiss()
                } else {
                    dialog.dismiss()
                    promptSilenceAutoStopCustomThreshold()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptSilenceAutoStopCustomThreshold() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(SilenceAutoStopThreshold.formatSeconds(SilenceAutoStopThreshold.decisecondsOrDefault(this@BehaviorActivity)).removeSuffix("s"))
            setSelection(text.length)
        }
        val minLabel = SilenceAutoStopThreshold.formatSeconds(SilenceAutoStopThreshold.MIN_DECISECONDS)
        val maxLabel = SilenceAutoStopThreshold.formatSeconds(SilenceAutoStopThreshold.MAX_DECISECONDS)
        android.app.AlertDialog.Builder(this)
            .setTitle("Custom silence threshold")
            .setMessage("Seconds of silence before auto-stop ($minLabel-$maxLabel).")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                val seconds = input.text.toString().toFloatOrNull()
                if (seconds != null) SilenceAutoStopThreshold.setDeciseconds(this, (seconds * 10).toInt())
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // Personal vocabulary (#26) editor + summaries moved to [VocabularyEditor] (#217), shared
    // with MainActivity's top-level row.

    companion object {
        /** [Section] name to show; absent shows every section under its own header. */
        const val EXTRA_SECTION = "com.trevornk.ramblr.extra.BEHAVIOR_SECTION"

        fun intent(context: android.content.Context, section: Section): android.content.Intent =
            android.content.Intent(context, BehaviorActivity::class.java).putExtra(EXTRA_SECTION, section.name)
    }
}
