package com.trevornk.ramblr

/**
 * Where dictated text ends up.
 *
 * Today the only implementation is [AccessibilityTextDestination], which drives an
 * `AccessibilityNodeInfo` in whatever app the user is dictating into. The point of the interface is
 * that it names exactly what the dictation pipeline needs of a target field -- read the real text,
 * read the caret, replace the content, or fall back to a paste -- without naming *how* that target
 * is reached. A future IME (#143) reaching the same field through `InputConnection` is then a second
 * implementation rather than a second copy of the write logic.
 *
 * **Deliberately free of accessibility semantics.** No method exposes a node, a window, an
 * `AccessibilityAction`, or an accessibility action id, because an `InputConnection`-backed
 * implementation could not satisfy those. Every member below maps onto plain `InputConnection`
 * calls; the mapping is spelled out per-method so a future IME author can check it, and so a later
 * change that quietly reintroduces a node-shaped concept is obvious in review.
 *
 * Every member is deliberately a function rather than a property: a target field's text, selection
 * and editability are all live reads that change as the app reacts, and the write sequence in
 * [DictationTextWriter] depends on reading them at specific points (notably *after*
 * [prepareForWrite]). A `val` would invite a caller to snapshot them once and silently reintroduce
 * the caret bugs fixed in #42/#140.
 */
interface TextDestination {
    /**
     * True when the destination can accept a whole-field replacement. False means only
     * [pasteFromClipboard] can deliver text here. Read live, after [prepareForWrite], because taking
     * focus can change what a target reports.
     *
     * Accessibility: the node is editable / EditText-like, so `ACTION_SET_TEXT` will work.
     * IME: constant `true` whenever an `InputConnection` is bound -- an IME is only ever attached to
     * a field that accepts text.
     */
    fun acceptsDirectWrite(): Boolean

    /**
     * Re-reads the destination's current state from its underlying source, returning false when it
     * has gone stale and must not be written to. Callers that hold a destination across a delay
     * (the streaming-preview handoff, #45) must refresh before trusting [readText].
     *
     * Accessibility: `AccessibilityNodeInfo.refresh()`.
     * IME: whether the current `InputConnection` is still non-null and still bound to the same
     * input target (`getExtractedText` returning non-null is the usual liveness probe).
     */
    fun refresh(): Boolean

    /**
     * The destination's real current content, with placeholder/hint text resolved away (#47, #140).
     * Never null: a field showing only a placeholder reads as an empty string, which is what the
     * insertion-composition helpers expect.
     *
     * Accessibility: [resolveRealText] over the node's text plus its hint/selection signals.
     * IME: `getExtractedText(ExtractedTextRequest(), 0).text` (or `getTextBeforeCursor` +
     * `getTextAfterCursor`). An IME never sees hint text as content, so it needs no equivalent of
     * the placeholder heuristics -- it simply returns what the connection reports.
     */
    fun readText(): String

    /**
     * Caret/selection anchor, in the coordinate space of [readText]. Negative when unreported.
     *
     * Accessibility: `AccessibilityNodeInfo.getTextSelectionStart()`.
     * IME: `ExtractedText.selectionStart`, or the value last delivered to `onUpdateSelection`.
     */
    fun selectionStart(): Int

    /**
     * Caret/selection end, in the coordinate space of [readText]. Negative when unreported.
     *
     * Accessibility: `AccessibilityNodeInfo.getTextSelectionEnd()`.
     * IME: `ExtractedText.selectionEnd`, or the value last delivered to `onUpdateSelection`.
     */
    fun selectionEnd(): Int

    /**
     * Best-effort preparation of the destination to receive a write. Must be safe to call when
     * nothing needs doing.
     *
     * Accessibility: `ACTION_FOCUS`, since dictation writes into a field the user may not have
     * focused.
     * IME: a no-op (the field is already the IME's input target), or `beginBatchEdit()`.
     */
    fun prepareForWrite()

