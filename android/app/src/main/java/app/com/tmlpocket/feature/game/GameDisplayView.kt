package app.com.tmlpocket.feature.game

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** A notice or performance label must never steal gameplay touches or keyboard focus. */
internal abstract class GameDisplayView(context: Context) : FrameLayout(context) {
    init {
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
    }

    final override fun dispatchTouchEvent(event: MotionEvent) = false

    final override fun dispatchGenericMotionEvent(event: MotionEvent) = false
}

internal class GameNoticeView(context: Context) : GameDisplayView(context) {
    private val label: TextView

    var message: String = ""
        set(value) {
            if (field == value) return
            field = value
            label.text = value
        }

    init {
        val density = context.resources.displayMetrics.density
        val padH = (14f * density).roundToInt()
        val padV = (8f * density).roundToInt()
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(0xED21232A.toInt())
        }
        label = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(padH, padV, padH, padV)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(
            label,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }
}
