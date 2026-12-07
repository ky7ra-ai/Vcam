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
 * Zoom halus dan stabil untuk video.
 *
 * - Semua perhitungan di skala logaritmik (zoom terasa linear di mata).
 * - Critically damped spring (ease-in / ease-out), tanpa lonjakan di awal dan akhir.
 * - Batas kecepatan zoom ([maxSpeed], satuan ln-zoom per detik) supaya lompat 1x ke 5x
 *   tetap berjalan pelan dan konstan, bukan "ngebut lalu rem".
 * - Mode drive: tahan tombol +/- untuk zoom dengan kecepatan konstan.
 */
class SmoothZoom(
    private val minZoom: Float,
    private val maxZoom: Float,
    private val onZoom: (Float) -> Unit,
) : Choreographer.FrameCallback {

    /** Waktu penghalusan (detik). Makin besar makin lembut. */
    var smoothTime = 0.25f

    /** Kecepatan zoom maksimum, dalam ln-zoom per detik (0.7 = kira-kira 2x tiap detik). */
    var maxSpeed = 0.7f

    private val lnMin = ln(minZoom)
    private val lnMax = ln(maxZoom)

    var current = 1f.coerceIn(minZoom, maxZoom)
        private set

    val target: Float get() = exp(logTarget)

    private var logTarget = ln(current)
    private var logCur = ln(current)
    private var vel = 0f
    private var lastNs = 0L
    private var running = false
    private var drive = 0f

    // Parameter yang sedang aktif (pinch memakai yang lebih longgar daripada tombol preset)
    private var activeSmooth = smoothTime
    private var activeMax = maxSpeed

    /** Pindah ke zoom [t]. Override dipakai pinch supaya jari tidak terasa "ketinggalan". */
    fun setTarget(t: Float, smoothOverride: Float? = null, maxSpeedOverride: Float? = null) {
        logTarget = ln(t.coerceIn(minZoom, maxZoom))
        activeSmooth = smoothOverride ?: smoothTime
        activeMax = maxSpeedOverride ?: maxSpeed
        ensureRunning()
    }

    /** dir: +1 zoom in, -1 zoom out. Panggil [stopDrive] saat tombol dilepas. */
    fun startDrive(dir: Float) {
        drive = dir
        activeSmooth = smoothTime
        activeMax = maxSpeed
        ensureRunning()
    }

    fun stopDrive() {
        drive = 0f
        // Rem halus tanpa memantul: target = posisi + jarak yang dibutuhkan untuk berhenti.
        logTarget = (logCur + vel * activeSmooth / 2f).coerceIn(lnMin, lnMax)
        ensureRunning()
    }

    fun stop() {
        running = false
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

        if (drive != 0f) {
            // Target berjalan di depan posisi sekarang dengan kecepatan konstan.
            logTarget = (logTarget + drive * activeMax * dt * 1.5f)
                .coerceIn(lnMin, lnMax)
                .coerceIn(logCur - activeMax * 0.6f, logCur + activeMax * 0.6f)
        }

        val st = activeSmooth.coerceAtLeast(0.03f)
        val omega = 2f / st
        val x = omega * dt
        val e = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)

        // Batasi jarak yang boleh dikejar sekaligus => batas kecepatan.
        val maxChange = activeMax * st
        val change = (logCur - logTarget).coerceIn(-maxChange, maxChange)
        val adjTarget = logCur - change
        val temp = (vel + omega * change) * dt
        vel = (vel - omega * temp) * e
        var out = adjTarget + (change + temp) * e

        // Jangan melewati target (overshoot).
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
