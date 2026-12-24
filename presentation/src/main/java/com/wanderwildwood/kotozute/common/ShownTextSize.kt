package com.wanderwildwood.kotozute.common

import android.content.Context
import com.wanderwildwood.kotozute.util.Preferences

/**
 * The text size to draw at: the one chosen in Settings, or the standard one on KompaktOS, which
 * sets the size for the whole phone. The choice is kept there, and not counted.
 */
fun Preferences.shownTextSize(context: Context): Int =
    if (DarkMode.phoneDecides(context)) Preferences.TEXT_SIZE_LARGE else textSize.get()
