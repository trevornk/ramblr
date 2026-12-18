package com.trevornk.ramblr

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.TextAttribute
import android.widget.EditText
import java.util.UUID

/** The shell can open this editor and replay one of two fixed local fixtures. */
class BenchmarkEditorActivity : Activity() {
    private lateinit var field: BenchmarkField

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        field = BenchmarkField(this)
        setContentView(field)
        field.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        OwnedDelivery.editor = field
    }

    override fun onPause() {
        if (OwnedDelivery.editor === field) OwnedDelivery.editor = null
        field.invalidateEpoch()
        super.onPause()
    }
}

private class BenchmarkField(activity: Activity) : EditText(activity), OwnedDeliveryEditor {
    private val main = Handler(Looper.getMainLooper())
    private var epoch = 0L
    private var pending: Attempt? = null
    private var acknowledgeOnly = false

    override val packageName = activity.packageName
    override val fieldId = android.R.id.edit
    override val qualifiedFieldId: String = resources.getResourceName(fieldId)
    override val editorKey = UUID.randomUUID().toString()

    init {
        id = fieldId
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        contentDescription = "Ramblr benchmark editor"
        isSaveEnabled = false
        setText("Ramblr proof Z")
        setSelection(length())
    }

    override fun cancel(route: DeliveryRoute) {
        pending?.takeIf { it.route == route }?.cancel()
    }

    override fun activeEpoch(): Long? =
        epoch.takeIf { isAttachedToWindow && isFocused && hasWindowFocus() && isShown }

