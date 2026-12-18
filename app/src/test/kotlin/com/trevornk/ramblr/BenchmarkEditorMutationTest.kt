package com.trevornk.ramblr

import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.TextAttribute
import android.widget.EditText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BenchmarkEditorMutationTest {
    @Test fun `both tagged writes retain mutation when confirmation never draws`() {
        for (route in DeliveryRoute.entries) {
            withWrite(route) { editor, field, timing, proof, write, rows ->
                assertTrue(write(proof.key))
                assertEquals("Synthetic transcript", field.text.toString())
                assertTrue(rows.isEmpty())

                OwnedDelivery.resolveTransport(timing, "DIRECT", DeliveryOutcome.UNKNOWN, proof)
                ShadowSystemClock.advanceBy(Duration.ofMillis(DELIVERY_PROOF_TIMEOUT_MS))
                timing.expire()
                val row = rows.single()
                assertEquals(DeliveryOutcome.TIMEOUT, row.outcome)
                assertEquals(17L, row.destinationChangedMs)
                assertNull(row.destinationPreDrawMs)
                editor.cancel(route)
            }
        }
    }

    @Test fun `same epoch pre draw before transport confirms both real field writes`() {
        for (route in DeliveryRoute.entries) {
            withWrite(route) { _, field, timing, proof, write, rows ->
                assertTrue(write(proof.key))
                ShadowSystemClock.advanceBy(Duration.ofMillis(9))
                field.viewTreeObserver.dispatchOnPreDraw()
                assertTrue(rows.isEmpty())
                ShadowSystemClock.advanceBy(Duration.ofMillis(8))
                OwnedDelivery.resolveTransport(timing, "DIRECT", DeliveryOutcome.UNKNOWN, proof)
                val row = rows.single()
                assertEquals(DeliveryOutcome.DELIVERED, row.outcome)
                assertEquals(17L, row.destinationChangedMs)
                assertEquals(26L, row.destinationPreDrawMs)
                assertEquals(34L, row.transportDoneMs)
            }
        }
    }

    @Test fun `stale nonce and deactivated focus cannot mutate the field`() {
        for (route in DeliveryRoute.entries) {
            withWrite(route) { _, field, timing, proof, write, rows ->
                val before = field.text.toString()
                assertFalse(write("stale"))
                field.clearFocus()
                assertFalse(write(proof.key))
                assertEquals(before, field.text.toString())
                OwnedDelivery.resolveTransport(timing, "DIRECT", DeliveryOutcome.UNKNOWN, proof)
                assertEquals(DeliveryOutcome.CANCELLED, rows.single().outcome)
                assertNull(rows.single().destinationChangedMs)
            }
        }
    }

    @Test fun `manual edit after the tagged write preserves the edit and invalidates draw proof`() {
        for (route in DeliveryRoute.entries) {
            withWrite(route) { _, field, timing, proof, write, rows ->
                assertTrue(write(proof.key))
                field.append(" manual edit")
                field.viewTreeObserver.dispatchOnPreDraw()
                OwnedDelivery.resolveTransport(timing, "DIRECT", DeliveryOutcome.UNKNOWN, proof)
                assertTrue(rows.isEmpty())
                ShadowSystemClock.advanceBy(Duration.ofMillis(DELIVERY_PROOF_TIMEOUT_MS))
                timing.expire()
                assertEquals("Synthetic transcript manual edit", field.text.toString())
                assertEquals(DeliveryOutcome.TIMEOUT, rows.single().outcome)
                assertEquals(17L, rows.single().destinationChangedMs)
                assertNull(rows.single().destinationPreDrawMs)
            }
        }
    }

    @Test fun `mutation clock is sampled before the editor write returns`() {
        for (route in DeliveryRoute.entries) {
            withWrite(route) { _, field, timing, proof, write, rows ->
                field.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        ShadowSystemClock.advanceBy(Duration.ofMillis(8))
                    }
                })
                assertTrue(write(proof.key))
                OwnedDelivery.resolveTransport(timing, "DIRECT", DeliveryOutcome.UNKNOWN, proof)
                field.viewTreeObserver.dispatchOnPreDraw()
                assertEquals(17L, rows.single().destinationChangedMs)
                assertEquals(25L, rows.single().transportDoneMs)
            }
        }
    }

    private fun withWrite(
        route: DeliveryRoute,
        block: (OwnedDeliveryEditor, EditText, PipelineMeasurement, OwnedDeliveryAttempt, (String) -> Boolean, List<PipelineStage>) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(BenchmarkEditorActivity::class.java).setup()
            .windowFocusChanged(true)
        try {
            val field = controller.get().findViewById<EditText>(android.R.id.edit)
            val editor = checkNotNull(OwnedDelivery.editor)
            val rows = mutableListOf<PipelineStage>()
            val timing = PipelineMeasurement(route, StopOrigin.USER, SystemClock.elapsedRealtime(), SystemClock::elapsedRealtime) {
                rows += it
            }
            val payload = "Synthetic transcript"
            field.selectAll()
            val proof = checkNotNull(editor.arm(checkNotNull(editor.activeEpoch()), route, payload, timing))
            val write: (String) -> Boolean = when (route) {
                DeliveryRoute.IME -> {
                    val input = checkNotNull(field.onCreateInputConnection(EditorInfo()))
                    val commit: (String) -> Boolean = { key ->
                        val attributes = TextAttribute.Builder()
                            .setExtras(android.os.PersistableBundle().apply { putString(OwnedDelivery.ATTEMPT_KEY, key) })
                            .build()
                        input.commitText(payload, 1, attributes)
                    }
                    commit
                }
                DeliveryRoute.OVERLAY -> { key ->
                    field.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putString(OwnedDelivery.ATTEMPT_KEY, key)
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, payload)
                    })
                }
            }
            timing.dispatch()
            ShadowSystemClock.advanceBy(Duration.ofMillis(17))
            block(editor, field, timing, proof, write, rows)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
