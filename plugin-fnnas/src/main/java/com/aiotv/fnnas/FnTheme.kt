package com.aiotv.fnnas

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 飞牛 fnOS 双主题配色引擎：
 * - LIGHT：飞牛经典蓝白主题（清透冰蓝白渐变底 + 纯白圆角卡片 + 飞牛科技蓝 #1677FF）
 * - DARK ：飞牛蓝黑夜间模式（半透明深邃午夜蓝黑，透出宿主壁纸 + 冰蓝聚焦发光边）
 */
data class FnPalette(
    val isDark: Boolean,
    val bgTop: Int,
    val bgBottom: Int,
    val cardBg: Int,
    val cardAltBg: Int,
    val cardFocusBg: Int,
    val primaryBg: Int,
    val primaryFocusBg: Int,
    val accent: Int,
    val accentSoft: Int,
    val borderIdle: Int,
    val borderFocus: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textOnPrimary: Int,
    val badgeBg: Int,
    val overlayScrim: Int,
    val dialogBg: Int,
)

object FnTheme {
    val LIGHT = FnPalette(
        isDark = false,
        bgTop = 0xE6EAF3FF.toInt(),
        bgBottom = 0xF2F7FAFF.toInt(),
        cardBg = 0xF5FFFFFF.toInt(),
        cardAltBg = 0xFFEAF2FF.toInt(),
        cardFocusBg = 0xFFD9EBFF.toInt(),
        primaryBg = 0xFF1677FF.toInt(),
        primaryFocusBg = 0xFF0958D9.toInt(),
        accent = 0xFF1677FF.toInt(),
        accentSoft = 0xFF3B82F6.toInt(),
        borderIdle = 0xFFD0E1F9.toInt(),
        borderFocus = 0xFF1677FF.toInt(),
        textPrimary = 0xFF0F172A.toInt(),
        textSecondary = 0xFF475569.toInt(),
        textOnPrimary = 0xFFFFFFFF.toInt(),
        badgeBg = 0xFFE0EEFF.toInt(),
        overlayScrim = 0x990A1428.toInt(),
        dialogBg = 0xFAFFFFFF.toInt(),
    )

    val DARK = FnPalette(
        isDark = true,
        bgTop = 0x88070D1A.toInt(),
        bgBottom = 0xCC0A1324.toInt(),
        cardBg = 0xA80F1A2E.toInt(),
        cardAltBg = 0xC215243E.toInt(),
        cardFocusBg = 0xE61B3A6B.toInt(),
        primaryBg = 0xDD1677FF.toInt(),
        primaryFocusBg = 0xFF38A3FF.toInt(),
        accent = 0xFF40A9FF.toInt(),
        accentSoft = 0xFF69C0FF.toInt(),
        borderIdle = 0x553B5A87.toInt(),
        borderFocus = 0xFF40A9FF.toInt(),
        textPrimary = 0xFFF8FAFC.toInt(),
        textSecondary = 0xFFA5B8D4.toInt(),
        textOnPrimary = 0xFFFFFFFF.toInt(),
        badgeBg = 0x441677FF.toInt(),
        overlayScrim = 0xCC040812.toInt(),
        dialogBg = 0xF20E1729.toInt(),
    )

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    fun rootBackground(p: FnPalette): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(p.bgTop, p.bgBottom),
    )

    fun rounded(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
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
        p: FnPalette,
        normalColor: Int = p.cardBg,
        focusedColor: Int = p.cardFocusBg,
        radiusDp: Int = 14,
        borderFocusColor: Int = p.borderFocus,
    ): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            rounded(context, focusedColor, radiusDp, borderFocusColor, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_selected),
            rounded(context, focusedColor, radiusDp, borderFocusColor, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_pressed),
            rounded(context, focusedColor, radiusDp, borderFocusColor, 2),
        )
        addState(
            intArrayOf(),
            rounded(context, normalColor, radiusDp, p.borderIdle, 1),
        )
    }

    fun makePillButton(
        context: Context,
        p: FnPalette,
        text: String,
        active: Boolean = false,
        onUp: (() -> Unit)? = null,
        onFocusGained: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(if (active) p.textOnPrimary else p.textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val ph = dp(context, 15)
        val pv = dp(context, 9)
        setPadding(ph, pv, ph, pv)
        background = focusableBg(
            context = context,
            p = p,
            normalColor = if (active) p.primaryBg else p.cardAltBg,
            focusedColor = if (active) p.primaryFocusBg else p.cardFocusBg,
            radiusDp = 20,
        )
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        if (onFocusGained != null) {
            setOnFocusChangeListener { _, hasFocus -> if (hasFocus) onFocusGained() }
        }
        if (onUp != null) {
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    onUp()
                    true
                } else false
            }
        }
    }

    fun makeCard(context: Context, p: FnPalette, paddingDp: Int = 14, focusable: Boolean = false): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = if (focusable) focusableBg(context, p, p.cardBg, p.cardFocusBg, 14)
            else rounded(context, p.cardBg, 14, p.borderIdle, 1)
            val pad = dp(context, paddingDp)
            setPadding(pad, pad, pad, pad)
            if (focusable) {
                isFocusable = true
                isFocusableInTouchMode = true
            }
        }

    fun makeTitle(context: Context, p: FnPalette, text: String, sizeSp: Float = 15f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(p.textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.DEFAULT_BOLD
    }

    fun makeSub(context: Context, p: FnPalette, text: String, sizeSp: Float = 12f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(p.textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    fun makeBadge(context: Context, p: FnPalette, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(p.accent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        val ph = dp(context, 8)
        val pv = dp(context, 3)
        setPadding(ph, pv, ph, pv)
        background = rounded(context, p.badgeBg, 8)
    }
}
