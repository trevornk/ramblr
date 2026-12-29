package com.trevornk.ramblr

import java.util.Locale

/**
 * Whether a new partial hypothesis from the streaming recognizer should be pushed into the
 * focused field right now (#29). Injecting on every audio chunk would hammer the target app's
 * input field and feel janky, so updates are throttled to at most one per [minIntervalMs] --
 * except the very first partial of a recording ([previousText] null), which fires immediately so
 * live preview doesn't feel laggy at speech onset.
 */
fun shouldInjectPartial(
    text: String,
    previousText: String?,
    lastInjectedAtMs: Long,
    nowMs: Long,
    minIntervalMs: Long
): Boolean {
    if (text.isBlank() || text == previousText) return false
    if (previousText == null) return true
    return nowMs - lastInjectedAtMs >= minIntervalMs
}

/**
 * Computes a text field's new contents when the streaming preview's last partial ([previousLength]
 * chars starting at [insertionStart]) is replaced by [newText] -- a plain substring swap, not an
 * append, since each streaming update revises the whole utterance hypothesis so far rather than
 * just adding to it (a streaming recognizer can and does rewrite earlier words as more audio
 * arrives). [insertionStart] and the replaced span are clamped to [current]'s bounds so a field
 * that changed out from under the session (e.g. an unrelated external edit) degrades to inserting
 * at the nearest valid point instead of throwing.
 */
fun replacePartialInField(current: String, insertionStart: Int, previousLength: Int, newText: String): String {
    val start = insertionStart.coerceIn(0, current.length)
    val end = (start + previousLength).coerceIn(start, current.length)
    return current.replaceRange(start, end, newText)
}

/**
 * Characters that dictated text should butt directly against with no separating space, even though
 * they aren't whitespace (#144). Two groups, both cases where a space would be visibly wrong:
 * openers that own what follows them (`He said "` + `hello` must not become `He said " hello`), and
 * joiners mid-token (`Nash-` + `Keller` must not become `Nash- Keller`).
 */
private val NO_SEPARATOR_AFTER = setOf(
    '(', '[', '{', '<',           // openers
    '"', '\'', '`', '\u201C', '\u2018', // quotes, incl. curly opening forms
    '-', '\u2013', '\u2014', '_', '/', '\\', // joiners
)

/**
 * The separator to place between a field's existing text and text about to be inserted at
 * [insertionStart] -- `" "` when the two would otherwise run together, `""` otherwise (#144).
 *
 * Dictating into a field that already held a draft used to glue the two together
 * (`Hello john` + `How old is Tom?` => `Hello johnHow old is Tom?`), because every write path
 * ultimately calls [replacePartialInField]/`replaceRange`, and none of them ever looked at the
 * character to the left of the insertion point. #140 fixed *where* the text lands; this fixes what
 * goes in front of it.
 *
 * The decision deliberately reads only the character immediately *before* [insertionStart], which
 * makes it stable across a streaming session: that character is upstream of the span being rewritten
 * on every partial, so it can't change as the hypothesis grows, and each partial therefore computes
 * the same separator. Because the separator is prepended to the partial *before* its length is
 * recorded as `previousLength`, it lives inside the tracked span and is replaced along with it --
 * never double-counted, never orphaned when the final text closes the span out.
 *
 * No separator is added when inserting at the very start of a field (nothing to separate from),
 * after existing whitespace (already separated), before text that brings its own leading whitespace,
 * for empty insertions (the streaming-leftover *clear* path passes `""` and must stay a pure
 * deletion), or after one of [NO_SEPARATOR_AFTER].
 *
 * Insertion at a genuine, explicitly-placed caret is treated the same as appending: a caret sitting
 * directly after a word character gets a space. That's deliberate -- running two words together is
 * a visible defect, while an extra space is trivially correctable -- and it keeps this rule a pure
 * function of the text, with no dependence on how the caret came to be where it is.
 */
fun leadingSeparatorFor(current: String, insertionStart: Int, insertText: String): String {
    if (insertText.isEmpty() || insertText.first().isWhitespace()) return ""
    val precedingIndex = insertionStart.coerceIn(0, current.length) - 1
    if (precedingIndex < 0) return ""
    val preceding = current[precedingIndex]
    if (preceding.isWhitespace() || preceding in NO_SEPARATOR_AFTER) return ""
    return " "
}

/**
 * [insertText] with any [leadingSeparatorFor] separator already applied, ready to hand to
 * [replacePartialInField] or `replaceRange` as the replacement for a span starting at
 * [insertionStart]. Call sites use this rather than composing the two by hand so the separator can
 * never be applied to one write path and forgotten on another.
 */
fun withLeadingSeparator(current: String, insertionStart: Int, insertText: String): String =
    leadingSeparatorFor(current, insertionStart, insertText) + insertText

