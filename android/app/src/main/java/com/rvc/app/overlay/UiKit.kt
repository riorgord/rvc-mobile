package com.rvc.app.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** 侧栏 RVC 页的配色/圆角/文本小工具(与小米游戏加速深色底 + 蓝高亮对齐)。 */
object UiKit {
    const val ACCENT = 0xFF2E9BFF.toInt()
    const val ACCENT_LIGHT = 0xFF7EBFFF.toInt()
    const val ACCENT_DARK = 0xFF1E6FD9.toInt()
    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT_SECONDARY = 0xCCFFFFFF.toInt()
    const val TEXT_HINT = 0x80FFFFFF.toInt()
    const val CARD_BG = 0xFF1B2435.toInt()
    const val CARD_BG_SELECTED = 0xFF20365A.toInt()
    const val STROKE_SUBTLE = 0x1FFFFFFF
    const val ERROR_BG = 0x33FF5252
    const val ERROR_TEXT = 0xFFFF9A91.toInt()
    const val OK = 0xFF43D17A.toInt()
    const val WARN = 0xFFFFB74D.toInt()
    const val IDLE = 0x80FFFFFF.toInt()
    const val PILL_BG = 0x332E9BFF
    const val PILL_STROKE = 0x5538A8FF

    fun dp(ctx: Context, v: Number): Int =
        (v.toFloat() * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun roundRect(
        ctx: Context,
        color: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeDp: Float = 1f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(ctx, radiusDp).toFloat()
        if (strokeColor != null) setStroke(dp(ctx, strokeDp).coerceAtLeast(1), strokeColor)
    }

    fun oval(ctx: Context, color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    fun ripple(content: Drawable): Drawable =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, null)

    fun text(
        ctx: Context,
        s: CharSequence,
        sp: Float,
        color: Int = TEXT_PRIMARY,
        bold: Boolean = false,
    ): TextView = TextView(ctx).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
    }

    fun pill(ctx: Context, s: String, color: Int = ACCENT_LIGHT): TextView = text(ctx, s, 10f, color, true).apply {
        background = roundRect(ctx, PILL_BG, 8f, PILL_STROKE, 0.8f)
        setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
        gravity = Gravity.CENTER
    }

    fun lpMatch(w: Int = -1, h: Int = -2): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h)
}
