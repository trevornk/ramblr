package com.trevornk.ramblr

import android.app.AlertDialog
import android.content.Context

/**
 * Shared one-time consent dialog shown before combining on-device transcription with cloud
 * cleanup (#23). Uses [CleanupDestination.consentHostsSummary] so every failover cloud host is
 * named instead of only the first.
 */
internal fun showLocalCleanupConsentDialog(
    context: Context,
    chain: ProviderChain,
    actionQuestion: String,
    positiveLabel: String,
    negativeLabel: String,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
): AlertDialog {
    val hosts = CleanupDestination.consentHostsSummary(chain)
    return AlertDialog.Builder(context)
        .setTitle("Cleanup sends text off-device")
        .setMessage(
            "Local transcription keeps audio on your phone, but cleanup sends the " +
                "transcribed text to $hosts to fix grammar and punctuation. $actionQuestion"
        )
        .setPositiveButton(positiveLabel) { _, _ -> onConfirm() }
        .setNegativeButton(negativeLabel) { _, _ -> onDecline() }
        .setOnCancelListener { onDecline() }
        .show()
}
