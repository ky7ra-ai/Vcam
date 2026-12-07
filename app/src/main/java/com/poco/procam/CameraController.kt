package com.poco.procam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.media.MediaActionSound
import android.media.MediaCodecInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ProSettings {
    var mode = CamMode.PHOTO
    var manualExposure = false
    var iso = 100
    var exposureNs = 16_666_666L
    var ev = 0

    /** null = autofocus. Nilai diopter: 0 = tak terhingga, makin besar makin dekat. */
    var focusDiopter: Float? = null
    var awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO

    /** -1..1 */
    var contrast = 0f
    var zoom = 1f
    var stab = StabMode.OFF
    var fps = 30
    var videoIndex = 0
    var flash = FlashMode.OFF
    var aspect = Aspect.R43
    var photoSizeIdx = 0
    var aeAfLock = false
}

private class PendingShot(val count: Int, val params: PhotoSaver.Params) {
    val parts = ArrayList<ByteArray>()
}

class CameraController(
    private val ctx: Context,
    private val textureView: AutoFitTextureView,
) {
    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera").also { it.start() }
    private val handler = Handler(thread.looper)
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    val settings = ProSettings()
    var onMessage: (String) -> Unit = {}
    var onRecordingChanged: (Boolean) -> Unit = {}
    var onVideoConfigChanged: () -> Unit = {}
    var onFpsMeasured: (Int) -> Unit = {}
    var onCameraChanged: () -> Unit = {}
    var onShotSaved: (Uri) -> Unit = {}

    @Volatile
    var isRecording = false
        private set

    @Volatile
    var info: CameraInfo = CameraInfo.pick(manager, true)
        private set

    // Properti pintas untuk panel Pro
    val zoomRange get() = info.zoomRange
    val isoRange get() = info.isoRange
    val exposureRange get() = info.exposureRange
    val evRange get() = info.evRange
    val evStep get() = info.evStep
    val minFocusDiopter get() = info.minFocusDiopter
    val supportsManualSensor get() = info.supportsManualSensor
    val supportsContrast get() = info.supportsContrast
    val awbModes get() = info.awbModes
    val stabModes get() = info.stabModes
    val videoOptions get() = info.videoOptions
    val fpsOptions get() = info.fpsOptions

    val hasFront: Boolean = CameraInfo.hasFront(manager)

    @Volatile
    var previewSize: Size = Size(1440, 1080)
        private set

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var repeatingBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var rawSuppressed = false
    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var recordUri: Uri? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private val updatePending = AtomicBoolean(false)
    private val pending = ConcurrentLinkedQueue<PendingShot>()
    private val rawResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private val rawImages = ConcurrentHashMap<Long, Image>()
    private var afRegion: MeteringRectangle? = null
    private var prevFps = 30
    private var hdrAttempt = 0
    private var forceH264 = false
    private var frames = 0
    private var fpsStart = 0L
    private var lowFpsChecks = 0

    private val sound: MediaActionSound by lazy {
        MediaActionSound().also {
            it.load(MediaActionSound.SHUTTER_CLICK)
            it.load(MediaActionSound.START_VIDEO_RECORDING)
            it.load(MediaActionSound.STOP_VIDEO_RECORDING)
        }
    }

    init {
        settings.aspect = runCatching { Aspect.valueOf(Prefs.aspect) }.getOrDefault(Aspect.R43)
        settings.photoSizeIdx = Prefs.photoSizeIdx
        settings.mode = runCatching { CamMode.valueOf(Prefs.lastMode) }.getOrDefault(CamMode.PHOTO)
        initForCamera()
    }

    private fun initForCamera() {
        val s = settings
        val i = info
        s.iso = i.isoRange?.lower ?: 100
        s.videoIndex = Prefs.videoRes.coerceIn(0, i.videoOptions.lastIndex)
        s.fps = if (Prefs.videoFps in i.fpsOptions) Prefs.videoFps else 30
        val saved = StabMode.values().firstOrNull { it.name == Prefs.stab }
        s.stab = saved?.takeIf { it in i.stabModes }
            ?: listOf(StabMode.OIS_EIS, StabMode.STANDARD, StabMode.OIS).firstOrNull { it in i.stabModes }
            ?: StabMode.OFF
        s.flash = FlashMode.OFF
        s.focusDiopter = null
        s.manualExposure = false
        s.ev = 0
        s.aeAfLock = false
        afRegion = null
        s.zoom = defaultZoom()
        if (s.mode == CamMode.CINEMATIC) {
            prevFps = s.fps
            s.fps = if (24 in i.fpsOptions) 24 else 30
        }
    }

    /** Zoom awal: menyesuaikan "jarak fokus bawaan kamera utama" (Pengaturan > Foto). */
    fun defaultZoom(): Float {
        val native = info.focalEquivMm
        if (!info.back || native !in 18f..32f) return 1f
        val r = Prefs.mainFocalMm / native
        if (r in 0.97f..1.03f) return 1f
        return r.coerceIn(max(1f, info.zoomRange.lower), info.zoomRange.upper)
    }

    // ---------------------------------------------------------------- mode / foto

    private fun swHdrActive(): Boolean =
        Prefs.hdrPhoto && !info.hasSceneHdr && info.evStep > 0f && info.evRange.upper > 0 &&
            (settings.mode == CamMode.PHOTO || settings.mode == CamMode.PRO)

    /** Batas piksel untuk pemrosesan yang memakan memori (HDR software, potret). */
    fun capMp(): Float? = if (settings.mode == CamMode.PORTRAIT || swHdrActive()) 13.5f else null

    fun photoSizes(): List<PhotoSize> = info.photoSizes(settings.aspect, capMp())

    fun currentPhotoSize(): PhotoSize {
        val l = photoSizes()
        return l[settings.photoSizeIdx.coerceIn(0, l.lastIndex)]
    }

    fun setMode(m: CamMode) {
        if (isRecording || m == settings.mode) return
        val old = settings.mode
        val capBefore = capMp()
        settings.mode = m
        Prefs.lastMode = m.name
        if (m == CamMode.CINEMATIC) {
            prevFps = settings.fps
            settings.fps = if (24 in fpsOptions) 24 else 30
        } else if (old == CamMode.CINEMATIC) {
            settings.fps = prevFps
        }
        afRegion = null
        settings.aeAfLock = false
        val restart = old.video != m.video || capBefore != capMp() ||
            (m == CamMode.PHOTO || m == CamMode.PRO) != (old == CamMode.PHOTO || old == CamMode.PRO)
        handler.post { if (device != null) { if (restart) startPreview() else updateRepeating() } }
    }

    fun setAspect(a: Aspect) {
        settings.aspect = a
        Prefs.aspect = a.name
        settings.photoSizeIdx = settings.photoSizeIdx.coerceIn(0, photoSizes().lastIndex)
        handler.post { if (device != null && !isRecording) startPreview() }
    }

    fun setPhotoSizeIdx(i: Int) {
        settings.photoSizeIdx = i
        Prefs.photoSizeIdx = i
        handler.post { if (device != null && !isRecording) startPreview() }
    }

    /** Dipanggil saat HDR foto / RAW / pengaturan lain yang mengubah session berubah. */
    fun reconfigure() {
        settings.photoSizeIdx = settings.photoSizeIdx.coerceIn(0, photoSizes().lastIndex)
        handler.post { if (device != null && !isRecording) startPreview() }
    }

    fun nextFlash(): FlashMode {
        val opts = if (settings.mode.video) listOf(FlashMode.OFF, FlashMode.TORCH)
        else listOf(FlashMode.OFF, FlashMode.AUTO, FlashMode.ON, FlashMode.TORCH)
        val n = opts[(opts.indexOf(settings.flash) + 1) % opts.size]
        settings.flash = n
        requestUpdate()
        return n
    }

    // ---------------------------------------------------------------- lifecycle

    fun open() {
        handler.post { openInternal() }
    }

    @SuppressLint("MissingPermission")
    private fun openInternal() {
        if (device != null) return
        try {
            manager.openCamera(info.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    startPreview()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    onMessage("Kamera error ($error)")
                }
            }, handler)
        } catch (e: Exception) {
            onMessage("Gagal membuka kamera: ${e.message}")
        }
    }

    fun close() {
        handler.post { closeInternal() }
    }

    private fun closeInternal() {
        stopRecordingInternal()
        closeSession()
        device?.close()
        device = null
        imageReader?.close()
        imageReader = null
        rawReader?.close()
        rawReader = null
        rawResults.clear()
        rawImages.clear()
        pending.clear()
    }

    fun release() {
        handler.post {
            closeInternal()
            thread.quitSafely()
        }
        worker.shutdown()
    }

    fun switchCamera() {
        if (isRecording) return
        handler.post {
            closeInternal()
            try {
                info = CameraInfo.pick(manager, !info.back)
            } catch (e: Exception) {
                onMessage("Kamera tidak tersedia")
                return@post
            }
            initForCamera()
            openInternal()
            ui.post { onCameraChanged() }
        }
    }

    private fun closeSession() {
        repeatingBuilder = null
        try { session?.close() } catch (_: Exception) {}
        session = null
    }

    // ---------------------------------------------------------------- preview

    private fun createSession(
        d: CameraDevice,
        outs: List<OutputConfiguration>,
        cb: CameraCaptureSession.StateCallback,
        params: CaptureRequest? = null,
    ) {
        val sc = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outs, Executor { r -> handler.post(r) }, cb
        )
        if (params != null) sc.sessionParameters = params
        d.createCaptureSession(sc)
    }

    private fun startPreview() {
        val d = device ?: return
        val tex = textureView.surfaceTexture ?: return
        closeSession()
        val s = settings
        val video = s.mode.video
        val wide = video || s.aspect == Aspect.R169
        val is4k60 = video && s.fps > 30 && info.videoOptions[s.videoIndex].label == "4K"
        previewSize = info.previewFor(if (wide) 16 else 4, if (wide) 9 else 3, if (is4k60) 1280 else 1920)
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val ps = Surface(tex)
        previewSurface = ps

        val aw = if (video) 9 else s.aspect.h
        val ah = if (video) 16 else s.aspect.w
        val mirrorPrev = !info.back && Prefs.mirrorSelfiePreview
        val pw = previewSize.width
        val ph = previewSize.height
        ui.post {
            textureView.setViewAspect(aw, ah)
            textureView.setBuffer(ph, pw, mirrorPrev)
        }

        val outs = mutableListOf(OutputConfiguration(ps))
        imageReader?.close(); imageReader = null
        rawReader?.close(); rawReader = null
        rawResults.clear(); rawImages.clear()
        if (!video) {
            val size = currentPhotoSize().capture
            val ir = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 4)
            ir.setOnImageAvailableListener({ r -> onJpegAvailable(r) }, handler)
            imageReader = ir
            outs += OutputConfiguration(ir.surface)
            val rs = info.rawSize
            if (Prefs.rawEnabled && rs != null && !rawSuppressed && (s.mode == CamMode.PHOTO || s.mode == CamMode.PRO)) {
                val rr = ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 3)
                rr.setOnImageAvailableListener({ r -> onRawAvailable(r) }, handler)
                rawReader = rr
                outs += OutputConfiguration(rr.surface)
            }
        }
        try {
            createSession(d, outs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    session = sess
                    updateRepeating()
                }

                override fun onConfigureFailed(sess: CameraCaptureSession) {
                    if (rawReader != null) {
                        rawSuppressed = true
                        onMessage("RAW tidak bisa dipakai bersama JPEG di mode ini, RAW dimatikan")
                        startPreview()
                    } else onMessage("Konfigurasi preview gagal")
                }
            })
        } catch (e: Exception) {
            onMessage("Preview gagal: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- settings -> request

    fun setZoom(ratio: Float) {
        settings.zoom = ratio
        requestUpdate()
    }

    /** Boleh dipanggil berkali-kali per frame; dikoalesi jadi satu update. */
    fun requestUpdate() {
        if (updatePending.compareAndSet(false, true)) {
            handler.post {
                updatePending.set(false)
                updateRepeating()
            }
        }
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            frames++
            val now = SystemClock.elapsedRealtime()
            if (fpsStart == 0L) { fpsStart = now; frames = 0; return }
            if (now - fpsStart >= 1000) {
                val fps = (frames * 1000f / (now - fpsStart)).roundToInt()
                frames = 0
                fpsStart = now
                if (isRecording) {
                    onFpsMeasured(fps)
                    if (settings.fps > 30 && fps < settings.fps * 0.75f) {
                        lowFpsChecks++
                        if (lowFpsChecks == 2) {
                            onMessage(
                                "HP hanya mengirim ~$fps fps (diminta ${settings.fps}). " +
                                    "Coba matikan Stabilizer atau pakai H.265."
                            )
                        }
                    }
                }
            }
        }
    }

    private fun updateRepeating() {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            val b = repeatingBuilder ?: d.createCaptureRequest(
                if (isRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            ).also { nb ->
                nb.addTarget(ps)
                if (isRecording) recorderSurface?.let { nb.addTarget(it) }
                repeatingBuilder = nb
            }
            applySettings(b, false)
            s.setRepeatingRequest(b.build(), previewCb, handler)
        } catch (_: Exception) {
            if (isRecording && settings.stab == StabMode.CINEMATIC) {
                settings.stab = if (StabMode.STANDARD in stabModes) StabMode.STANDARD else StabMode.OFF
                repeatingBuilder = null
                onMessage("Stabilizer Sinematik gagal, beralih ke ${settings.stab.label}")
                ui.post { onVideoConfigChanged() }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> CaptureRequest.Builder.setOrClear(key: CaptureRequest.Key<T>, v: T?) {
        set(key, v as T)
    }

    private fun cropRect(): Rect {
        val a = info.activeArray
        val lower = info.zoomRange.lower
        val zr = max(1f, settings.zoom / (if (lower < 1f) lower else 1f))
        val w = (a.width() / zr).toInt()
        val h = (a.height() / zr).toInt()
        val l = a.left + (a.width() - w) / 2
        val t = a.top + (a.height() - h) / 2
        return Rect(l, t, l + w, t + h)
    }

    private fun regionAt(nx: Float, ny: Float, size: Float): MeteringRectangle {
        val c = cropRect()
        val half = (c.width() * size / 2).toInt()
        val cx = c.left + (nx * c.width()).toInt()
        val cy = c.top + (ny * c.height()).toInt()
        val l = (cx - half).coerceIn(c.left, c.right - 2 * half)
        val t = (cy - half).coerceIn(c.top, c.bottom - 2 * half)
        return MeteringRectangle(l, t, 2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    private fun meteringRegion(): MeteringRectangle? = when (Prefs.metering) {
        "center" -> regionAt(0.5f, 0.5f, 0.5f)
        "spot" -> regionAt(0.5f, 0.5f, 0.08f)
        else -> null
    }

    private fun applySettings(b: CaptureRequest.Builder, still: Boolean) {
        val s = settings
        val i = info
        val mode = s.mode
        val photoLike = !mode.video
        val manual = s.manualExposure && i.supportsManualSensor && i.isoRange != null && i.exposureRange != null

        val scene = when {
            manual || mode.video -> -1
            mode == CamMode.NIGHT && i.hasSceneNight -> CameraMetadata.CONTROL_SCENE_MODE_NIGHT
            (mode == CamMode.PHOTO || mode == CamMode.PRO) && Prefs.hdrPhoto && i.hasSceneHdr ->
                CameraMetadata.CONTROL_SCENE_MODE_HDR
            mode == CamMode.PORTRAIT && i.hasScenePortrait -> CameraMetadata.CONTROL_SCENE_MODE_PORTRAIT
            mode == CamMode.PORTRAIT && i.hasSceneFace -> CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY
            else -> -1
        }
        if (scene >= 0) {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
            b.set(CaptureRequest.CONTROL_SCENE_MODE, scene)
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        }
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom.coerceIn(zoomRange.lower, zoomRange.upper))

        if (manual) {
            val iso = i.isoRange!!
            val exp = i.exposureRange!!
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            var ns = s.exposureNs
            if (isRecording || mode.video) ns = min(ns, 1_000_000_000L / s.fps)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, s.iso.coerceIn(iso.lower, iso.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns.coerceIn(exp.lower, exp.upper))
        } else {
            val aeMode = if (still && photoLike && i.flashAvailable) when (s.flash) {
                FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            } else CameraMetadata.CONTROL_AE_MODE_ON
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.ev.coerceIn(evRange.lower, evRange.upper))
            b.set(CaptureRequest.CONTROL_AE_LOCK, s.aeAfLock)
        }
        b.set(
            CaptureRequest.FLASH_MODE,
            if (s.flash == FlashMode.TORCH && i.flashAvailable) CameraMetadata.FLASH_MODE_TORCH
            else CameraMetadata.FLASH_MODE_OFF
        )

        val fd = s.focusDiopter
        if (fd != null && i.minFocusDiopter > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd.coerceIn(0f, i.minFocusDiopter))
        } else {
            b.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (mode.video) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        }
        if (i.maxAfRegions > 0) b.setOrClear(CaptureRequest.CONTROL_AF_REGIONS, afRegion?.let { arrayOf(it) })
        if (i.maxAeRegions > 0) {
            val r = afRegion ?: meteringRegion()
            b.setOrClear(CaptureRequest.CONTROL_AE_REGIONS, r?.let { arrayOf(it) })
        }

        b.set(CaptureRequest.CONTROL_AWB_MODE, s.awbMode)

        if (Prefs.metering == "face" && CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in i.faceModes) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }
        if (mode == CamMode.NIGHT && CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in i.nrModes) {
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        }
        if (i.distortionModes.isNotEmpty()) {
            val want = when {
                !Prefs.lensCorrection -> CameraMetadata.DISTORTION_CORRECTION_MODE_OFF
                still -> CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                else -> CameraMetadata.DISTORTION_CORRECTION_MODE_FAST
            }
            val pick = if (want in i.distortionModes) want
            else i.distortionModes.firstOrNull { it != CameraMetadata.DISTORTION_CORRECTION_MODE_OFF }
                ?.takeIf { Prefs.lensCorrection }
            if (pick != null) b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, pick)
        }

        if (s.contrast != 0f && i.supportsContrast) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, contrastCurve(s.contrast))
        }

        applyStabilization(b)

        if (mode.video) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, i.fpsRangeFor(s.fps, Prefs.autoFps))
        } else if (mode == CamMode.NIGHT && !still) {
            // Izinkan eksposur lebih lama di pratinjau (lebih terang).
            i.fpsRanges.filter { it.upper in 24..30 }.minByOrNull { it.lower }?.let {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
        }
    }

    private fun eisValueFor(m: StabMode): Int = when (m) {
        StabMode.STANDARD, StabMode.OIS_EIS ->
            if (info.eisAvail) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        StabMode.CINEMATIC -> when {
            info.previewStabAvail -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            info.eisAvail -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
    }

    /** OIS aktif sejak pratinjau video; EIS hanya saat merekam (supaya FOV pratinjau tidak melompat). */
    private fun applyStabilization(b: CaptureRequest.Builder) {
        if (!settings.mode.video) return
        val m = settings.stab
        if (info.oisAvail) {
            val ois = m == StabMode.OIS || m == StabMode.OIS_EIS || m == StabMode.CINEMATIC
            b.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (ois) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (isRecording && (info.eisAvail || info.previewStabAvail)) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisValueFor(m))
        }
    }

    /** Kurva S ringan: c>0 menambah kontras, c<0 menurunkan. */
    private fun contrastCurve(c: Float): TonemapCurve {
        val n = 33
        val pts = FloatArray(n * 2)
        for (i in 0 until n) {
            val x = i / (n - 1f)
            val smooth = x * x * (3f - 2f * x)
            pts[2 * i] = x
            pts[2 * i + 1] = (x + c * (smooth - x)).coerceIn(0f, 1f)
        }
        return TonemapCurve(pts, pts, pts)
    }

    // ---------------------------------------------------------------- fokus sentuh

    private fun displayToSensor(dx: Float, dy: Float): PointF = when (info.sensorOrientation) {
        90 -> PointF(dy, 1f - dx)
        270 -> PointF(1f - dy, dx)
        180 -> PointF(1f - dx, 1f - dy)
        else -> PointF(dx, dy)
    }

    private fun afTrigger(start: Boolean) {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applySettings(b, false)
            b.set(
                CaptureRequest.CONTROL_AF_TRIGGER,
                if (start) CameraMetadata.CONTROL_AF_TRIGGER_START else CameraMetadata.CONTROL_AF_TRIGGER_CANCEL
            )
            s.capture(b.build(), null, handler)
        } catch (_: Exception) {
        }
    }

    /** Ketuk untuk fokus dan ukur cahaya di titik (koordinat view). */
    fun tapFocus(viewX: Float, viewY: Float) {
        if (settings.focusDiopter != null) return
        val bp = textureView.mapToBuffer(viewX, viewY)
        handler.post {
            val sp = displayToSensor(bp.x, bp.y)
            afRegion = regionAt(sp.x, sp.y, 0.14f)
            settings.aeAfLock = false
            afTrigger(true)
            updateRepeating()
            if (!Prefs.trackFocus) {
                handler.postDelayed({
                    afRegion = null
                    afTrigger(false)
                    updateRepeating()
                }, 3500)
            }
        }
    }

    /** Ketuk dua kali: kunci / lepas kunci AE dan AF. Mengembalikan status kunci baru. */
    fun toggleLock(viewX: Float, viewY: Float): Boolean {
        val lock = !settings.aeAfLock
        val bp = textureView.mapToBuffer(viewX, viewY)
        handler.post {
            if (lock) {
                val sp = displayToSensor(bp.x, bp.y)
                afRegion = regionAt(sp.x, sp.y, 0.14f)
                settings.aeAfLock = true
                afTrigger(true)
            } else {
                settings.aeAfLock = false
                afRegion = null
                afTrigger(false)
            }
            updateRepeating()
        }
        return lock
    }

    // ---------------------------------------------------------------- foto

    private fun onJpegAvailable(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return
        val bytes = try {
            val buf = img.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            img.close()
        }
        val shot = pending.peek() ?: return
        shot.parts += bytes
        if (shot.parts.size >= shot.count) {
            pending.poll()
            if (shot.count > 1 || shot.params.portrait) onMessage("Memproses foto...")
            worker.execute {
                val (uri, msg) = PhotoSaver.process(ctx, shot.parts, shot.params)
                onMessage(msg)
                uri?.let { onShotSaved(it) }
            }
        }
    }

    private fun onRawAvailable(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return
        rawImages[img.timestamp] = img
        tryDng(img.timestamp)
    }

    private fun tryDng(ts: Long) {
        val res = rawResults[ts]
        val img = rawImages[ts]
        if (res != null && img != null) {
            rawResults.remove(ts)
            rawImages.remove(ts)
            val chars = info.chars
            val orient = info.sensorOrientation
            worker.execute {
                val msg = PhotoSaver.saveDng(ctx, chars, res, img, orient)
                img.close()
                onMessage(msg)
            }
        }
    }

    private val stillCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            if (request.tag == "raw") {
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                if (ts != null) {
                    rawResults[ts] = result
                    tryDng(ts)
                }
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure,
        ) {
            pending.poll()
            onMessage("Pengambilan foto gagal")
        }
    }

    fun takePhoto() {
        handler.post {
            if (isRecording || device == null || session == null || imageReader == null) return@post
            if (pending.size >= 2) {
                onMessage("Masih memproses foto sebelumnya")
                return@post
            }
            val flashNeeded = info.flashAvailable && !settings.manualExposure &&
                (settings.flash == FlashMode.AUTO || settings.flash == FlashMode.ON)
            if (flashNeeded) {
                runPrecapture()
                handler.postDelayed({ doCapture() }, 700)
            } else doCapture()
        }
    }

    private fun runPrecapture() {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applySettings(b, true)
            b.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
            )
            s.capture(b.build(), null, handler)
        } catch (_: Exception) {
        }
    }

    private fun evForStops(stops: Float): Int =
        (stops / info.evStep).roundToInt().coerceIn(info.evRange.lower, info.evRange.upper)

    private fun doCapture() {
        val d = device ?: return
        val s = session ?: return
        val ir = imageReader ?: return
        val st = settings
        val i = info
        val ps = currentPhotoSize()
        val hdrSw = swHdrActive()
        val portrait = st.mode == CamMode.PORTRAIT
        val mirror = !i.back && Prefs.mirrorSelfie
        val heavy = hdrSw || portrait || mirror ||
            ps.outW < ps.capture.width || ps.outH < ps.capture.height
        val params = PhotoSaver.Params(
            ps.capture.width, ps.capture.height, ps.outW, ps.outH,
            i.sensorOrientation, mirror, Prefs.jpegQuality, hdrSw, portrait,
        )
        val count = if (hdrSw) 3 else 1
        val raw = rawReader?.takeIf { count == 1 }
        val evs: List<Int?> = if (hdrSw) listOf(evForStops(-2f), 0, evForStops(2f)) else listOf(null)
        try {
            val reqs = ArrayList<CaptureRequest>()
            for (ev in evs) {
                val template = if (Prefs.shutterType == "fast") CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG
                else CameraDevice.TEMPLATE_STILL_CAPTURE
                val b = try {
                    d.createCaptureRequest(template)
                } catch (_: Exception) {
                    d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                }
                b.addTarget(ir.surface)
                if (raw != null) {
                    b.addTarget(raw.surface)
                    b.setTag("raw")
                }
                applySettings(b, true)
                b.set(CaptureRequest.JPEG_ORIENTATION, i.sensorOrientation)
                b.set(CaptureRequest.JPEG_QUALITY, (if (heavy) 97 else Prefs.jpegQuality).toByte())
                if (ev != null) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                reqs += b.build()
            }
            pending.add(PendingShot(count, params))
            if (Prefs.shutterSound) sound.play(MediaActionSound.SHUTTER_CLICK)
            if (count == 1) s.capture(reqs[0], stillCb, handler) else s.captureBurst(reqs, stillCb, handler)
        } catch (e: Exception) {
            pending.poll()
            onMessage("Gagal mengambil foto: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- video

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun videoLabel(): String = videoOptions[settings.videoIndex.coerceIn(videoOptions.indices)].label

    private fun hdrCandidates(): List<Long> =
        if (Build.VERSION.SDK_INT >= 33 && Prefs.hdrVideo) info.hdrProfiles else emptyList()

    private fun hevcProfileFor(p: Long): Int = when (p) {
        android.hardware.camera2.params.DynamicRangeProfiles.HDR10_PLUS ->
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        android.hardware.camera2.params.DynamicRangeProfiles.HDR10 ->
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        else -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
    }

    /** HDR yang akan dicoba untuk rekaman saat ini (null = SDR). */
    fun activeHdrName(): String? = hdrCandidates().getOrNull(hdrAttempt)?.let { CameraInfo.hdrName(it) }

    fun startRecording() {
        handler.post {
            hdrAttempt = 0
            forceH264 = false
            startRecordingInternal()
        }
    }

    private fun audioSources(): List<Int> = when (Prefs.audioSource) {
        "mic" -> listOf(MediaRecorder.AudioSource.MIC)
        "camcorder" -> listOf(MediaRecorder.AudioSource.CAMCORDER)
        else -> listOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC)
    }

    private fun makeRecorder(pfd: ParcelFileDescriptor, size: Size, fps: Int, hdr: Long?): MediaRecorder {
        var last: Exception? = null
        val hevc = hdr != null || (Prefs.codec == "h265" && !forceH264)
        for (channels in listOf(if (Prefs.audioStereo) 2 else 1, 1).distinct()) {
            for (src in audioSources()) {
                val rec = MediaRecorder(ctx)
                try {
                    rec.setAudioSource(src)
                    rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    rec.setOutputFile(pfd.fileDescriptor)
                    val factor = (if (hevc) 0.10 else 0.15) * (if (hdr != null) 1.25 else 1.0)
                    val br = (size.width.toLong() * size.height * fps * factor).toLong()
                        .coerceIn(4_000_000L, 120_000_000L)
                    rec.setVideoEncodingBitRate(br.toInt())
                    rec.setVideoFrameRate(fps)
                    rec.setVideoSize(size.width, size.height)
                    rec.setVideoEncoder(
                        if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264
                    )
                    if (hdr != null && Build.VERSION.SDK_INT >= 33) {
                        rec.setVideoEncodingProfileLevel(
                            hevcProfileFor(hdr), MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                        )
                    }
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    rec.setAudioEncodingBitRate(Prefs.audioBitrateKbps * 1000)
                    rec.setAudioSamplingRate(48_000)
                    rec.setAudioChannels(channels)
                    rec.setOrientationHint(info.sensorOrientation)
                    rec.prepare()
                    return rec
                } catch (e: Exception) {
                    last = e
                    rec.release()
                }
            }
        }
        throw last ?: IllegalStateException("MediaRecorder gagal")
    }

    private fun startRecordingInternal() {
        val d = device ?: return
        val ps = previewSurface ?: return
        if (isRecording || recorder != null) return
        val st = settings
        val opt = videoOptions[st.videoIndex.coerceIn(videoOptions.indices)]
        val fps = st.fps
        val hdr = hdrCandidates().getOrNull(hdrAttempt)
        try {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "VCAM_${timestamp()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Vcam")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("MediaStore menolak")
            recordUri = uri
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("Tidak bisa membuka file")
            recordPfd = pfd

            val rec = try {
                makeRecorder(pfd, opt.size, fps, hdr)
            } catch (e: Exception) {
                abortRecording()
                when {
                    hdr != null -> {
                        hdrAttempt++
                        onMessage("Encoder menolak ${CameraInfo.hdrName(hdr)}, mencoba opsi lain")
                        startRecordingInternal()
                    }
                    Prefs.codec == "h265" && !forceH264 -> {
                        forceH264 = true
                        onMessage("Encoder H.265 gagal, memakai H.264")
                        startRecordingInternal()
                    }
                    else -> {
                        onMessage("Gagal menyiapkan rekaman: ${e.message}")
                        startPreview()
                    }
                }
                return
            }
            recorder = rec
            recorderSurface = rec.surface

            closeSession()
            lowFpsChecks = 0
            frames = 0
            fpsStart = 0L
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    isRecording = true
                    updateRepeating()
                    try {
                        rec.start()
                        if (Prefs.shutterSound) sound.play(MediaActionSound.START_VIDEO_RECORDING)
                        onRecordingChanged(true)
                    } catch (e: Exception) {
                        onMessage("Rekaman gagal mulai: ${e.message}")
                        abortRecording()
                        startPreview()
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    abortRecording()
                    fallbackVideoConfig()
                }
            }
            val recCfg = OutputConfiguration(rec.surface)
            if (hdr != null && Build.VERSION.SDK_INT >= 33) recCfg.setDynamicRangeProfile(hdr)
            val sp = try {
                if (info.eisAvail || info.previewStabAvail) {
                    d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).also {
                        it.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisValueFor(st.stab))
                    }.build()
                } else null
            } catch (_: Exception) {
                null
            }
            createSession(d, listOf(OutputConfiguration(ps), recCfg), callback, sp)
        } catch (e: Exception) {
            onMessage("Gagal mulai rekam: ${e.message}")
            abortRecording()
            startPreview()
        }
    }

    /** Konfigurasi ditolak hardware: coba HDR lain/SDR, lalu turunkan fps, lalu resolusi. */
    private fun fallbackVideoConfig() {
        val st = settings
        val hdr = hdrCandidates()
        if (hdr.isNotEmpty() && hdrAttempt < hdr.size) {
            hdrAttempt++
            onMessage(
                if (hdrAttempt < hdr.size) "Profil HDR ditolak, mencoba ${CameraInfo.hdrName(hdr[hdrAttempt])}"
                else "HDR tidak didukung pada kombinasi ini, merekam SDR"
            )
        } else if (st.fps > 30) {
            onMessage("${videoLabel()} ${st.fps}fps ditolak HP, turun ke 30fps")
            st.fps = 30
        } else if (st.videoIndex < videoOptions.lastIndex) {
            st.videoIndex += 1
            onMessage("Resolusi sebelumnya tidak didukung, turun ke ${videoLabel()}")
        } else {
            onMessage("Perangkat tidak mendukung konfigurasi rekaman ini")
            startPreview()
            return
        }
        ui.post { onVideoConfigChanged() }
        startRecordingInternal()
    }

    fun stopRecording() {
        handler.post {
            stopRecordingInternal()
            startPreview()
        }
    }

    /** Batalkan rekaman yang belum jalan: lepas recorder dan hapus file kosong. */
    private fun abortRecording() {
        isRecording = false
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        recorderSurface = null
        try { recordPfd?.close() } catch (_: Exception) {}
        recordPfd = null
        recordUri?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
        recordUri = null
    }

    private fun stopRecordingInternal() {
        val rec = recorder
        val was = isRecording
        if (rec == null && !was) return
        isRecording = false
        try {
            session?.stopRepeating()
            session?.abortCaptures()
        } catch (_: Exception) {}
        var valid = true
        if (rec != null) {
            try {
                rec.stop()
            } catch (_: RuntimeException) {
                valid = false
                onMessage("Rekaman terlalu singkat, tidak disimpan")
            }
            try { rec.reset() } catch (_: Exception) {}
            rec.release()
        }
        recorder = null
        recorderSurface = null
        try { recordPfd?.close() } catch (_: Exception) {}
        recordPfd = null
        val uri = recordUri
        recordUri = null
        uri?.let {
            try {
                if (valid) {
                    val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    ctx.contentResolver.update(it, cv, null, null)
                } else {
                    ctx.contentResolver.delete(it, null, null)
                }
            } catch (_: Exception) {}
        }
        if (was) {
            if (Prefs.shutterSound) sound.play(MediaActionSound.STOP_VIDEO_RECORDING)
            onRecordingChanged(false)
            if (valid) {
                onMessage("Video tersimpan di Movies/Vcam")
                uri?.let { onShotSaved(it) }
            }
        }
    }
}