    /**
     * Replaces the destination's *entire* content with [text]. Returns false when the write failed.
     *
     * This is whole-field replacement, not an append: [DictationTextWriter] has already composed the
     * complete new value, precisely so the caret and separator rules (#42/#140/#144) live in one
     * pure, unit-tested place instead of being re-derived per destination.
     *
     * Accessibility: `ACTION_SET_TEXT` with the full string.
     * IME: `setSelection(0, currentLength)` followed by `commitText(text, 1)` -- or equivalently
     * `deleteSurroundingText(before, after)` then `commitText` -- inside a
     * `beginBatchEdit()`/`endBatchEdit()` pair so the target app sees one atomic edit.
     */
    fun replaceAllText(text: String): Boolean

    /**
     * Delivers [text] through an input-method channel instead of the clipboard: an insert at the
     * caret, with no clipboard round-trip. Tried by [DictationTextWriter.commit] before
     * [pasteFromClipboard] (the ordinary fallback and the lossy rich-text path), because a paste leaves the
     * dictation on the clipboard and a background accessibility service on Android 10+ cannot read
     * the clipboard to restore what the user had (#378). Returns true when the text was handed to
     * the input connection; that does not prove it landed, so the caller reads the field back.
     * Default false: the destination has no such channel and the caller falls through to a paste.
     *
     * Accessibility: `AccessibilityInputConnection.commitText` (API 33+), for the focused editor.
     */
    fun commitViaInputConnection(text: String): Boolean = false

    /**
     * True when replacing this destination's *entire* content ([replaceAllText]) would destroy
     * something the read cannot see: a rich-text (contenteditable) editor inside a WebView, whose
     * line breaks, formatting, signature and quoted thread live in a DOM that a flat string does not
     * carry (#376). Such a destination must only ever be written by inserting at the caret
     * ([commitViaInputConnection], else [pasteFromClipboard]); [DictationTextWriter.commit] never calls [replaceAllText] on it and
     * never falls back to it. Read live, after [prepareForWrite].
     *
     * Accessibility: [isLossyWholeFieldDestination] over the node's structure (editable, WebView
     * ancestor, children, non-empty raw text).
     * Only [AccessibilityTextDestination] implements this today; there is no IME implementation
     * (RamblrImeService does not implement [TextDestination]).
     */
    fun wholeFieldWriteIsLossy(): Boolean

    /**
     * Asks the destination to pull [payload] into itself at the caret, replacing any selection.
     * Used when [acceptsDirectWrite] is false, a direct write failed, or [wholeFieldWriteIsLossy].
     * [payload] is exactly what must end up in the field (for the lossy path it already carries the
     * #144 separator). Returns false when no paste route worked.
     *
     * Accessibility: stages [payload] on the clipboard (only now, never ahead of time), then a
     * labelled custom paste action, else `ACTION_PASTE`.
     * Only [AccessibilityTextDestination] implements this today; RamblrImeService does not implement
     * [TextDestination].
     */
    fun pasteFromClipboard(payload: String): Boolean

    /**
     * Moves the caret to [position] (a collapsed selection). Best-effort; failure never
     * invalidates the write that preceded it.
     *
     * This is the end of the *dictated text*, not necessarily the end of the field: a mid-text
     * insertion that parks the caret at the field's end scrolls the view to the bottom (#367).
     *
     * Accessibility: `ACTION_SET_SELECTION`. IME: `setSelection(position, position)`.
     */
    fun placeCaret(position: Int)

    /**
     * Inserts [text] at the destination's real caret through the input-method channel, for
     * destinations where a whole-field rewrite cannot keep the view on the insertion (#367: a
     * Chrome `<textarea>` ignores accessibility selection changes for scrolling, but scrolls its
     * caret into view natively for a real input-connection edit). The caller has already applied
     * the separator (#144) and replaces any selection itself, so [text] is exactly what lands at
     * the caret. Returns true when the text was handed over; that does not prove it landed, so the
     * caller reads the field back. Default false: use the whole-field write.
     *
     * Accessibility: `AccessibilityInputConnection.commitText` (API 33+), WebView text fields only.
     * IME: `commitText(text, 1)`.
     */
    fun insertAtCaretNatively(text: String): Boolean = false
}

/** Injectable pause so the write-confirmation loop is deterministic under test. */
fun interface WritePause {
    fun sleep(ms: Long)

    companion object {
        val REAL = WritePause { ms -> Thread.sleep(ms) }
    }
}

