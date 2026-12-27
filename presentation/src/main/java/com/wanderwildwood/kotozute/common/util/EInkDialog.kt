package com.wanderwildwood.kotozute.common.util

import android.content.Context
import android.util.TypedValue
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.darkWindow

/**
 * An AlertDialog drawn as STYLE.md's `EInkDialog`: no scrim, no animation, a white frame with a
 * 2dp rim of ink and a 12dp corner. Every slot of AlertDialog's builder is kept, so a dialog
 * moves over by changing its first line. See the `EInkDialog` style. In dark mode it is dark
 * from its first frame, like the screen under it.
 */
fun Context.einkDialog(): AlertDialog.Builder = EInkBuilder(this)

/**
 * Shows the whole title. AppCompat cuts one off after two lines, which a question about something
 * that cannot be taken back must never be. Its size is the one AppCompat itself gives a long title.
 */
fun AlertDialog.wholeTitle(): AlertDialog = apply {
    findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.run {
        isSingleLine = false
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
    }
}

private class EInkBuilder(context: Context) : AlertDialog.Builder(context, R.style.EInkDialog) {
    override fun create(): AlertDialog = super.create().darkWindow()
}
