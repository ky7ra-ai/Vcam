package com.poco.procam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var info: DeviceInfo

    private var cam: CameraController? = null
    private var zoomer: SmoothZoom? = null
    private var videoMode = false
    private var cameraStarted = false
    private var shizukuHandled = false
    private var shizukuConnected = false
    private var permissionRequested = false
    private var primaryAction: (() -> Unit)? = null

    private val zoomChipViews = mutableListOf<Pair<Float, TextView>>()
    private var lastZoomLabel = ""
    private var pinchStartZoom = 1f
    private var pinchStartSpan = 1f

    private val ui = Handler(Looper.getMainLooper())
    private var recStart = 0L
    private val timerTick = object : Runnable {
        override fun run() {
            val sec = (SystemClock.elapsedRealtime() - recStart) / 1000
            b.recTimer.text = String.format(Locale.US, "● %02d:%02d", sec / 60, sec % 60)
            ui.postDelayed(this, 500)
        }
    }

    private val onBinder = Shizuku.OnBinderReceivedListener { runOnUiThread { evaluateShizuku() } }
    private val onDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            shizukuHandled = false
            shizukuConnected = false
            permissionRequested = false
            updateShizukuChip()
            if (!cameraStarted) evaluateShizuku()
        }
    }
    private val onPerm = Shizuku.OnRequestPermissionResultListener { _, result ->
        runOnUiThread {
            if (result == PackageManager.PERMISSION_GRANTED) {
                onShizukuGranted()
            } else {
                permissionRequested = false
                setStatus("Izin Shizuku ditolak. Tanpa izin ini, optimasi tidak aktif.", "Minta lagi") {
                    permissionRequested = true
                    Shizuku.requestPermission(ShizukuHelper.REQUEST_CODE)
                }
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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            b.topBar.setPadding(dp(12), bars.top + dp(8), dp(12), 0)
            b.bottomArea.setPadding(dp(12), 0, dp(12), bars.bottom + dp(14))
            b.setupOverlay.setPadding(dp(24), bars.top + dp(24), dp(24), bars.bottom + dp(24))
            insets
        }

        info = DeviceDetector.detect()
        b.setupInfo.text = info.summary()

        Shizuku.addBinderReceivedListenerSticky(onBinder)
        Shizuku.addBinderDeadListener(onDead)
        Shizuku.addRequestPermissionResultListener(onPerm)

        b.btnPrimary.setOnClickListener { primaryAction?.invoke() }
        b.btnSkip.setOnClickListener { proceedToCamera() }

        evaluateShizuku()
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

    private fun updateShizukuChip() {
        b.shizukuChip.text = if (shizukuConnected) "Shizuku ON" else "Shizuku OFF"
        b.shizukuChip.setTextColor(if (shizukuConnected) 0xFF7CFC9A.toInt() else 0xFFFFFFFF.toInt())
    }

    private fun evaluateShizuku() {
        if (cameraStarted || shizukuHandled) return
        when {
            !ShizukuHelper.isAvailable() ->
                setStatus(
                    "Shizuku belum aktif. Buka aplikasi Shizuku lalu tekan Start " +
                        "(lewat Wireless debugging), kemudian kembali ke sini.",
                    "Buka Shizuku"
                ) { openShizuku() }

            ShizukuHelper.granted() -> onShizukuGranted()

            Shizuku.shouldShowRequestPermissionRationale() ->
                setStatus(
                    "Izin Shizuku ditolak permanen. Aktifkan lewat Shizuku > Authorized apps.",
                    "Cek lagi"
                ) { evaluateShizuku() }

            else -> if (!permissionRequested) {
                permissionRequested = true
                setStatus("Meminta izin Shizuku...")
                Shizuku.requestPermission(ShizukuHelper.REQUEST_CODE)
            }
        }
    }

    private fun openShizuku() {
        val intent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, "Shizuku belum terpasang", Toast.LENGTH_LONG).show()
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
        }
    }

    private fun onShizukuGranted() {
        if (shizukuHandled) return
        shizukuHandled = true
        setStatus("Shizuku terhubung. Menerapkan optimasi...")
        ShizukuHelper.bind(packageName, onReady = { svc ->
            Thread {
                ShizukuHelper.applyTweaks(svc, packageName)
                runOnUiThread {
                    shizukuConnected = true
                    updateShizukuChip()
                    proceedToCamera()
                }
            }.start()
        })
    }

    private fun proceedToCamera() {
        if (cameraStarted) return
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) startCamera() else permLauncher.launch(need.toTypedArray())
    }

    // ------------------------------------------------------------ camera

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
        updateShizukuChip()

        c.onMessage = { m -> runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
        c.onRecordingChanged = { rec -> runOnUiThread { onRecordingUi(rec) } }
        c.onVideoConfigChanged = { runOnUiThread { refreshVideoChips() } }
        cam = c

        b.textureView.setAspectRatio(c.previewSize.height, c.previewSize.width)

        val z = SmoothZoom(c.zoomRange.lower, c.zoomRange.upper) { r ->
            c.setZoom(r)
            onZoomChanged(r)
        }
        zoomer = z
        buildZoomChips(c, z)
        ProPanel(this, b.proPanel, c, z)
        setupControls(c, z)
        setupPinch(z)
        onZoomChanged(z.current)

        b.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { c.open() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (b.textureView.isAvailable) c.open()
    }

    private fun newChip(text: String): TextView =
        TextView(this, null, 0, R.style.Chip).apply {
            this.text = text
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(2), 0, dp(2), 0) }
        }

    private fun buildZoomChips(c: CameraController, z: SmoothZoom) {
        b.zoomChips.removeAllViews()
        zoomChipViews.clear()
        val presets = listOf(0.6f, 1f, 2f, 3f, 5f, 8f, 10f)
            .filter { it >= c.zoomRange.lower - 0.01f && it <= c.zoomRange.upper + 0.01f }
        for (p in presets) {
            val chip = newChip(if (p == p.toInt().toFloat()) "${p.toInt()}x" else "${p}x")
            chip.setOnClickListener { z.setTarget(p) }
            b.zoomChips.addView(chip)
            zoomChipViews += p to chip
        }
    }

    private fun onZoomChanged(r: Float) {
        val label = String.format(Locale.US, "%.1fx", r)
        if (label != lastZoomLabel) {
            b.zoomLabel.text = label
            lastZoomLabel = label
        }
        for ((p, v) in zoomChipViews) {
            val active = abs(ln(r / p)) < 0.1f
            if (v.isActivated != active) v.isActivated = active
        }
    }

    private fun setupPinch(z: SmoothZoom) {
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                pinchStartZoom = z.target
                pinchStartSpan = d.currentSpan.coerceAtLeast(1f)
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                // Zoom absolut terhadap jarak jari saat mulai: tidak menumpuk error tiap frame.
                val ratio = d.currentSpan / pinchStartSpan
                z.setTarget(pinchStartZoom * ratio, smoothOverride = 0.10f, maxSpeedOverride = 2.5f)
                return true
            }
        })
        b.textureView.setOnTouchListener { v, e ->
            detector.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }

    private fun bindHold(v: View, dir: Float, z: SmoothZoom) {
        v.setOnTouchListener { view, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    z.startDrive(dir)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    z.stopDrive()
                    if (e.action == MotionEvent.ACTION_UP) view.performClick()
                }
            }
            true
        }
    }

    private fun setupControls(c: CameraController, z: SmoothZoom) {
        bindHold(b.btnZoomIn, 1f, z)
        bindHold(b.btnZoomOut, -1f, z)

        b.btnPro.setOnClickListener {
            val show = b.proScroll.visibility != View.VISIBLE
            b.proScroll.visibility = if (show) View.VISIBLE else View.GONE
            b.btnPro.isActivated = show
        }

        b.tabPhoto.setOnClickListener { setMode(c, false) }
        b.tabVideo.setOnClickListener { setMode(c, true) }

        b.btnRes.setOnClickListener {
            if (c.isRecording) return@setOnClickListener
            val s = c.settings
            s.videoIndex = (s.videoIndex + 1) % c.videoOptions.size
            val opts = c.fpsOptionsFor(s.videoIndex)
            if (s.fps !in opts) s.fps = opts.lastOrNull { it <= s.fps } ?: opts.first()
            refreshVideoChips()
        }

        b.btnFps.setOnClickListener {
            if (c.isRecording) return@setOnClickListener
            val s = c.settings
            val opts = c.fpsOptionsFor(s.videoIndex)
            s.fps = opts[(opts.indexOf(s.fps) + 1) % opts.size]
            refreshVideoChips()
        }

        b.btnStab.setOnClickListener {
            if (c.isRecording || c.stabModes.size <= 1) return@setOnClickListener
            val s = c.settings
            s.stab = c.stabModes[(c.stabModes.indexOf(s.stab) + 1) % c.stabModes.size]
            c.requestUpdate()
            refreshVideoChips()
        }

        b.btnShutter.setOnClickListener {
            when {
                !videoMode -> c.takePhoto()
                c.isRecording -> c.stopRecording()
                else -> c.startRecording()
            }
        }

        setMode(c, false)
        refreshVideoChips()
    }

    private fun setMode(c: CameraController, video: Boolean) {
        if (c.isRecording) return
        videoMode = video
        b.tabPhoto.isActivated = !video
        b.tabVideo.isActivated = video
        b.btnShutter.isSelected = video
        b.videoOptions.visibility = if (video) View.VISIBLE else View.GONE
        c.setVideoMode(video)
        b.textureView.setAspectRatio(c.previewSize.height, c.previewSize.width)
    }

    private fun refreshVideoChips() {
        val c = cam ?: return
        b.btnRes.text = c.videoLabel()
        b.btnFps.text = "${c.settings.fps} fps"
        b.btnStab.text = if (c.stabModes.size <= 1) "STAB tidak ada" else "STAB ${c.settings.stab.label}"
        b.btnStab.isEnabled = c.stabModes.size > 1
        b.btnRes.isEnabled = c.videoOptions.size > 1
        b.btnFps.isEnabled = c.fpsOptionsFor(c.settings.videoIndex).size > 1
    }

    private fun onRecordingUi(rec: Boolean) {
        b.btnShutter.isActivated = rec
        b.tabPhoto.isEnabled = !rec
        b.tabVideo.isEnabled = !rec
        ui.removeCallbacks(timerTick)
        if (rec) {
            b.btnRes.isEnabled = false
            b.btnFps.isEnabled = false
            b.btnStab.isEnabled = false
            b.recTimer.visibility = View.VISIBLE
            recStart = SystemClock.elapsedRealtime()
            ui.post(timerTick)
        } else {
            b.recTimer.visibility = View.GONE
            b.recTimer.text = ""
            refreshVideoChips()
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        cam?.let { if (b.textureView.isAvailable) it.open() }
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
