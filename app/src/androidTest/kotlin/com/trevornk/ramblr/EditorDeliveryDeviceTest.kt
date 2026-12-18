package com.trevornk.ramblr

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs in GithubDebug on a fresh, offline API 34+ AVD with the two Ramblr services enabled. */
@RunWith(AndroidJUnit4::class)
class EditorDeliveryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun imeDeliversSpokenPeriodAndRecordsOneHistoryEntry() =
        assertNormalSpokenDelivery(DeliveryRoute.IME)

    @Test fun overlayDeliversSpokenPeriodAndUndoesWithoutChangingHistory() =
        assertNormalSpokenDelivery(DeliveryRoute.OVERLAY)

    private fun assertNormalSpokenDelivery(route: DeliveryRoute) = withEditor(
        needsOverlay = route == DeliveryRoute.OVERLAY,
    ) { activity, editor ->
        configure(activity, editor, FILTER, EditorInfo.IME_ACTION_DONE, needsImePanel = route == DeliveryRoute.IME)
        awaitWriteReady(editor, route)

        val nonce = UUID.randomUUID().toString().replace("-", "")
        val raw = "review draft$nonce: insert punctuation period."
        val expected = "Review draft$nonce."
        val accepted = PostProcessor.Result(
            raw.replaceFirstChar { it.uppercaseChar() }, null,
            processing = CleanupProcessing(CleanupProcessingProfile.LOCAL_GENERIC_SIMPLE, CleanupStepGroup.LOCAL_LLM),
        )
        val formatted = SpokenFormattingDelivery.apply(
            raw, accepted, CleanupStyleIntent.NATURAL, "en", autoSelected = false, requestedTranslation = null,
        )
        assertEquals(SpokenFormatting.Result(expected, explicitTerminalPeriod = true), formatted)

        val prior = if (route == DeliveryRoute.OVERLAY) "  Zürich  draft $nonce — keep  " else ""
        val initial = EditorState(prior, 0, prior.length)
        val connection = if (route == DeliveryRoute.IME) awaitImeSelection(editor, prior, initial.start, initial.end) else {
            assertFalse("Use the direct-delivery overlay fixture", PreviewBeforeInjectToggle.isEnabled(context))
            onMain {
                editor.text.replace(0, editor.length(), prior)
                editor.setSelection(initial.start, initial.end)
            }
            awaitOverlayReady(editor, expectedState = initial)
            null
        }

        val history = DictationHistoryStore.forContext(context)
        val before = history.all()
        assertTrue(
            "The isolated AVD history must have room for this session",
            before.size < DictationHistoryStore.DEFAULT_MAX_ENTRIES,
        )
        val (owner, overlay) = onMain {
            assertEquals(initial, editor.state())
            val owner = checkNotNull(OwnedDelivery.bind())
            val service = if (route == DeliveryRoute.OVERLAY) checkNotNull(WhisperAccessibilityService.instance) else null
            val (runtime, listener) = if (service != null) {
                service.runtime to service.runtimeListener
            } else {
                assertTrue("IME connection changed before capture", imeConnection(editor) === connection)
                val ime = checkNotNull(RamblrImeService.debugInstance)
                checkNotNull(imeRuntime.get(ime) as? DictationRuntime) to checkNotNull(ime.panelControllerForTest()).listener
            }
            assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())

            // Enter at the real host's lifecycle callbacks and accepted post-ASR result.
            // No recorder, provider, session token or replay measurement is started.
            listener.onRecordingStartRequested()
            try {
                listener.onEnterTranscribingUi()
                if (service != null) {
                    val target = checkNotNull(service.dictationTarget)
                    val node = checkNotNull(target.node)
                    assertTrue("Overlay did not capture the exact native editor", target.nativeEditor && owner.matches(node))
                    assertEquals(initial, node.state())
                }
                val result = checkNotNull(formatted)
                runtime.deliverFinalText(
                    result.text, rawText = raw, paidFallbackGroup = null,
                    cleanupError = null, feedbackDurationMs = 2000,
                    explicitTerminalPeriod = result.explicitTerminalPeriod,
                )
            } finally {
                listener.onIdleUi()
                listener.onStreamingTeardown()
            }
            owner to service
        }

        await("$route did not deliver to the synthetic editor") { editor.text.toString() != prior }
        assertEquals("$route final widget text", expected, onMain { editor.text.toString() })
        val deadline = SystemClock.uptimeMillis() + 8_000
        var after = history.all()
        while (after == before && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(35)
            after = history.all()
        }
        assertEquals("$route history row count", before.size + 1, after.size)
        assertEquals(DictationHistoryEntry(after.first().timestamp, raw, expected), after.first())
        assertEquals("Prior history rows changed during delivery", before, after.drop(1))

        if (overlay != null) {
            // The shipped overlay long-press action. Invoke its handler directly on the live
            // service so the test needs neither a timed gesture nor a change to ring settings.
            onMain {
                assertTrue("Editor binding changed before overlay undo", owner.isCurrent())
                assertEquals(expected, editor.text.toString())
                undoOverlayInjection.invoke(overlay)
            }
            await("Overlay undo did not change the synthetic editor") { editor.text.toString() != expected }
            assertEquals("Overlay undo did not restore the prior text exactly", prior, onMain { editor.text.toString() })
            instrumentation.waitForIdleSync()
            assertEquals("Overlay undo changed history", after, history.all())
        }
    }

    @Test fun imePreservesExistingSelectionAndComposingBehavior() = withEditor(needsOverlay = false) { activity, editor ->
        configure(activity, editor, InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_DONE, needsImePanel = true)
        awaitWriteReady(editor, DeliveryRoute.IME)
        val selected = "α  β"
        onMain {
            // setText replaces the Editable and schedules an input restart. Edit the served buffer.
            editor.text.replace(0, editor.length(), selected)
            editor.setSelection(1, 3)
        }
        awaitImeSelection(editor, selected, 1, 3)
        assertTrue(replay(DeliveryRoute.IME))
        await("IME commit left the synthetic selection fixture unchanged") { editor.text.toString() != selected }
        assertEquals("α${PAYLOAD}β", onMain { editor.text.toString() })

        onMain {
            editor.text.replace(0, editor.length(), "compose")
            editor.setSelection(editor.length())
        }
        val connection = awaitImeSelection(editor, "compose", 7, 7)
        assertTrue("Served connection rejected the composing region", connection.setComposingRegion(0, 7))
        await("Served composing region did not reach the widget", { inputDiagnostics(editor) }) {
            BaseInputConnection.getComposingSpanStart(editor.text) == 0 &&
                BaseInputConnection.getComposingSpanEnd(editor.text) == 7
        }
        awaitImeSelection(editor, "compose", 7, 7)
        assertTrue(replay(DeliveryRoute.IME))
        await("IME commit left the synthetic composing fixture unchanged") { editor.text.toString() != "compose" }
        assertEquals(PAYLOAD, onMain { editor.text.toString() })
    }

    @Test fun overlayFinalMergePreservesLiveDraftAndSelectionWithStaleNode() = withEditor { activity, editor ->
        configure(activity, editor, FILTER, EditorInfo.IME_ACTION_DONE, hint = NATIVE_HINT)
        awaitOverlayReady(editor, empty = true)
        val live = EditorState("prefix remove suffix", 7, 13)
        val expected = EditorState("prefix $PAYLOAD suffix", 7 + PAYLOAD.length, 7 + PAYLOAD.length)
        val mutations = mutableListOf<String>()
        val observer = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                mutations += s.toString()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        }
        try {
            val cached = onMain {
                val service = checkNotNull(WhisperAccessibilityService.instance)
                val binding = checkNotNull(OwnedDelivery.bind())
                val epoch = overlayInputEpoch.getLong(service)
                check(epoch > 0)
                assertEquals(EditorState("", 0, 0), editor.state())
                val node = checkNotNull(service.readCaptureTarget()?.second)
                // finishInjection owns the candidate after handoff. Keep the exact handle obtained
                // before the edit so a second focus lookup cannot substitute a newer snapshot.
                var handedOff = false
                try {
                    assertTrue("Baseline node did not match the owned editor", binding.matches(node))
                    assertTrue("Baseline node was not showing its native hint", node.isShowingHintText)
                    assertEquals(NATIVE_HINT, node.text?.toString())
                    val baseline = node.state()
                    assertEquals("Baseline merge input", "", baseline.text)
                    assertTrue(baseline.start == baseline.end && baseline.start in -1..0)

                    editor.text.replace(0, editor.length(), live.text)
                    editor.setSelection(live.start, live.end)
                    assertEquals("Live widget before final delivery", live, editor.state())
                    assertTrue("Edit changed the owned binding", binding.matches(node))
                    assertEquals("Edit restarted overlay input", epoch, overlayInputEpoch.getLong(service))
                    val snapshot = node.state()
                    assertEquals("Retained node should still report its original merge inputs", baseline, snapshot)
                    assertTrue("Retained node unexpectedly stopped showing the hint", node.isShowingHintText)

                    val target = WhisperAccessibilityService.DictationTarget(context.packageName, node, inputEpoch = epoch)
                    val timing = OwnedDelivery.replay(context, DeliveryRoute.OVERLAY)
                    val finish = finishOverlayInjection
                    editor.addTextChangedListener(observer)
                    handedOff = true
                    finish.invoke(
                        service, listOf(node), PAYLOAD, null, null, null, 0L, null, 0L,
                        null, timing, binding, true, target,
                    )
                    assertTrue("Binding was lost during final delivery", binding.isCurrent())
                    snapshot
                } finally {
                    if (!handedOff) node.recycle()
                }
            }
            instrumentation.waitForIdleSync()
            val (actual, writes) = onMain { editor.state() to mutations.toList() }
            assertTrue("Probe inconclusive: no widget write. Node=$cached, before=$live, after=$actual", writes.isNotEmpty())
            assertEquals("Final overlay merge. Node=$cached, before=$live, widget mutations=$writes", expected, actual)
        } finally {
            onMain { editor.removeTextChangedListener(observer) }
        }
    }

    @Test fun richAndProtectedEditorsUseTheirExistingDeliveryRules() = withEditor { activity, editor ->
        val filter = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
        onMain { editor.setOnReceiveContentListener(arrayOf("image/png")) { _, payload -> payload } }
        configure(activity, editor, filter, EditorInfo.IME_ACTION_SEARCH, hint = NATIVE_HINT, needsImePanel = true)
        for (route in DeliveryRoute.entries) {
            await("$route did not observe the rich editor MIME type", { inputDiagnostics(editor) }) {
                val info = when (route) {
                    DeliveryRoute.IME -> RamblrImeService.debugInstance?.currentInputEditorInfo
                    DeliveryRoute.OVERLAY -> WhisperAccessibilityService.instance?.inputMethod?.currentInputEditorInfo
                }
                editor.matches(info) && info?.contentMimeTypes?.contains("image/png") == true &&
                    (route != DeliveryRoute.IME || imeConnection(editor) != null)
            }
            assertWrite(editor, route)
        }

        onMain { editor.setOnReceiveContentListener(null, null) }
        configure(
            activity, editor, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_SEARCH, hint = NATIVE_HINT,
        )
        for (route in DeliveryRoute.entries) {
            when (route) {
                DeliveryRoute.IME -> await("IME did not bind the protected editor", { inputDiagnostics(editor) }) {
                    protectedImeReady(editor)
                }
                DeliveryRoute.OVERLAY -> awaitOverlayReady(editor, password = true)
            }
            assertFalse("$route accepted replay into the protected editor", replay(route))
            instrumentation.waitForIdleSync()
            assertEquals("$route changed the protected editor", EditorState("", 0, 0), onMain { editor.state() })
        }
    }

    @Test fun sameAppFocusSwitchCannotRetargetEitherOwnedWrite() {
        for (route in DeliveryRoute.entries) withEditor(needsOverlay = route == DeliveryRoute.OVERLAY) { activity, editor ->
            configure(
                activity, editor, FILTER, EditorInfo.IME_ACTION_SEARCH, hint = NATIVE_HINT,
                needsImePanel = route == DeliveryRoute.IME,
            )
            awaitWriteReady(editor, route)
            val original = onMain { checkNotNull(OwnedDelivery.bind()) }
            val second = onMain {
                EditText(activity).apply {
                    inputType = editor.inputType
                    imeOptions = editor.imeOptions
                    activity.addContentView(this, android.view.ViewGroup.LayoutParams(240, 120))
                    requestFocus()
                    setSelection(0)
                }
            }
            await("Synthetic second editor did not take focus for $route") { second.hasFocus() && !original.isCurrent() }
            val before = onMain { listOf(editor.state(), second.state()) }
            assertFalse("$route accepted replay after the focus switch", replay(route, binding = original))
            instrumentation.waitForIdleSync()
            assertEquals("$route changed either editor", before, onMain { listOf(editor.state(), second.state()) })
        }
    }

    private fun assertWrite(editor: EditText, route: DeliveryRoute) {
        onMain {
            editor.text.clear()
            editor.setSelection(0)
        }
        instrumentation.waitForIdleSync()
        awaitWriteReady(editor, route)
        assertTrue("Replay rejected for $route", replay(route))
        await("$route did not write to the synthetic editor") { editor.text.isNotEmpty() }
        assertEquals("$route wrote unexpected text", PAYLOAD, onMain { editor.text.toString() })
    }

    private fun replay(route: DeliveryRoute, binding: OwnedEditorBinding? = null): Boolean = onMain {
        val owner = binding ?: checkNotNull(OwnedDelivery.bind())
        val timing = OwnedDelivery.replay(context, route)
        when (route) {
            DeliveryRoute.IME -> RamblrImeService.debugInstance?.replayOwnedDelivery(owner, PAYLOAD, timing) == true
            DeliveryRoute.OVERLAY -> WhisperAccessibilityService.instance?.replayOwnedDelivery(owner, PAYLOAD, timing) == true
        }
    }

    private fun configure(
        activity: Activity,
        editor: EditText,
        type: Int,
        options: Int,
        hint: String? = null,
        needsImePanel: Boolean = false,
    ) {
        onMain {
            editor.inputType = type
            editor.imeOptions = options
            editor.hint = hint
            editor.setText("")
            editor.setSelection(0)
            editor.requestFocus()
            val imm = activity.getSystemService(InputMethodManager::class.java)
            imm.restartInput(editor)
            if (!needsImePanel) editor.windowInsetsController?.show(WindowInsets.Type.ime())
        }
        if (!needsImePanel) return

        // The debug activity starts with stateAlwaysHidden. Match the shell replay's explicit
        // touch after launch and configuration, before installing the selection/composing state.
        instrumentation.waitForIdleSync()
        val (x, y) = onMain {
            val visible = Rect()
            check(editor.hasWindowFocus() && editor.hasFocus() && editor.getLocalVisibleRect(visible))
            val origin = IntArray(2).also(editor::getLocationOnScreen)
            (origin[0] + visible.exactCenterX()) to (origin[1] + visible.exactCenterY())
        }
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun withEditor(needsOverlay: Boolean = true, block: (Activity, EditText) -> Unit) {
        if (needsOverlay) {
            // The runner enables accessibility after test start. Let the service receive the
            // editor's initial input binding by waiting for its input method before launch.
            await("Overlay accessibility input method was not ready before editor launch") {
                val service = WhisperAccessibilityService.instance ?: return@await false
                val flags = service.serviceInfo?.flags ?: return@await false
                flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0 && service.inputMethod != null
            }
        }
        val activity = instrumentation.startActivitySync(
            Intent().setClassName(context, "${context.packageName}.BenchmarkEditorActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            val editor = activity.findViewById<EditText>(android.R.id.edit)
            await { editor.hasWindowFocus() && editor.hasFocus() }
            block(activity, editor)
        } finally {
            onMain { activity.finish() }
        }
    }

    private fun imeConnection(editor: EditText): InputConnection? {
        val ime = RamblrImeService.debugInstance ?: return null
        val info = ime.currentInputEditorInfo ?: return null
        return ime.currentInputConnection.takeIf {
            ime.isInputViewShown && editor.matches(info) && OwnedDelivery.bind()?.matches(info.identity()) == true
        }
    }

    private fun awaitImeSelection(editor: EditText, expectedText: String, start: Int, end: Int): InputConnection {
        await("IME panel or input identity did not match the synthetic editor", { inputDiagnostics(editor) }) {
            imeConnection(editor) != null
        }
        // Query from the instrumentation thread so the same-process widget's main looper can
        // service the input request, including on an emulator with a binder-backed connection.
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline) {
            val connection = onMain { imeConnection(editor) }
            val actual = connection?.getExtractedText(ExtractedTextRequest(), 0)
            if (connection != null && actual?.startOffset == 0 && actual.selectionStart == start &&
                actual.selectionEnd == end && actual.text?.toString() == expectedText &&
                onMain { imeConnection(editor) === connection && editor.state() == EditorState(expectedText, start, end) }
            ) return connection
            SystemClock.sleep(35)
        }
        throw AssertionError("Live IME connection did not report the synthetic text and selection. " +
            onMain { inputDiagnostics(editor) })
    }

    private fun inputDiagnostics(editor: EditText): String {
        val ime = RamblrImeService.debugInstance
        val info = ime?.currentInputEditorInfo
        val imm = context.getSystemService(InputMethodManager::class.java)
        val selectedIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return "selectedIme=$selectedIme, imeInstance=${ime != null}, panelShown=${ime?.isInputViewShown}, " +
            "imeInsetsVisible=${editor.rootWindowInsets?.isVisible(WindowInsets.Type.ime())}, " +
            "widgetServed=${imm.isActive(editor)}, imeConnection=${ime?.currentInputConnection != null}, " +
            "imeEditor=${info?.let { "${it.packageName}/${it.fieldId}/${it.inputType}/${it.imeOptions}" }}, " +
            "imeEditorMatches=${editor.matches(info)}, " +
            "imeOwnerMatches=${info?.let { OwnedDelivery.bind()?.matches(it.identity()) }}, " +
            "widgetMime=${editor.receiveContentMimeTypes?.toList()}, imeMime=${info?.contentMimeTypes?.toList()}, " +
            "overlayMime=${WhisperAccessibilityService.instance?.inputMethod?.currentInputEditorInfo?.contentMimeTypes?.toList()}. " +
            overlayInputDiagnostics(editor)
    }

    private fun protectedImeReady(editor: EditText): Boolean {
        val ime = RamblrImeService.debugInstance ?: return false
        val info = ime.currentInputEditorInfo ?: return false
        val binding = OwnedDelivery.bind() ?: return false
        if (!editor.matches(info) || !binding.matches(info.identity())) return false
        if (!ime.isInputViewShown) return true
        val secureLabel = ime.getString(R.string.ime_status_secure_field)
        val controls = ArrayList<View>()
        ime.window?.window?.decorView?.findViewsWithText(controls, secureLabel, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        return controls.any { it.isShown && !it.isEnabled && it.contentDescription == secureLabel }
    }

    private fun awaitWriteReady(editor: EditText, route: DeliveryRoute) {
        when (route) {
            DeliveryRoute.IME -> awaitImeSelection(editor, "", 0, 0)
            DeliveryRoute.OVERLAY -> awaitOverlayReady(editor, empty = true)
        }
    }

    private fun awaitOverlayReady(
        editor: EditText,
        password: Boolean = false,
        empty: Boolean = false,
        expectedState: EditorState? = null,
    ) {
        await(
            "Overlay input session did not match the synthetic editor",
            timeoutDetails = { overlayInputDiagnostics(editor) },
        ) {
            val method = WhisperAccessibilityService.instance?.inputMethod ?: return@await false
            method.currentInputStarted && method.currentInputConnection != null && editor.matches(method.currentInputEditorInfo)
        }
        await("Overlay did not expose the owned native node (password=$password, empty=$empty)") {
            val binding = OwnedDelivery.bind() ?: return@await false
            val node = WhisperAccessibilityService.instance?.readCaptureTarget()?.second ?: return@await false
            try {
                binding.matches(node) && node.inputType == editor.inputType && node.isPassword == password &&
                    (!empty || node.showsEmptyBuffer(editor)) &&
                    (expectedState == null || (node.state() == expectedState && editor.state() == expectedState))
            } finally {
                node.recycle()
            }
        }
    }

    private fun overlayInputDiagnostics(editor: EditText): String {
        val service = WhisperAccessibilityService.instance
        val flags = service?.serviceInfo?.flags
        val method = service?.inputMethod
        val info = method?.currentInputEditorInfo
        val expected = "packageName=${context.packageName}, fieldId=${editor.id}, " +
            "inputType=0x${editor.inputType.toString(16)}, imeOptions=0x${editor.imeOptions.toUInt().toString(16)}"
        val actual = info?.let {
            "packageName=${it.packageName}, fieldId=${it.fieldId}, " +
                "inputType=0x${it.inputType.toString(16)}, imeOptions=0x${it.imeOptions.toUInt().toString(16)}"
        }
        return "serviceInstance=${service?.javaClass?.name}, " +
            "inputMethodEditorFlag=${flags?.let { it and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0 }}, " +
            "inputMethodPresent=${method != null}, currentInputStarted=${method?.currentInputStarted}, " +
            "currentInputConnectionPresent=${method?.let { it.currentInputConnection != null }}, " +
            "editorFocused=${editor.hasFocus()}, editorWindowFocused=${editor.hasWindowFocus()}, " +
            "expectedEditorInfo=[$expected], actualEditorInfo=${actual?.let { "[$it]" }}, " +
            "imeOptionsMask=0x${IME_OPTIONS_MASK.toString(16)}, editorInfoMatches=${editor.matches(info)}"
    }

    private fun AccessibilityNodeInfo.showsEmptyBuffer(editor: EditText): Boolean {
        val hint = editor.hint?.toString()
        val emptyText = if (hint == null) !isShowingHintText && text.isNullOrEmpty()
        else isShowingHintText && text?.toString() == hint
        return editor.state() == EditorState("", 0, 0) &&
            textSelectionStart == textSelectionEnd && textSelectionStart in -1..0 && emptyText
    }

    private fun EditText.matches(info: EditorInfo?): Boolean =
        info != null && info.packageName == context.packageName && info.fieldId == id && info.inputType == inputType &&
            (info.imeOptions and IME_OPTIONS_MASK) == (imeOptions and IME_OPTIONS_MASK)

    private fun EditorInfo.identity() = ImeEditorIdentity(packageName, fieldId, inputType, imeOptions, privateImeOptions)

    private data class EditorState(val text: String, val start: Int, val end: Int)

    private fun EditText.state() = EditorState(text.toString(), selectionStart, selectionEnd)

    private fun AccessibilityNodeInfo.state(): EditorState = AccessibilityTextDestination(this).let {
        EditorState(it.readText(), it.selectionStart(), it.selectionEnd())
    }

    private fun await(
        message: String = "Timed out waiting for the synthetic editor",
        timeoutDetails: (() -> String)? = null,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMain(condition)) return
            SystemClock.sleep(35)
        }
        onMain {
            if (!condition()) throw AssertionError(timeoutDetails?.let { "$message. ${it()}" } ?: message)
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return checkNotNull(value).getOrThrow()
    }

    private companion object {
        val imeRuntime by lazy {
            RamblrImeService::class.java.getDeclaredField("runtime").apply { isAccessible = true }
        }
        val undoOverlayInjection by lazy {
            WhisperAccessibilityService::class.java.getDeclaredMethod("undoLastInjection").apply { isAccessible = true }
        }
        val finishOverlayInjection by lazy {
            WhisperAccessibilityService::class.java.declaredMethods.single { it.name == "finishInjection" }
                .apply { isAccessible = true }
        }
        val overlayInputEpoch by lazy {
            WhisperAccessibilityService::class.java.getDeclaredField("inputEpoch").apply { isAccessible = true }
        }
        const val FILTER = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
        const val IME_OPTIONS_MASK = EditorInfo.IME_MASK_ACTION or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        const val NATIVE_HINT = "Type here"
        const val PAYLOAD = "Where  is central Zürich. — authored.example."
    }
}
