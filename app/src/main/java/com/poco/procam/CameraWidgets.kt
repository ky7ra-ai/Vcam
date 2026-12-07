package com.poco.procam

import android.content.Context
import android.util.AttributeSet
import android.view.Choreographer
import android.view.TextureView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextureView(context, attrs) {

    private var ratioW = 0
    private var ratioH = 0

    fun setAspectRatio(w: Int, h: Int) {
        ratioW = w
        ratioH = h
        requestLayout()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, heightSpec)
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        if (ratioW == 0 || ratioH == 0) {
            setMeasuredDimension(w, h)
        } else if (w * ratioH < h * ratioW) {
            setMeasuredDimension(w, w * ratioH / ratioW)
        } else {
            setMeasuredDimension(h * ratioW / ratioH, h)
        }
    }
}

/**
 * Zoom halus: critically damped spring di domain logaritmik.
 * Zoom terasa seperti gerakan lensa (ease-in / ease-out), tanpa lompatan langkah.
 */
class SmoothZoom(
    private val minZoom: Float,
    private val maxZoom: Float,
    private val onZoom: (Float) -> Unit,
) : Choreographer.FrameCallback {

    /** Waktu penghalusan (detik). Makin besar makin sinematik. */
    var baseSmoothTime = 0.25f

    var current = 1f.coerceIn(minZoom, maxZoom)
        private set
    var target = current
        private set

    private var smoothTime = baseSmoothTime
    private var logCur = ln(current)
    private var vel = 0f
    private var lastNs = 0L
    private var running = false

    fun setTarget(t: Float, smoothTimeSeconds: Float = baseSmoothTime) {
        target = t.coerceIn(minZoom, maxZoom)
        smoothTime = smoothTimeSeconds
        if (!running) {
            running = true
            lastNs = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun stop() {
        running = false
        lastNs = 0L
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (lastNs == 0L) 1f / 60f
        else ((frameTimeNanos - lastNs) / 1e9f).coerceIn(0.001f, 0.1f)
        lastNs = frameTimeNanos

        val lt = ln(target)
        val omega = 2f / smoothTime
        val x = omega * dt
        val e = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)
        val change = logCur - lt
        val temp = (vel + omega * change) * dt
        vel = (vel - omega * temp) * e
        logCur = lt + (change + temp) * e

        current = exp(logCur).coerceIn(minZoom, maxZoom)
        if (abs(logCur - lt) < 0.0008f && abs(vel) < 0.003f) {
            logCur = lt
            vel = 0f
            current = target
            running = false
        }
        onZoom(current)
        if (running) Choreographer.getInstance().postFrameCallback(this)
    }
}