/**
 * The full new contents of a field for a one-shot (non-streaming) injection of [text] -- selection
 * resolution (#140), separator (#144), and the range replacement itself, in one place.
 *
 * Exists as a pure function so the composition is JVM-testable end to end. The service's call site
 * reads its selection/text off a live `AccessibilityNodeInfo`, which can't be constructed in a unit
 * test (same constraint `ProviderCredentialStoreTest` documents for `Context`), so a test that only
 * covered the individual helpers would still pass if the call site quietly stopped applying one of
 * them -- which is exactly what mutation testing caught here. Keeping the whole composition behind
 * one function reduces the untestable surface to a single delegating line.
 */
fun composeOneShotInjection(current: String, selStart: Int, selEnd: Int, text: String): String =
    composeOneShotInjectionWrite(current, selStart, selEnd, text).updatedText

/**
 * A composed whole-field write plus where the caret belongs once it lands: directly after the
 * dictated text (#367). Whole-field replacement (`ACTION_SET_TEXT`) leaves the platform caret at
 * the end of the field, so a mid-text dictation used to be followed by a caret move to the *end of
 * the field*, which scrolled the view to the bottom. The caret must go back to where the insertion
 * ended so the view stays where the user was working.
 */
data class InjectionWrite(val updatedText: String, val caret: Int)

fun composeOneShotInjectionWrite(current: String, selStart: Int, selEnd: Int, text: String): InjectionWrite {
    val span = resolveReplacementSpan(selStart, selEnd, current.length)
    val inserted = withLeadingSeparator(current, span.start, text)
    return InjectionWrite(
        updatedText = current.replaceRange(span.start, span.endExclusive, inserted),
        caret = span.start + inserted.length,
    )
}

/**
 * The new field contents and the span bookkeeping for one streaming-preview partial (#29/#144).
 *
 * [updatedText] goes straight to the node; [trackedLength] is what the session must record as its
 * `previousLength` so the next partial replaces this one exactly -- separator included, since the
 * separator is folded in *before* the length is measured. Returned together, and computed here
 * rather than at the call site, so the text and the length that describes it can't drift apart.
 */
data class StreamingPartialWrite(val updatedText: String, val trackedLength: Int)

/**
 * Computes one streaming partial write: [displayText] gets its [leadingSeparatorFor] separator and
 * replaces the previously-tracked span ([previousLength] chars at [insertionStart]; zero for the
 * first partial of a session, which is a pure insertion).
 *
 * Pure for the same reason as [composeOneShotInjection]: the real call sites hold live
 * `AccessibilityNodeInfo`s, so this is the only layer a unit test can reach.
 */
fun composeStreamingPartial(
    current: String,
    insertionStart: Int,
    previousLength: Int,
    displayText: String
): StreamingPartialWrite {
    val separated = withLeadingSeparator(current, insertionStart, displayText)
    return StreamingPartialWrite(
        updatedText = replacePartialInField(current, insertionStart, previousLength, separated),
        trackedLength = separated.length,
    )
}

/**
 * The first streaming partial of a session, resolved against the field's selection (#300).
 *
 * [updatedText] goes to the node and [span] is what the session tracks from then on. The first
 * partial replaces the *same* range a one-shot injection would ([resolveReplacementSpan]), so a
 * ranged selection (select-all, a highlighted word) is overwritten rather than the partial being
 * inserted in front of it -- the original bug was that the streaming path only used the selection's
 * start and left the selected text sitting after the dictation. The overwritten text is carried in
 * [StreamingSpan.replacedText] so a dictation that never produces a final commit can put it back.
 *
 * The caller passes the *corrected* selection (see `correctWebViewSelectAllEnd`). A collapsed caret,
 * an unfocused `-1/-1` and a `(0, 0)` against non-empty text all resolve to a pure insertion
 * exactly as before ([StreamingSpan.replacedText] is empty).
 */
data class StreamingFirstPartialWrite(val updatedText: String, val span: StreamingSpan)

fun composeFirstStreamingPartial(
    current: String,
    selStart: Int,
    selEnd: Int,
    displayText: String
): StreamingFirstPartialWrite {
    val replacement = resolveReplacementSpan(selStart, selEnd, current.length)
    val write = composeStreamingPartial(
        current,
        replacement.start,
        previousLength = replacement.endExclusive - replacement.start,
        displayText = displayText,
    )
    return StreamingFirstPartialWrite(
        updatedText = write.updatedText,
        span = StreamingSpan(
            insertionStart = replacement.start,
            previousLength = write.trackedLength,
            replacedText = current.substring(replacement.start, replacement.endExclusive),
            trace = StreamingWriteTrace(
                writtenText = write.updatedText,
                priorText = current,
                priorLength = replacement.endExclusive - replacement.start,
            ),
        ),
    )
}

