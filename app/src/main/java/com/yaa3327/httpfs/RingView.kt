package com.yaa3327.httpfs

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/** 首页中央的圆环状态按钮 */
class RingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var running = false
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(9f)
        color = Color.parseColor("#232B39")
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4.5f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#22C55E")
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(11f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#3322C55E")
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = dp(17f)
        letterSpacing = 0.12f
        color = Color.parseColor("#4C9AFF")
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = dp(12f)
        color = Color.parseColor("#8A94A6")
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#8A94A6")
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - dp(12f)
        rect.set(cx - r, cy - r, cx + r, cy + r)

        canvas.drawCircle(cx, cy, r, track)

        val accent = if (running) Color.parseColor("#22C55E") else Color.parseColor("#4C9AFF")
        arc.color = accent
        glow.color = if (running) Color.parseColor("#3322C55E") else Color.parseColor("#1A4C9AFF")
        canvas.drawArc(rect, -90f, if (running) 300f else 60f, false, glow)
        canvas.drawArc(rect, -90f, if (running) 300f else 60f, false, arc)

        titlePaint.color = accent
        val title = if (running) "运行中" else "已停止"
        canvas.drawText(title, cx, cy - dp(6f), titlePaint)
        canvas.drawText(if (running) "点击停止" else "点击启动", cx, cy + dp(14f), subPaint)

        // 电源图标
        val iy = cy + dp(38f)
        val ir = dp(13f)
        iconPaint.color = accent
        rect.set(cx - ir, iy - ir, cx + ir, iy + ir)
        canvas.drawArc(rect, -60f, 300f, false, iconPaint)
        canvas.drawLine(cx, iy - ir - dp(2f), cx, iy - dp(2f), iconPaint)
    }
}
