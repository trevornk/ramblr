package com.trevornk.ramblr

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.EditText

/**
 * Debug-only test host that records the ACTION_PROCESS_TEXT result and applies it to its own
 * selection like a real host; exported=false.
 */
class ResultHostActivity : Activity() {

    lateinit var editor: EditText
    @Volatile var resultCode: Int? = null
    @Volatile var resultText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editor = EditText(this)
        setContentView(editor)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val text = data?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (resultCode == RESULT_OK && text != null) {
            val start = minOf(editor.selectionStart, editor.selectionEnd).coerceIn(0, editor.text.length)
            val end = maxOf(editor.selectionStart, editor.selectionEnd).coerceIn(start, editor.text.length)
            editor.text.replace(start, end, text)
        }
        resultText = text
        this.resultCode = resultCode
    }
}
