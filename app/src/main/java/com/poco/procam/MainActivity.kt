package com.poco.procam

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.SurfaceTexture
import android.media.MediaCodecList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.poco.procam.databinding.ActivityMainBinding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var info: DeviceInfo

    private var cam: CameraController? = null
    private var zoomer: SmoothZoom? = null
    private var cameraStarted = false
    private var shizukuHandled = false
    private var permissionRequested = false
    private var primaryAction: (() -> Unit)? = null
    private var lastUri: Uri? = null
    private var measuredFps = 0

    private val zoomChipViews = mutableListOf<Pair<Float, TextView>>()
    private val modeViews = mutableMapOf<CamMode, TextView>()
    private var pinchStartZoom = 1f
    private var pinchStartSpan = 1f

    private val ui = Handler(Looper.getMainLooper())
    private var recStart = 0L
    private val timerTick = object : Runnable {
        override fun run() {
            val sec = (SystemClock.elapsedRealtime() - recStart) / 1000
            val fps = if (measuredFps > 0) " · $measuredFps fps" else ""
            b.recTimer.text = String.format(Locale.US, "● %02d:%02d%s", sec / 60, sec % 60, fps)
            ui.postDelayed(this, 500)
        }
    }

    private val onBinder = Shizuku.OnBinderReceivedListener { runOnUiThread { evaluateShizuku() } }
    private val onDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            shizukuHandled = false
            permissionRequested = false
            updateDot()
            evaluateShizuku()
        }
    }
    private val onPerm = Shizuku.OnRequestPermissionResultListener { _, result ->
        runOnUiThread {
            if (result == PackageManager.PERMISSION_GRANTED) {
                onShizukuGranted()
            } else {
                permissionRequested = false
                setStatus(
                    "Izin Shizuku ditolak. Aktifkan manual: buka Shizuku > Aplikasi yang diizinkan > Vcam.",
                    "Minta lagi"
                ) { askPermission() }
                refreshDiag()
            }
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res.values.all { it }) startCamera()
            else setStatus("Izin kamera dan mikrofon dibutuhkan untuk lanjut.", "Coba lagi") { proceedToCamera() }
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            b.topBar.setPadding(dp(14), bars.top + dp(8), dp(14), 0)
            (b.quickScroll.layoutParams as android.widget.FrameLayout.LayoutParams).topMargin =
                bars.top + dp(60)
            b.quickScroll.requestLayout()
            b.bottomArea.setPadding(dp(14), 0, dp(14), bars.bottom + dp(14))
            b.setupBox.setPadding(dp(24), bars.top + dp(16), dp(24), bars.bottom + dp(24))
            insets
        }

        info = DeviceDetector.detect()
        b.setupInfo.text = info.summary()

        Shizuku.addBinderReceivedListenerSticky(onBinder)
        Shizuku.addBinderDeadListener(onDead)
        Shizuku.addRequestPermissionResultListener(onPerm)

        b.btnPrimary.setOnClickListener { primaryAction?.invoke() }
        b.btnSecondary.setOnClickListener { openShizuku() }
        b.btnSkip.setOnClickListener { proceedToCamera() }
        b.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        b.textureView.addOnLayoutChangeListener { v, l, t, r, bt, _, _, _, _ ->
            b.overlay.setPreviewRect(l.toFloat(), t.toFloat(), r.toFloat(), bt.toFloat())
        }

        updateDot()
        // evaluateShizuku() dipanggil dari onResume().
    }

    // ------------------------------------------------------------ setup / Shizuku

    private fun setStatus(text: String, primaryLabel: String? = null, action: (() -> Unit)? = null) {
        b.setupStatus.text = text
        primaryAction = action
        if (primaryLabel != null && action != null) {
            b.btnPrimary.text = primaryLabel
            b.btnPrimary.visibility = View.VISIBLE
        } else {
            b.btnPrimary.visibility = View.GONE
        }
    }

    private fun refreshDiag() {
        b.setupDiag.text = ShizukuHelper.diagnostics(this)
    }

    /** Titik status: abu = mati, kuning = izin ada tapi layanan belum tersambung, hijau = tersambung. */
    private fun updateDot() {
        val state = when {
            ShizukuHelper.service?.asBinder()?.pingBinder() == true -> 2
            ShizukuHelper.isAvailable() && ShizukuHelper.granted() -> 1
            else -> 0
        }
        val color = when (state) {
            2 -> 0xFF4CD964.toInt()
            1 -> 0xFFFFC400.toInt()
            else -> 0xFF8E8E96.toInt()
        }
        b.shizukuDot.imageTintList = ColorStateList.valueOf(color)
    }

    private fun evaluateShizuku() {
        refreshDiag()
        updateDot()
        if (cameraStarted || shizukuHandled) return
        b.btnSecondary.visibility = View.VISIBLE
        when {
            !ShizukuHelper.isAvailable() -> {
                val inst = ShizukuHelper.installed(this)
                setStatus(
                    if (!inst) "Shizuku belum terpasang. Pasang dulu, lalu tekan Start lewat Wireless debugging."
                    else "Shizuku belum berjalan. Buka Shizuku, tekan Start, lalu kembali ke sini.",
                    "Cek lagi"
                ) { evaluateShizuku() }
            }

            ShizukuHelper.granted() -> onShizukuGranted()

            Shizuku.shouldShowRequestPermissionRationale() ->
                setStatus(
                    "Izin ditolak permanen. Buka Shizuku > Aplikasi yang diizinkan, lalu aktifkan Vcam.",
                    "Cek lagi"
                ) { evaluateShizuku() }

            else -> askPermission()
        }
    }

    private fun askPermission() {
        if (permissionRequested) return
        permissionRequested = true
        setStatus(
            "Meminta izin Shizuku... Jika dialog tidak muncul (HyperOS sering memblokirnya), " +
                "buka Shizuku > Aplikasi yang diizinkan, lalu aktifkan Vcam.",
            "Minta izin lagi"
        ) { permissionRequested = false; askPermission() }
        if (!ShizukuHelper.requestPermission()) {
            permissionRequested = false
            refreshDiag()
        }
    }

    private fun openShizuku() {
        val intent = packageManager.getLaunchIntentForPackage(ShizukuHelper.MANAGER_PKG)
        if (intent != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, "Shizuku belum terpasang", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            } catch (_: ActivityNotFoundException) {
            }
        }
    }

    private fun onShizukuGranted() {
        if (shizukuHandled) return
        shizukuHandled = true
        setStatus("Izin Shizuku diterima. Menghubungkan layanan...")
        refreshDiag()
        ShizukuHelper.bind(
            packageName,
            onReady = { svc ->
                Thread {
                    ShizukuHelper.applyTweaks(svc, packageName)
                    runOnUiThread {
                        updateDot()
                        refreshDiag()
                        proceedToCamera()
                    }
                }.start()
            },
            onFail = { err ->
                runOnUiThread {
                    updateDot()
                    refreshDiag()
                    setStatus("Izin OK, tetapi layanan shell gagal: $err\nKamera tetap dibuka tanpa optimasi.")
                    ui.postDelayed({ proceedToCamera() }, 2500)
                }
            },
        )
    }

    private fun proceedToCamera() {
        if (cameraStarted) return
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) startCamera() else permLauncher.launch(need.toTypedArray())
    }

    // ------------------------------------------------------------ kamera

    private fun startCamera() {
        if (cameraStarted) return
        val c = try {
            CameraController(this, b.textureView)
        } catch (e: Exception) {
            setStatus("Kamera tidak bisa diinisialisasi: ${e.message}")
            return
        }
        cameraStarted = true
        b.setupOverlay.visibility = View.GONE
        cam = c

        c.onMessage = { m -> runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
        c.onRecordingChanged = { rec -> runOnUiThread { onRecordingUi(rec) } }
        c.onVideoConfigChanged = { runOnUiThread { rebuildQuickRow() } }
        c.onFpsMeasured = { f -> runOnUiThread { measuredFps = f } }
        c.onCameraChanged = { runOnUiThread { onCameraSwitched(c) } }
        c.onShotSaved = { uri -> runOnUiThread { setThumb(uri) } }

        buildModes(c)
        buildZoom(c)
        setupControls(c)
        setupGestures(c)
        applyModeUi(c)
        applyPrefsUi(c)

        b.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { c.open() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (b.textureView.isAvailable) c.open()
        Thread { latestMedia()?.let { u -> runOnUiThread { setThumb(u) } } }.start()
    }

    private fun applyPrefsUi(c: CameraController) {
        b.overlay.grid = Prefs.grid
        applyZoomSpeed(c)
        if (Prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.btnFlip.visibility = if (c.hasFront) View.VISIBLE else View.INVISIBLE
        updateFlashIcon(c)
        rebuildQuickRow()
    }

    private fun onCameraSwitched(c: CameraController) {
        buildZoom(c)
        updateFlashIcon(c)
        rebuildQuickRow()
        applyModeUi(c)
    }

    // ------------------------------------------------------------ zoom

    private fun buildZoom(c: CameraController) {
        zoomer?.stop()
        val z = SmoothZoom(c.zoomRange.lower, c.zoomRange.upper, c.settings.zoom) { r ->
            c.setZoom(r)
            onZoomChanged(r)
        }
        zoomer = z
        applyZoomSpeed(c)
        b.proPanel.removeAllViews()
        ProPanel(this, b.proPanel, c, z)
        applyZoomSpeed(c)

        b.zoomChips.removeAllViews()
        zoomChipViews.clear()
        val presets = listOf(0.6f, 1f, 2f, 3f, 5f, 8f, 10f)
            .filter { it >= c.zoomRange.lower - 0.01f && it <= c.zoomRange.upper + 0.01f }
        for (p in presets) {
            val chip = newChip(zoomText(p))
            chip.setOnClickListener { z.animateTo(if (p == 1f) c.defaultZoom() else p) }
            b.zoomChips.addView(chip)
            zoomChipViews += p to chip
        }
        onZoomChanged(z.current)
    }

    private fun applyZoomSpeed(c: CameraController) {
        val z = zoomer ?: return
        // Kecepatan dan kurva dari Pengaturan > Kurva zoom; mode Sinematik dua kali lebih lambat.
        val cine = c.settings.mode == CamMode.CINEMATIC
        val f = if (cine) 0.5f else 1f
        val base = Prefs.zoomAvgSpeed()
        z.curve = Bezier.parse(Prefs.zoomCurve)
        z.avgSpeed = base * f
        z.maxSpeed = base * 0.75f * f
        z.smoothTime = if (cine) 0.50f else 0.25f
    }

    private fun zoomText(r: Float): String =
        if (abs(r - r.roundToInt()) < 0.05f) "${r.roundToInt()}x" else String.format(Locale.US, "%.1fx", r)

    private fun onZoomChanged(r: Float) {
        if (zoomChipViews.isEmpty()) return
        val nearest = zoomChipViews.minByOrNull { abs(ln(r / it.first)) }?.second
        for ((p, v) in zoomChipViews) {
            val active = v === nearest
            if (v.isActivated != active) v.isActivated = active
            val t = if (active) zoomText(r) else zoomText(p)
            if (v.text.toString() != t) v.text = t
        }
    }

    // ------------------------------------------------------------ gestur

    private fun setupGestures(c: CameraController) {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                pinchStartZoom = zoomer?.target ?: 1f
                pinchStartSpan = d.currentSpan.coerceAtLeast(1f)
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomer?.setTarget(
                    pinchStartZoom * (d.currentSpan / pinchStartSpan),
                    smoothOverride = 0.10f, maxSpeedOverride = 2.5f,
                )
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (c.settings.mode != CamMode.PRO || c.settings.focusDiopter == null) {
                    c.tapFocus(e.x, e.y)
                    b.overlay.showFocus(e.x + b.textureView.left, e.y + b.textureView.top, false)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val locked = c.toggleLock(e.x, e.y)
                b.overlay.showFocus(e.x + b.textureView.left, e.y + b.textureView.top, locked)
                Toast.makeText(
                    this@MainActivity, if (locked) "AE/AF terkunci" else "AE/AF dilepas", Toast.LENGTH_SHORT
                ).show()
                return true
            }
        })
        b.textureView.setOnTouchListener { v, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) taps.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }

    // ------------------------------------------------------------ mode, opsi cepat

    private fun newChip(text: String): TextView =
        TextView(this, null, 0, R.style.Chip).apply {
            this.text = text
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(3), 0, dp(3), 0) }
        }

    private fun addChip(text: String, enabled: Boolean = true, active: Boolean = false, onClick: () -> Unit) {
        val v = newChip(text)
        v.isEnabled = enabled
        v.isActivated = active
        v.setOnClickListener { onClick() }
        b.quickRow.addView(v)
    }

    private fun buildModes(c: CameraController) {
        b.modeRow.removeAllViews()
        modeViews.clear()
        for (m in CamMode.values()) {
            val tv = TextView(this).apply {
                text = m.label
                textSize = 13f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(getColorStateList(R.color.mode_text))
                setPadding(dp(14), dp(6), dp(14), dp(6))
                isActivated = c.settings.mode == m
                setOnClickListener { selectMode(c, m) }
            }
            modeViews[m] = tv
            b.modeRow.addView(tv)
        }
    }

    private fun selectMode(c: CameraController, m: CamMode) {
        if (c.isRecording) return
        c.setMode(m)
        applyModeUi(c)
    }

    private fun applyModeUi(c: CameraController) {
        val m = c.settings.mode
        for ((k, v) in modeViews) v.isActivated = k == m
        b.btnShutter.isSelected = m.video
        if (m.video && c.settings.flash != FlashMode.OFF && c.settings.flash != FlashMode.TORCH) {
            c.settings.flash = FlashMode.OFF
        }
        applyZoomSpeed(c)
        updateFlashIcon(c)
        if (m == CamMode.PRO) b.proScroll.visibility = View.VISIBLE
        rebuildQuickRow()
        modeViews[m]?.let { v ->
            b.modeScroll.post {
                b.modeScroll.smoothScrollTo(v.left - (b.modeScroll.width - v.width) / 2, 0)
            }
        }
    }

    private fun rebuildQuickRow() {
        val c = cam ?: return
        val s = c.settings
        val m = s.mode
        val rec = c.isRecording
        b.quickRow.removeAllViews()
        if (!m.video) {
            addChip(s.aspect.label, !rec) {
                val all = Aspect.values()
                c.setAspect(all[(all.indexOf(s.aspect) + 1) % all.size])
                rebuildQuickRow()
            }
            val sizes = c.photoSizes()
            addChip(c.currentPhotoSize().label, sizes.size > 1) {
                c.setPhotoSizeIdx((s.photoSizeIdx + 1) % sizes.size)
                rebuildQuickRow()
            }
            if (m == CamMode.PHOTO || m == CamMode.PRO) {
                addChip("HDR", true, Prefs.hdrPhoto) {
                    Prefs.hdrPhoto = !Prefs.hdrPhoto
                    c.reconfigure()
                    Toast.makeText(
                        this,
                        if (!Prefs.hdrPhoto) "HDR mati"
                        else if (c.info.hasSceneHdr) "HDR bawaan perangkat aktif"
                        else "HDR software aktif (3 foto digabung, jaga ponsel tetap diam)",
                        Toast.LENGTH_SHORT
                    ).show()
                    rebuildQuickRow()
                }
            }
            if (m == CamMode.PORTRAIT) {
                addChip("Blur latar", false, true) {}
            }
        } else {
            addChip(c.videoLabel(), !rec && c.videoOptions.size > 1) {
                s.videoIndex = (s.videoIndex + 1) % c.videoOptions.size
                Prefs.videoRes = s.videoIndex
                c.reconfigure()
                rebuildQuickRow()
            }
            addChip("${s.fps} fps", !rec) {
                val o = c.fpsOptions
                s.fps = o[(o.indexOf(s.fps) + 1) % o.size]
                if (m != CamMode.CINEMATIC) Prefs.videoFps = s.fps
                c.reconfigure()
                rebuildQuickRow()
            }
            if (c.info.hdrProfiles.isNotEmpty()) {
                addChip("HDR", !rec, Prefs.hdrVideo) {
                    Prefs.hdrVideo = !Prefs.hdrVideo
                    rebuildQuickRow()
                }
            }
            addChip(
                if (c.stabModes.size <= 1) "STAB -" else "STAB ${s.stab.label}",
                !rec && c.stabModes.size > 1,
            ) {
                val l = c.stabModes
                s.stab = l[(l.indexOf(s.stab) + 1) % l.size]
                Prefs.stab = s.stab.name
                c.requestUpdate()
                rebuildQuickRow()
            }
            val hevc = Prefs.codec == "h265" || (Prefs.hdrVideo && c.info.hdrProfiles.isNotEmpty())
            addChip(if (hevc) "H.265" else "H.264", !rec) {
                if (Prefs.codec == "h264" && !hasHevcEncoder()) {
                    Toast.makeText(this, "Perangkat tidak punya encoder H.265", Toast.LENGTH_SHORT).show()
                } else {
                    Prefs.codec = if (Prefs.codec == "h265") "h264" else "h265"
                }
                rebuildQuickRow()
            }
        }
        addChip("PRO", true, b.proScroll.visibility == View.VISIBLE) {
            b.proScroll.visibility = if (b.proScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            rebuildQuickRow()
        }
    }

    private fun hasHevcEncoder(): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any {
            it.isEncoder && it.supportedTypes.any { t -> t.equals("video/hevc", true) }
        }

    private fun updateFlashIcon(c: CameraController) {
        b.btnFlash.visibility = if (c.info.flashAvailable) View.VISIBLE else View.INVISIBLE
        b.btnFlash.setImageResource(
            when (c.settings.flash) {
                FlashMode.OFF -> R.drawable.ic_flash_off
                FlashMode.AUTO -> R.drawable.ic_flash_auto
                FlashMode.ON -> R.drawable.ic_flash_on
                FlashMode.TORCH -> R.drawable.ic_flash_torch
            }
        )
    }

    private fun setupControls(c: CameraController) {
        b.btnFlash.setOnClickListener {
            c.nextFlash()
            updateFlashIcon(c)
        }
        b.btnFlip.setOnClickListener { c.switchCamera() }
        b.btnShutter.setOnClickListener { shutter(c) }
        b.btnGallery.setOnClickListener {
            val u = lastUri ?: return@setOnClickListener
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(u, contentResolver.getType(u))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Tidak ada aplikasi galeri", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shutter(c: CameraController) {
        when {
            !c.settings.mode.video -> c.takePhoto()
            c.isRecording -> c.stopRecording()
            else -> {
                measuredFps = 0
                c.startRecording()
            }
        }
    }

    private fun onRecordingUi(rec: Boolean) {
        b.btnShutter.isActivated = rec
        ui.removeCallbacks(timerTick)
        modeViews.values.forEach { it.alpha = if (rec) 0.4f else 1f }
        b.btnFlip.alpha = if (rec) 0.4f else 1f
        if (rec) {
            b.recTimer.visibility = View.VISIBLE
            recStart = SystemClock.elapsedRealtime()
            ui.post(timerTick)
        } else {
            b.recTimer.visibility = View.GONE
            b.recTimer.text = ""
        }
        rebuildQuickRow()
    }

    // ------------------------------------------------------------ galeri

    private fun setThumb(uri: Uri) {
        lastUri = uri
        Thread {
            val bm = try {
                contentResolver.loadThumbnail(uri, Size(160, 160), null)
            } catch (_: Exception) {
                null
            }
            runOnUiThread { if (bm != null) b.btnGallery.setImageBitmap(bm) }
        }.start()
    }

    private fun latestMedia(): Uri? {
        fun q(base: Uri, path: String): Pair<Long, Uri>? {
            contentResolver.query(
                base,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$path%"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { c ->
                if (c.moveToFirst()) return c.getLong(1) to ContentUris.withAppendedId(base, c.getLong(0))
            }
            return null
        }
        return try {
            listOfNotNull(
                q(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "DCIM/Vcam"),
                q(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/Vcam"),
            ).maxByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------ tombol volume

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val c = cam
        if (c != null && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            when (Prefs.volumeKey) {
                "shutter" -> {
                    if (event.repeatCount == 0) shutter(c)
                    return true
                }
                "zoom" -> {
                    zoomer?.startDrive(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1f else -1f)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (cam != null && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            when (Prefs.volumeKey) {
                "zoom" -> { zoomer?.stopDrive(); return true }
                "shutter" -> return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    // ------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        val c = cam
        if (c != null) {
            applyPrefsUi(c)
            if (b.textureView.isAvailable) c.open()
        } else {
            evaluateShizuku()
        }
        updateDot()
    }

    override fun onPause() {
        zoomer?.stop()
        cam?.close()
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacks(timerTick)
        Shizuku.removeBinderReceivedListener(onBinder)
        Shizuku.removeBinderDeadListener(onDead)
        Shizuku.removeRequestPermissionResultListener(onPerm)
        cam?.release()
        super.onDestroy()
    }
}
