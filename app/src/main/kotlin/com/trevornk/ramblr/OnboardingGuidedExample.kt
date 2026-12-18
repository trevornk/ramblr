package com.trevornk.ramblr

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.view.ViewTreeObserver
import android.widget.RadioButton
import android.widget.RadioGroup

internal object OnboardingGuidedExample {
    fun recommendedModel(): Model = MODEL_CATALOG.first { it.recommended }

    private fun installedSampleModel(context: Context): Model? {
        val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val selectedArchive = if (prefs.getBoolean("use_local", true)) {
            prefs.getString("model_name", null)
        } else null
        val selected = MODEL_CATALOG.firstOrNull { it.archive == selectedArchive }
        val candidates = listOfNotNull(selected, recommendedModel()) + MODEL_CATALOG
        return candidates.distinct().firstOrNull { model ->
            LocalTranscriber.modelFiles(context, model) == LocalTranscriber.ModelFiles.READY
        }
    }

    fun routeInstructions(mode: OnboardingSetupMode): String = when (mode) {
        OnboardingSetupMode.FLOATING_BUTTON ->
            "Floating button. In a text field, tap Ramblr’s floating button, speak, and tap again to insert."
        OnboardingSetupMode.VOICE_KEYBOARD ->
            "Ramblr Voice keyboard. In a text field, switch to Ramblr Voice and tap its microphone."
    }

    fun show(activity: Activity, setupMode: OnboardingSetupMode?, onReturn: () -> Unit): AlertDialog {
        val context = activity.applicationContext
        val model = installedSampleModel(context)
        val page = OnboardingPage(activity, "Guided example")
        if (setupMode == null) page.paragraph("Choose a route to preview")
        val route = page.paragraph(routeInstructions(setupMode ?: OnboardingSetupMode.FLOATING_BUTTON))
        if (setupMode == null) {
            val routes = RadioGroup(activity)
            listOf(
                "Floating button" to OnboardingSetupMode.FLOATING_BUTTON,
                "Voice keyboard" to OnboardingSetupMode.VOICE_KEYBOARD,
            ).forEach { (label, mode) ->
                routes.addView(RadioButton(activity).apply {
                    text = label
                    id = android.view.View.generateViewId()
                    setOnClickListener { route.text = routeInstructions(mode) }
                })
            }
            routes.check(routes.getChildAt(0).id)
            page.column.addView(routes, page.column.indexOfChild(route))
        }
        page.paragraph("The example inserts text into the preview below. Use the simulated example anytime.")
        val status = page.paragraph("")
        val heard = page.paragraph("Heard")
        val inserted = page.paragraph("Inserted into the preview")
        inserted.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE

        var take: OnboardingSampleCapture? = null
        fun simulate(reason: String = "") {
            status.text = if (reason.isBlank()) "Simulated example" else "Simulated example\n$reason"
            heard.text = "Heard (simulated)\nmeet me at three thirty"
            inserted.text = "Inserted into the preview (simulated)\nMeet me at 3:30."
        }
        page.action("Show simulated example") {
            take?.cancel()
            take = null
            simulate()
        }

        if (model == null) {
            page.paragraph("A microphone sample needs a ready on-device transcription model. You can download one during setup.")
            simulate()
        } else if (!hasMicPermission(context)) {
            page.paragraph("A microphone sample is available after you grant microphone access in setup.")
            simulate()
        } else {
            page.paragraph(
                "The local sample listens for up to four seconds. ${model.name} runs on this device, " +
                    "and the audio is discarded. The preview trims surrounding whitespace."
            )
            page.action("Record local sample") {
                if (take == null && page.dialog.window?.decorView?.hasWindowFocus() == true) {
                    val capture = OnboardingSampleCapture(context, model)
                    take = capture
                    status.text = "Local sample in progress…"
                    heard.text = "Heard\nSpeak now"
                    inserted.text = "Inserted into the preview"
                    capture.start { transcript ->
                        if (take !== capture || !page.dialog.isShowing) return@start
                        take = null
                        if (page.dialog.window?.decorView?.hasWindowFocus() != true) {
                            simulate("The local sample was interrupted.")
                        } else if (transcript.isNullOrBlank()) {
                            simulate("The local sample was unavailable or produced no text.")
                        } else {
                            status.text = "Transcribed on-device with ${model.name}"
                            heard.text = "Heard\n$transcript"
                            inserted.text = "Inserted into the preview\n${transcript.trim()}"
                        }
                    }
                }
            }
        }
        page.action("Skip example") { page.dialog.dismiss(); onReturn() }
        val dialog = page.show(onBack = onReturn)
        val decor = dialog.window!!.decorView
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused && take != null) {
                take?.cancel()
                take = null
                simulate("The local sample was interrupted.")
            }
        }
        decor.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        dialog.setOnDismissListener {
            take?.cancel()
            take = null
            if (decor.viewTreeObserver.isAlive) {
                decor.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
        }
        return dialog
    }

    internal fun hasMicPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
