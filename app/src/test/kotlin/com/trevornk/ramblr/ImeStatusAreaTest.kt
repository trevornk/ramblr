package com.trevornk.ramblr

import android.graphics.Typeface
import android.view.Gravity
import android.view.View.MeasureSpec
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** #414: a typed failure reason is fully readable in the keyboard's status line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImeStatusAreaTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).roundToInt()

    private inner class Panel {
        val status = TextView(context).apply { textSize = 16f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER }
        val partial = TextView(context)
        val area = ImeStatusArea(context, status, partial)

        fun show(text: String) {
            status.text = text
            val width = MeasureSpec.makeMeasureSpec(dp(360), MeasureSpec.EXACTLY)
            area.measure(width, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            area.layout(0, 0, area.measuredWidth, area.measuredHeight)
        }
    }

    private val failures = FailureReason.entries.flatMap {
        listOf(FinishedDictation.statusFor(true, it), FinishedDictation.statusFor(false, it))
    }

    private fun assertEveryReasonIsWhole() {
        val panel = Panel()
        for (message in failures) {
            panel.show(message)
            val layout = panel.status.layout
            assertEquals(message, message.length, layout.getLineEnd(layout.lineCount - 1))
            check(layout.height <= panel.status.height) { "clipped (${layout.height} > ${panel.status.height}): $message" }
            assertEquals("same total height", dp(72), panel.area.height)
        }
    }

    @Test fun `every failure reason fits at the default font scale`() = assertEveryReasonIsWhole()

    @Test fun `every failure reason fits at large font scale`() {
        RuntimeEnvironment.setFontScale(1.3f)
        assertEveryReasonIsWhole()
    }

    @Test fun `a short status keeps the usual split, also after a long reason`() {
        val panel = Panel()
        panel.show("Ready to dictate")
        val size = panel.status.textSize
        assertEquals(dp(28), panel.status.height)
        assertEquals(dp(44), panel.partial.height)

        panel.show(FinishedDictation.statusFor(true, FailureReason.QUOTA_EXHAUSTED))
        assertEquals(0, panel.partial.height)

        panel.show("Ready to dictate")
        assertEquals(dp(28), panel.status.height)
        assertEquals(dp(44), panel.partial.height)
        assertEquals(size, panel.status.textSize)
    }
}