    fun invalidateEpoch() {
        epoch++
        pending?.cancel()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) invalidateEpoch()
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        if (!focused) invalidateEpoch()
    }

    override fun onDetachedFromWindow() {
        invalidateEpoch()
        super.onDetachedFromWindow()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.extras.putString(OwnedDelivery.EDITOR_KEY, editorKey)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs) ?: return null
        outAttrs.privateImeOptions = editorKey
        if (android.os.Build.VERSION.SDK_INT < 33) return connection
        return object : InputConnectionWrapper(connection, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
                val key = textAttribute?.extras?.getString(OwnedDelivery.ATTEMPT_KEY)
                    ?: return super.commitText(text, newCursorPosition, textAttribute)
                val attempt = claim(key, DeliveryRoute.IME, text.toString()) ?: return false
                val editable = this@BenchmarkField.text
                val composingStart = BaseInputConnection.getComposingSpanStart(editable)
                val composingEnd = BaseInputConnection.getComposingSpanEnd(editable)
                val start = if (composingStart >= 0 && composingEnd >= 0) composingStart else selectionStart
                val end = if (composingStart >= 0 && composingEnd >= 0) composingEnd else selectionEnd
                val before = editable.toString()
                val left = minOf(start, end)
                val right = maxOf(start, end)
                val expected = if (left >= 0 && right <= before.length) {
                    before.replaceRange(left, right, text)
                } else null
                return observeWrite(attempt, before, expected) { super.commitText(text, newCursorPosition, textAttribute) }
            }
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val key = arguments?.getString(OwnedDelivery.ATTEMPT_KEY)
        if (action != AccessibilityNodeInfo.ACTION_SET_TEXT || key == null) {
            return super.performAccessibilityAction(action, arguments)
        }
        val replacement = arguments.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
            ?.toString() ?: return false
        val attempt = claim(key, DeliveryRoute.OVERLAY, replacement) ?: return false
        return observeWrite(attempt, text.toString(), replacement) { super.performAccessibilityAction(action, arguments) }
    }

    private fun claim(key: String, route: DeliveryRoute, payload: String): Attempt? =
        pending?.takeIf { it.claim(key, route, payload) }

    private inline fun observeWrite(attempt: Attempt, before: String, expected: String?, write: () -> Boolean): Boolean {
        if (attempt.ackOnly) return true
        if (expected == null || before == expected) return write()
        var mutationAt: Long? = null
        val mutationObserver = object : TextWatcher {
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (expected.contentEquals(s)) mutationAt = SystemClock.elapsedRealtime()
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: Editable?) = Unit
        }
        addTextChangedListener(mutationObserver)
        val accepted = try {
            write()
        } finally {
            removeTextChangedListener(mutationObserver)
        }
        if (accepted) mutationAt?.let { attempt.observe(before, expected, text.toString(), it) }
        return accepted
    }

    override fun arm(epoch: Long, route: DeliveryRoute, payload: String, timing: PipelineMeasurement): OwnedDeliveryAttempt? {
        if (activeEpoch() != epoch || (route == DeliveryRoute.IME && android.os.Build.VERSION.SDK_INT < 33)) return null
        pending?.cancel()
        return Attempt(epoch, route, payload, timing, acknowledgeOnly).also {
            pending = it
            main.postDelayed(it.deadline, DELIVERY_PROOF_TIMEOUT_MS)
        }
    }

    fun replay(route: DeliveryRoute, ackOnly: Boolean) {
        val binding = OwnedDelivery.bind() ?: return
        if (pending != null || OwnedDelivery.editor !== this) return
        val fixture = if (text.toString() == "Ramblr proof A") "Ramblr proof B" else "Ramblr proof A"
        val timing = OwnedDelivery.replay(context, route)
        setSelection(0, length())
        acknowledgeOnly = ackOnly
        try {
            val dispatched = when (route) {
                DeliveryRoute.IME -> RamblrImeService.debugInstance?.replayOwnedDelivery(binding, fixture, timing)
                DeliveryRoute.OVERLAY -> WhisperAccessibilityService.instance?.replayOwnedDelivery(binding, fixture, timing)
            }
            if (dispatched != true) timing.settle(DeliveryOutcome.CANCELLED)
        } finally {
            acknowledgeOnly = false
        }
    }

    private inner class Attempt(
        private val boundEpoch: Long,
        val route: DeliveryRoute,
        private var payload: String?,
        private val timing: PipelineMeasurement,
        val ackOnly: Boolean,
    ) : OwnedDeliveryAttempt, ViewTreeObserver.OnPreDrawListener, TextWatcher {
        override val key = UUID.randomUUID().toString()
        private val check = OwnedWriteCheck(key, boundEpoch)
        private var observer: ViewTreeObserver? = null
        private var watching = false
        private var accepted = false
        private var lost = false
        private var ready: Pair<Long, Long>? = null
        val deadline = object : Runnable {
            override fun run() {
                val remaining = timing.expire()
                if (remaining != null) main.postDelayed(this, remaining)
                else discard()
            }
        }

        fun claim(key: String, route: DeliveryRoute, payload: String): Boolean {
            if (activeEpoch() != boundEpoch || this.key != key || this.route != route || this.payload != payload) return false
            this.payload = null
            return true
        }

        fun observe(before: String, expected: String, after: String, at: Long) {
            if (pending !== this || activeEpoch() != boundEpoch) return
            if (check.mutated(key, boundEpoch, before, expected, after, at)) {
                timing.destinationMutated(at)
                observer = viewTreeObserver.also { it.addOnPreDrawListener(this) }
                addTextChangedListener(this)
                watching = true
                invalidate()
            }
        }

        override fun onPreDraw(): Boolean {
            stopObserving()
            ready = activeEpoch()?.let { check.preDraw(it, text.toString(), SystemClock.elapsedRealtime()) }
            if (ready != null && accepted) confirm()
            return true
        }

        override fun afterTextChanged(s: Editable?) {
            // Any other edit before pre-draw breaks the one-shot proof, even if later reverted.
            stopObserving()
            check.clear()
        }

        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

        override fun accepted() {
            if (lost) {
                timing.settle(DeliveryOutcome.CANCELLED)
                return
            }
            accepted = true
            main.removeCallbacks(deadline)
            main.postDelayed(deadline, DELIVERY_PROOF_TIMEOUT_MS)
            if (ready != null) confirm()
        }

        private fun confirm() {
            val (changed, draw) = ready ?: return
            if (activeEpoch() == boundEpoch) timing.visible(this, changed, draw)
            else timing.settle(DeliveryOutcome.CANCELLED)
            discard()
        }

        fun cancel() {
            lost = true
            if (accepted) timing.settle(DeliveryOutcome.CANCELLED)
            discard()
        }

        private fun stopObserving() {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
            if (watching) removeTextChangedListener(this)
            watching = false
        }

        override fun discard() {
            main.removeCallbacks(deadline)
            stopObserving()
            check.clear()
            ready = null
            payload = null
            if (pending === this) pending = null
        }
    }
}

internal fun replayBenchmarkEditor(route: DeliveryRoute, ackOnly: Boolean) {
    (OwnedDelivery.editor as? BenchmarkField)?.replay(route, ackOnly)
}