/**
 * Whether the streaming live-preview path should be active: both the explicit opt-in setting and
 * a fully-installed streaming model are required, checked fresh at load time so a model deleted
 * after being enabled just silently falls back to no preview (#29's "cleanly disabled" acceptance
 * criterion) instead of crashing on a missing file. The offline/cloud batch path is never gated by
 * this -- it's independent and always available regardless of the outcome here.
 */
fun shouldUseStreamingPreview(settingEnabled: Boolean, streamingModelInstalled: Boolean): Boolean =
    settingEnabled && streamingModelInstalled

/**
 * Whether the "Live preview" setting may be turned on: it means "show live text in the field while
 * I speak", and that text can come from the on-device streaming model OR from Cloud Live
 * transcription's interims (#245). Gating only on the model locked cloud-only users out of it.
 * This gates the *setting* only -- the local engine still loads solely via [shouldUseStreamingPreview].
 */
fun canEnableLivePreview(streamingModelInstalled: Boolean, cloudLiveEnabled: Boolean): Boolean =
    streamingModelInstalled || cloudLiveEnabled

/**
 * Whether the Live preview setting is effectively on, for display. The pref is left untouched when
 * the last source disappears (Cloud Live turned off, no model), so re-enabling the source restores
 * it; meanwhile the UI reports it as off instead of a switch that is on with nothing behind it.
 */
fun isLivePreviewOn(settingEnabled: Boolean, streamingModelInstalled: Boolean, cloudLiveEnabled: Boolean): Boolean =
    settingEnabled && canEnableLivePreview(streamingModelInstalled, cloudLiveEnabled)

/**
 * Whether a live streaming partial should render inside the floating feedback bubble instead of
 * writing directly to the real accessibility field (bug fix, live-preview + preview-before-insert
 * interaction). When Preview-before-insert is on, the real field must stay completely untouched
 * until the user explicitly commits (or the preview safety-timeout auto-commits the raw
 * fallback) -- otherwise a discarded/timed-out preview can leave stale streamed text sitting in
 * the target app with nothing left to reconcile it against. When Preview-before-insert is off,
 * this returns false and [WhisperAccessibilityService.maybeInjectPartial] keeps writing straight
 * into the field exactly as it always has.
 *
 * [livePreviewEnabled] is the user's own "Live preview" setting. Cloud Live interims (#245) reach
 * the partial path regardless of it, so with the setting off the field must stay untouched until
 * the final text lands -- the partial goes to the feedback bubble instead.
 *
 * [lossyFieldSession] (#376) is set once the session's field turned out to be a non-empty rich-text
 * editor: a partial there would be a whole-field write that destroys its paragraphs, so the field
 * stays untouched and the final text arrives by paste.
 */
fun shouldRouteStreamingPartialToBubble(
    previewBeforeInjectEnabled: Boolean,
    livePreviewEnabled: Boolean = true,
    lossyFieldSession: Boolean = false,
): Boolean = previewBeforeInjectEnabled || !livePreviewEnabled || lossyFieldSession

/** True when a reported caret ([selStart] >= 0) lies beyond the end of the read [current] text. */
fun caretPastReadText(current: String, selStart: Int): Boolean = selStart >= 0 && selStart > current.length

/**
 * The text a lossy (rich-text) destination must paste at the caret for a one-shot injection of
 * [text] (#376): the #144 separator for the *resolved* insertion start (#140/#300 selection rules,
 * the same ones [composeOneShotInjectionWrite] applies) followed by [text]. A selected range gets no
 * separator derived from the text it replaces -- only the character before the range matters.
 */
fun composeOneShotPastePayload(current: String, selStart: Int, selEnd: Int, text: String): String {
    // A caret past the read text means the read lost characters (flattened newlines). The separator
    // is then a guess from the last read char: right at the end of a line of text (the common #376
    // case), a stray leading space on a fresh blank line (known limitation).
    val span = resolveReplacementSpan(selStart, selEnd, current.length)
    return withLeadingSeparator(current, span.start, text)
}

/**
 * Formats a raw partial hypothesis for display only (#42). The bundled streaming model
 * (`sherpa-onnx-streaming-zipformer-en-20M-2023-02-17`, see [StreamingTranscriber]) is trained
 * purely on LibriSpeech, whose recipes commonly use an uppercase-only, unpunctuated token
 * vocabulary -- so raw partials come back as unbroken ALL CAPS. This lowercases everything, then
 * capitalizes the first letter of the string and of each sentence following ". "/"! "/"? ". Purely
 * a display transform for the live-preview string: never re-fed into the recognizer, never applied
 * to the final batch-injected transcript. Kept allocation-light since it runs on every throttled
 * partial update.
 */