/**
 * Outcome of one write attempt against a [TextDestination]. [priorText] is the destination's full
 * content *before* replacement, captured only on the [InjectMethod.DIRECT] path -- that is the only
 * case where undo (#27) can restore it.
 */
data class TextCommitResult(
    val method: InjectMethod,
    val priorText: String? = null,
    /** True when [DictationTextWriter.commit] took the lossy paste-only path (#376), success or not. */
    val lossyPathTaken: Boolean = false,
    /** The bound destination could not supply a current snapshot for its direct merge. */
    val mergeSnapshotUnavailable: Boolean = false,
)

/**
 * The destination-agnostic half of text delivery: given a [TextDestination] and the text to land,
 * runs the exact write sequence dictation has always used, with no Android or AccessibilityService
 * types anywhere in sight. Extracted verbatim out of `WhisperAccessibilityService` so it can be
 * exercised in plain JVM unit tests and reused by a future IME input surface (#143).
 *
 * All ordering here is load-bearing and behaviour-preserving; see the individual functions.
 */
object DictationTextWriter {

    /** Receives a one-line note whenever a write is observed to have been swallowed. The host
     *  routes it to its log; the default is silent so this object stays free of Android types. */
    @Volatile var diagnostic: (String) -> Unit = {}

    /** How long one write gets to show up in the destination before it counts as swallowed. */
    internal const val LAND_TIMEOUT_MS = 400L
    private const val LAND_POLL_MS = 25L

    /**
     * Whether the write of [expected] over [previous] has taken effect. `ACTION_SET_TEXT` returning
     * true only means the action was dispatched: a Compose text field applies it on its next
     * recomposition and some targets drop it outright (Hermes Relay's composer does, silently),
     * so success has to be read back. "Took effect" means the field no longer holds [previous];
     * a target that normalises what it was given (trims, caps, filters) still counts as landed
     * rather than being rewritten and then reported as a failure. A destination that cannot be
     * re-read is given the benefit of the doubt -- there is nothing to verify against.
     */
    private fun awaitLanded(
        destination: TextDestination,
        previous: String,
        expected: String,
        pause: WritePause,
        // False for an insert (input-connection commit), where [expected] is the inserted text, not
        // the whole field: a field already equal to it must still change if the commit landed.
        unchangedIsLanded: Boolean = true,
    ): Boolean {
        if (unchangedIsLanded && expected == previous) return true
        var waited = 0L
        while (true) {
            if (!destination.refresh()) return true
            if (destination.readText() != previous) return true
            if (waited >= LAND_TIMEOUT_MS) return false
            pause.sleep(LAND_POLL_MS)
            waited += LAND_POLL_MS
        }
    }

    /**
     * Counts-only note when a confirmed whole-field write came back with fewer line breaks than
     * were written (#376): the signature of a target that flattens or normalises newlines. Never a
     * failure (targets that normalise would loop on rewrites) and never carries field content.
     */
    private fun noteLostLineBreaks(destination: TextDestination, expected: String) {
        val expectedBreaks = expected.count { it == '\n' }
        if (expectedBreaks == 0) return
        val observedBreaks = destination.readText().count { it == '\n' }
        if (observedBreaks < expectedBreaks) {
            diagnostic("line breaks: expected $expectedBreaks, observed $observedBreaks")
        }
    }

