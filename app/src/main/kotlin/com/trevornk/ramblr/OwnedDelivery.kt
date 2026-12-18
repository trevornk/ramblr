package com.trevornk.ramblr

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** The registry has a producer only in the debug source set. All calls are on main. */
internal object OwnedDelivery {
    const val ATTEMPT_KEY = "com.trevornk.ramblr.OWNED_WRITE"
    const val EDITOR_KEY = "com.trevornk.ramblr.OWNED_EDITOR"
    var editor: OwnedDeliveryEditor? = null

    fun bind(): OwnedEditorBinding? {
        val current = editor ?: return null
        return current.activeEpoch()?.let { OwnedEditorBinding(current, it) }
    }

    fun cancel(route: DeliveryRoute) { editor?.cancel(route) }

    fun replay(context: Context, route: DeliveryRoute): PipelineMeasurement {
        val id = "replay-${java.util.UUID.randomUUID()}"
        return PipelineMeasurement(route, StopOrigin.DEBUG_REPLAY, SystemClock.elapsedRealtime(), SystemClock::elapsedRealtime) {
            BenchmarkLogger.log(context, id, pipeline = it)
        }
    }

    fun resolveTransport(
        timing: PipelineMeasurement?,
        method: String?,
        outcome: DeliveryOutcome,
        proof: OwnedDeliveryAttempt? = null,
        legacyTotal: Boolean = false,
    ) {
        if (outcome == DeliveryOutcome.UNKNOWN && proof != null) {
            timing?.transport(method, outcome, proof, legacyTotal)
            proof.accepted()
        } else {
            proof?.discard()
            timing?.transport(method, outcome, legacyTotal = legacyTotal)
        }
    }
}

internal interface OwnedDeliveryEditor {
    val packageName: String
    val fieldId: Int
    val qualifiedFieldId: String
    val editorKey: String
    fun activeEpoch(): Long?
    fun cancel(route: DeliveryRoute)
    fun arm(epoch: Long, route: DeliveryRoute, payload: String, timing: PipelineMeasurement): OwnedDeliveryAttempt?
}

internal interface OwnedDeliveryAttempt {
    val key: String
    fun accepted()
    fun discard()
}

internal class OwnedEditorBinding(private val editor: OwnedDeliveryEditor, private val epoch: Long) {
    fun isCurrent(): Boolean = OwnedDelivery.editor === editor && editor.activeEpoch() == epoch

    fun matches(identity: ImeEditorIdentity): Boolean =
        isCurrent() && identity.packageName == editor.packageName && identity.fieldId == editor.fieldId &&
            identity.privateImeOptions == editor.editorKey

    fun matches(node: AccessibilityNodeInfo): Boolean =
        isCurrent() && node.packageName == editor.packageName && node.viewIdResourceName == editor.qualifiedFieldId &&
            node.isFocused && node.extras.getString(OwnedDelivery.EDITOR_KEY) == editor.editorKey

    fun arm(route: DeliveryRoute, payload: String, timing: PipelineMeasurement?): OwnedDeliveryAttempt? =
        if (timing != null && isCurrent()) editor.arm(epoch, route, payload, timing) else null
}