fun smartCapitalize(text: String): String {
    if (text.isEmpty()) return text
    // Locale.ROOT, not the default locale: a Turkish device would otherwise lowercase 'I' to the
    // dotless 'ı' (and uppercase 'i' to 'İ'), mangling the English live-preview string (L12).
    val chars = text.lowercase(Locale.ROOT).toCharArray()
    var capitalizeNext = true
    for (i in chars.indices) {
        val c = chars[i]
        if (capitalizeNext && c.isLetter()) {
            chars[i] = c.uppercaseChar()
            capitalizeNext = false
        }
        if ((c == '.' || c == '!' || c == '?') && i + 1 < chars.size && chars[i + 1] == ' ') {
            capitalizeNext = true
        }
    }
    return String(chars)
}

/**
 * A streaming-preview session's tracked span (#29), stripped of its Android/node dependency so the
 * final-injection handoff decision (#45) can be unit tested in isolation. [WhisperAccessibilityService]
 * builds one of these from its own (node-holding) `StreamingPreviewSession` right before reconciling.
 */
data class StreamingSpan(
    val insertionStart: Int,
    val previousLength: Int,
    val replacedText: String = "",
    val trace: StreamingWriteTrace? = null,
)

/**
 * What the streaming session last did to the field, so its span arithmetic can notice when the
 * target did not keep a write. A target app can report `ACTION_SET_TEXT` success and still end up
 * holding the *previous* value (Hermes Relay's Compose composer re-applies its stale value when a
 * selection action races the recomposition). The tracked length then describes text that is not in
 * the field, and the next replacement leaves the difference behind as a duplicated trailing
 * fragment.
 *
 * [writtenText] is the full field text the last write produced; [priorText] the full field text
 * just before that write and [priorLength] the span length that applied to it.
 */
data class StreamingWriteTrace(
    val writtenText: String,
    val priorText: String,
    val priorLength: Int,
    /** True once a read after a write observed non-empty text in the field (#489). */
    val observedLanded: Boolean = false,
)

/**
 * Records that [current] was read from the tracked field after a write (#489). Monotonic: once a
 * write is observed to land (non-empty text read back), later reads keep [StreamingWriteTrace.observedLanded]
 * true so a subsequent Send/clear to empty is distinguishable from a first write that never stuck.
 */
fun observeStreamingWriteTrace(trace: StreamingWriteTrace?, current: String): StreamingWriteTrace? {
    if (trace == null || trace.observedLanded || current.isEmpty()) return trace
    return trace.copy(observedLanded = true)
}

/**
 * True once the streaming session is known to have held real text (either [StreamingWriteTrace.priorText]
 * was non-empty before the first partial, or a subsequent read observed non-empty text in the field).
 */
fun hasStreamingContent(trace: StreamingWriteTrace?): Boolean =
    trace != null && (trace.observedLanded || trace.priorText.isNotEmpty())

/**
 * True when a field that previously held streamed preview text (or pre-existing text before the
 * first partial) is now empty per [resolveRealText] -- e.g. the user pressed Send or manually
 * cleared the composer mid-dictation (#489).
 *
 * Does not false-positive when the first write never stuck (field still empty because
 * `ACTION_SET_TEXT` was not kept): requires either [StreamingWriteTrace.observedLanded] or a
 * non-empty [StreamingWriteTrace.priorText].
 */
fun isStreamingFieldCleared(current: String, trace: StreamingWriteTrace?): Boolean =
    current.isEmpty() && hasStreamingContent(trace)

/**
 * Decision when the original tracked node can no longer be refreshed (#489): if preview/prior text
 * had been observed in that node and the current focused editable destination in the same app is
 * empty (per [resolveRealText]), the app recreated the composer on Send/clear -- consume it.
 * A different app, an unreadable package, a non-empty destination, or a first write that never
 * stuck keeps today's behaviour.
 */
fun isRecreatedStreamingFieldCleared(
    trace: StreamingWriteTrace?,
    trackedPackage: String?,
    destinationPackage: String?,
    destinationText: String?,
): Boolean {
    if (!hasStreamingContent(trace)) return false
    if (trackedPackage.isNullOrEmpty() || destinationPackage != trackedPackage) return false
    return destinationText != null && destinationText.isEmpty()
}

/** Result of probing the current focused editable destination after the tracked node went stale (#489). */
enum class LostStreamingDestinationState {
    /** Same app and empty editor (per [resolveRealText]) -> consume as sent/cleared. */
    CLEARED,
    /** No focused editable destination yet (e.g. composer recreation in progress) -> keep bounded polling. */
    ABSENT,
    /** Different app, non-empty editor, or unobserved first write -> do not consume. */
    NOT_CLEARED,
}

