package com.poco.procam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * TextureView dengan rasio tampilan [setViewAspect] dan buffer kamera [setBuffer].
 * Jika rasio buffer berbeda, gambar di-crop dari tengah (cover), jadi pratinjau
 * selalu sama dengan bingkai hasil akhir.
 */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextureView(context, attrs) {

    private var aw = 0
    private var ah = 0
    private var bw = 0
    private var bh = 0
    private var mirror = false
    private var sx = 1f
    private var sy = 1f

    fun setViewAspect(w: Int, h: Int) {
        if (aw == w && ah == h) return
        aw = w
        ah = h
        requestLayout()
    }

    /** [w] x [h] = ukuran buffer dalam orientasi tampilan (potret). */
    fun setBuffer(w: Int, h: Int, mirrorX: Boolean) {
        bw = w
        bh = h
        mirror = mirrorX
        updateTransform()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val maxW = MeasureSpec.getSize(widthSpec)
        val maxH = MeasureSpec.getSize(heightSpec)
        if (aw == 0 || ah == 0) {
            setMeasuredDimension(maxW, maxH)
            return
        }
        var w = maxW
        var h = w * ah / aw
        if (h > maxH) {
            h = maxH
            w = h * aw / ah
        }
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTransform()
    }

    private fun updateTransform() {
        val vw = width
        val vh = height
        if (vw == 0 || vh == 0 || bw == 0 || bh == 0) return
        val viewAspect = vw.toFloat() / vh
        val bufAspect = bw.toFloat() / bh
        sx = 1f
        sy = 1f
        if (bufAspect > viewAspect) sx = bufAspect / viewAspect else sy = viewAspect / bufAspect
        val m = Matrix()
        m.setScale(sx * (if (mirror) -1f else 1f), sy, vw / 2f, vh / 2f)
        setTransform(m)
    }

    /** Titik sentuh di view -> koordinat buffer ternormalisasi (orientasi tampilan). */
    fun mapToBuffer(x: Float, y: Float): PointF {
        val nx = x / width.coerceAtLeast(1)
        val ny = y / height.coerceAtLeast(1)
        var bx = 0.5f + (nx - 0.5f) / sx
        val by = 0.5f + (ny - 0.5f) / sy
        if (mirror) bx = 1f - bx
        return PointF(bx.coerceIn(0f, 1f), by.coerceIn(0f, 1f))
    }
}

/** Garis grid dan cincin fokus, digambar di atas pratinjau. */
class PreviewOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        strokeWidth = resources.displayMetrics.density
        style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        strokeWidth = 2f * resources.displayMetrics.density
        style = Paint.Style.STROKE
    }

    private var left = 0f
    private var top = 0f
    private var right = 0f
    private var bottom = 0f
    var grid: String = "3x3"
        set(v) { field = v; invalidate() }

    private var ringX = 0f
    private var ringY = 0f
    private var ringStart = 0L
    private var ringLocked = false

    fun setPreviewRect(l: Float, t: Float, r: Float, b: Float) {
        left = l; top = t; right = r; bottom = b
        invalidate()
    }

    fun showFocus(x: Float, y: Float, locked: Boolean) {
        ringX = x
        ringY = y
        ringLocked = locked
        ringStart = System.currentTimeMillis()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = right - left
        val h = bottom - top
        if (w > 0 && h > 0) {
            val fr = when (grid) {
                "3x3" -> floatArrayOf(1 / 3f, 2 / 3f)
                "4x4" -> floatArrayOf(0.25f, 0.5f, 0.75f)
                "golden" -> floatArrayOf(0.382f, 0.618f)
                else -> floatArrayOf()
            }
            for (f in fr) {
                c.drawLine(left + w * f, top, left + w * f, bottom, gridPaint)
                c.drawLine(left, top + h * f, right, top + h * f, gridPaint)
            }
        }
        if (ringStart != 0L) {
            val t = System.currentTimeMillis() - ringStart
            val life = if (ringLocked) 2500L else 1200L
            if (t < life) {
                val d = resources.displayMetrics.density
                val k = if (t < 180) 1.4f - 0.4f * (t / 180f) else 1f
                ringPaint.alpha = if (t > life - 400) (255 * (life - t) / 400f).toInt().coerceIn(0, 255) else 255
                c.drawCircle(ringX, ringY, 34 * d * k, ringPaint)
                if (ringLocked) c.drawCircle(ringX, ringY, 4 * d, ringPaint)
                postInvalidateOnAnimation()
            } else ringStart = 0L
        }
    }
}

/**
 * Zoom halus dan stabil untuk video.
 *
 * - Semua perhitungan di skala logaritmik (zoom terasa linear di mata).
 * - Critically damped spring (ease-in / ease-out), tanpa lonjakan di awal dan akhir.
 * - Batas kecepatan zoom ([maxSpeed], ln-zoom per detik) supaya lompat 1x ke 5x tetap
 *   berjalan pelan dan konstan.
 * - Mode drive: tahan tombol volume untuk zoom dengan kecepatan konstan.
 */
