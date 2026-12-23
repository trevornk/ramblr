package com.trevornk.ramblr

import android.content.Context
import android.text.StaticLayout
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import kotlin.math.roundToInt

/**
 * The keyboard's status line over its partial transcript, in one fixed-height slot so the mic and
 * keys never move. A status that fits on one line gets the usual 28dp + 44dp split. A longer one
 * (a failure reason, #414) borrows the partial's space until the status changes, and shrinks a
 * little only if it still doesn't fit (large font, narrow screen).
 */
internal class ImeStatusArea(
    context: Context,
    private val status: TextView,
    private val partial: TextView,
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        addView(status, LayoutParams(-1, dp(STATUS_DP)))
        addView(partial, LayoutParams(-1, dp(PARTIAL_DP)))
        // A TextView with a fixed height doesn't ask for layout when only its text changes.
        status.doAfterTextChanged { requestLayout() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - status.paddingLeft - status.paddingRight
        if (width > 0) fit(width)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(STATUS_DP + PARTIAL_DP), MeasureSpec.EXACTLY))
    }

    private fun fit(width: Int) {
        var size = TEXT_SP
        var text = layoutAt(size, width)
        val long = text.lineCount > 1
        while (long && size > MIN_TEXT_SP && text.height > dp(STATUS_DP + PARTIAL_DP)) {
            text = layoutAt(--size, width)
        }
        val px = sp(size)
        if (status.textSize != px) status.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        status.layoutParams.height = dp(if (long) STATUS_DP + PARTIAL_DP else STATUS_DP)
        partial.layoutParams.height = dp(if (long) 0 else PARTIAL_DP)
    }

    /** How the status text would wrap at [sizeSp], without touching the view while measuring. */
    private fun layoutAt(sizeSp: Int, width: Int): StaticLayout {
        val paint = android.text.TextPaint(status.paint).apply { textSize = sp(sizeSp) }
        return StaticLayout.Builder.obtain(status.text, 0, status.text.length, paint, width)
            .setBreakStrategy(status.breakStrategy)
            .setHyphenationFrequency(status.hyphenationFrequency)
            .setIncludePad(status.includeFontPadding)
            .build()
    }

    private fun sp(value: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value.toFloat(), resources.displayMetrics)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val STATUS_DP = 28
        const val PARTIAL_DP = 44
        const val TEXT_SP = 16
        const val MIN_TEXT_SP = 12
    }
}