fun classifyLostStreamingDestination(
    trace: StreamingWriteTrace?,
    trackedPackage: String?,
    hasDestination: Boolean,
    destinationPackage: String?,
    destinationText: String?,
): LostStreamingDestinationState {
    if (!hasStreamingContent(trace) || trackedPackage.isNullOrEmpty()) {
        return LostStreamingDestinationState.NOT_CLEARED
    }
    if (!hasDestination) return LostStreamingDestinationState.ABSENT
    return if (isRecreatedStreamingFieldCleared(trace, trackedPackage, destinationPackage, destinationText)) {
        LostStreamingDestinationState.CLEARED
    } else {
        LostStreamingDestinationState.NOT_CLEARED
    }
}

/**
 * Whether the ~500 ms cleared-field poll should run (#489): only while a live streaming session
 * exists and the recording is actively recording (never when paused, transcribing, or idle).
 */
fun shouldPollStreamingClear(hasLiveSession: Boolean, isRecording: Boolean, isPaused: Boolean): Boolean =
    hasLiveSession && isRecording && !isPaused

/**
 * Whether the ~500 ms cleared-field poll should keep waiting for a replacement composer after the
 * tracked node went stale (#489). Bounded by [maxAttempts] so absent focus cannot poll forever.
 */
fun shouldContinueLostNodePoll(
    hasLostSession: Boolean,
    attemptsSoFar: Int,
    maxAttempts: Int,
    isRecording: Boolean,
    isPaused: Boolean,
    consumed: Boolean,
): Boolean = hasLostSession && !consumed && isRecording && !isPaused && attemptsSoFar < maxAttempts

/**
 * The span length to replace in [current]. Trusts [trackedLength] when the field holds what the
 * last write produced (or anything unrecognised -- an external edit keeps the clamped, loss-free
 * behaviour of [replacePartialInField]); when the field still holds the text from *before* that
 * write the write did not stick, so the span is the one that applied to that earlier text.
 */
fun effectivePreviousLength(current: String, trackedLength: Int, trace: StreamingWriteTrace?): Int = when {
    trace == null -> trackedLength
    current == trace.writtenText -> trackedLength
    current == trace.priorText -> trace.priorLength
    else -> trackedLength
}

/** One streaming partial with its drift-aware span and the trace to record for the next one. */
data class TracedStreamingPartialWrite(val updatedText: String, val trackedLength: Int, val trace: StreamingWriteTrace)

/** Outcome of evaluating a later streaming partial against the field's current real text (#489). */
sealed class StreamingPartialOutcome {
    data class Write(val write: TracedStreamingPartialWrite) : StreamingPartialOutcome()
    data object FieldCleared : StreamingPartialOutcome()
}

fun composeTracedStreamingPartial(
    current: String,
    insertionStart: Int,
    trackedLength: Int,
    trace: StreamingWriteTrace?,
    displayText: String,
): TracedStreamingPartialWrite {
    val observed = observeStreamingWriteTrace(trace, current)
    val previousLength = effectivePreviousLength(current, trackedLength, observed)
    val write = composeStreamingPartial(current, insertionStart, previousLength, displayText)
    return TracedStreamingPartialWrite(
        updatedText = write.updatedText,
        trackedLength = write.trackedLength,
        trace = StreamingWriteTrace(
            writtenText = write.updatedText,
            priorText = current,
            priorLength = previousLength,
            observedLanded = observed?.observedLanded == true,
        ),
    )
}

/**
 * Pure decision for a later streaming partial (#489): consume the dictation if the field was
 * cleared after holding preview/prior text; otherwise compose the next drift-aware write.
 */
fun decideTracedStreamingPartial(
    current: String,
    insertionStart: Int,
    trackedLength: Int,
    trace: StreamingWriteTrace?,
    displayText: String,
): StreamingPartialOutcome {
    if (isStreamingFieldCleared(current, trace)) return StreamingPartialOutcome.FieldCleared
    return StreamingPartialOutcome.Write(
        composeTracedStreamingPartial(current, insertionStart, trackedLength, trace, displayText),
    )
}

/**
 * What a field the streaming-preview session (#29) was tracking should become now that the final
 * batch transcript is ready (#45). Returns null when [session] is null -- streaming preview never
 * ran (or never injected a partial) this recording, so there's nothing to reconcile and the final
 * injection's existing selection-based path must run completely unmodified.
 *
 * When [isFinalInjectionTarget] is true, the node in question is the exact one the final text is
 * about to land in, so its tracked span is closed out with [finalText] -- replacing it outright
 * (see [replacePartialInField]) rather than leaving the final injection to compute an independent,
 * selection-based insertion point that has no knowledge the span exists. This is what guarantees the
 * streaming leftover never survives concatenated alongside the final text.
 *
 * When false, the final injection is landing in a *different* node (focus moved after recording
 * stopped) -- so this node's tracked span is instead reverted (replaced with nothing) so it isn't
 * left silently orphaned in a field nobody is about to overwrite. If the session's first partial
 * overwrote a selection (#300), the span is put back to that original text instead of deleted, so
 * a dictation that never lands can't cost the user what they had selected.
 */