    /**
     * Delivery for a [TextDestination.wholeFieldWriteIsLossy] destination (#376): one paste of the
     * separator-prefixed text at the caret, nothing else. Never [TextDestination.replaceAllText]
     * (it would flatten or normalise the editor's paragraphs), never a second paste (that would
     * duplicate if the first merely landed late), never [TextDestination.placeCaret] (Chromium
     * offsets are unreliable, #300; a paste leaves the caret after the inserted text). The result
     * carries no priorText, so undo (#27) and raw-text swap (#343) degrade to clipboard-only.
     */
    private fun commitByPasteOnly(destination: TextDestination, text: String, pause: WritePause): TextCommitResult {
        val current = destination.readText()
        val selStart = destination.selectionStart()
        if (caretPastReadText(current, selStart)) {
            diagnostic("caret $selStart past read length ${current.length}; separator guessed from last read char")
        }
        val payload = composeOneShotPastePayload(current, selStart, destination.selectionEnd(), text)
        // #378: an input-connection commit inserts at the caret like a paste but never touches the clipboard.
        if (destination.commitViaInputConnection(payload)) {
            if (awaitLanded(destination, current, payload, pause, unchangedIsLanded = false)) {
                return TextCommitResult(InjectMethod.DIRECT, lossyPathTaken = true)
            }
            diagnostic("Input-connection commit was sent but the field is unchanged; falling back to paste")
        }
        if (!destination.pasteFromClipboard(payload)) return TextCommitResult(InjectMethod.NONE, lossyPathTaken = true)
        // Bounded look at whether anything changed; informational only, there is no retry.
        var waited = 0L
        while (destination.refresh() && destination.readText() == current) {
            if (waited >= LAND_TIMEOUT_MS) {
                diagnostic("Paste reported success but the field is unchanged")
                break
            }
            pause.sleep(LAND_POLL_MS)
            waited += LAND_POLL_MS
        }
        return TextCommitResult(InjectMethod.FROM_CLIPBOARD, lossyPathTaken = true)
    }

    /**
     * Writes [text] over a field currently holding [previous] and only reports success once it is
     * observed to have landed, retrying a swallowed write once. The caret move is deliberately
     * issued *after* landing: sent straight behind the write it races the field's recomposition
     * and makes a Compose field re-apply its stale value, undoing the write (the root cause of
     * the final transcript failing to replace the live preview in Hermes Relay).
     */
    private fun writeConfirmed(
        destination: TextDestination,
        previous: String,
        text: String,
        pause: WritePause,
        caret: Int,
    ): Boolean {
        repeat(2) { attempt ->
            if (!destination.replaceAllText(text)) return false
            if (awaitLanded(destination, previous, text, pause)) {
                noteLostLineBreaks(destination, text)
                destination.placeCaret(caret)
                return true
            }
            diagnostic("Write reported success but the field is unchanged (attempt ${attempt + 1} of 2)")
        }
        return false
    }

    /**
     * Replaces the destination's whole content [previous] with [updated] and puts the caret at
     * [caret] once the write is observed to land -- the same confirmed write the injection paths
     * use, for edits that rewrite text already in the field ("Tap to use raw text", #343). Returns
     * false when the write failed or never landed.
     */
    fun replaceConfirmed(
        destination: TextDestination,
        previous: String,
        updated: String,
        caret: Int,
        pause: WritePause = WritePause.REAL,
    ): Boolean = writeConfirmed(destination, previous, updated, pause, caret.coerceIn(0, updated.length))

    /**
     * #367: tries to land [write] as a real insert at the caret instead of a whole-field rewrite,
     * so a destination that cannot scroll to a rewrite's caret keeps the insertion in view. A
     * non-empty selection is replaced by the commit itself. Returns false -- and the caller does
     * the whole-field write -- when the destination does not offer the channel, the commit was not
     * handed over, or the field still reads back unchanged.
     */
    private fun insertedNatively(
        destination: TextDestination,
        current: String,
        selStart: Int,
        selEnd: Int,
        write: InjectionWrite,
        pause: WritePause,
    ): Boolean {
        val span = resolveReplacementSpan(selStart, selEnd, current.length)
        val inserted = write.updatedText.substring(span.start, write.caret)
        if (inserted.isEmpty() || !destination.insertAtCaretNatively(inserted)) return false
        if (awaitLanded(destination, current, write.updatedText, pause)) return true
        diagnostic("Native insert was sent but the field is unchanged; using the whole-field write")
        return false
    }

    /**
     * The ordinary one-shot delivery of a finished transcript into [destination].
     *
     * Direct write is tried before paste (#111): an ordinary editable field supports a whole-field
     * replacement with no clipboard round-trip, which also avoids Android 12+'s "X pasted from your
     * clipboard" system toast sitting over the just-injected text. Paste is reserved for
     * destinations that don't accept a direct write (some Compose fields report non-editable yet
     * still expose a working paste action) or where the direct write failed.
     *
     * [TextDestination.prepareForWrite] runs first, and the text/selection reads happen after it,
     * because the destination can report a different caret once focused. Composition of the new
     * value is delegated to [composeOneShotInjection] so this path and the streaming path cannot
     * disagree about where the caret really is (#140) or about the separator before dictated text
     * (#144).
     */
    fun commit(destination: TextDestination, text: String, pause: WritePause = WritePause.REAL): TextCommitResult =
        commit(destination, text, refreshMergeSnapshot = null, pause = pause)

