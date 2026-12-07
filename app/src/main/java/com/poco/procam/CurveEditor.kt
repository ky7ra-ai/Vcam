package com.poco.procam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min

/**
 * Editor kurva zoom: geser dua titik kontrol untuk membentuk kurva percepatan.
 * Titik putih bergerak mengikuti kurva (pratinjau gerak 1x ke 5x).
 */
class ZoomCurveView(ctx: Context) : View(ctx) {

    var curve: Bezier = Bezier.DEFAULT
        set(v) { field = v; invalidate() }
    var avgSpeed = 1f
    var onChange: (Bezier) -> Unit = {}

    private val d = resources.displayMetrics.density
    private var drag = -1

    private fun color(id: Int) = context.getColor(id)

    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.set_divider); strokeWidth = d; style = Paint.Style.STROKE
    }
    private val diag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.set_sub); strokeWidth = d; style = Paint.Style.STROKE
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 6 * d), 0f)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.set_sub); strokeWidth = 1.5f * d; style = Paint.Style.STROKE
    }
    private val curveP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.set_accent); strokeWidth = 3.5f * d; style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = color(R.color.set_accent) }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); strokeWidth = 2.5f * d; style = Paint.Style.STROKE
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = color(R.color.set_text) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.set_sub); textSize = 11 * d; textAlign = Paint.Align.CENTER
    }

    private fun size() = min(width, height) - 2 * 30 * d
    private fun ox() = (width - size()) / 2f
    private fun oy() = (height - size()) / 2f
    private fun px(x: Float) = ox() + x * size()
    private fun py(y: Float) = oy() + (1f - y) * size()

    /** Durasi pratinjau gerak 1x ke 5x. */
    fun previewSeconds(): Float = (ln(5f) / avgSpeed).coerceIn(0.35f, 5f)

    override fun onDraw(c: Canvas) {
        val s = size()
        if (s <= 0f) return
        for (i in 0..4) {
            val f = i / 4f
            c.drawLine(px(f), py(0f), px(f), py(1f), grid)
            c.drawLine(px(0f), py(f), px(1f), py(f), grid)
        }
        c.drawLine(px(0f), py(0f), px(1f), py(1f), diag)

        val h1x = px(curve.x1); val h1y = py(curve.y1)
        val h2x = px(curve.x2); val h2y = py(curve.y2)
        c.drawLine(px(0f), py(0f), h1x, h1y, line)
        c.drawLine(px(1f), py(1f), h2x, h2y, line)

        val path = Path()
        path.moveTo(px(0f), py(0f))
        for (i in 1..60) {
            val p = curve.pointAt(i / 60f)
            path.lineTo(px(p.x), py(p.y))
        }
        c.drawPath(path, curveP)

        for ((x, y) in listOf(h1x to h1y, h2x to h2y)) {
            c.drawCircle(x, y, 11 * d, handleFill)
            c.drawCircle(x, y, 11 * d, handleRing)
        }

        // Pratinjau: titik bergerak sesuai waktu dan progres zoom.
        val dur = previewSeconds()
        val t = (SystemClock.uptimeMillis() % ((dur + 0.8f) * 1000).toLong()) / 1000f
        val p = (t / dur).coerceAtMost(1f)
        c.drawCircle(px(p), py(curve.ease(p)), 6 * d, dot)
        c.drawCircle(px(0f) - 14 * d, py(curve.ease(p)), 5 * d, dot)

        c.drawText("waktu", px(0.5f), py(0f) + 22 * d, label)
        c.drawText("progres zoom", px(0.5f), py(1f) - 10 * d, label)
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val s = size()
        if (s <= 0f) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val d1 = hypot(e.x - px(curve.x1), e.y - py(curve.y1))
                val d2 = hypot(e.x - px(curve.x2), e.y - py(curve.y2))
                drag = when {
                    d1 < 40 * d && d1 <= d2 -> 0
                    d2 < 40 * d -> 1
                    else -> -1
                }
                if (drag >= 0) parent.requestDisallowInterceptTouchEvent(true)
                return drag >= 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (drag < 0) return false
                val x = ((e.x - ox()) / s).coerceIn(0f, 1f)
                val y = (1f - (e.y - oy()) / s).coerceIn(0f, 1f)
                curve = if (drag == 0) Bezier(x, y, curve.x2, curve.y2) else Bezier(curve.x1, curve.y1, x, y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (drag >= 0) onChange(curve)
                drag = -1
                parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }
}
