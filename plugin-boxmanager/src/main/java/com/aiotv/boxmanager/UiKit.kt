package com.aiotv.boxmanager

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 纯代码半透明毛玻璃 TV UI 组件工具（透出宿主统一壁纸背景，零 R.* 资源依赖）。
 */
object UiKit {
    const val BG_CARD = 0x99101828.toInt()
    const val BG_CARD_ALT = 0xB3162236.toInt()
    const val BG_FOCUS = 0xDC1C3B66.toInt()
    const val BG_OVERLAY = 0xCC060912.toInt()
    const val ACCENT = 0xFF42A5FF.toInt()
    const val ACCENT_PRIMARY = 0xCC1E64C8.toInt()
    const val ACCENT_GREEN = 0xFF2ECC71.toInt()
    const val ACCENT_AMBER = 0xFFF5A623.toInt()
    const val ACCENT_RED = 0xFFE74C3C.toInt()
    const val TEXT_PRIMARY = 0xFFF8FAFC.toInt()
    const val TEXT_SECONDARY = 0xFFB0C0D8.toInt()
    const val BORDER_IDLE = 0x55476085.toInt()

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
        onFocusGained: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val ph = dp(context, 14)
        val pv = dp(context, 9)
        setPadding(ph, pv, ph, pv)
        background = focusableBg(
            context,
            normalColor = if (primary) ACCENT_PRIMARY else BG_CARD_ALT,
            focusedColor = if (primary) ACCENT else BG_FOCUS,
            radiusDp = 10,
        )
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        if (onFocusGained != null) {
            setOnFocusChangeListener { _, hasFocus -> if (hasFocus) onFocusGained() }
        }
        if (onUpToTopNav != null) {
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    onUpToTopNav()
                    true
                } else false
            }
        }
    }

    fun makeCard(context: Context, paddingDp: Int = 14, focusable: Boolean = false): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = if (focusable) focusableBg(context, BG_CARD, BG_FOCUS, 14)
        else roundedBg(BG_CARD, 14, context, BORDER_IDLE, 1)
        val p = dp(context, paddingDp)
        setPadding(p, p, p, p)
        if (focusable) {
            isFocusable = true
            isFocusableInTouchMode = true
        }
    }

    fun makeTitle(context: Context, text: String, sizeSp: Float = 15f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.DEFAULT_BOLD
    }

    fun makeSubtitle(context: Context, text: String, sizeSp: Float = 12.5f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    fun makeProgressBar(context: Context, percent: Int, barColor: Int): View {
        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(0x88090E18.toInt(), 5, context)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 8),
            ).apply { topMargin = dp(context, 8) }
        }
        val fill = View(context).apply {
            background = roundedBg(barColor, 5, context)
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
