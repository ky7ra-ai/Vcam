package com.poco.procam

import android.content.Context
import android.graphics.Color
import android.hardware.camera2.CameraMetadata
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt

/** Panel mode Pro. Baris yang tidak didukung hardware otomatis dinonaktifkan. */
class ProPanel(
    private val ctx: Context,
    private val root: LinearLayout,
    private val cam: CameraController,
    private val zoom: SmoothZoom,
) {
    private val s = cam.settings

    init {
        build()
    }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun fmt(f: String, vararg a: Any) = String.format(Locale.US, f, *a)

    private fun label(t: String, widthPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        TextView(ctx).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    private fun header(t: String) {
        root.addView(TextView(ctx).apply {
            text = t
            setTextColor(0xFFFFC400.toInt())
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
        })
    }

    private fun row(
        name: String,
        enabled: Boolean,
        max: Int,
        start: Int,
        format: (Int) -> String,
        onChange: (Int) -> Unit,
    ): SeekBar {
        val line = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = if (enabled) 1f else 0.4f
        }
        val value = label(format(start), dp(70)).apply { gravity = Gravity.END }
        val bar = SeekBar(ctx).apply {
            this.max = max
            progress = start
            isEnabled = enabled
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    value.text = format(p)
                    if (fromUser) onChange(p)
                }

                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        line.addView(label(name, dp(80)))
        line.addView(bar)
        line.addView(value)
        root.addView(line)
        return bar
    }

    private fun toggle(name: String, enabled: Boolean, checked: Boolean, onChange: (Boolean) -> Unit) {
        root.addView(Switch(ctx).apply {
            text = name
            setTextColor(Color.WHITE)
            isEnabled = enabled
            isChecked = checked
            alpha = if (enabled) 1f else 0.4f
            setOnCheckedChangeListener { _, c -> onChange(c) }
        })
    }

    private fun cycle(name: String, enabled: Boolean, options: List<String>, start: Int, onSelect: (Int) -> Unit) {
        var i = start
        root.addView(Button(ctx).apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.4f
            text = "$name: ${options[i]}"
            setOnClickListener {
                i = (i + 1) % options.size
                text = "$name: ${options[i]}"
                onSelect(i)
            }
        })
    }

    private fun logMap(lo: Double, hi: Double, p: Int): Double =
        exp(ln(lo) + (ln(hi) - ln(lo)) * p / 100.0)

    private fun build() {
        // --- Eksposur manual: ISO + shutter
        header("EKSPOSUR")
        val isoR = cam.isoRange
        val expR = cam.exposureRange
        val manualOk = cam.supportsManualSensor && isoR != null && expR != null
        val isoLo = (isoR?.lower ?: 100).toDouble()
        val isoHi = (isoR?.upper ?: 3200).toDouble()
        val expLo = (expR?.lower ?: 1_000_000L).toDouble()
        val expHi = min(expR?.upper ?: 1_000_000_000L, 1_000_000_000L).toDouble()

        toggle(
            if (manualOk) "Eksposur manual (ISO + shutter)" else "Eksposur manual (tidak didukung)",
            manualOk, false
        ) { s.manualExposure = it; cam.requestUpdate() }

        row("ISO", manualOk, 100, 0, { logMap(isoLo, isoHi, it).roundToInt().toString() }) {
            s.iso = logMap(isoLo, isoHi, it).roundToInt()
            cam.requestUpdate()
        }

        val startShutter = (((ln(16_666_666.0) - ln(expLo)) / (ln(expHi) - ln(expLo))) * 100)
            .roundToInt().coerceIn(0, 100)
        s.exposureNs = logMap(expLo, expHi, startShutter).toLong()
        row("Shutter", manualOk, 100, startShutter, { p ->
            val ns = logMap(expLo, expHi, p)
            if (ns >= 500_000_000) fmt("%.1fs", ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"
        }) {
            s.exposureNs = logMap(expLo, expHi, it).toLong()
            cam.requestUpdate()
        }

        // --- Brightness (EV) untuk mode auto
        val evLo = cam.evRange.lower
        val span = cam.evRange.upper - cam.evRange.lower
        row("Brightness", span > 0, span, -evLo, { p ->
            fmt("%+.1f EV", (p + evLo) * cam.evStep)
        }) {
            s.ev = it + evLo
            cam.requestUpdate()
        }

        // --- Fokus manual
        header("FOKUS DAN WARNA")
        val minF = cam.minFocusDiopter
        row("Fokus", minF > 0f, 100, 0, { p ->
            if (p == 0) "AF" else {
                val d = minF * (p - 1) / 99f
                if (d < 0.05f) "inf" else fmt("%.0f cm", 100f / d)
            }
        }) {
            s.focusDiopter = if (it == 0) null else minF * (it - 1) / 99f
            cam.requestUpdate()
        }

        // --- Kontras
        row("Kontras", cam.supportsContrast, 200, 100, { fmt("%+.1f", (it - 100) / 100f) }) {
            s.contrast = (it - 100) / 100f
            cam.requestUpdate()
        }

        // --- White balance
        val wbAll = listOf(
            "Auto" to CameraMetadata.CONTROL_AWB_MODE_AUTO,
            "Pijar" to CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
            "Neon" to CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
            "Siang" to CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
            "Berawan" to CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        ).filter { it.second in cam.awbModes }.ifEmpty {
            listOf("Auto" to CameraMetadata.CONTROL_AWB_MODE_AUTO)
        }
        cycle("White balance", wbAll.size > 1, wbAll.map { it.first }, 0) {
            s.awbMode = wbAll[it].second
            cam.requestUpdate()
        }

        // --- Zoom
        header("ZOOM")
        // (nama, waktu penghalusan detik, kecepatan maksimum ln-zoom/detik)
        val speeds = listOf(
            Triple("Cepat", 0.12f, 1.2f),
            Triple("Halus", 0.25f, 0.7f),
            Triple("Sinematik", 0.50f, 0.35f),
        )
        zoom.smoothTime = speeds[1].second
        zoom.maxSpeed = speeds[1].third
        cycle("Kecepatan zoom", true, speeds.map { it.first }, 1) {
            zoom.smoothTime = speeds[it].second
            zoom.maxSpeed = speeds[it].third
        }
    }
}
