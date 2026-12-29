package com.aiotv.fnnas

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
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
 * 飞牛 fnOS 双主题沉浸式视觉引擎（v1.1.0）：
 * - DARK ：根背景完全透明，透出宿主全局壁纸 + 半透明蓝黑毛玻璃卡片 + 冰蓝发光边；
 * - LIGHT：顶部完全透明渐变至轻透淡冰蓝，消除顶栏割裂线 + 高透纯白蓝边卡片 + 飞牛科技蓝 #1677FF。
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
    val textOnWallpaper: Int,
    val badgeBg: Int,
    val overlayScrim: Int,
    val dialogBg: Int,
)

object FnTheme {
    val LIGHT = FnPalette(
        isDark = false,
        bgTop = 0x00DCEBFF,           // 顶部完全透明，与宿主顶栏零断层沉浸
        bgBottom = 0x4DDCEBFF,        // 底部轻透冰蓝薄雾，保留飞牛蓝白质感
        cardBg = 0xE6F8FBFF.toInt(),  // 高透冰白卡片
        cardAltBg = 0xD9E8F2FF.toInt(),
        cardFocusBg = 0xF5D2E6FF.toInt(),
        primaryBg = 0xEE1677FF.toInt(),
        primaryFocusBg = 0xFF0958D9.toInt(),
        accent = 0xFF1677FF.toInt(),
        accentSoft = 0xFF3B82F6.toInt(),
        borderIdle = 0x99A5C8F5.toInt(),
        borderFocus = 0xFF1677FF.toInt(),
        textPrimary = 0xFF0F172A.toInt(),
        textSecondary = 0xFF334155.toInt(),
        textOnPrimary = 0xFFFFFFFF.toInt(),
        textOnWallpaper = 0xFFF8FAFC.toInt(),
        badgeBg = 0xDDE0EEFF.toInt(),
        overlayScrim = 0xB8081224.toInt(),
        dialogBg = 0xF7FFFFFF.toInt(),
    )

    val DARK = FnPalette(
        isDark = true,
        bgTop = Color.TRANSPARENT,    // 夜间模式全透明，100% 与宿主壁纸和顶栏融合
        bgBottom = Color.TRANSPARENT,
        cardBg = 0x990D182C.toInt(),
        cardAltBg = 0xB814233D.toInt(),
        cardFocusBg = 0xE61B3B6F.toInt(),
        primaryBg = 0xDD1677FF.toInt(),
        primaryFocusBg = 0xFF38A3FF.toInt(),
        accent = 0xFF4FB3FF.toInt(),
        accentSoft = 0xFF7CC8FF.toInt(),
        borderIdle = 0x55446594.toInt(),
        borderFocus = 0xFF4FB3FF.toInt(),
        textPrimary = 0xFFF8FAFC.toInt(),
        textSecondary = 0xFFB0C4DE.toInt(),
        textOnPrimary = 0xFFFFFFFF.toInt(),
        textOnWallpaper = 0xFFF8FAFC.toInt(),
        badgeBg = 0x551677FF.toInt(),
        overlayScrim = 0xCC040812.toInt(),
        dialogBg = 0xF20D1628.toInt(),
    )

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    fun rootBackground(p: FnPalette): Drawable = if (p.isDark) {
        ColorDrawable(Color.TRANSPARENT)
    } else {
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(p.bgTop, p.bgBottom),
        )
    }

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

    /** 画在透明壁纸底上的状态/路径文字，始终保持高对比度清晰可读。 */
    fun makeWallpaperText(context: Context, p: FnPalette, text: String, sizeSp: Float = 13f): TextView = TextView(context).apply {
        this.text = text
        setTextColor(p.textOnWallpaper)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.DEFAULT_BOLD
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
