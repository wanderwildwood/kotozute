package com.wanderwildwood.kotozute.common.widget

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import com.wanderwildwood.kotozute.common.util.extensions.dpToPx

/**
 * The line around a picture in a conversation: thin for theirs, thick for ours, as the text
 * bubbles have it (message_in_only, message_out_only).
 *
 * Laid over the box the picture is in, never drawn on the picture: a picture keeps its colours
 * in dark mode, and a line that was part of it would stay black on a black page.
 */
object PictureFrame {

    private const val LARGE = 18
    private const val SMALL = 4

    /** The corners of a picture that stands alone. */
    val corners = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) =
            outline.setRoundRect(0, 0, view.width, view.height, LARGE.dpToPx(view.context).toFloat())
    }

    fun of(
        context: Context,
        outgoing: Boolean,
        style: BubbleImageView.Style = BubbleImageView.Style.ONLY
    ): GradientDrawable {
        val line = (if (outgoing) 3 else 1).dpToPx(context)
        // The line is drawn half its width in from the edge, so its corner is that much tighter
        // than the picture's; otherwise the picture shows past it.
        fun corner(large: Boolean) = (if (large) LARGE else SMALL).dpToPx(context) - line / 2f
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.TRANSPARENT)
            setStroke(line, Color.BLACK)
            cornerRadii = listOf(style.topLeft, style.topRight, style.bottomRight, style.bottomLeft)
                .flatMap { large -> corner(large).coerceAtLeast(0f).let { listOf(it, it) } }
                .toFloatArray()
        }
    }
}
