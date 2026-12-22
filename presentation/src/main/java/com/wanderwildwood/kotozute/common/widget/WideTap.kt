package com.wanderwildwood.kotozute.common.widget

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.wanderwildwood.kotozute.R

/**
 * Gives the reactions under a message a finger's worth of room.
 *
 * They are drawn small, and in an SMS thread they hang below the box that holds the bubble. A
 * touch is only passed down inside that box, so most of what could be seen could not be pressed,
 * and the press went to the message instead. The row looks first: a touch that starts on or near
 * the reactions goes to them, as if it had landed in their middle. Nothing is drawn differently.
 */
internal class WideTap(private val row: ViewGroup) {

    private val area = Rect()
    private var target: View? = null

    /** True when the touch was the reactions' and has been given to them. */
    fun take(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) target = under(event)
        val view = target ?: return false
        val inside = area.contains(event.x.toInt(), event.y.toInt())
        val moved = MotionEvent.obtain(event)
        // Off the area is off the reactions too, so sliding away still lets go of the press.
        if (inside) moved.setLocation(view.width / 2f, view.height / 2f) else moved.setLocation(-1000f, -1000f)
        view.dispatchTouchEvent(moved)
        moved.recycle()
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) target = null
        return true
    }

    private fun under(event: MotionEvent): View? {
        val view = row.findViewById<View>(R.id.reactions) ?: return null
        if (!view.isShown || view.width == 0) return null
        area.set(0, 0, view.width, view.height)
        row.offsetDescendantRectToMyCoords(view, area)
        val density = row.resources.displayMetrics.density
        val least = (LEAST_DP * density).toInt()
        val wide = maxOf(least, area.width() + (2 * SIDE_DP * density).toInt())
        val (left, right) = widen(area.left, area.right, wide, row.width, downFirst = false)
        val (top, bottom) = widen(area.top, area.bottom, least, row.height, downFirst = true)
        area.set(left, top, right, bottom)
        return view.takeIf { area.contains(event.x.toInt(), event.y.toInt()) }
    }

    companion object {
        /** The house's touch rule. */
        const val LEAST_DP = 48

        /** Room given on either side however wide the reactions are: there is only the message's edge there. */
        const val SIDE_DP = 16

        /**
         * [start]..[end] made at least [least] long inside 0..[limit]. With [downFirst] the free
         * space after it is used before any is taken from what stands before it: below the
         * reactions is empty, above them is the message.
         */
        fun widen(start: Int, end: Int, least: Int, limit: Int, downFirst: Boolean): Pair<Int, Int> {
            val short = least - (end - start)
            if (short <= 0) return start to end
            val roomAfter = (limit - end).coerceAtLeast(0)
            val roomBefore = start.coerceAtLeast(0)
            var after = minOf(if (downFirst) short else short - short / 2, roomAfter)
            val before = minOf(short - after, roomBefore)
            after = minOf(short - before, roomAfter)
            return (start - before) to (end + after)
        }
    }
}

/** A message row in an SMS thread; see [WideTap]. */
class ReactionsFrameLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    FrameLayout(context, attrs) {
    private val wideTap = WideTap(this)
    override fun dispatchTouchEvent(event: MotionEvent): Boolean = wideTap.take(event) || super.dispatchTouchEvent(event)
}

/** A message row in a Signal thread; see [WideTap]. */
class ReactionsLinearLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    private val wideTap = WideTap(this)
    override fun dispatchTouchEvent(event: MotionEvent): Boolean = wideTap.take(event) || super.dispatchTouchEvent(event)
}
