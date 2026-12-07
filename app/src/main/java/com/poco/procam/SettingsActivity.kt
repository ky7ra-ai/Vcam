package com.poco.procam

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraManager
import android.media.MediaCodecList
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlin.math.ln

class SettingsActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var tabRow: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView

    private var tab = 0
    private var page: String? = null
    private var direct = false

    private val camInfo: CameraInfo? by lazy {
        try {
            CameraInfo.pick(getSystemService(CAMERA_SERVICE) as CameraManager, true)
        } catch (_: Exception) {
            null
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun col(id: Int) = getColor(id)

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply {
        cornerRadius = dp(r).toFloat()
        setColor(color)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !night

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(dp(16), bars.top + dp(8), dp(16), bars.bottom)
            insets
        }

        val back = TextView(this).apply {
            text = "←"
            textSize = 26f
            setTextColor(col(R.color.set_text))
            setPadding(dp(8), dp(4), dp(16), dp(4))
            setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        }
        root.addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        titleView = TextView(this).apply {
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(R.color.set_text))
            setPadding(dp(8), dp(8), dp(8), dp(16))
        }
        root.addView(titleView)

        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(tabRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        page = intent.getStringExtra("page")
        direct = page != null
        onBackPressedDispatcher.addCallback(this) {
            if (page != null && !direct) {
                page = null
                render()
            } else finish()
        }
        render()
    }

    // ------------------------------------------------------------ kerangka

    private fun render() {
        content.removeAllViews()
        tabRow.removeAllViews()
        val sub = page
        tabRow.visibility = if (sub == null) View.VISIBLE else View.GONE
        titleView.text = when (sub) {
            null -> "Pengaturan"
            "audio" -> "Setelan audio"
            "selfie" -> "Setelan Selfie"
            "display" -> "Parameter tampilan (Foto)"
            "shizuku" -> "Shizuku"
            "zoomcurve" -> "Kurva zoom"
            else -> "Pengaturan"
        }
        if (sub == null) {
            listOf("Foto", "Video", "Umum").forEachIndexed { i, name ->
                val on = i == tab
                tabRow.addView(TextView(this).apply {
                    text = name
                    gravity = Gravity.CENTER
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(col(if (on) R.color.set_text else R.color.set_sub))
                    background = rounded(col(if (on) R.color.set_tab_active else R.color.set_tab_bg), 18)
                    setPadding(0, dp(12), 0, dp(12))
                    setOnClickListener { tab = i; render() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = if (i == 0) 0 else dp(8)
                })
            }
        }
        when (sub) {
            null -> when (tab) {
                0 -> photoTab()
                1 -> videoTab()
                else -> generalTab()
            }
            "audio" -> audioPage()
            "selfie" -> selfiePage()
            "display" -> displayPage()
            "shizuku" -> shizukuPage()
            "zoomcurve" -> zoomCurvePage()
        }
        content.addView(View(this), LinearLayout.LayoutParams(1, dp(24)))
    }

    private fun card(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(col(R.color.set_card), 22)
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        content.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
        return c
    }

    private fun add(card: LinearLayout, row: View) {
        if (card.childCount > 0) {
            card.addView(View(this).apply { setBackgroundColor(col(R.color.set_divider)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        card.addView(row)
    }

    private fun note(text: String) {
        content.addView(TextView(this).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(col(R.color.set_sub))
            setPadding(dp(8), 0, dp(8), dp(12))
        })
    }

    private fun ripple(v: View) {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        v.foreground = getDrawable(tv.resourceId)
    }

    private fun valueRow(card: LinearLayout, title: String, value: String?, enabled: Boolean = true, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, dp(16))
            alpha = if (enabled) 1f else 0.4f
            isEnabled = enabled
            setOnClickListener { if (enabled) onClick() }
        }
        ripple(row)
        row.addView(TextView(this).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(R.color.set_text))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (value != null) row.addView(TextView(this).apply {
            text = value
            textSize = 14f
            setTextColor(col(R.color.set_sub))
            setPadding(dp(8), 0, dp(4), 0)
        })
        row.addView(TextView(this).apply {
            text = "›"
            textSize = 24f
            setTextColor(col(R.color.set_sub))
        })
        add(card, row)
    }

    private fun switchRow(card: LinearLayout, title: String, desc: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
            alpha = if (enabled) 1f else 0.4f
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(R.color.set_text))
        })
        if (desc != null) texts.addView(TextView(this).apply {
            text = desc
            textSize = 13f
            setTextColor(col(R.color.set_sub))
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
        val sw = MaterialSwitch(this).apply {
            isChecked = checked
            isEnabled = enabled
            setOnCheckedChangeListener { _, c -> onChange(c) }
        }
        row.addView(sw)
        if (enabled) row.setOnClickListener { sw.toggle() }
        add(card, row)
    }

    private fun choose(title: String, labels: List<String>, current: Int, onPick: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), current) { d, w ->
                onPick(w)
                d.dismiss()
                render()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showText(title: String, text: String) {
        val tv = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun hasHevc() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
        it.isEncoder && it.supportedTypes.any { t -> t.equals("video/hevc", true) }
    }

    private fun trackFocusRow(card: LinearLayout) {
        switchRow(
            card, "Fokus pelacakan gerakan",
            "Ketuk layar untuk fokus; area fokus dipertahankan saat subjek bergerak. Ketuk 2x untuk mengunci fokus dan cahaya.",
            Prefs.trackFocus
        ) { Prefs.trackFocus = it }
    }

    // ------------------------------------------------------------ tab Foto

    private fun photoTab() {
        val info = camInfo
        val c = card()
        valueRow(c, "Jarak fokus bawaan kamera utama", "${Prefs.mainFocalMm}mm") {
            val opts = listOf(24, 26, 28, 35)
            choose("Jarak fokus bawaan", opts.map { "${it}mm" }, opts.indexOf(Prefs.mainFocalMm)) { Prefs.mainFocalMm = opts[it] }
        }
        valueRow(c, "Format gambar", if (Prefs.rawEnabled) "JPG + RAW" else "JPG") {
            choose("Format gambar", listOf("JPG", "JPG + RAW (DNG)"), if (Prefs.rawEnabled) 1 else 0) {
                if (it == 1 && info?.rawAvail != true) {
                    Toast.makeText(this, "Kamera ini tidak menyediakan RAW untuk aplikasi lain", Toast.LENGTH_LONG).show()
                } else Prefs.rawEnabled = it == 1
            }
        }
        valueRow(c, "Kualitas gambar", listOf("Tinggi", "Sedang", "Rendah")[Prefs.imageQuality]) {
            choose("Kualitas gambar", listOf("Tinggi", "Sedang", "Rendah"), Prefs.imageQuality) { Prefs.imageQuality = it }
        }
        val meter = listOf("face" to "Wajah", "matrix" to "Matriks", "center" to "Tengah", "spot" to "Titik")
        valueRow(c, "Preferensi pengukuran", meter.first { it.first == Prefs.metering }.second) {
            choose("Preferensi pengukuran", meter.map { it.second }, meter.indexOfFirst { it.first == Prefs.metering }) {
                Prefs.metering = meter[it].first
            }
        }
        valueRow(c, "Setelan Selfie", null) { page = "selfie"; render() }
        val shutter = listOf("standard" to "Standar", "fast" to "Cepat")
        valueRow(c, "Tipe rana", shutter.first { it.first == Prefs.shutterType }.second) {
            choose("Tipe rana", listOf("Standar", "Cepat (tanpa jeda rana, jika didukung)"), if (Prefs.shutterType == "fast") 1 else 0) {
                Prefs.shutterType = shutter[it].first
            }
        }
        trackFocusRow(c)
        val lens = info == null || info.distortionModes.isNotEmpty()
        switchRow(
            c, "Memperbaiki distorsi lensa",
            if (lens) "Memperbaiki distorsi lensa pada foto" else "Tidak didukung oleh kamera ini",
            Prefs.lensCorrection, lens
        ) { Prefs.lensCorrection = it }
        valueRow(c, "Parameter tampilan (Foto)", null) { page = "display"; render() }
        note("Panjang fokus bawaan memakai zoom awal agar setara nilai yang dipilih " +
            "(perkiraan dari sensor${info?.let { " ≈ %.0f mm".format(it.focalEquivMm) } ?: ""}).")
    }

    // ------------------------------------------------------------ tab Video

    private fun videoTab() {
        val info = camInfo
        val c = card()
        valueRow(c, "Pengkodean video", if (Prefs.codec == "h265") "H.265" else "H.264") {
            choose("Pengkodean video", listOf("H.264 (AVC)", "H.265 (HEVC)"), if (Prefs.codec == "h265") 1 else 0) {
                if (it == 1 && !hasHevc()) {
                    Toast.makeText(this, "Perangkat tidak punya encoder H.265", Toast.LENGTH_LONG).show()
                } else Prefs.codec = if (it == 1) "h265" else "h264"
            }
        }
        valueRow(c, "Setelan audio", null) { page = "audio"; render() }
        valueRow(c, "Kurva dan kecepatan zoom", null) { page = "zoomcurve"; render() }
        trackFocusRow(c)
        val hdr = info?.hdrProfiles.orEmpty()
        switchRow(
            c, "HDR10+",
            if (hdr.isEmpty()) "Tidak didukung oleh kamera ini untuk aplikasi lain."
            else "Rekam video HDR (memakai ${hdr.joinToString("/") { CameraInfo.hdrName(it) }} sesuai dukungan, otomatis H.265). " +
                "Video HDR hanya tampil benar di perangkat yang kompatibel.",
            Prefs.hdrVideo && hdr.isNotEmpty(), hdr.isNotEmpty()
        ) { Prefs.hdrVideo = it }
        switchRow(
            c, "Laju bingkai otomatis",
            "Kurangi laju bingkai video di lingkungan cahaya rendah secara otomatis.",
            Prefs.autoFps
        ) { Prefs.autoFps = it }
        note("Resolusi, fps, dan stabilizer diatur dari layar kamera. Jika 4K60 tidak tercapai, lihat Umum > Info kamera.")
    }

    // ------------------------------------------------------------ tab Umum

    private fun generalTab() {
        val c = card()
        switchRow(c, "Suara rana", "Bunyi saat memotret dan mulai/berhenti merekam", Prefs.shutterSound) { Prefs.shutterSound = it }
        val vol = listOf("shutter" to "Rana", "zoom" to "Zoom", "none" to "Tidak ada")
        valueRow(c, "Tombol volume", vol.first { it.first == Prefs.volumeKey }.second) {
            choose("Tombol volume", vol.map { it.second }, vol.indexOfFirst { it.first == Prefs.volumeKey }) {
                Prefs.volumeKey = vol[it].first
            }
        }
        switchRow(c, "Layar tetap menyala", "Mencegah layar mati saat kamera dibuka", Prefs.keepScreenOn) { Prefs.keepScreenOn = it }

        val d = card()
        valueRow(d, "Kurva dan kecepatan zoom", null) { page = "zoomcurve"; render() }
        valueRow(d, "Info kamera dan FPS", null) {
            showText("Info kamera", camInfo?.report() ?: "Kamera tidak terbaca")
        }
        val z = ShizukuHelper.service?.asBinder()?.pingBinder() == true
        val state = when {
            z -> "Tersambung"
            ShizukuHelper.isAvailable() && ShizukuHelper.granted() -> "Izin OK"
            ShizukuHelper.isAvailable() -> "Belum diizinkan"
            else -> "Tidak aktif"
        }
        valueRow(d, "Shizuku", state) { page = "shizuku"; render() }

        val e = card()
        valueRow(e, "Setel ulang pengaturan", null) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Setel ulang?")
                .setMessage("Semua pengaturan Vcam kembali ke bawaan.")
                .setPositiveButton("Setel ulang") { _, _ -> Prefs.reset(); render() }
                .setNegativeButton("Batal", null)
                .show()
        }
        val v = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        valueRow(e, "Versi", "Vcam $v") {}
    }

    // ------------------------------------------------------------ sub-halaman

    private fun audioPage() {
        val c = card()
        val src = listOf("auto" to "Otomatis", "camcorder" to "Mikrofon kamera", "mic" to "Mikrofon utama")
        valueRow(c, "Sumber mikrofon", src.first { it.first == Prefs.audioSource }.second) {
            choose("Sumber mikrofon", src.map { it.second }, src.indexOfFirst { it.first == Prefs.audioSource }) {
                Prefs.audioSource = src[it].first
            }
        }
        val rates = listOf(128, 192, 256, 320)
        valueRow(c, "Kualitas audio", "${Prefs.audioBitrateKbps} kbps") {
            choose("Bitrate audio", rates.map { "$it kbps" }, rates.indexOf(Prefs.audioBitrateKbps)) {
                Prefs.audioBitrateKbps = rates[it]
            }
        }
        switchRow(c, "Stereo", "Rekam audio dua saluran (jika mikrofon mendukung)", Prefs.audioStereo) { Prefs.audioStereo = it }
    }

    private fun selfiePage() {
        val c = card()
        switchRow(c, "Cermin foto selfie", "Hasil foto kamera depan dibalik seperti pratinjau", Prefs.mirrorSelfie) { Prefs.mirrorSelfie = it }
        switchRow(c, "Cermin pratinjau selfie", "Pratinjau kamera depan seperti bercermin", Prefs.mirrorSelfiePreview) { Prefs.mirrorSelfiePreview = it }
    }

    private fun displayPage() {
        val c = card()
        val grids = listOf("off" to "Mati", "3x3" to "3 × 3", "4x4" to "4 × 4", "golden" to "Rasio emas")
        valueRow(c, "Garis grid", grids.first { it.first == Prefs.grid }.second) {
            choose("Garis grid", grids.map { it.second }, grids.indexOfFirst { it.first == Prefs.grid }) {
                Prefs.grid = grids[it].first
            }
        }
    }

    private fun zoomCurvePage() {
        val presets = listOf(
            "Linear" to "0.000,0.000,1.000,1.000",
            "Halus (awal dan akhir lembut)" to "0.450,0.000,0.550,1.000",
            "Sinematik (sangat lembut)" to "0.750,0.000,0.250,1.000",
            "Mulai cepat, rem lembut" to "0.000,0.000,0.200,1.000",
            "Mulai lambat, akhir cepat" to "0.800,0.000,1.000,1.000",
        )
        val cur = Bezier.parse(Prefs.zoomCurve)
        val presetIdx = presets.indexOfFirst { Bezier.parse(it.second).sameAs(cur) }

        val c = card()
        val view = ZoomCurveView(this).apply {
            curve = cur
            avgSpeed = Prefs.zoomAvgSpeed()
        }
        c.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280)).apply {
            topMargin = dp(12); bottomMargin = dp(12)
        })

        val p = card()
        valueRow(p, "Preset kurva", if (presetIdx >= 0) presets[presetIdx].first.substringBefore(" (") else "Kustom") {
            choose("Preset kurva", presets.map { it.first }, presetIdx) { Prefs.zoomCurve = presets[it].second }
        }
        valueRow(p, "Kurva bawaan", null) { Prefs.zoomCurve = Bezier.DEFAULT.toString(); Prefs.zoomSpeed = 5; render() }

        val s = card()
        val label = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(R.color.set_text))
            setPadding(0, dp(16), 0, dp(4))
        }
        fun refresh() {
            val sp = Prefs.zoomAvgSpeed()
            val sec = (ln(5f) / sp).coerceIn(0.35f, 5f)
            label.text = "Kecepatan: level ${Prefs.zoomSpeed} · 1x → 5x ≈ ${"%.1f".format(sec)} dtk"
            view.avgSpeed = sp
        }
        refresh()
        s.addView(label)
        s.addView(SeekBar(this).apply {
            max = 9
            progress = Prefs.zoomSpeed.coerceIn(1, 10) - 1
            setPadding(dp(4), dp(6), dp(4), dp(16))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    Prefs.zoomSpeed = v + 1
                    refresh()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // Saat titik kontrol digeser, simpan; preset tidak di-render ulang agar tidak mengganggu drag.
        view.onChange = { Prefs.zoomCurve = it.toString() }

        note("Geser dua titik biru untuk membentuk kurva. Titik putih menunjukkan gerak zoom 1x ke 5x. " +
            "Kurva dan kecepatan berlaku untuk zoom lewat tombol 0.6x / 1x / 2x dst dan tombol volume. " +
            "Cubit dua jari mengikuti gerak jari Anda sehingga tidak memakai kurva. Mode Sinematik dua kali lebih lambat.")
    }

    private fun shizukuPage() {
        val c = card()
        c.addView(TextView(this).apply {
            text = ShizukuHelper.diagnostics(this@SettingsActivity)
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextColor(col(R.color.set_text))
            setPadding(0, dp(14), 0, dp(14))
        })
        val a = card()
        valueRow(a, "Minta izin Shizuku", null) {
            val ok = ShizukuHelper.isAvailable() && ShizukuHelper.requestPermission()
            Toast.makeText(this, if (ok) "Permintaan dikirim" else "Shizuku belum berjalan", Toast.LENGTH_SHORT).show()
        }
        valueRow(a, "Hubungkan ulang layanan", null) {
            if (!ShizukuHelper.isAvailable() || !ShizukuHelper.granted()) {
                Toast.makeText(this, "Shizuku belum aktif atau belum diizinkan", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Menghubungkan...", Toast.LENGTH_SHORT).show()
                ShizukuHelper.bind(
                    packageName,
                    onReady = { s ->
                        Thread {
                            ShizukuHelper.applyTweaks(s, packageName)
                            runOnUiThread { Toast.makeText(this, "Tersambung", Toast.LENGTH_SHORT).show(); render() }
                        }.start()
                    },
                    onFail = { err -> runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show(); render() } },
                )
            }
        }
        valueRow(a, "Buka aplikasi Shizuku", null) {
            val i = packageManager.getLaunchIntentForPackage(ShizukuHelper.MANAGER_PKG)
            try {
                startActivity(i ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            } catch (_: ActivityNotFoundException) {
            }
        }
        valueRow(a, "Diagnostik kamera sistem", null) {
            Toast.makeText(this, "Membaca dari sistem...", Toast.LENGTH_SHORT).show()
            Thread {
                val out = ShizukuHelper.cameraDump()
                runOnUiThread { showText("Kamera (dumpsys via Shizuku)", out) }
            }.start()
        }
        valueRow(a, "Log optimasi", null) {
            showText("Log optimasi", ShizukuHelper.tweakLog.ifBlank { "Belum ada." })
        }
        note("Jika dialog izin tidak muncul di HyperOS, buka Shizuku > Aplikasi yang diizinkan lalu aktifkan Vcam. " +
            "Shizuku tidak membuka fitur kamera tersembunyi; ia memberi akses shell untuk izin dan diagnostik.")
    }

    override fun onResume() {
        super.onResume()
        render()
    }
}
