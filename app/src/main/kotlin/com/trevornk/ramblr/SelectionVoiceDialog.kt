package com.trevornk.ramblr

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Main-thread owner of consent, capture, cloud rewrite, and reviewed delivery (#429). */
internal class SelectionVoiceDialog(
    private val activity: ProcessTextActivity,
    private var selection: String,
    private val canApply: () -> Boolean,
    private val deliver: (String) -> Unit,
    private val finish: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val mainDelivery = Executor { handler.post(it) }
    private var rewriteExecutor: ExecutorService? = null
    private var dialog: AlertDialog? = null
    private var capture: SelectionVoiceCapture? = null
    private var rewrite: SelectionVoiceRewriteRequest? = null
    private var readyChain: ProviderChain? = null
    private var submitted = false
    private var closed = false

    fun show() {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showFailure(R.string.selection_voice_permission)
            return
        }
        val ready = when (val plan = SelectionVoiceCloudRewriter.plan(activity)) {
            is SelectionVoiceCloudPlan.Ready -> plan
            is SelectionVoiceCloudPlan.Unavailable -> {
                showFailure(unavailableMessageFor(plan.reason))
                return
            }
        }
        readyChain = ready.chain
        if (!SelectionVoiceCloudConsent.isGranted(activity)) {
            showConsent(CleanupDestination.cloudHosts(ready.chain))
            return
        }
        showInstructions()
    }

    private fun showConsent(hosts: List<String>) {
        val summary = if (hosts.isEmpty()) {
            CleanupDestination.consentHostsSummary(readyChain ?: ProviderChain(emptyList()))
        } else {
            hosts.joinToString(", ")
        }
        val title = if (hosts.size > 1) {
            activity.getString(R.string.selection_voice_consent_title_multiple)
        } else {
            activity.getString(R.string.selection_voice_consent_title, summary)
        }
        val body = if (hosts.size > 1) {
            activity.getString(R.string.selection_voice_consent_body_multiple, summary)
        } else {
            activity.getString(R.string.selection_voice_consent_body, summary)
        }
        showDialog(title) {
            setMessage(body)
            setPositiveButton(R.string.selection_voice_consent_allow) { _, _ ->
                if (closed || !canApply()) return@setPositiveButton finish()
                SelectionVoiceCloudConsent.grant(activity)
                showInstructions()
            }
            setNegativeButton(R.string.selection_voice_consent_decline) { _, _ -> finish() }
        }
    }

    private fun showInstructions() {
        showDialog(R.string.selection_voice_action) {
            setMessage(R.string.selection_voice_instructions)
            setPositiveButton(R.string.selection_voice_start) { _, _ -> startCapture() }
        }
    }

    private fun startCapture() {
        if (closed || !canApply()) return finish()
        if (capture != null || submitted) return
        val take = SelectionVoiceCapture(activity.applicationContext)
        capture = take
        showDialog(R.string.selection_voice_action) { setMessage(R.string.selection_voice_preparing) }
        handler.postDelayed({
            if (capture === take) {
                take.cancel()
                capture = null
                if (!closed) {
                    if (canApply()) showFailure(R.string.selection_voice_timeout)
                    else finish()
                }
            }
        }, CAPTURE_TIMEOUT_MS)
        take.start(
            onListening = {
                post(take) {
                    showDialog(R.string.selection_voice_listening) {
                        setMessage(R.string.selection_voice_example_command)
                        setPositiveButton(R.string.selection_voice_stop) { _, _ ->
                            if (capture === take && canApply()) {
                                take.stop()
                                showDecoding()
                            }
                        }
                    }
                }
            },
            onDecoding = { post(take, ::showDecoding) },
            onComplete = { result ->
                post(take) {
                    capture = null
                    handler.removeCallbacksAndMessages(null)
                    when (result) {
                        is SelectionVoiceCapture.Result.Failed -> showFailure(result.message)
                        is SelectionVoiceCapture.Result.Transcribed -> onInstructionRecognized(result.instruction)
                    }
                }
            },
        )
    }

    private fun post(take: SelectionVoiceCapture, update: () -> Unit) {
        handler.post {
            if (!closed && capture === take && canApply()) update()
        }
    }

    private fun showDecoding() {
        showDialog(R.string.selection_voice_action) { setMessage(R.string.selection_voice_decoding) }
    }

    private fun onInstructionRecognized(rawInstruction: String) {
        if (closed || !canApply()) return finish()
        if (submitted || capture != null) return
        val instruction = rawInstruction.trim()
        if (instruction.isEmpty()) {
            showFailure(R.string.selection_voice_no_speech)
            return
        }
        val appContext = activity.applicationContext
        if (!SelectionVoiceCloudConsent.isGranted(appContext)) {
            showFailure(R.string.selection_voice_consent_required)
            return
        }
        if (!CloudFeatureToggle.cleanupEnabled(appContext)) {
            showFailure(R.string.selection_voice_cloud_disabled)
            return
        }
        val chain = readyChain ?: when (val plan = SelectionVoiceCloudRewriter.plan(activity)) {
            is SelectionVoiceCloudPlan.Ready -> plan.chain
            is SelectionVoiceCloudPlan.Unavailable -> {
                showFailure(unavailableMessageFor(plan.reason))
                return
            }
        }
        submitted = true
        showDialog(R.string.selection_voice_action) { setMessage(R.string.selection_voice_rewriting) }

        val executor = rewriteExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "selection-voice-rewrite").apply { isDaemon = true }
        }.also { rewriteExecutor = it }

        val original = selection
        val request = SelectionVoiceCloudRewriter.rewrite(
            context = appContext,
            selection = original,
            instruction = instruction,
            chain = chain,
            consentGranted = {
                SelectionVoiceCloudConsent.isGranted(appContext) &&
                    CloudFeatureToggle.cleanupEnabled(appContext)
            },
            executor = executor,
            delivery = mainDelivery,
        ) { result ->
            rewrite = null
            shutdownRewriteExecutor()
            handler.removeCallbacksAndMessages(null)
            if (!closed) {
                if (canApply()) {
                    when (result) {
                        is SelectionVoiceRewriteResult.Proposal -> showPreview(result.text, result.warnings)
                        is SelectionVoiceRewriteResult.Failure -> {
                            val redirectCode = result.redirectHttpCode
                            if (redirectCode != null) showFailure(NetworkClients.redirectMessage(redirectCode))
                            else showFailure(failureMessageFor(result))
                        }
                    }
                } else {
                    finish()
                }
            }
        }
        rewrite = request
        handler.postDelayed({
            if (rewrite === request) {
                request.cancel()
                rewrite = null
                shutdownRewriteExecutor()
                if (!closed) {
                    if (canApply()) showFailure(R.string.selection_voice_timeout)
                    else finish()
                }
            }
        }, REWRITE_TIMEOUT_MS)
    }

    private fun shutdownRewriteExecutor() {
        rewriteExecutor?.shutdown()
        rewriteExecutor = null
    }

    private fun unavailableMessageFor(reason: SelectionVoiceCloudUnavailableReason): Int = when (reason) {
        SelectionVoiceCloudUnavailableReason.CLOUD_DISABLED -> R.string.selection_voice_cloud_disabled
        SelectionVoiceCloudUnavailableReason.NO_CLOUD_PROVIDER -> R.string.selection_voice_no_cloud_provider
        SelectionVoiceCloudUnavailableReason.NO_KEY -> R.string.selection_voice_no_cloud_key
    }

    private fun failureMessageFor(failure: SelectionVoiceRewriteResult.Failure): Int = when (failure.reason) {
        SelectionVoiceRewriteFailureReason.CONSENT_REQUIRED -> R.string.selection_voice_consent_required
        SelectionVoiceRewriteFailureReason.PROVIDER_FAILED -> R.string.selection_voice_provider_failed
        SelectionVoiceRewriteFailureReason.NO_USABLE_REPLY -> R.string.selection_voice_invalid_proposal
        SelectionVoiceRewriteFailureReason.NO_CHANGE -> R.string.selection_voice_no_change
        SelectionVoiceRewriteFailureReason.CANCELLED -> R.string.selection_voice_cancelled
        SelectionVoiceRewriteFailureReason.BLOCKED_BY_GUARD -> when (failure.violation) {
            SelectionVoiceRewriteViolation.DROPPED_NUMBER -> R.string.selection_voice_guard_dropped_number
            SelectionVoiceRewriteViolation.INVENTED_NUMBER -> R.string.selection_voice_guard_invented_number
            SelectionVoiceRewriteViolation.NEGATION_CHANGED -> R.string.selection_voice_guard_negation
            SelectionVoiceRewriteViolation.META_REPLY,
            SelectionVoiceRewriteViolation.EXPANSION_RUNAWAY,
            SelectionVoiceRewriteViolation.EMPTY,
            SelectionVoiceRewriteViolation.UNCHANGED,
            null,
            -> R.string.selection_voice_invalid_proposal
        }
    }

    private fun formatWarnings(warnings: Set<SelectionVoiceRewriteWarning>): String = buildList {
        if (SelectionVoiceRewriteWarning.DROPPED_NUMBER in warnings) {
            add(activity.getString(R.string.selection_voice_warning_dropped_number))
        }
        if (SelectionVoiceRewriteWarning.NAME_DROPPED in warnings) {
            add(activity.getString(R.string.selection_voice_warning_name_dropped))
        }
    }.joinToString("\n\n")

    private fun showPreview(proposed: String, warnings: Set<SelectionVoiceRewriteWarning>) {
        showDialog(R.string.selection_voice_preview) {
            val comparison = LayoutInflater.from(context).inflate(R.layout.selection_voice_preview, null)
            comparison.findViewById<TextView>(R.id.selection_voice_original_text).text = selection
            comparison.findViewById<TextView>(R.id.selection_voice_proposed_text).text = proposed
            val warningsView = comparison.findViewById<TextView>(R.id.selection_voice_warnings_text)
            if (warnings.isNotEmpty()) {
                warningsView.text = formatWarnings(warnings)
                warningsView.visibility = View.VISIBLE
            }
            setView(comparison)
            setPositiveButton(R.string.selection_voice_apply) { review, _ ->
                if (review === dialog && !closed) {
                    if (canApply()) {
                        copy(proposed)
                        deliver(proposed)
                    } else {
                        finish()
                    }
                }
            }
        }
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
    }

    private fun copy(proposed: String) {
        val clip = ClipData.newPlainText(activity.getString(R.string.selection_voice_clip_label), proposed)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        val copied = try {
            activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            true
        } catch (_: RuntimeException) {
            false
        }
        Toast.makeText(
            activity,
            if (copied) R.string.selection_voice_copied else R.string.selection_voice_copy_failed,
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun showFailure(message: Int) {
        showDialog(R.string.selection_voice_action) { setMessage(message) }
    }

    private fun showFailure(message: CharSequence) {
        showDialog(R.string.selection_voice_action) { setMessage(message) }
    }

    private fun showDialog(title: Int, configure: AlertDialog.Builder.() -> Unit) {
        showDialog(activity.getString(title), configure)
    }

    private fun showDialog(title: CharSequence, configure: AlertDialog.Builder.() -> Unit) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .apply(configure)
            .create()
            .also {
                it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                it.show()
            }
    }

    fun close() {
        closed = true
        capture?.cancel()
        capture = null
        rewrite?.cancel()
        rewrite = null
        shutdownRewriteExecutor()
        readyChain = null
        handler.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        dialog = null
        selection = ""
    }

    private companion object {
        const val CAPTURE_TIMEOUT_MS = 45_000L
        const val REWRITE_TIMEOUT_MS = 20_000L
    }
}