class SmoothZoom(
    private val minZoom: Float,
    private val maxZoom: Float,
    startZoom: Float = 1f,
    private val onZoom: (Float) -> Unit,
) : Choreographer.FrameCallback {

    var smoothTime = 0.25f
    var maxSpeed = 0.7f

    /** Kurva easing dan kecepatan rata-rata (ln-zoom/detik) untuk perpindahan preset ([animateTo]). */
    var curve: Bezier = Bezier.DEFAULT
    var avgSpeed = 1.0f

    private var timed = false
    private var tElapsed = 0f
    private var tDur = 1f
    private var logFrom = 0f
    private var logTo = 0f

    private val lnMin = ln(minZoom)
    private val lnMax = ln(maxZoom)

    var current = startZoom.coerceIn(minZoom, maxZoom)
        private set

    val target: Float get() = exp(logTarget)

    private var logTarget = ln(current)
    private var logCur = ln(current)
    private var vel = 0f
    private var lastNs = 0L
    private var running = false
    private var drive = 0f
    private var activeSmooth = smoothTime
    private var activeMax = maxSpeed

    /** Pindah ke [t] mengikuti [curve]; durasi dari jarak zoom dan [avgSpeed]. */
    fun animateTo(t: Float) {
        val to = ln(t.coerceIn(minZoom, maxZoom))
        if (abs(to - logCur) < 0.002f) return
        cancelTimed()
        drive = 0f
        logFrom = logCur
        logTo = to
        logTarget = to
        tDur = (abs(to - logFrom) / avgSpeed.coerceAtLeast(0.05f)).coerceIn(0.35f, 5f)
        tElapsed = 0f
        vel = 0f
        timed = true
        ensureRunning()
    }

    /** Hentikan animasi kurva dan teruskan kecepatan terakhirnya ke pegas agar tidak tersentak. */
    private fun cancelTimed() {
        if (!timed) return
        val p = (tElapsed / tDur).coerceIn(0f, 1f)
        vel = (logTo - logFrom) * curve.slope(p) / tDur
        timed = false
    }

    fun setTarget(t: Float, smoothOverride: Float? = null, maxSpeedOverride: Float? = null) {
        cancelTimed()
        logTarget = ln(t.coerceIn(minZoom, maxZoom))
        activeSmooth = smoothOverride ?: smoothTime
        activeMax = maxSpeedOverride ?: maxSpeed
        ensureRunning()
    }

    fun startDrive(dir: Float) {
        cancelTimed()
        drive = dir
        activeSmooth = smoothTime
        activeMax = maxSpeed
        ensureRunning()
    }

    fun stopDrive() {
        drive = 0f
        logTarget = (logCur + vel * activeSmooth / 2f).coerceIn(lnMin, lnMax)
        ensureRunning()
    }

    fun stop() {
        running = false
        timed = false
        drive = 0f
        lastNs = 0L
        Choreographer.getInstance().removeFrameCallback(this)
    }

    private fun ensureRunning() {
        if (!running) {
            running = true
            lastNs = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (lastNs == 0L) 1f / 60f
        else ((frameTimeNanos - lastNs) / 1e9f).coerceIn(0.001f, 0.1f)
        lastNs = frameTimeNanos

        if (timed) {
            tElapsed += dt
            val p = (tElapsed / tDur).coerceAtMost(1f)
            logCur = logFrom + (logTo - logFrom) * curve.ease(p)
            if (p >= 1f) {
                logCur = logTo
                logTarget = logTo
                vel = 0f
                timed = false
                running = false
            }
            current = exp(logCur).coerceIn(minZoom, maxZoom)
            onZoom(current)
            if (running) Choreographer.getInstance().postFrameCallback(this)
            return
        }

        if (drive != 0f) {
            logTarget = (logTarget + drive * activeMax * dt * 1.5f)
                .coerceIn(lnMin, lnMax)
                .coerceIn(logCur - activeMax * 0.6f, logCur + activeMax * 0.6f)
        }

        val st = activeSmooth.coerceAtLeast(0.03f)
        val omega = 2f / st
        val x = omega * dt
        val e = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)

        val maxChange = activeMax * st
        val change = (logCur - logTarget).coerceIn(-maxChange, maxChange)
        val adjTarget = logCur - change
        val temp = (vel + omega * change) * dt
        vel = (vel - omega * temp) * e
        var out = adjTarget + (change + temp) * e

        if ((logTarget - logCur > 0f) == (out > logTarget)) {
            out = logTarget
            vel = 0f
        }
        logCur = out.coerceIn(lnMin, lnMax)
        current = exp(logCur).coerceIn(minZoom, maxZoom)

        val settled = drive == 0f && abs(logCur - logTarget) < 0.0008f && abs(vel) < 0.003f
        if (settled) {
            logCur = logTarget
            vel = 0f
            current = exp(logCur).coerceIn(minZoom, maxZoom)
            running = false
        }
        onZoom(current)
        if (running) Choreographer.getInstance().postFrameCallback(this)
    }
}
