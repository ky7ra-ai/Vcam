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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.poco.procam.databinding.ActivityMainBinding
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var info: DeviceInfo

    private var cam: CameraController? = null
    private var zoomer: SmoothZoom? = null
    private var videoMode = false
    private var cameraStarted = false
    private var shizukuHandled = false
    private var permissionRequested = false
    private var primaryAction: (() -> Unit)? = null

    private val ui = Handler(Looper.getMainLooper())
    private var recStart = 0L
    private val timerTick = object : Runnable {
        override fun run() {
            val sec = (SystemClock.elapsedRealtime() - recStart) / 1000
            b.recTimer.text = "REC %02d:%02d".format(sec / 60, sec % 60)
            ui.postDelayed(this, 500)
        }
    }

    private val onBinder = Shizuku.OnBinderReceivedListener { runOnUiThread { evaluateShizuku() } }
    private val onDead = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            shizukuHandled = false
            permissionRequested = false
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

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
                runOnUiThread { proceedToCamera() }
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

        c.onMessage = { m -> runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
        c.onRecordingChanged = { rec -> runOnUiThread { onRecordingUi(rec) } }
        cam = c

        b.textureView.setAspectRatio(c.previewSize.height, c.previewSize.width)

        val z = SmoothZoom(c.zoomRange.lower, c.zoomRange.upper) { r ->
            c.setZoom(r)
            b.zoomLabel.text = "%.1fx".format(r)
        }
        zoomer = z
        buildZoomChips(c, z)
        ProPanel(this, b.proPanel, c, z)
        setupControls(c)
        setupPinch(z)

        b.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { c.open() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (b.textureView.isAvailable) c.open()
    }

    private fun buildZoomChips(c: CameraController, z: SmoothZoom) {
        b.zoomChips.removeAllViews()
        val presets = listOf(0.6f, 1f, 2f, 3f, 5f, 8f, 10f)
            .filter { it >= c.zoomRange.lower - 0.01f && it <= c.zoomRange.upper + 0.01f }
        for (p in presets) {
            val chip = Button(this).apply {
                text = if (p == p.toInt().toFloat()) "${p.toInt()}x" else "${p}x"
                setTextColor(0xFFFFFFFF.toInt())
                setOnClickListener { z.setTarget(p) }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            b.zoomChips.addView(chip)
        }
    }

    private fun setupPinch(z: SmoothZoom) {
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                z.setTarget(z.target * d.scaleFactor, 0.08f)
                return true
            }
        })
        b.textureView.setOnTouchListener { v, e ->
            detector.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }

    private fun setupControls(c: CameraController) {
        b.btnPro.setOnClickListener {
            b.proScroll.visibility = if (b.proScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        b.btnMode.setOnClickListener {
            if (c.isRecording) return@setOnClickListener
            videoMode = !videoMode
            b.btnMode.text = if (videoMode) "VIDEO" else "FOTO"
            b.btnRes.visibility = if (videoMode) View.VISIBLE else View.GONE
            b.btnFps.visibility = if (videoMode) View.VISIBLE else View.GONE
            c.setVideoMode(videoMode)
            b.textureView.setAspectRatio(c.previewSize.height, c.previewSize.width)
        }

        b.btnRes.setOnClickListener {
            if (c.isRecording) return@setOnClickListener
            c.settings.video4k = !c.settings.video4k
            b.btnRes.text = if (c.settings.video4k) "4K" else "1080p"
        }

        b.btnFps.setOnClickListener {
            if (c.isRecording) return@setOnClickListener
            val opts = c.fpsOptions
            val next = opts[(opts.indexOf(c.settings.fps) + 1) % opts.size]
            c.settings.fps = next
            b.btnFps.text = "${next}fps"
        }
        b.btnFps.text = "${c.settings.fps}fps"

        b.btnShutter.setOnClickListener {
            when {
                !videoMode -> c.takePhoto()
                c.isRecording -> c.stopRecording()
                else -> c.startRecording()
            }
        }
    }

    private fun onRecordingUi(rec: Boolean) {
        b.btnShutter.isActivated = rec
        b.btnMode.isEnabled = !rec
        b.btnRes.isEnabled = !rec
        b.btnFps.isEnabled = !rec
        ui.removeCallbacks(timerTick)
        if (rec) {
            recStart = SystemClock.elapsedRealtime()
            ui.post(timerTick)
        } else {
            b.recTimer.text = ""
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