fun reconcileStreamingSpan(
    current: String,
    session: StreamingSpan?,
    finalText: String,
    isFinalInjectionTarget: Boolean
): String? = reconcileStreamingSpanWithCaret(current, session, finalText, isFinalInjectionTarget)?.updatedText

/** Outcome of reconciling a streaming span on finalization or revert (#45/#489). */
sealed class StreamingReconciliation {
    /** No streaming session was active; run the unmodified selection-based path. */
    data object NoSession : StreamingReconciliation()
    /** The field was cleared after preview/prior text was in it (#489); consume without writing. */
    data object FieldCleared : StreamingReconciliation()
    /** Apply [write] to close out or revert the tracked span. */
    data class Apply(val write: InjectionWrite) : StreamingReconciliation()
}

/**
 * Like [reconcileStreamingSpanWithCaret], but distinguishes a cleared editor (#489) from both
 * "no active session" and an ordinary mid-dictation edit.
 */
fun reconcileStreamingSpanOutcome(
    current: String,
    session: StreamingSpan?,
    finalText: String,
    isFinalInjectionTarget: Boolean,
): StreamingReconciliation {
    if (session == null) return StreamingReconciliation.NoSession
    if (isStreamingFieldCleared(current, session.trace)) return StreamingReconciliation.FieldCleared
    return StreamingReconciliation.Apply(
        requireNotNull(reconcileStreamingSpanWithCaret(current, session, finalText, isFinalInjectionTarget)),
    )
}

/** [reconcileStreamingSpan] plus the caret position at the end of whatever now occupies the span (#367). */
fun reconcileStreamingSpanWithCaret(
    current: String,
    session: StreamingSpan?,
    finalText: String,
    isFinalInjectionTarget: Boolean
): InjectionWrite? {
    if (session == null) return null
    // #300: reverting must hand back whatever the first partial overwrote. Applied verbatim, with
    // no separator -- it is the user's own text, already correctly placed before it was replaced.
    val previousLength = effectivePreviousLength(current, session.previousLength, session.trace)
    if (!isFinalInjectionTarget) {
        return InjectionWrite(
            replacePartialInField(current, session.insertionStart, previousLength, session.replacedText),
            session.insertionStart + session.replacedText.length,
        )
    }
    // #144: routed through composeStreamingPartial so closing the span applies the same separator
    // rule the partials inside it were built with -- otherwise closing strips it back off and the
    // final text re-glues itself to the preceding draft. The clear path passes "", which
    // leadingSeparatorFor never decorates, so it stays a pure deletion.
    val write = composeStreamingPartial(current, session.insertionStart, previousLength, finalText)
    return InjectionWrite(write.updatedText, session.insertionStart + write.trackedLength)
}

