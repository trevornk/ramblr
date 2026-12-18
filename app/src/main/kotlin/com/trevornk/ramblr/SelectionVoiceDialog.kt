package com.trevornk.ramblr

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.WindowManager
import android.widget.Toast

/** Main-thread owner of the preview. Each capture is valid only for this dialog session. */
internal class SelectionVoiceDialog(
    private val activity: ProcessTextActivity,
    private var selection: String,
    private val canApply: () -> Boolean,
    private val finish: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var capture: SelectionVoiceCapture? = null
    private var closed = false

    fun show() {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showFailure(R.string.selection_voice_permission)
            return
        }
        showDialog(R.string.selection_voice_action) {
            setMessage(R.string.selection_voice_instructions)
            setPositiveButton(R.string.selection_voice_start) { _, _ -> startCapture() }
        }
    }

    private fun startCapture() {
        if (closed || !canApply()) return finish()
        val take = SelectionVoiceCapture(activity.applicationContext)
        capture = take
        showDialog(R.string.selection_voice_action) { setMessage(R.string.selection_voice_preparing) }
        handler.postDelayed({
            if (capture === take) {
                take.cancel()
                capture = null
                showFailure(R.string.selection_voice_timeout)
            }
        }, 45_000)
        take.start(
            onListening = {
                post(take) {
                    showDialog(R.string.selection_voice_listening) {
                        setMessage(R.string.selection_voice_example_command)
                        setPositiveButton(R.string.selection_voice_stop) { _, _ ->
                            take.stop()
                            showDecoding()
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
                        is SelectionVoiceCapture.Result.Transcribed -> showProposal(result.instruction)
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

    private fun showProposal(instruction: String) {
        if (!SelectionVoiceEdit.supports(instruction)) {
            return showFailure(R.string.selection_voice_unsupported)
        }
        val proposed = SelectionVoiceEdit.shorten(selection, instruction)
            ?: return showFailure(R.string.selection_voice_no_change)
        showDialog(R.string.selection_voice_preview) {
            setMessage(activity.getString(R.string.selection_voice_preview_body, selection, proposed))
            setPositiveButton(R.string.selection_voice_apply) { _, _ ->
                if (!closed && canApply()) copy(proposed)
                finish()
            }
        }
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

    private fun showDialog(title: Int, configure: AlertDialog.Builder.() -> Unit) {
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
        handler.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        dialog = null
        selection = ""
    }
}
