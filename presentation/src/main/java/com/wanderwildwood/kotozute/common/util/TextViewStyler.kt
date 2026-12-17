/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.common.util

import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.widget.EditText
import android.widget.TextView
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.util.TextViewStyler.Companion.SIZE_PRIMARY
import com.wanderwildwood.kotozute.common.util.TextViewStyler.Companion.SIZE_SECONDARY
import com.wanderwildwood.kotozute.common.util.TextViewStyler.Companion.SIZE_TERTIARY
import com.wanderwildwood.kotozute.common.util.TextViewStyler.Companion.SIZE_TOOLBAR
import com.wanderwildwood.kotozute.common.util.extensions.getColorCompat
import com.wanderwildwood.kotozute.common.widget.QkEditText
import com.wanderwildwood.kotozute.common.widget.QkTextView
import com.wanderwildwood.kotozute.util.Preferences
import javax.inject.Inject



class TextViewStyler @Inject constructor(
    private val prefs: Preferences,
    private val colors: Colors,
    private val fontProvider: FontProvider
) {

    companion object {
        const val COLOR_THEME = 0
        const val COLOR_PRIMARY_ON_THEME = 1
        const val COLOR_SECONDARY_ON_THEME = 2
        const val COLOR_TERTIARY_ON_THEME = 3

        const val SIZE_PRIMARY = 0
        const val SIZE_SECONDARY = 1
        const val SIZE_TERTIARY = 2
        const val SIZE_TOOLBAR = 3
        const val SIZE_DIALOG = 4
        const val SIZE_EMOJI = 5

        /**
         * Nothing smaller than 16 sp anywhere (STYLE.md, Mudita's review of 4 Nov 2026): a
         * 14 sp line is 22 px tall on the Kompakt, under the 24 px they ask for; 16 sp is 25.6.
         * The same floor as shared-housetype's houseTypography in the Compose apps.
         */
        const val HOUSE_TYPE_FLOOR_SP = 16f

        /**
         * The size in sp for one of the [SIZE_PRIMARY]... roles at the reader's text size
         * setting, or null for a role this does not size. Small makes the primary text
         * smaller; the two below it stop at the floor.
         */
        fun sizeFor(textSizeAttr: Int, textSizePref: Int): Float? = when (textSizeAttr) {
            SIZE_PRIMARY -> when (textSizePref) {
                Preferences.TEXT_SIZE_SMALL -> 16f
                Preferences.TEXT_SIZE_NORMAL -> 18f
                Preferences.TEXT_SIZE_LARGE -> 20f
                // Larger is a clear step between Large and Super (kotozute #15): +2 sp read as
                // nothing on e-ink, and Super doubles everything.
                Preferences.TEXT_SIZE_LARGER -> 28f
                Preferences.TEXT_SIZE_SUPER -> 44f
                else -> 18f
            }

            SIZE_SECONDARY -> when (textSizePref) {
                Preferences.TEXT_SIZE_SMALL -> HOUSE_TYPE_FLOOR_SP
                Preferences.TEXT_SIZE_NORMAL -> HOUSE_TYPE_FLOOR_SP
                Preferences.TEXT_SIZE_LARGE -> 17f
                Preferences.TEXT_SIZE_LARGER -> 24f
                Preferences.TEXT_SIZE_SUPER -> 37f
                else -> HOUSE_TYPE_FLOOR_SP
            }

            SIZE_TERTIARY -> when (textSizePref) {
                Preferences.TEXT_SIZE_LARGER -> 22f
                Preferences.TEXT_SIZE_SUPER -> 34f
                else -> HOUSE_TYPE_FLOOR_SP
            }

            // A top bar's title is MMD's titleLarge, 24sp, as in every other app here. Only
            // the two largest settings, for reading at a distance, make it bigger.
            SIZE_TOOLBAR -> when (textSizePref) {
                Preferences.TEXT_SIZE_LARGER -> 30f
                Preferences.TEXT_SIZE_SUPER -> 48f
                else -> 24f
            }

            SIZE_DIALOG -> when (textSizePref) {
                Preferences.TEXT_SIZE_SMALL -> 16f
                Preferences.TEXT_SIZE_NORMAL -> 18f
                Preferences.TEXT_SIZE_LARGE -> 20f
                Preferences.TEXT_SIZE_LARGER -> 30f
                Preferences.TEXT_SIZE_SUPER -> 48f
                else -> 18f
            }

            SIZE_EMOJI -> when (textSizePref) {
                Preferences.TEXT_SIZE_SMALL -> 28f
                Preferences.TEXT_SIZE_NORMAL -> 32f
                Preferences.TEXT_SIZE_LARGE -> 36f
                Preferences.TEXT_SIZE_LARGER -> 52f
                Preferences.TEXT_SIZE_SUPER -> 80f
                else -> 32f
            }

            else -> null
        }

        fun applyEditModeAttributes(textView: TextView, attrs: AttributeSet?) {
            textView.run {
                var colorAttr = 0
                var textSizeAttr = 0

                when (this) {
                    is QkTextView -> context.obtainStyledAttributes(attrs, R.styleable.QkTextView).run {
                        colorAttr = getInt(R.styleable.QkTextView_textColor, -1)
                        textSizeAttr = getInt(R.styleable.QkTextView_textSize, -1)
                        recycle()
                    }

                    is QkEditText -> context.obtainStyledAttributes(attrs, R.styleable.QkEditText).run {
                        colorAttr = getInt(R.styleable.QkEditText_textColor, -1)
                        textSizeAttr = getInt(R.styleable.QkEditText_textSize, -1)
                        recycle()
                    }

                    else -> return
                }
                setTextColor(when (colorAttr) {
                    COLOR_PRIMARY_ON_THEME -> context.getColorCompat(R.color.textPrimaryDark)
                    COLOR_SECONDARY_ON_THEME -> context.getColorCompat(R.color.textSecondaryDark)
                    COLOR_TERTIARY_ON_THEME -> context.getColorCompat(R.color.textTertiaryDark)
                    COLOR_THEME -> context.getColorCompat(R.color.tools_theme)
                    else -> currentTextColor
                })

                textSize = when (textSizeAttr) {
                    SIZE_PRIMARY -> 18f
                    SIZE_SECONDARY -> HOUSE_TYPE_FLOOR_SP
                    SIZE_TERTIARY -> HOUSE_TYPE_FLOOR_SP
                    SIZE_TOOLBAR -> 24f
                    SIZE_DIALOG -> 18f
                    SIZE_EMOJI -> 32f
                    else -> textSize / paint.density
                }
            }
        }
    }

    fun applyAttributes(textView: TextView, attrs: AttributeSet?) {
        var colorAttr = 0
        var textSizeAttr = 0

        if (!prefs.systemFont.get()) {
            fontProvider.getLato { lato ->
                textView.setTypeface(lato, textView.typeface?.style ?: Typeface.NORMAL)
            }
        }

        when (textView) {
            is QkTextView -> textView.context.obtainStyledAttributes(attrs, R.styleable.QkTextView).run {
                colorAttr = getInt(R.styleable.QkTextView_textColor, -1)
                textSizeAttr = getInt(R.styleable.QkTextView_textSize, -1)
                recycle()
            }

            is QkEditText -> textView.context.obtainStyledAttributes(attrs, R.styleable.QkEditText).run {
                colorAttr = getInt(R.styleable.QkEditText_textColor, -1)
                textSizeAttr = getInt(R.styleable.QkEditText_textSize, -1)
                recycle()
            }

            else -> return
        }

        when (colorAttr) {
            COLOR_THEME -> textView.setTextColor(colors.theme().theme)
            COLOR_PRIMARY_ON_THEME -> textView.setTextColor(colors.theme().textPrimary)
            COLOR_SECONDARY_ON_THEME -> textView.setTextColor(colors.theme().textSecondary)
            COLOR_TERTIARY_ON_THEME -> textView.setTextColor(colors.theme().textTertiary)
        }

        setTextSize(textView, textSizeAttr)

        if (textView is EditText) {
            val drawable = textView.resources.getDrawable(R.drawable.cursor).apply { setTint(colors.theme().theme) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                textView.textCursorDrawable = drawable
            }
        }
    }

    /**
     * @see SIZE_PRIMARY
     * @see SIZE_SECONDARY
     * @see SIZE_TERTIARY
     * @see SIZE_TOOLBAR
     */
    fun setTextSize(textView: TextView, textSizeAttr: Int) {
        sizeFor(textSizeAttr, prefs.textSize.get())?.let { textView.textSize = it }
    }

}