/**
 * Resolves a node's real text content, treating placeholder/hint text as empty (#47). When a field
 * is empty and displaying its hint (e.g. "RCS message"), `AccessibilityNodeInfo.getText()` returns
 * the hint string itself, not an empty string -- so every call site that reads "what's currently in
 * this field" to insert relative to must check `isShowingHintText()` first, or the hint gets glued
 * onto the front of the dictated text with no separating space. Single shared choke point for that
 * check so it can't be missed at a new call site.
 *
 * [selectionStart]/[selectionEnd] are a second, independent line of defence added for #140
 * (WhatsApp's "Message" composer). `isShowingHintText()` is only reliable for a placeholder rendered
 * through the framework's own `android:hint` machinery. WhatsApp's composer instead seeds the
 * placeholder as the field's own text: measured on-device it reports `text='Message'` with
 * `isShowingHintText=false` AND `hintText=null`, so neither the #47 check nor any hint comparison
 * can see it. What *does* distinguish it is the text selection: a placeholder has no cursor
 * position inside it, so the node reports `-1/-1`, whereas a field holding real content always
 * reports a real insertion point.
 *
 * Measured on a Pixel 10a across WhatsApp, Google Keep and Chrome (the full matrix is in #140).
 * Placeholder states reported `-1/-1`; every field holding genuine text reported an index >= 0,
 * including the cases most likely to be mistaken for a placeholder:
 *  - a WhatsApp draft restored after navigating away and back  -> `0/0`
 *  - Keep note title/body text in an unfocused node            -> `0/0`
 *  - a web input prefilled via `value=` and programmatically focused, never touched by the
 *    user, so no selection-changed event had ever fired for it -> `0/0`
 *
 * That last case is the specific hazard [resolveInsertionStart] documents below -- selection being
 * unreported until a selection-changed event occurs -- which is why it was tested explicitly rather
 * than assumed. It reports `0`, not `-1`, so it is not mistaken for a placeholder.
 *
 * The rule is deliberately conservative: it requires the node to be editable and focused, and the
 * selection to be entirely absent, before overriding what the field claims to contain. An
 * unfocused node is never blanked by this path, so a stray non-target node holding real text cannot
 * be destroyed by it. If a future app reports no selection for genuine content, the failure mode is
 * that the user's existing text is replaced rather than appended to -- hence the narrow guards.
 *
 * A whitespace-only [rawText] (e.g. `"\n"`, which Chromium WebView composers such as Sable v2's
 * report for an empty box) is likewise treated as empty regardless of focus or selection: it can
 * never be content worth preserving, and keeping it made every dictation start with a newline.
 *
 * [viewIdResourceName] covers a second self-drawn placeholder the selection signal cannot see:
 * WhatsApp's chat-list SEARCH field (`com.whatsapp:id/search_input`, EditText, focused, editable,
 * inputType 0x2c001). Measured on a Pixel 10a, WhatsApp 2.26.44.90:
 *  - empty: text="Ask Meta AI or Search" (len 21), isShowingHintText=false, hintText=null,
 *    selection 1/1 (the cursor of the hidden ZWSP-only content), not Spanned, no leading U+200B
 *  - typed "abc": text="​abc" (len 4), selection 4/4, hintText="Ask Meta AI or Search", Spanned
 *  - typed "Ask": text="​Ask", selection 4/4
 *  - deleted back to empty: returns to the empty state above
 * Every real text in this view starts with U+200B and the placeholder never does, so in that view
 * a focused editable [rawText] without the leading ZWSP is the placeholder and resolves to "".
 * Without this, resolveInsertionStart trusts the 1/1 and splices the dictation at index 1
 * ("S" + dictation + "earch..."). The rule is keyed on the view id: the same string and selection in
 * any other view (including WhatsApp's chat composer, which reports -1/-1 and is handled above, and
 * a restored composer draft at 0/0) is kept as real text. viewIdResourceName is only populated
 * because both accessibility configs declare flagReportViewIds; without it the id is null and the
 * rule never matches.
 *
 * #373: the result is LOGICAL text. WhatsApp's search field prepends U+200B to everything it holds
 * (after ACTION_SET_TEXT "X" it holds "\u200BX", selection reported one past), so the prefix is
 * removed last, keyed on the view id ([hiddenPrefixLength]); the destination shifts selection and
 * caret by the same amount so every offset the writer tracks is in the coordinates it wrote.
 *
 * Note for maintainers: every parameter is required on purpose. Defaults here would let a new call
 * site silently opt out of the #140 signals and quietly reinstate the bug; a compile error is the
 * cheaper failure. An earlier attempt at #140 compared `text == hintText` instead. That was
 * based on a UIAutomator dump of Keep's search field showing `text` and `hint` as an identical
 * pair -- but UIAutomator does not expose `isShowingHintText`, and reading the real
 * `AccessibilityNodeInfo` showed Keep already reports `isShowingHintText=true` there. The #47 check
 * had always covered Keep; the hint comparison was redundant, did nothing for WhatsApp (which
 * exposes no hint at all), and risked blanking a genuine draft that happened to equal the
 * placeholder. It was removed in favour of the selection signal above.
 */
fun resolveRealText(
    rawText: String?,
    isShowingHintText: Boolean,
    selectionStart: Int,
    selectionEnd: Int,
    isEditable: Boolean,
    isFocused: Boolean,
    viewIdResourceName: String?,
): String = when {
    isShowingHintText -> ""
    // A whitespace-only value is never real content. Chromium WebView composers (Sable v2's
    // message box) report an empty contenteditable/textarea as "\n", which would otherwise survive
    // as "real" text and make every dictation open with a newline. The accepted collateral: a field
    // the user deliberately filled with only spaces/newlines is treated as empty and replaced.
    rawText.isNullOrBlank() -> ""
    isEditable &&
        isFocused &&
        selectionStart < 0 &&
        selectionEnd < 0 -> ""
    isEditable &&
        isFocused &&
        viewIdResourceName == WHATSAPP_SEARCH_INPUT_ID &&
        !rawText.startsWith(ZERO_WIDTH_SPACE) -> ""
    // #373: logical text, without the app-added hidden prefix (see [hiddenPrefixLength]); applied
    // last so every placeholder/blank/hint rule above sees the raw text exactly as before.
    else -> rawText.orEmpty().substring(hiddenPrefixLength(viewIdResourceName, rawText))
}

