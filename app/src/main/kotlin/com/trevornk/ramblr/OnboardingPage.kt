package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Keeps the actions in the same scrolling column as the explanation at large font sizes. */
internal class OnboardingPage(activity: Activity, title: String) {
    val column = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val inset = (20 * resources.displayMetrics.density).toInt()
        setPadding(inset, inset / 2, inset, inset)
    }
    val dialog = AlertDialog.Builder(activity)
        .setTitle(title)
        .setView(ScrollView(activity).apply { addView(column) })
        .create()

    fun paragraph(copy: String) = TextView(column.context).apply {
        text = copy
        textSize = 16f
        setPadding(0, 0, 0, (8 * resources.displayMetrics.density).toInt())
        column.addView(this)
    }

    fun action(label: String, click: () -> Unit) = Button(column.context).apply {
        text = label
        isAllCaps = false
        column.addView(this)
        setOnClickListener { click() }
    }

    fun show(onBack: () -> Unit): AlertDialog = dialog.apply {
        setOnCancelListener { onBack() }
        show()
    }
}
