package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingPreviewTest {

    // --- shouldInjectPartial (throttling) ---

    @Test fun `first partial of a recording injects immediately, bypassing the interval`() {
        assertTrue(shouldInjectPartial("hello", previousText = null, lastInjectedAtMs = 0, nowMs = 0, minIntervalMs = 400))
    }

    @Test fun `a second partial before the interval elapses is held back`() {
        assertFalse(shouldInjectPartial("hello there", previousText = "hello", lastInjectedAtMs = 1000, nowMs = 1200, minIntervalMs = 400))
    }

    @Test fun `a second partial once the interval elapses is injected`() {
        assertTrue(shouldInjectPartial("hello there", previousText = "hello", lastInjectedAtMs = 1000, nowMs = 1400, minIntervalMs = 400))
    }

    @Test fun `right at the interval boundary is injected`() {
        assertTrue(shouldInjectPartial("hello there", previousText = "hello", lastInjectedAtMs = 1000, nowMs = 1399, minIntervalMs = 399))
    }

    @Test fun `unchanged text never re-injects, even well past the interval`() {
        assertFalse(shouldInjectPartial("hello", previousText = "hello", lastInjectedAtMs = 0, nowMs = 100_000, minIntervalMs = 400))
    }

    @Test fun `blank text never injects, even as the first partial`() {
        assertFalse(shouldInjectPartial("", previousText = null, lastInjectedAtMs = 0, nowMs = 0, minIntervalMs = 400))
        assertFalse(shouldInjectPartial("   ", previousText = null, lastInjectedAtMs = 0, nowMs = 0, minIntervalMs = 400))
    }

    // --- replacePartialInField (replace-not-append) ---

    @Test fun `replaces the previous partial span with the new text, not appending after it`() {
        // "Hello wrld" -> user said "world", replacing the 4-char "wrld" starting at index 6
        val updated = replacePartialInField(current = "Hello wrld", insertionStart = 6, previousLength = 4, newText = "world")
        assertEquals("Hello world", updated)
    }

    @Test fun `first partial of a session has previousLength zero, so it inserts rather than replaces`() {
        val updated = replacePartialInField(current = "Hello ", insertionStart = 6, previousLength = 0, newText = "world")
        assertEquals("Hello world", updated)
    }

    @Test fun `a shorter revision shrinks the field instead of leaving stray characters`() {
        val updated = replacePartialInField(current = "Hello world today", insertionStart = 6, previousLength = 5, newText = "there")
        assertEquals("Hello there today", updated)
    }

    @Test fun `preserves text before and after the insertion point untouched`() {
        val updated = replacePartialInField(current = "Subject: hello line two", insertionStart = 9, previousLength = 5, newText = "howdy")
        assertEquals("Subject: howdy line two", updated)
    }

    @Test fun `clamps an insertion point past the end of a field that shrank out from under the session`() {
        val updated = replacePartialInField(current = "short", insertionStart = 100, previousLength = 4, newText = "world")
        assertEquals("shortworld", updated)
    }

    @Test fun `clamps a replacement span that would run past the end of the field`() {
        val updated = replacePartialInField(current = "Hello wr", insertionStart = 6, previousLength = 40, newText = "world")
        assertEquals("Hello world", updated)
    }

    // --- reconcileStreamingSpan (final-injection handoff, #45) ---

    @Test fun `streaming session tracking the final injection's own target node has its span replaced with the final text`() {
        // "S awright now..." bug repro: the tracked 1-char leftover "S" must be fully replaced by
        // the final transcript, not left concatenated alongside it.
        val updated = reconcileStreamingSpan(
            current = "S",
            session = StreamingSpan(insertionStart = 0, previousLength = 1),
            finalText = "awright now so this is what it looks like",
            isFinalInjectionTarget = true
        )
        assertEquals("awright now so this is what it looks like", updated)
    }

    @Test fun `streaming session tracking a different node than the final injection has its leftover span cleared, not left orphaned`() {
        val updated = reconcileStreamingSpan(
            current = "Draft: S",
            session = StreamingSpan(insertionStart = 7, previousLength = 1),
            finalText = "irrelevant -- lands elsewhere",
            isFinalInjectionTarget = false
        )
        assertEquals("Draft: ", updated)
    }

    @Test fun `no streaming session at all is completely unaffected`() {
        assertEquals(
            null,
            reconcileStreamingSpan(
                current = "whatever is currently in the field",
                session = null,
                finalText = "final transcript",
                isFinalInjectionTarget = true
            )
        )
    }

    // --- leadingSeparatorFor / withLeadingSeparator (#144) ---

    @Test fun `dictating after an existing draft gets a separating space`() {
        // The exact reported case: "Hello john" + "How old is Tom?" used to glue into
        // "Hello johnHow old is Tom?" on a Pixel 10a WhatsApp composer.
        val current = "Hello john"
        assertEquals(
            "Hello john How old is Tom?",
            current.replaceRange(
                current.length, current.length,
                withLeadingSeparator(current, current.length, "How old is Tom?")
            )
        )
    }

    @Test fun `inserting into an empty field gets no leading space`() {
        assertEquals("", leadingSeparatorFor("", 0, "hello world"))
    }

    @Test fun `inserting at the very start of existing text gets no leading space`() {
        assertEquals("", leadingSeparatorFor("existing", 0, "hello"))
    }

    @Test fun `a draft already ending in a space is not given a second one`() {
        assertEquals("", leadingSeparatorFor("Hello john ", 11, "How old"))
    }

    @Test fun `a draft ending in a newline is already separated`() {
        assertEquals("", leadingSeparatorFor("first line\n", 11, "second line"))
    }

    @Test fun `text that brings its own leading whitespace is not given another separator`() {
        assertEquals("", leadingSeparatorFor("Hello john", 10, " How old"))
    }

    @Test fun `an empty insertion never produces a stray space`() {
        // The streaming-leftover clear path relies on this staying a pure deletion.
        assertEquals("", leadingSeparatorFor("Hello john", 10, ""))
    }

    @Test fun `an open quote or bracket keeps the dictation butted against it`() {
        for (opener in listOf("He said \"", "a list (", "an array [", "a brace {", "Nash-", "path/")) {
            assertEquals(
                "no separator expected after '${opener.last()}'",
                "",
                leadingSeparatorFor(opener, opener.length, "hello")
            )
        }
    }

    @Test fun `a word character before the insertion point gets a separator`() {
        for (current in listOf("word", "ends with digit 7", "ends with period.", "ends with comma,")) {
            assertEquals(
                "separator expected after '${current.last()}'",
                " ",
                leadingSeparatorFor(current, current.length, "hello")
            )
        }
    }

    @Test fun `an insertion point past the end of the field is clamped, not thrown`() {
        assertEquals(" ", leadingSeparatorFor("short", 999, "hello"))
    }

    @Test fun `a caret placed mid-text separates from the character actually before it`() {
        // "Hello john" with caret at index 5 (right after "Hello"): the preceding char is 'o'.
        assertEquals(" ", leadingSeparatorFor("Hello john", 5, "there"))
        // Caret at index 6 (right after the space): already separated.
        assertEquals("", leadingSeparatorFor("Hello john", 6, "there"))
    }

    @Test fun `a streaming session's separator is inside the tracked span, so partials never double it`() {
        // Simulates the real sequence: first partial establishes the span (separator folded in and
        // counted in previousLength), later partials replace that whole span. A separator counted
        // outside the span would accumulate one space per partial.
        val current = "Hello john"
        val start = current.length

        val firstSeparated = withLeadingSeparator(current, start, "How")
        val afterFirst = replacePartialInField(current, start, 0, firstSeparated)
        assertEquals("Hello john How", afterFirst)

        val secondSeparated = withLeadingSeparator(afterFirst, start, "How old")
        val afterSecond = replacePartialInField(afterFirst, start, firstSeparated.length, secondSeparated)
        assertEquals("Hello john How old", afterSecond)

        val thirdSeparated = withLeadingSeparator(afterSecond, start, "How old is Tom")
        val afterThird = replacePartialInField(afterSecond, start, secondSeparated.length, thirdSeparated)
        assertEquals("Hello john How old is Tom", afterThird)
    }

    @Test fun `a shorter streaming revision still keeps exactly one separator`() {
        val current = "draft"
        val start = current.length
        val longSeparated = withLeadingSeparator(current, start, "hello there world")
        val afterLong = replacePartialInField(current, start, 0, longSeparated)
        assertEquals("draft hello there world", afterLong)

        val shortSeparated = withLeadingSeparator(afterLong, start, "hello")
        val afterShort = replacePartialInField(afterLong, start, longSeparated.length, shortSeparated)
        assertEquals("draft hello", afterShort)
    }

    @Test fun `the final injection closing a streaming span keeps the separator`() {
        // #45 handoff + #144: closing the span must not strip the separator back off.
        val current = "Hello john How old"
        val updated = reconcileStreamingSpan(
            current = current,
            session = StreamingSpan(insertionStart = 10, previousLength = 8),
            finalText = "How old is Tom?",
            isFinalInjectionTarget = true
        )
        assertEquals("Hello john How old is Tom?", updated)
    }

    @Test fun `clearing a streaming leftover removes the separator too, leaving the draft untouched`() {
        // The clear path must restore the field exactly, with no orphaned space.
        val updated = reconcileStreamingSpan(
            current = "Hello john How old",
            session = StreamingSpan(insertionStart = 10, previousLength = 8),
            finalText = "",
            isFinalInjectionTarget = false
        )
        assertEquals("Hello john", updated)
    }

    @Test fun `a streaming session starting in an empty field never gains a leading space`() {
        val start = 0
        val firstSeparated = withLeadingSeparator("", start, "How")
        val afterFirst = replacePartialInField("", start, 0, firstSeparated)
        assertEquals("How", afterFirst)

        val secondSeparated = withLeadingSeparator(afterFirst, start, "How old")
        val afterSecond = replacePartialInField(afterFirst, start, firstSeparated.length, secondSeparated)
        assertEquals("How old", afterSecond)
    }

    // --- composeOneShotInjection / composeStreamingPartial (call-site composition, #140 + #144) ---
    //
    // These target the exact composition the service delegates to. Testing only the individual
    // helpers left both service call sites free to silently stop applying them -- mutation testing
    // proved it: reverting either call site kept every helper-level test green.

    @Test fun `one-shot injection into a restored draft appends with a separator`() {
        // The real Pixel 10a case end to end: WhatsApp restored draft reports (0, 0) with the caret
        // visibly at the end. #140 puts the text at the end; #144 separates it.
        assertEquals(
            "Hello john How old is Tom?",
            composeOneShotInjection("Hello john", selStart = 0, selEnd = 0, text = "How old is Tom?")
        )
    }

    @Test fun `one-shot injection into an empty field is just the text`() {
        assertEquals(
            "How old is Tom?",
            composeOneShotInjection("", selStart = -1, selEnd = -1, text = "How old is Tom?")
        )
    }

    @Test fun `one-shot injection with an unreported selection appends to existing text`() {
        assertEquals(
            "draft hello",
            composeOneShotInjection("draft", selStart = -1, selEnd = -1, text = "hello")
        )
    }

    @Test fun `one-shot injection replacing a highlighted range gets no leading space`() {
        // Selecting "world" in "hello world" and dictating over it must replace, not append, and
        // the preceding char is a space so no separator is added either.
        assertEquals(
            "hello there",
            composeOneShotInjection("hello world", selStart = 6, selEnd = 11, text = "there")
        )
    }

    @Test fun `one-shot injection replacing a range mid-text separates from the preceding word`() {
        assertEquals(
            "hello there",
            composeOneShotInjection("helloworld", selStart = 5, selEnd = 10, text = "there")
        )
    }

    @Test fun `streaming first partial folds the separator into the tracked length`() {
        val write = composeStreamingPartial("Hello john", insertionStart = 10, previousLength = 0, displayText = "How")
        assertEquals("Hello john How", write.updatedText)
        // 4, not 3: the separator is inside the span, so the next partial replaces it too.
        assertEquals(4, write.trackedLength)
    }

    @Test fun `streaming partials in a draft never accumulate extra separators`() {
        var current = "Hello john"
        var tracked = 0
        for (partial in listOf("How", "How old", "How old is", "How old is Tom")) {
            val write = composeStreamingPartial(current, insertionStart = 10, previousLength = tracked, displayText = partial)
            current = write.updatedText
            tracked = write.trackedLength
        }
        assertEquals("Hello john How old is Tom", current)
    }

    @Test fun `streaming first partial in an empty field gets no separator`() {
        val write = composeStreamingPartial("", insertionStart = 0, previousLength = 0, displayText = "How")
        assertEquals("How", write.updatedText)
        assertEquals(3, write.trackedLength)
    }

    // --- shouldUseStreamingPreview (streaming-vs-offline gating) ---

    @Test fun `streaming preview requires both the setting and an installed model`() {
        assertTrue(shouldUseStreamingPreview(settingEnabled = true, streamingModelInstalled = true))
    }

    @Test fun `streaming preview is off when the setting is off, even with the model installed`() {
        assertFalse(shouldUseStreamingPreview(settingEnabled = false, streamingModelInstalled = true))
    }

    @Test fun `streaming preview is off when the model isn't installed, even with the setting on`() {
        // Covers the "cleanly disabled" acceptance criterion: a model deleted after being
        // enabled must fall back to no preview, not crash on a missing file.
        assertFalse(shouldUseStreamingPreview(settingEnabled = true, streamingModelInstalled = false))
    }

    @Test fun `streaming preview is off when neither the setting nor the model are present`() {
        assertFalse(shouldUseStreamingPreview(settingEnabled = false, streamingModelInstalled = false))
    }

    // --- canEnableLivePreview / isLivePreviewOn: Live preview works for cloud-only users ---

    @Test fun `live preview can be enabled with an installed streaming model`() {
        assertTrue(canEnableLivePreview(streamingModelInstalled = true, cloudLiveEnabled = false))
    }

    @Test fun `live preview can be enabled with cloud live on and no streaming model`() {
        // The cloud-only user: nothing local to download, Cloud Live supplies the live text.
        assertTrue(canEnableLivePreview(streamingModelInstalled = false, cloudLiveEnabled = true))
    }

    @Test fun `live preview cannot be enabled with neither a model nor cloud live`() {
        assertFalse(canEnableLivePreview(streamingModelInstalled = false, cloudLiveEnabled = false))
    }

    @Test fun `live preview shows on for a cloud-only user who enabled it`() {
        assertTrue(isLivePreviewOn(settingEnabled = true, streamingModelInstalled = false, cloudLiveEnabled = true))
    }

    @Test fun `live preview shows off when cloud live is later turned off and no model exists`() {
        // The pref stays true (so turning Cloud Live back on restores it) but the UI reports
        // unavailable rather than a switch that is on with nothing behind it.
        assertFalse(isLivePreviewOn(settingEnabled = true, streamingModelInstalled = false, cloudLiveEnabled = false))
    }

    @Test fun `live preview shows off when the setting is off regardless of sources`() {
        assertFalse(isLivePreviewOn(settingEnabled = false, streamingModelInstalled = true, cloudLiveEnabled = true))
    }

    @Test fun `the local streaming engine stays gated on the model even when cloud live allows the setting`() {
        // Enabling for a cloud-only user must not make the local engine load.
        assertFalse(shouldUseStreamingPreview(settingEnabled = true, streamingModelInstalled = false))
    }

    // --- shouldRouteStreamingPartialToBubble (live-preview + preview-before-insert interaction fix) ---

    @Test fun `partials are routed to the bubble when Preview-before-insert is on`() {
        // The real field must never be touched pre-commit once Preview-before-insert is enabled,
        // so live partials render in the floating feedback bubble instead of the field.
        assertTrue(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = true))
    }

    @Test fun `partials keep writing straight to the field when Preview-before-insert is off`() {
        // Today's default: no behavior change at all when the toggle is off.
        assertFalse(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = false))
    }

    @Test fun `partials of a session on a lossy rich-text field go to the bubble whatever the settings say`() {
        assertTrue(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = false, livePreviewEnabled = true, lossyFieldSession = true))
        assertFalse(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = false, livePreviewEnabled = true, lossyFieldSession = false))
    }

    @Test fun `the paste payload carries the separator for the resolved insertion start only`() {
        assertEquals(" X", composeOneShotPastePayload("foo bar", 3, 7, "X"))
        assertEquals("X", composeOneShotPastePayload("foo bar", 4, 7, "X"))
        assertEquals("X", composeOneShotPastePayload("one\n\n", 5, 5, "X"))
        assertEquals(composeOneShotInjectionWrite("abc def", 3, 3, "X").updatedText, "abc" + composeOneShotPastePayload("abc def", 3, 3, "X") + " def")
    }

    // --- smartCapitalize (display-only sentence case, #42) ---

    @Test fun `empty string stays empty`() {
        assertEquals("", smartCapitalize(""))
    }

    @Test fun `single sentence gets only its first letter capitalized`() {
        assertEquals("Hello world", smartCapitalize("HELLO WORLD"))
    }

    @Test fun `multiple sentences are capitalized after period, exclamation and question mark`() {
        assertEquals(
            "Hello world. How are you! Fine then? Great",
            smartCapitalize("HELLO WORLD. HOW ARE YOU! FINE THEN? GREAT")
        )
    }

    @Test fun `all-caps input produces correctly cased output throughout, not just the first word`() {
        assertEquals("This is a longer sentence with many words", smartCapitalize("THIS IS A LONGER SENTENCE WITH MANY WORDS"))
    }

    @Test fun `a trailing partial word with no sentence terminator is left as a normal lowercase continuation`() {
        // Streaming hypotheses are incomplete -- the last word may be a mid-utterance fragment.
        assertEquals("Hello world this is a tes", smartCapitalize("HELLO WORLD THIS IS A TES"))
    }

    // --- resolveRealText (hint-text-is-not-content, #47) ---
    //
    // The #47 cases below predate the #140 selection signals, so they pin a plain focused field
    // holding a real cursor -- the state in which only isShowingHintText decides the outcome.

    /** A focused editable field with a real cursor: the #47 state, before #140's signals apply. */
    private fun realText(rawText: String?, isShowingHintText: Boolean): String = resolveRealText(
        rawText = rawText,
        isShowingHintText = isShowingHintText,
        selectionStart = 0,
        selectionEnd = 0,
        isEditable = true,
        isFocused = true,
        viewIdResourceName = null,
    )

    @Test fun `hint text showing is treated as empty, not the hint string itself`() {
        assertEquals("", realText(rawText = "RCS message", isShowingHintText = true))
    }

    @Test fun `real typed text is returned unchanged when hint isn't showing`() {
        assertEquals("already typed", realText(rawText = "already typed", isShowingHintText = false))
    }

    @Test fun `null text with hint not showing resolves to empty`() {
        assertEquals("", realText(rawText = null, isShowingHintText = false))
    }

    // --- resolveRealText: self-drawn placeholders (#140) ---
    // WhatsApp's "Message" composer reports isShowingHintText = false AND hintText = null while
    // getText() still returns "Message", so neither the #47 check nor any hint comparison can see
    // it. The distinguishing signal measured on-device is the text selection: a placeholder has no
    // cursor inside it and reports -1/-1, while a field holding real content always reports an
    // insertion point (>= 0). Every constant below is a value observed on a Pixel 10a.

    @Test fun `WhatsApp's self-drawn placeholder with no selection is treated as empty`() {
        // Measured: text='Message' hint=null showingHint=false selStart=-1 selEnd=-1
        assertEquals(
            "",
            resolveRealText(
                rawText = "Message",
                isShowingHintText = false,
                selectionStart = -1,
                selectionEnd = -1,
                isEditable = true,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `the same string typed by the user is kept, because it reports a real cursor`() {
        // Measured: user typed "Message" -> selStart=7 selEnd=7. Identical text to the placeholder
        // above, so selection is the only thing separating a real draft from a placeholder.
        assertEquals(
            "Message",
            resolveRealText(
                rawText = "Message",
                isShowingHintText = false,
                selectionStart = 7,
                selectionEnd = 7,
                isEditable = true,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `a restored WhatsApp draft is never treated as a placeholder`() {
        // Measured: navigate away from a chat with an unsent draft and return -> selStart=0.
        // This is the case that would silently destroy a user's unsent message if 0 were
        // treated the same as -1.
        assertEquals(
            "DraftMyDraft",
            resolveRealText(
                rawText = "DraftMyDraft",
                isShowingHintText = false,
                selectionStart = 0,
                selectionEnd = 0,
                isEditable = true,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `prefilled text that never received a selection event is kept`() {
        // Measured in Chrome: <input value="RealPrefilledText"> focused programmatically and never
        // touched -- the exact "selection not yet reported" hazard resolveInsertionStart documents.
        // It reports 0, not -1, so it must survive.
        assertEquals(
            "RealPrefilledText",
            resolveRealText(
                rawText = "RealPrefilledText",
                isShowingHintText = false,
                selectionStart = 0,
                selectionEnd = 0,
                isEditable = true,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `an unfocused node holding real text is never blanked`() {
        // Measured: Keep note title/body nodes are collected as candidates while unfocused and
        // hold genuine content. The focus guard keeps this path away from them entirely.
        assertEquals(
            "Mushrooms",
            resolveRealText(
                rawText = "Mushrooms",
                isShowingHintText = false,
                selectionStart = -1,
                selectionEnd = -1,
                isEditable = true,
                isFocused = false,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `a non-editable node holding real text is never blanked`() {
        assertEquals(
            "static label",
            resolveRealText(
                rawText = "static label",
                isShowingHintText = false,
                selectionStart = -1,
                selectionEnd = -1,
                isEditable = false,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `Keep's search placeholder is still caught by the framework hint flag`() {
        // Measured: Keep reports isShowingHintText=true, so #47's original check already covered
        // it. This is why the earlier text==hint comparison was redundant.
        assertEquals(
            "",
            resolveRealText(
                rawText = "Search Keep",
                isShowingHintText = true,
                selectionStart = -1,
                selectionEnd = -1,
                isEditable = true,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    // --- resolveRealText: whitespace-only content (Sable v2 empty composer reports "\n") ---

    private fun resolved(raw: String?, focused: Boolean, selStart: Int = 0, selEnd: Int = 0, hint: Boolean = false) =
        resolveRealText(
            rawText = raw,
            isShowingHintText = hint,
            selectionStart = selStart,
            selectionEnd = selEnd,
            isEditable = true,
            isFocused = focused,
            viewIdResourceName = null,
        )

    @Test fun `a lone newline from an empty WebView composer resolves to empty`() {
        assertEquals("", resolved("\n", focused = false))
        assertEquals("", resolved("\n", focused = true, selStart = 1, selEnd = 1))
    }

    @Test fun `whitespace-only text resolves to empty whatever the focus or selection`() {
        for (blank in listOf("", " ", "   ", "\n", "\n\n", " \t\n ", "\u00A0")) {
            assertEquals("blank=[$blank] unfocused", "", resolved(blank, focused = false))
            assertEquals("blank=[$blank] focused", "", resolved(blank, focused = true))
            assertEquals("blank=[$blank] no selection", "", resolved(blank, focused = true, selStart = -1, selEnd = -1))
        }
    }

    @Test fun `text with real content around whitespace is not trimmed`() {
        assertEquals("\nhello", resolved("\nhello", focused = false))
        assertEquals("hello \n", resolved("hello \n", focused = true))
    }

    @Test fun `dictating into an empty WebView composer does not begin with a newline`() {
        // End to end through the pure composition the writer uses: raw "\n", caret reported at 1.
        val current = resolved("\n", focused = false, selStart = 1, selEnd = 1)
        assertEquals("hello world", composeOneShotInjection(current, 1, 1, "hello world"))
        assertEquals("hello world", composeOneShotInjection(resolved("\n", focused = false, selStart = -1, selEnd = -1), -1, -1, "hello world"))
    }

    @Test fun `a partially reported selection is not treated as a placeholder`() {
        // Only a fully absent selection (-1/-1) is a placeholder signal; a half-reported
        // selection is ambiguous and must not blank real content.
        assertEquals(
            "real text",
            resolveRealText(
                rawText = "real text",
                isShowingHintText = false,
                selectionStart = -1,
                selectionEnd = 3,
                isEditable = true,
                isFocused = true,
                viewIdResourceName = null,
            ),
        )
    }

    @Test fun `isShowingHintText still wins regardless of selection`() {
        // The #47 framework-hint check must short-circuit before the #140 signals are consulted,
        // in every selection state -- otherwise a hint reporting a real cursor would leak through.
        for (selection in listOf(-1, 0, 4)) {
            assertEquals(
                "",
                resolveRealText(
                    rawText = "RCS message",
                    isShowingHintText = true,
                    selectionStart = selection,
                    selectionEnd = selection,
                    isEditable = true,
                    isFocused = true,
                    viewIdResourceName = null,
                ),
            )
        }
    }

    // --- resolveRealText: WhatsApp chat-list SEARCH field placeholder ---
    // Measured on a Pixel 10a, WhatsApp 2.26.44.90, view com.whatsapp:id/search_input (EditText,
    // focused, editable, inputType 0x2c001). Empty: text="Ask Meta AI or Search" (len 21),
    // isShowingHintText=false, hintText=null, selection 1/1 (the cursor of the hidden ZWSP-only
    // content), not Spanned, no leading U+200B. After typing "abc": "​abc", selection 4/4,
    // hintText set. Every real text in this view starts with U+200B, the placeholder never does.
    // The #140 selection signal cannot see it (1/1, not -1/-1).

    private val whatsAppSearchId = "com.whatsapp:id/search_input"
    private val whatsAppComposerId = "com.whatsapp:id/entry"
    private val whatsAppSearchPlaceholder = "Ask Meta AI or Search"

    private fun resolvedInView(raw: String?, selStart: Int, selEnd: Int, viewId: String?) = resolveRealText(
        rawText = raw,
        isShowingHintText = false,
        selectionStart = selStart,
        selectionEnd = selEnd,
        isEditable = true,
        isFocused = true,
        viewIdResourceName = viewId,
    )

    @Test fun `WhatsApp search placeholder at selection 1-1 is treated as empty`() {
        assertEquals("", resolvedInView(whatsAppSearchPlaceholder, 1, 1, whatsAppSearchId))
    }

    @Test fun `WhatsApp search real typed text resolves without its hidden ZWSP prefix (#373)`() {
        assertEquals("abc", resolvedInView("​abc", 4, 4, whatsAppSearchId))
        assertEquals("Ask", resolvedInView("​Ask", 4, 4, whatsAppSearchId))
    }

    @Test fun `dictating into the empty WhatsApp search field does not splice the placeholder`() {
        val current = resolvedInView(whatsAppSearchPlaceholder, 1, 1, whatsAppSearchId)
        assertEquals("Testing one two three", composeOneShotInjection(current, 1, 1, "Testing one two three"))
        assertEquals(
            "Testing one two three",
            composeFirstStreamingPartial(current, 1, 1, "Testing one two three").updatedText,
        )
    }

    @Test fun `the search placeholder string is real text under any other view id`() {
        assertEquals(whatsAppSearchPlaceholder, resolvedInView(whatsAppSearchPlaceholder, 1, 1, null))
        assertEquals(whatsAppSearchPlaceholder, resolvedInView(whatsAppSearchPlaceholder, 1, 1, whatsAppComposerId))
    }

    @Test fun `WhatsApp composer placeholder and restored draft behave as before`() {
        assertEquals("", resolvedInView("Message", -1, -1, whatsAppComposerId))
        assertEquals("DraftMyDraft", resolvedInView("DraftMyDraft", 0, 0, whatsAppComposerId))
    }

    // --- resolveInsertionStart (first-partial insertion point, #42) ---

    @Test fun `negative selection falls back to the end of the existing text`() {
        assertEquals(12, resolveInsertionStart(selStart = -1, selEnd = -1, currentTextLength = 12))
    }

    @Test fun `a genuine non-zero selection is trusted as intentional cursor placement`() {
        assertEquals(3, resolveInsertionStart(selStart = 3, selEnd = 7, currentTextLength = 20))
    }

    @Test fun `an ambiguous (0, 0) report against non-empty existing text falls back to the end`() {
        // Many EditText/keyboard implementations report a stale (0, 0) selection before any real
        // selection-changed event has fired for the field -- not a genuine cursor-at-start.
        assertEquals(9, resolveInsertionStart(selStart = 0, selEnd = 0, currentTextLength = 9))
    }

    @Test fun `a genuine (0, 0) report against empty existing text is trusted`() {
        assertEquals(0, resolveInsertionStart(selStart = 0, selEnd = 0, currentTextLength = 0))
    }

    @Test fun `a restored WhatsApp draft appends at the end rather than prepending (#140)`() {
        // Regression guard for the direct ACTION_SET_TEXT path in tryInjectIntoNode, which used to
        // trust node.textSelectionStart directly instead of routing through this helper. Measured
        // on-device: leaving a WhatsApp chat with an unsent draft and returning reports selStart=0
        // while the visible cursor sits at the end, so dictating "draft" + " world" produced
        // " worlddraft". Both paths now agree and insert at the end.
        assertEquals(5, resolveInsertionStart(selStart = 0, selEnd = 0, currentTextLength = 5))
    }

    // --- resolveReplacementSpan (one-shot ACTION_SET_TEXT overwrite span, #140) ---

    /** Applies the span the way tryInjectIntoNode does, so the tests assert real user-visible text. */
    private fun inject(current: String, selStart: Int, selEnd: Int, spoken: String): String {
        val span = resolveReplacementSpan(selStart, selEnd, current.length)
        return current.replaceRange(span.start, span.endExclusive, spoken)
    }

    @Test fun `a restored draft reporting (0, 0) is appended to, not prepended (#140)`() {
        // The exact on-device failure: WhatsApp draft restored by leaving and re-entering the chat.
        assertEquals("draft world", inject("draft", selStart = 0, selEnd = 0, spoken = " world"))
    }

    @Test fun `an unreported selection appends at the end`() {
        assertEquals("hello world", inject("hello", selStart = -1, selEnd = -1, spoken = " world"))
    }

    @Test fun `a genuine caret mid-text inserts exactly there`() {
        assertEquals("hel-X-lo", inject("hel-lo", selStart = 4, selEnd = 4, spoken = "X-"))
    }

    @Test fun `a genuine ranged selection replaces the highlighted text`() {
        // Dictating over a highlighted word must still overwrite it rather than insert alongside.
        assertEquals("hello there", inject("hello world", selStart = 6, selEnd = 11, spoken = "there"))
    }

    @Test fun `a reversed ranged selection is normalised rather than crashing`() {
        // Some nodes report the anchor after the focus when the user drags right-to-left.
        assertEquals("hello there", inject("hello world", selStart = 11, selEnd = 6, spoken = "there"))
    }

    @Test fun `a genuine (0, 0) caret in an empty field is trusted`() {
        assertEquals("world", inject("", selStart = 0, selEnd = 0, spoken = "world"))
    }

    @Test fun `a stale index past the end of the text is clamped instead of throwing`() {
        // A node can report a selection against a string it is no longer showing; replaceRange
        // would throw IndexOutOfBoundsException uncaught and kill the accessibility service.
        assertEquals("hi world", inject("hi", selStart = 99, selEnd = 99, spoken = " world"))
    }

    @Test fun `a partially reported selection is treated as unreliable and appends`() {
        assertEquals("hello world", inject("hello", selStart = 0, selEnd = -1, spoken = " world"))
    }

    @Test fun `an overridden start never deletes existing text`() {
        // start is overridden to the end as unreliable; the span must collapse to a pure insertion
        // rather than deleting through to a selEnd derived from the same distrusted report.
        val span = resolveReplacementSpan(selStart = 0, selEnd = 0, currentTextLength = 5)
        assertEquals(span.start, span.endExclusive)
    }

    // --- composeFirstStreamingPartial: ranged selection (#300, live transcription) ---

    @Test fun `first partial over a select-all replaces the whole field instead of prepending`() {
        val write = composeFirstStreamingPartial("hello there friend", selStart = 0, selEnd = 18, displayText = "Replaced")
        assertEquals("Replaced", write.updatedText)
        assertEquals(
            StreamingSpan(insertionStart = 0, previousLength = 8, replacedText = "hello there friend"),
            write.span.copy(trace = null),
        )
        assertEquals("the overwritten selection is the prior state a dropped write falls back to", "hello there friend", write.span.trace?.priorText)
        assertEquals(18, write.span.trace?.priorLength)
    }

    @Test fun `first partial over a partial selection replaces only that range`() {
        val write = composeFirstStreamingPartial("hello there friend", selStart = 6, selEnd = 11, displayText = "Replaced")
        // Separator rule (#144) still applies: the char before the range is a space, so none is added.
        assertEquals("hello Replaced friend", write.updatedText)
        assertEquals(6, write.span.insertionStart)
        assertEquals("there", write.span.replacedText)
    }

    @Test fun `a reversed ranged selection replaces the same range`() {
        val write = composeFirstStreamingPartial("hello there friend", selStart = 11, selEnd = 6, displayText = "X")
        assertEquals("hello X friend", write.updatedText)
    }

    @Test fun `later partials replace only the tracked span and keep text around the selection`() {
        val first = composeFirstStreamingPartial("keep this drop me end", selStart = 10, selEnd = 17, displayText = "Hi")
        assertEquals("keep this Hi end", first.updatedText)
        val second = composeStreamingPartial(first.updatedText, first.span.insertionStart, first.span.previousLength, "Hi there")
        assertEquals("keep this Hi there end", second.updatedText)
        val closed = reconcileStreamingSpan(
            second.updatedText,
            first.span.copy(previousLength = second.trackedLength),
            "Hi there friend",
            isFinalInjectionTarget = true,
        )
        assertEquals("keep this Hi there friend end", closed)
    }

    @Test fun `closing the span after a select-all leaves only the final text`() {
        val first = composeFirstStreamingPartial("old draft", selStart = 0, selEnd = 9, displayText = "New")
        val closed = reconcileStreamingSpan(first.updatedText, first.span, "New final text.", isFinalInjectionTarget = true)
        assertEquals("New final text.", closed)
    }

    @Test fun `clearing a span that overwrote a selection restores the original text`() {
        val first = composeFirstStreamingPartial("old draft", selStart = 0, selEnd = 9, displayText = "New")
        val cleared = reconcileStreamingSpan(first.updatedText, first.span, "", isFinalInjectionTarget = false)
        assertEquals("old draft", cleared)
    }

    @Test fun `clearing after several partials still restores a mid-field selection exactly`() {
        val first = composeFirstStreamingPartial("one two three", selStart = 4, selEnd = 7, displayText = "A")
        val second = composeStreamingPartial(first.updatedText, first.span.insertionStart, first.span.previousLength, "A longer partial")
        val cleared = reconcileStreamingSpan(
            second.updatedText,
            first.span.copy(previousLength = second.trackedLength),
            "",
            isFinalInjectionTarget = false,
        )
        assertEquals("one two three", cleared)
    }

    @Test fun `a collapsed caret mid-field is a pure insertion with nothing to restore`() {
        val write = composeFirstStreamingPartial("hello world", selStart = 5, selEnd = 5, displayText = "there")
        assertEquals("hello there world", write.updatedText)
        assertEquals("", write.span.replacedText)
        val cleared = reconcileStreamingSpan(write.updatedText, write.span, "", isFinalInjectionTarget = false)
        assertEquals("hello world", cleared)
    }

    @Test fun `a caret at the end appends with a separator`() {
        val write = composeFirstStreamingPartial("hello", selStart = 5, selEnd = 5, displayText = "world")
        assertEquals("hello world", write.updatedText)
        assertEquals("", write.span.replacedText)
    }

    @Test fun `an unreported selection and a (0, 0) report against existing text both append at the end`() {
        assertEquals("hello world", composeFirstStreamingPartial("hello", -1, -1, "world").updatedText)
        val zero = composeFirstStreamingPartial("hello", 0, 0, "world")
        assertEquals("hello world", zero.updatedText)
        assertEquals("", zero.span.replacedText)
    }

    @Test fun `a stale selection past the end of the text is clamped instead of throwing`() {
        val write = composeFirstStreamingPartial("abc", selStart = 1, selEnd = 99, displayText = "X")
        assertEquals("aX", write.updatedText.replace(" ", ""))
        assertEquals("bc", write.span.replacedText)
    }

    // --- cloud-live interims honor the Live preview setting ---

    @Test
    fun `with live preview off a partial never goes to the field even without preview-before-insert`() {
        assertTrue(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = false, livePreviewEnabled = false))
    }

    @Test
    fun `with live preview on and preview-before-insert off the partial goes to the field`() {
        assertFalse(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = false, livePreviewEnabled = true))
    }

    @Test
    fun `preview-before-insert keeps priority with live preview on`() {
        assertTrue(shouldRouteStreamingPartialToBubble(previewBeforeInjectEnabled = true, livePreviewEnabled = true))
    }

    // --- span drift: a partial write the target dropped or reverted ---

    private val trace = StreamingWriteTrace(
        writtenText = "Alpha beta gamma delta.",
        priorText = "Alpha beta gamma delta. To you.",
        priorLength = 31,
    )

    @Test
    fun `tracked length is trusted when the field holds what was written`() {
        assertEquals(23, effectivePreviousLength("Alpha beta gamma delta.", 23, trace))
    }

    @Test
    fun `tracked length falls back to the prior length when the field holds the prior text`() {
        assertEquals(31, effectivePreviousLength("Alpha beta gamma delta. To you.", 23, trace))
    }

    @Test
    fun `tracked length is kept for an unrecognised field value or no trace`() {
        assertEquals(23, effectivePreviousLength("something the user typed", 23, trace))
        assertEquals(23, effectivePreviousLength("Alpha beta gamma delta. To you.", 23, null))
    }

    @Test
    fun `closing a drifted span replaces the whole leftover instead of leaving a duplicated tail`() {
        val span = StreamingSpan(insertionStart = 0, previousLength = 23, trace = trace)
        // Without the trace this was "Final. To you." -- the duplicated trailing fragment.
        assertEquals(
            "Final.",
            reconcileStreamingSpan("Alpha beta gamma delta. To you.", span, "Final.", isFinalInjectionTarget = true),
        )
        assertEquals(
            "",
            reconcileStreamingSpan("Alpha beta gamma delta. To you.", span, "", isFinalInjectionTarget = false),
        )
    }

    @Test
    fun `the first partial records the original field as the prior state`() {
        val write = composeFirstStreamingPartial("draft", 5, 5, "hello")
        assertEquals("draft hello", write.updatedText)
        assertEquals(
            StreamingWriteTrace(writtenText = "draft hello", priorText = "draft", priorLength = 0),
            write.span.trace,
        )
    }

    // --- #489: cleared editor (Send / manual clear) ---

    @Test
    fun `observeStreamingWriteTrace latches true once non-empty text is read`() {
        val emptyTrace = StreamingWriteTrace(writtenText = "Hello", priorText = "", priorLength = 0)
        assertEquals(emptyTrace, observeStreamingWriteTrace(emptyTrace, ""))
        val observed = observeStreamingWriteTrace(emptyTrace, "Hello")
        assertTrue(observed!!.observedLanded)
        assertTrue(observeStreamingWriteTrace(observed, "")!!.observedLanded)
        assertEquals(null, observeStreamingWriteTrace(null, "Hello"))
    }

    @Test
    fun `first write into empty field that never stuck is not treated as cleared`() {
        val first = composeFirstStreamingPartial("", 0, 0, "Hello")
        assertFalse(first.span.trace!!.observedLanded)
        assertFalse(isStreamingFieldCleared("", first.span.trace))
        assertTrue(decideTracedStreamingPartial("", 0, first.span.previousLength, first.span.trace, "Hello world") is StreamingPartialOutcome.Write)
        assertTrue(reconcileStreamingSpanOutcome("", first.span, "Hello world.", isFinalInjectionTarget = true) is StreamingReconciliation.Apply)
    }

    @Test
    fun `later partial detects cleared field after write was observed to land`() {
        val first = composeFirstStreamingPartial("", 0, 0, "Hello")
        val observed = observeStreamingWriteTrace(first.span.trace, "Hello")
        val decision = decideTracedStreamingPartial("", 0, first.span.previousLength, observed, "Hello world")
        assertEquals(StreamingPartialOutcome.FieldCleared, decision)
    }

    @Test
    fun `later partial preserves observedLanded across subsequent writes`() {
        val first = composeFirstStreamingPartial("", 0, 0, "Hello")
        val second = decideTracedStreamingPartial("Hello", 0, first.span.previousLength, first.span.trace, "Hello world")
            as StreamingPartialOutcome.Write
        assertTrue(second.write.trace.observedLanded)
        assertEquals(
            StreamingPartialOutcome.FieldCleared,
            decideTracedStreamingPartial("", 0, second.write.trackedLength, second.write.trace, "Hello world again"),
        )
    }

    @Test
    fun `field cleared after non-empty prior draft is detected even before a read-back`() {
        val first = composeFirstStreamingPartial("draft", 5, 5, "hello")
        assertEquals(
            StreamingPartialOutcome.FieldCleared,
            decideTracedStreamingPartial("", first.span.insertionStart, first.span.previousLength, first.span.trace, "hello world"),
        )
        assertEquals(
            StreamingReconciliation.FieldCleared,
            reconcileStreamingSpanOutcome("", first.span, "hello world.", isFinalInjectionTarget = true),
        )
    }

    @Test
    fun `hint, self-drawn placeholder, and newline count as empty via resolveRealText`() {
        val first = composeFirstStreamingPartial("", 0, 0, "Hello")
        val observedSpan = first.span.copy(trace = observeStreamingWriteTrace(first.span.trace, "Hello"))
        val hintText = resolveRealText("Message", true, 0, 0, isEditable = true, isFocused = true, viewIdResourceName = null)
        val selfDrawn = resolveRealText("Message", false, -1, -1, isEditable = true, isFocused = true, viewIdResourceName = null)
        val webViewNewline = resolveRealText("\n", false, 0, 0, isEditable = true, isFocused = true, viewIdResourceName = null)
        for (empty in listOf(hintText, selfDrawn, webViewNewline)) {
            assertEquals(StreamingReconciliation.FieldCleared, reconcileStreamingSpanOutcome(empty, observedSpan, "Hello.", true))
        }
    }

    @Test
    fun `finalization and revert both detect a cleared field without restoring replaced text`() {
        val first = composeFirstStreamingPartial("old selected", 0, 12, "new")
        assertEquals(
            StreamingReconciliation.FieldCleared,
            reconcileStreamingSpanOutcome("", first.span, "final", isFinalInjectionTarget = true),
        )
        assertEquals(
            StreamingReconciliation.FieldCleared,
            reconcileStreamingSpanOutcome("", first.span, "", isFinalInjectionTarget = false),
        )
        assertEquals(
            StreamingReconciliation.NoSession,
            reconcileStreamingSpanOutcome("", null, "final", isFinalInjectionTarget = true),
        )
    }

    @Test
    fun `ordinary mid-dictation edit and focus change with text still in old field are unchanged`() {
        val first = composeFirstStreamingPartial("", 0, 0, "Hello")
        val observedSpan = first.span.copy(trace = observeStreamingWriteTrace(first.span.trace, "Hello"))
        val edited = decideTracedStreamingPartial("Hel", 0, observedSpan.previousLength, observedSpan.trace, "Hello world")
        assertTrue(edited is StreamingPartialOutcome.Write)
        val revertOnFocusMove = reconcileStreamingSpanOutcome("Hello", observedSpan, "", isFinalInjectionTarget = false)
        assertEquals(StreamingReconciliation.Apply(InjectionWrite("", 0)), revertOnFocusMove)
    }

    @Test
    fun `recreated editor in same app after content was observed is cleared only for empty destination`() {
        val landed = StreamingWriteTrace(writtenText = "Hello", priorText = "", priorLength = 0, observedLanded = true)
        val nonEmptyPrior = StreamingWriteTrace(writtenText = "draft Hello", priorText = "draft", priorLength = 0)
        val unverifiedEmpty = StreamingWriteTrace(writtenText = "Hello", priorText = "", priorLength = 0, observedLanded = false)

        assertTrue(isRecreatedStreamingFieldCleared(landed, "com.chat", "com.chat", ""))
        assertTrue(isRecreatedStreamingFieldCleared(nonEmptyPrior, "com.chat", "com.chat", ""))
        assertFalse(isRecreatedStreamingFieldCleared(unverifiedEmpty, "com.chat", "com.chat", ""))
        assertFalse(isRecreatedStreamingFieldCleared(landed, "com.chat", "com.other", ""))
        assertFalse(isRecreatedStreamingFieldCleared(landed, "com.chat", "com.chat", "still here"))
        assertFalse(isRecreatedStreamingFieldCleared(landed, "com.chat", "com.chat", null))
        assertFalse(isRecreatedStreamingFieldCleared(landed, null, null, ""))
    }

    @Test
    fun `shouldPollStreamingClear only runs for active unpaused recording with live session`() {
        assertTrue(shouldPollStreamingClear(hasLiveSession = true, isRecording = true, isPaused = false))
        assertFalse(shouldPollStreamingClear(hasLiveSession = false, isRecording = true, isPaused = false))
        assertFalse(shouldPollStreamingClear(hasLiveSession = true, isRecording = false, isPaused = false))
        assertFalse(shouldPollStreamingClear(hasLiveSession = true, isRecording = true, isPaused = true))
    }

    @Test
    fun `classifyLostStreamingDestination distinguishes cleared, absent, and non-cleared destinations`() {
        val landed = StreamingWriteTrace(writtenText = "Hello", priorText = "", priorLength = 0, observedLanded = true)
        val unverified = StreamingWriteTrace(writtenText = "Hello", priorText = "", priorLength = 0, observedLanded = false)

        assertEquals(
            LostStreamingDestinationState.CLEARED,
            classifyLostStreamingDestination(landed, "com.chat", hasDestination = true, "com.chat", ""),
        )
        assertEquals(
            LostStreamingDestinationState.ABSENT,
            classifyLostStreamingDestination(landed, "com.chat", hasDestination = false, null, null),
        )
        assertEquals(
            LostStreamingDestinationState.NOT_CLEARED,
            classifyLostStreamingDestination(landed, "com.chat", hasDestination = true, "com.other", ""),
        )
        assertEquals(
            LostStreamingDestinationState.NOT_CLEARED,
            classifyLostStreamingDestination(landed, "com.chat", hasDestination = true, "com.chat", "still here"),
        )
        assertEquals(
            LostStreamingDestinationState.NOT_CLEARED,
            classifyLostStreamingDestination(unverified, "com.chat", hasDestination = false, null, null),
        )
    }

    @Test
    fun `shouldContinueLostNodePoll is bounded by maxAttempts and active unpaused recording`() {
        assertTrue(shouldContinueLostNodePoll(hasLostSession = true, attemptsSoFar = 0, maxAttempts = 6, isRecording = true, isPaused = false, consumed = false))
        assertTrue(shouldContinueLostNodePoll(hasLostSession = true, attemptsSoFar = 5, maxAttempts = 6, isRecording = true, isPaused = false, consumed = false))
        assertFalse(shouldContinueLostNodePoll(hasLostSession = true, attemptsSoFar = 6, maxAttempts = 6, isRecording = true, isPaused = false, consumed = false))
        assertFalse(shouldContinueLostNodePoll(hasLostSession = false, attemptsSoFar = 0, maxAttempts = 6, isRecording = true, isPaused = false, consumed = false))
        assertFalse(shouldContinueLostNodePoll(hasLostSession = true, attemptsSoFar = 0, maxAttempts = 6, isRecording = false, isPaused = false, consumed = false))
        assertFalse(shouldContinueLostNodePoll(hasLostSession = true, attemptsSoFar = 0, maxAttempts = 6, isRecording = true, isPaused = true, consumed = false))
        assertFalse(shouldContinueLostNodePoll(hasLostSession = true, attemptsSoFar = 0, maxAttempts = 6, isRecording = true, isPaused = false, consumed = true))
    }
}