/** View id of WhatsApp's chat-list search field; see [resolveRealText]. */
const val WHATSAPP_SEARCH_INPUT_ID = "com.whatsapp:id/search_input"

/** U+200B, which WhatsApp's search field prefixes to every piece of real text; see [resolveRealText]. */
const val ZERO_WIDTH_SPACE = "​"

/**
 * Hidden prefixes a target app silently prepends to the text it holds, keyed by view id. Measured
 * on a Pixel 10a: after ACTION_SET_TEXT "X", WhatsApp's chat-list search field holds U+200B + "X"
 * and reports the selection in those raw coordinates. Keyed on the view id, never a blanket
 * "strip a leading ZWSP", so another app's text that legitimately starts with U+200B is untouched.
 */
private val HIDDEN_PREFIX_BY_VIEW_ID = mapOf(WHATSAPP_SEARCH_INPUT_ID to ZERO_WIDTH_SPACE)

/** Length of the app-added hidden prefix at the start of [rawText] in view [viewId], else 0. */
fun hiddenPrefixLength(viewId: String?, rawText: String?): Int {
    val prefix = HIDDEN_PREFIX_BY_VIEW_ID[viewId] ?: return 0
    return if (rawText != null && rawText.startsWith(prefix)) prefix.length else 0
}

/** Raw node selection -> logical (text as we wrote it). Negative (unreported) is kept; never below 0. */
fun logicalSelection(rawSelection: Int, prefixLength: Int): Int =
    if (rawSelection < 0) rawSelection else (rawSelection - prefixLength).coerceAtLeast(0)

/** Logical caret position -> raw node coordinates, for ACTION_SET_SELECTION. */
fun rawCaret(logicalPosition: Int, prefixLength: Int): Int = logicalPosition + prefixLength

/**
 * Decides where the very first partial of a recording should be inserted (#42). Many Android
 * EditText/keyboard implementations don't reliably report selection state via
 * `AccessibilityNodeInfo` until a real selection-changed event has fired for that field, and can
 * report `(0, 0)` even when the visible cursor is actually at the end of existing text -- the
 * common case of tapping the mic to continue dictating after an existing draft. A negative
 * [selStart]/[selEnd] (unreported) and an exact `(0, 0)` report against non-empty existing text are
 * both treated as unreliable and fall back to [currentTextLength] (end of the field); any other
 * selection is trusted as a genuine, explicit cursor placement and used as-is.
 */
fun resolveInsertionStart(selStart: Int, selEnd: Int, currentTextLength: Int): Int {
    if (selStart < 0 || selEnd < 0) return currentTextLength
    if (selStart == 0 && selEnd == 0 && currentTextLength > 0) return currentTextLength
    return minOf(selStart, selEnd)
}

/**
 * The span of existing text that a one-shot injection should overwrite: [start] inclusive,
 * [endExclusive] exclusive, ready to hand straight to `String.replaceRange`.
 */
data class ReplacementSpan(val start: Int, val endExclusive: Int)

/**
 * The span that a one-shot (non-streaming) injection should overwrite, for the direct
 * `ACTION_SET_TEXT` path.
 *
 * Start is delegated to [resolveInsertionStart] so this path can't disagree with the streaming path
 * about where the cursor really is -- they previously did, and a WhatsApp draft restored by leaving
 * and re-entering a chat (which reports `(0, 0)` with the caret visibly at the end) had dictation
 * prepended rather than appended (#140).
 *
 * The end preserves a genuine ranged selection, so dictating over highlighted text still replaces
 * it, which [resolveInsertionStart] alone would lose by collapsing to a single insertion point.
 * When the start was overridden as unreliable, the span collapses to a pure insertion -- deleting a
 * range computed from a selection we just declared untrustworthy would risk destroying real text.
 * Both ends are clamped into `0..currentTextLength`, because a node can report a stale index past
 * the end of its own current text and `replaceRange` would otherwise throw uncaught, taking down
 * the whole accessibility service.
 */
fun resolveReplacementSpan(selStart: Int, selEnd: Int, currentTextLength: Int): ReplacementSpan {
    val start = resolveInsertionStart(selStart, selEnd, currentTextLength)
    val trusted = selStart >= 0 && selEnd >= 0 && start == minOf(selStart, selEnd)
    val end = if (trusted) maxOf(selStart, selEnd) else start
    val safeStart = start.coerceIn(0, currentTextLength)
    val safeEnd = end.coerceIn(safeStart, currentTextLength)
    return ReplacementSpan(safeStart, safeEnd)
}
