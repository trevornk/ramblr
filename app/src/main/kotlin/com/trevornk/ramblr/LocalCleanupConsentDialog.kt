package com.trevornk.ramblr

import android.app.AlertDialog
import android.content.Context

/** Pure message formatter for [showLocalCleanupConsentDialog], truthful when cloud fallback is on. */
internal fun localCleanupConsentMessage(
    hosts: String,
    allowCloudFallback: Boolean,
    actionQuestion: String,
): String {
    val lead = if (allowCloudFallback) {
        "Local transcription normally keeps audio on your phone (though cloud fallback is on if on-device fails), and cleanup sends"
    } else {
        "Local transcription keeps audio on your phone, but cleanup sends"
    }
    return "$lead the transcribed text to $hosts to fix grammar and punctuation. $actionQuestion"
}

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
    allowCloudFallback: Boolean = DictationModeToggle.allowCloudFallback(context),
): AlertDialog {
    val hosts = CleanupDestination.consentHostsSummary(chain)
    return AlertDialog.Builder(context)
        .setTitle("Cleanup sends text off-device")
        .setMessage(localCleanupConsentMessage(hosts, allowCloudFallback, actionQuestion))
        .setPositiveButton(positiveLabel) { _, _ -> onConfirm() }
        .setNegativeButton(negativeLabel) { _, _ -> onDecline() }
        .setOnCancelListener { onDecline() }
        .show()
}
