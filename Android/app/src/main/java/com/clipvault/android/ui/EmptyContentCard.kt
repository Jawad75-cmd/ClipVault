package com.clipvault.android.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils

/** Shared empty surface for Transfers and the three clipboard history pages. */
internal class EmptyContentCard(context: Context, arabic: Boolean, colors: TransfersOverlay.Colors,
    glyph: String, title: String = "", subtitle: String = "") : LinearLayout(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    val titleView = TextView(context).apply {
        text = title; textSize = 17f; setTextColor(colors.text)
        typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
    }
    val subtitleView = TextView(context).apply {
        text = subtitle; textSize = 12f; setTextColor(colors.muted)
        gravity = Gravity.CENTER; setPadding(0, dp(7), 0, 0)
    }
    init {
        orientation = VERTICAL; gravity = Gravity.CENTER
        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        setPadding(dp(22), dp(20), dp(22), dp(20))
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            ColorUtils.blendARGB(colors.buttonSurface, colors.accent, .04f), colors.card)).apply {
            cornerRadius = dp(13).toFloat()
            setStroke(dp(1), ColorUtils.blendARGB(colors.control, colors.accent, .22f))
        }
        addView(FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(ColorUtils.blendARGB(colors.card, colors.accent, .12f)); cornerRadius = dp(18).toFloat()
            }
            addView(UiIcons(context, glyph, colors.accent, glyphScale = .7f),
                FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        }, LayoutParams(dp(54), dp(54)).apply { bottomMargin = dp(12) })
        addView(titleView); addView(subtitleView)
    }
}
