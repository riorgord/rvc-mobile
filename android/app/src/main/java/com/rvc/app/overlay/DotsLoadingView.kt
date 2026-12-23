package com.rvc.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * 三点呼吸 (Bouncing Dots):
 * 侧栏状态条「引擎：启动中」专用。3 个 4dp 圆点错峰轻微上下浮动 + 透明度呼吸,
 * 周期 1.2s,视觉权重低;运行/错误/未启动时由调用方隐藏并停表。
 */
class DotsLoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val radius = 2f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UiKit.ACCENT
        style = Paint.Style.FILL
    }
    private var running = false
    private var startNs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            invalidate()
            postOnAnimation(this)
        }
    }

    fun start() {
        if (running) return
        running = true
        startNs = System.nanoTime()
        postOnAnimation(ticker)
    }

    fun stop() {
        running = false
        removeCallbacks(ticker)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running) postOnAnimation(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val elapsedSec = if (running) ((System.nanoTime() - startNs) / 1_000_000_000.0) else 0.0
        val cycleSec = 1.2
        val centers = floatArrayOf(w * 0.17f, w * 0.5f, w * 0.83f)
        for (i in 0..2) {
            val raw = (elapsedSec / cycleSec) - i * 0.16
            val phase = ((raw % 1.0) + 1.0) % 1.0
            val wave = (0.5 + 0.5 * sin(2.0 * PI * phase)).toFloat()
            val cy = h / 2f - wave * 2.0f * density
            paint.alpha = (0.40f + 0.60f * wave).coerceIn(0f, 1f).let { (it * 255).toInt() }
            canvas.drawCircle(centers[i], cy, radius, paint)
        }
    }
}
