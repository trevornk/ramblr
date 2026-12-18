package com.trevornk.ramblr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Debug-only test seam for on-device verification of insertion behaviour without speaking.
 * Lives in app/src/debug (see the manifest overlay), so it is compiled into debug builds only and
 * never reaches a release APK. The receiver requires `android.permission.DUMP`, which only the
 * shell (adb) and system hold, so no installed app can drive it -- debug builds are daily-driven,
 * and an open receiver would let any app type into the focused field or log on-screen text.
 *
 * Deliver a canned transcript through the same path a finished dictation takes
 * ([DictationRuntime.deliverFinalText]):
 *
 *     adb shell am broadcast -n com.trevornk.ramblr/.DebugDeliverReceiver \
 *         -a com.trevornk.ramblr.DEBUG_DELIVER --es text "hello world"
 *
 * Feed a streaming (live-preview) partial through the real [WhisperAccessibilityService]
 * partial-injection path without a live recording, then finish with DEBUG_DELIVER (the real final
 * path) or abandon with DEBUG_PARTIAL_CANCEL (the real teardown path, no final text):
 *
 *     adb shell am broadcast -n com.trevornk.ramblr/.DebugDeliverReceiver \
 *         -a com.trevornk.ramblr.DEBUG_PARTIAL --es text "hello wor"
 *     adb shell am broadcast -n com.trevornk.ramblr/.DebugDeliverReceiver \
 *         -a com.trevornk.ramblr.DEBUG_PARTIAL_CANCEL
 *
 * Feed a Cloud Live (Gemini) interim through the live-preview field path exactly as the service's
 * `onCloudLiveInterim` does (display as received, no smartCapitalize). `--ez normalize true` first runs
 * it through the same [CloudInterimNormalizer] DictationRuntime applies per attempt; `--ez reset true`
 * starts a fresh attempt's normalizer:
 *
 *     adb shell am broadcast -n com.trevornk.ramblr/.DebugDeliverReceiver \
 *         -a com.trevornk.ramblr.DEBUG_CLOUD_INTERIM --es text "send areport to" --ez normalize true
 *
 * Log the editable nodes of the active window (class, focus, selection, hint flags, text length,
 * first 40 chars of text -- up to 4000 with `--ez full true`) under tag PhoneWhisper:
 *
 *     adb shell am broadcast -n com.trevornk.ramblr/.DebugDeliverReceiver -a com.trevornk.ramblr.DEBUG_DUMP
 */
class DebugDeliverReceiver : BroadcastReceiver() {
    private companion object {
        var cloudNormalizer = CloudInterimNormalizer()
        var dumpFull = false
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.trevornk.ramblr.DEBUG_BENCHMARK") {
            val route = when (intent.getStringExtra("route")) {
                "IME" -> DeliveryRoute.IME
                "OVERLAY" -> DeliveryRoute.OVERLAY
                else -> return
            }
            val ackOnly = when (intent.getStringExtra("scenario")) {
                null, "WRITE" -> false
                "ACK_ONLY" -> true
                else -> return
            }
            replayBenchmarkEditor(route, ackOnly)
            return
        }
        val service = WhisperAccessibilityService.instance
        if (service == null) {
            Log.w("PhoneWhisper", "DebugDeliverReceiver: accessibility service not running")
            return
        }
        when (intent.action) {
            "com.trevornk.ramblr.DEBUG_DELIVER" -> {
                val text = intent.getStringExtra("text") ?: return
                service.runtime.deliverFinalText(
                    text,
                    rawText = null,
                    paidFallbackGroup = null,
                    cleanupError = null,
                    feedbackDurationMs = 2000,
                )
            }
            "com.trevornk.ramblr.DEBUG_PARTIAL" -> {
                val text = intent.getStringExtra("text") ?: return
                service.maybeInjectPartial(text, requireRecording = false)
            }
            "com.trevornk.ramblr.DEBUG_CLOUD_INTERIM" -> {
                if (intent.getBooleanExtra("reset", false)) cloudNormalizer = CloudInterimNormalizer()
                val text = intent.getStringExtra("text") ?: return
                val shown = if (intent.getBooleanExtra("normalize", false)) cloudNormalizer.normalize(text) else text
                service.maybeInjectPartial(shown, requireRecording = false, alreadyCased = true)
            }
            // #414: show the floating icon's terminal-failure state without a real provider
            // failure: `--es reason OFFLINE|QUOTA_EXHAUSTED|... --ez saved true|false`.
            "com.trevornk.ramblr.DEBUG_FAIL" -> {
                val reason = runCatching { FailureReason.valueOf(intent.getStringExtra("reason") ?: "OFFLINE") }
                    .getOrDefault(FailureReason.UNKNOWN)
                service.runtimeListener.onDictationFailed(DictationFailure(reason, intent.getBooleanExtra("saved", true)))
            }
            "com.trevornk.ramblr.DEBUG_PARTIAL_CANCEL" -> service.runtimeListener.onStreamingTeardown()
            "com.trevornk.ramblr.DEBUG_DUMP" -> {
                val root = service.rootInActiveWindow ?: return
                dumpFull = intent.getBooleanExtra("full", false)
                walk(root)
            }
        }
    }

    private fun walk(node: AccessibilityNodeInfo) {
        if (node.isEditable || node.className?.contains("EditText") == true) {
            Log.i(
                "PhoneWhisper",
                "DUMP class=${node.className} focused=${node.isFocused} editable=${node.isEditable} " +
                    "showingHint=${node.isShowingHintText} hint=${node.hintText} " +
                    "sel=${node.textSelectionStart}/${node.textSelectionEnd} len=${node.text?.length} " +
                    "text=${node.text?.toString()?.take(if (dumpFull) 4000 else 40)?.replace("\n", "\\n")}",
            )
        }
        for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
    }
}