    internal fun commit(
        destination: TextDestination,
        text: String,
        refreshMergeSnapshot: (() -> Boolean)?,
        pause: WritePause = WritePause.REAL,
    ): TextCommitResult {
        destination.prepareForWrite()

        if (refreshMergeSnapshot != null && !refreshMergeSnapshot()) {
            return TextCommitResult(InjectMethod.NONE, mergeSnapshotUnavailable = true)
        }

        if (destination.acceptsDirectWrite()) {
            // Use the same snapshot for the lossy decision and the direct merge.
            if (destination.wholeFieldWriteIsLossy()) return commitByPasteOnly(destination, text, pause)
            val current = destination.readText()
            val selStart = destination.selectionStart()
            val selEnd = destination.selectionEnd()
            val write = composeOneShotInjectionWrite(current, selStart, selEnd, text)
            if (insertedNatively(destination, current, selStart, selEnd, write, pause)) {
                return TextCommitResult(InjectMethod.DIRECT, priorText = current)
            }
            if (writeConfirmed(destination, current, write.updatedText, pause, write.caret)) {
                return TextCommitResult(InjectMethod.DIRECT, priorText = current)
            }
        }

        // #378: avoid the clipboard when a paste would be needed. A paste leaves the dictation on
        // the clipboard and the prior clip cannot be restored from a background service.
        val beforeCommit = destination.readText()
        if (destination.commitViaInputConnection(text)) {
            if (awaitLanded(destination, beforeCommit, text, pause, unchangedIsLanded = false)) {
                return TextCommitResult(InjectMethod.DIRECT, priorText = beforeCommit)
            }
            diagnostic("Input-connection commit was sent but the field is unchanged; falling back to paste")
        }

        if (destination.pasteFromClipboard(text)) return TextCommitResult(InjectMethod.FROM_CLIPBOARD)

        return TextCommitResult(InjectMethod.NONE)
    }

    /**
     * Delivery of a finished transcript into the *same* destination a streaming-preview session
     * (#29) was already writing partials into. The tracked [span] is closed out with [text] instead
     * of an independent, caret-based insert, so the streaming leftover is replaced rather than left
     * concatenated alongside the final transcript (#45).
     *
     * There is no prepare step and no paste fallback here on purpose: this destination was already
     * being written to directly this recording, and a paste would append next to the leftover the
     * whole reconciliation exists to remove. A stale destination or a span that cannot be
     * reconciled yields [InjectMethod.NONE] so the caller falls through to its next candidate.
     */
    fun commitClosingStreamingSpan(
        destination: TextDestination,
        span: StreamingSpan,
        text: String,
        pause: WritePause = WritePause.REAL,
    ): TextCommitResult {
        if (!destination.refresh()) return TextCommitResult(InjectMethod.NONE)
        val current = destination.readText()
        val write = reconcileStreamingSpanWithCaret(current, span, text, isFinalInjectionTarget = true)
            ?: return TextCommitResult(InjectMethod.NONE)
        return if (writeConfirmed(destination, current, write.updatedText, pause, write.caret)) {
            TextCommitResult(InjectMethod.DIRECT, priorText = current)
        } else {
            TextCommitResult(InjectMethod.NONE)
        }
    }

    /**
     * Reverts a streaming-preview session's leftover partial when the final text landed somewhere
     * else (#45, e.g. focus moved after recording stopped) -- otherwise that fragment is left
     * silently orphaned in a field nobody is about to overwrite. Best-effort: a destination that has
     * gone stale by now simply has nothing left to revert.
     */
    fun clearStreamingSpan(destination: TextDestination, span: StreamingSpan, pause: WritePause = WritePause.REAL) {
        if (!destination.refresh()) return
        val current = destination.readText()
        val cleared = reconcileStreamingSpanWithCaret(
            current,
            span,
            finalText = "",
            isFinalInjectionTarget = false,
        ) ?: return
        writeConfirmed(destination, current, cleared.updatedText, pause, cleared.caret)
    }
}
