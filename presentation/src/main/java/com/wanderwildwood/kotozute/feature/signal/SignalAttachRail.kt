package com.wanderwildwood.kotozute.feature.signal

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.widget.QkTextView

/**
 * Signal's attach choices drawn the way an SMS chat draws its own: a column of round buttons
 * standing on the + button, each with its name beside it, over a plain white page. Each row is
 * only as wide as its name. It used to be a full-width list dialog, unlike the SMS one (12-09).
 *
 * The rows are given top to bottom; the last one sits nearest the + button, as the SMS gallery
 * does. Tapping the white page, the + again, or Back closes it without choosing.
 */
class SignalAttachRail(
    private val activity: Activity,
    private val attach: View,
    private val top: View,
) {

    class Row(@DrawableRes val icon: Int, @StringRes val label: Int, val run: () -> Unit)

    private var popup: PopupWindow? = null

    val isShowing: Boolean get() = popup?.isShowing == true

    fun dismiss() {
        popup?.dismiss()
    }

    fun show(rows: List<Row>) {
        if (isShowing) {
            dismiss()
            return
        }
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        lateinit var window: PopupWindow
        rows.forEach { row ->
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    window.dismiss()
                    row.run()
                }
            }
            line.addView(ImageView(activity).apply {
                setBackgroundResource(R.drawable.circle_outline)
                setImageResource(row.icon)
                setColorFilter(Color.BLACK)
                setPadding(px(14), px(14), px(14), px(14))
                contentDescription = activity.getString(row.label)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(px(48), px(48)))
            line.addView(QkTextView(activity).apply {
                setBackgroundResource(R.drawable.rounded_rectangle_outline)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(8), 0, px(8), 0)
                setTextColor(Color.BLACK)
                setText(row.label)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(32)).apply {
                marginStart = px(8)
            })
            column.addView(line, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(12) })
        }

        // The page between the top bar and the + button; the column stands on the button,
        // its round buttons in line with it, as the SMS ones are.
        val topLoc = IntArray(2).also { top.getLocationInWindow(it) }
        val attachLoc = IntArray(2).also { attach.getLocationInWindow(it) }
        val pageTop = topLoc[1] + top.height + px(1) // below the 1dp rule under the top bar
        val pageHeight = (attachLoc[1] - pageTop).coerceAtLeast(px(48))
        val page = FrameLayout(activity).apply {
            setBackgroundColor(Color.WHITE)
            setOnClickListener { window.dismiss() }
            addView(column, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { marginStart = attachLoc[0] })
        }

        window = PopupWindow(page, ViewGroup.LayoutParams.MATCH_PARENT, pageHeight, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            animationStyle = 0
            isOutsideTouchable = true
            setOnDismissListener {
                attach.rotation = 0f
                popup = null
            }
        }
        popup = window
        attach.rotation = 135f
        window.showAtLocation(attach.rootView, Gravity.TOP or Gravity.START, 0, pageTop)
    }
}
