package com.aiotv.boxmanager

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 纯代码深色沉浸式 TV UI 样式与焦点组件工具（零 R.* 资源依赖）。
 */
object UiKit {
    const val BG_ROOT = 0xFF0B0F17.toInt()
    const val BG_CARD = 0xFF141C2B.toInt()
    const val BG_CARD_ALT = 0xFF1A2538.toInt()
    const val BG_FOCUS = 0xFF1D3557.toInt()
    const val ACCENT = 0xFF38A3FF.toInt()
    const val ACCENT_GREEN = 0xFF2ECC71.toInt()
    const val ACCENT_AMBER = 0xFFF5A623.toInt()
    const val ACCENT_RED = 0xFFE74C3C.toInt()
    const val TEXT_PRIMARY = 0xFFF1F5F9.toInt()
    const val TEXT_SECONDARY = 0xFF94A3B8.toInt()
    const val BORDER_IDLE = 0xFF25344D.toInt()

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    fun roundedBg(
        fillColor: Int,
        radiusDp: Int,
        context: Context,
        strokeColor: Int = 0,
        strokeWidthDp: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(context, radiusDp).toFloat()
        if (strokeWidthDp > 0 && strokeColor != 0) {
            setStroke(dp(context, strokeWidthDp), strokeColor)
        }
    }

    fun focusableBg(
        context: Context,
        normalColor: Int = BG_CARD,
        focusedColor: Int = BG_FOCUS,
        radiusDp: Int = 12,
        strokeFocusColor: Int = ACCENT,
    ): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            roundedBg(focusedColor, radiusDp, context, strokeFocusColor, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_selected),
            roundedBg(focusedColor, radiusDp, context, strokeFocusColor, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_pressed),
            roundedBg(focusedColor, radiusDp, context, strokeFocusColor, 2),
        )
        addState(
            intArrayOf(),
            roundedBg(normalColor, radiusDp, context, BORDER_IDLE, 1),
        )
    }

    fun makeButton(
        context: Context,
        text: String,
        primary: Boolean = false,
        onUpToTopNav: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        val ph = dp(context, 16)
        val pv = dp(context, 10)
        setPadding(ph, pv, ph, pv)
        background = focusableBg(
            context,
            normalColor = if (primary) 0xFF1B5BB8.toInt() else BG_CARD_ALT,
            focusedColor = if (primary) ACCENT else BG_FOCUS,
            radiusDp = 10,
        )
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        if (onUpToTopNav != null) {
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    onUpToTopNav()
                    true
                } else false
            }
        }
    }

    fun makeCard(context: Context, paddingDp: Int = 14): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(BG_CARD, 14, context, BORDER_IDLE, 1)
        val p = dp(context, paddingDp)
        setPadding(p, p, p, p)
    }

    fun makeTitle(context: Context, text: String, sizeSp: Float = 16f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.DEFAULT_BOLD
    }

    fun makeSubtitle(context: Context, text: String, sizeSp: Float = 13f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    fun makeProgressBar(context: Context, percent: Int, barColor: Int): View {
        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(0xFF0E1522.toInt(), 6, context)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 10),
            ).apply { topMargin = dp(context, 8) }
        }
        val fill = View(context).apply {
            background = roundedBg(barColor, 6, context)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, percent.coerceIn(0, 100).toFloat())
        }
        val rest = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (100 - percent.coerceIn(0, 100)).toFloat())
        }
        track.addView(fill)
        track.addView(rest)
        return track
    }
}
