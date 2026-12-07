package com.poco.procam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

enum class StabMode(val label: String) {
    OFF("Mati"),
    STANDARD("Standar"),
    OIS("OIS"),
    OIS_EIS("OIS + EIS"),
    CINEMATIC("Sinematik"),
}

data class VideoOption(val label: String, val size: Size)

class ProSettings {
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
}

class CameraController(
    private val ctx: Context,
    private val textureView: AutoFitTextureView,
) {
    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera").also { it.start() }
    private val handler = Handler(thread.looper)

    val settings = ProSettings()
    var onMessage: (String) -> Unit = {}
    var onRecordingChanged: (Boolean) -> Unit = {}

    /** Dipanggil saat resolusi / fps / stabilizer berubah otomatis (fallback). */
    var onVideoConfigChanged: () -> Unit = {}

    @Volatile
    var isRecording = false
        private set

    @Volatile
    private var videoMode = false

    val cameraId: String = pickBackCamera()
    val chars: CameraCharacteristics = manager.getCameraCharacteristics(cameraId)
    private val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    val sensorOrientation: Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    val zoomRange: Range<Float> =
        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    val isoRange: Range<Int>? = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val exposureRange: Range<Long>? = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val evRange: Range<Int> =
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float =
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    val minFocusDiopter: Float =
        chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val supportsManualSensor: Boolean =
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    val supportsContrast: Boolean =
        chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            ?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true
    val awbModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        ?: intArrayOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)

    // ------------------------------------------------------------ stabilizer (sesuai hardware)

    private val videoStabModes: IntArray =
        chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
    private val eisAvail = videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
    private val previewStabAvail = Build.VERSION.SDK_INT >= 33 &&
        videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
    private val oisAvail =
        chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

    val stabModes: List<StabMode> = buildList {
        add(StabMode.OFF)
        if (eisAvail) add(StabMode.STANDARD)
        if (oisAvail) add(StabMode.OIS)
        if (eisAvail && oisAvail) add(StabMode.OIS_EIS)
        if (previewStabAvail) add(StabMode.CINEMATIC)
    }

    // ------------------------------------------------------------ opsi video (sesuai hardware)

    private val fpsRanges: Array<Range<Int>> =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()

    val videoOptions: List<VideoOption> = buildVideoOptions()

    private fun buildVideoOptions(): List<VideoOption> {
        val all = map.getOutputSizes(MediaRecorder::class.java).orEmpty()
        val sizes169 = all.filter { it.width * 9 == it.height * 16 }
        val wanted = listOf(3840 to "4K", 1920 to "1080p", 1280 to "720p")
        val list = wanted.mapNotNull { (w, label) ->
            sizes169.firstOrNull { it.width == w }?.let { VideoOption(label, it) }
        }
        if (list.isNotEmpty()) return list
        val best = sizes169.maxByOrNull { it.width } ?: all.maxByOrNull { it.width * it.height }!!
        return listOf(VideoOption("${best.height}p", best))
    }

    /** fps yang benar-benar didukung untuk resolusi ke-[index] di perangkat ini. */
    fun fpsOptionsFor(index: Int): List<Int> {
        val size = videoOptions[index.coerceIn(videoOptions.indices)].size
        val minDur = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        val maxFps = if (minDur > 0) 1_000_000_000.0 / minDur + 0.5 else 30.0
        return listOf(24, 30, 60)
            .filter { f -> f <= maxFps && fpsRanges.any { it.upper == f } }
            .ifEmpty { listOf(30) }
    }

    fun videoLabel(): String = videoOptions[settings.videoIndex.coerceIn(videoOptions.indices)].label

    // ------------------------------------------------------------ ukuran preview / foto

    private val photoPreview: Size = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
        .maxByOrNull { it.width }
        ?: map.getOutputSizes(SurfaceTexture::class.java).first()
    private val videoPreview: Size = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        .filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
        .maxByOrNull { it.width }
        ?: photoPreview
    private val jpegSize: Size = map.getOutputSizes(ImageFormat.JPEG).orEmpty()
        .filter { it.width * 3 == it.height * 4 }
        .maxByOrNull { it.width * it.height }
        ?: map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width * it.height }!!

    @Volatile
    var previewSize: Size = photoPreview
        private set

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var repeatingBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var recordUri: Uri? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private val updatePending = AtomicBoolean(false)

    init {
        settings.iso = isoRange?.lower ?: 100
        settings.videoIndex = 0
        val fpsList = fpsOptionsFor(0)
        settings.fps = if (30 in fpsList) 30 else fpsList.first()
        settings.stab = listOf(StabMode.OIS_EIS, StabMode.STANDARD, StabMode.OIS)
            .firstOrNull { it in stabModes } ?: StabMode.OFF
    }

    private fun pickBackCamera(): String {
        val candidates = manager.cameraIdList.filter { id ->
            val c = manager.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true
        }
        // Logical multi-camera biasanya punya rentang zoom paling lebar.
        return candidates.maxByOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f
        } ?: error("Kamera belakang tidak ditemukan")
    }

    // ---------------------------------------------------------------- lifecycle

    @SuppressLint("MissingPermission")
    fun open() {
        if (device != null) return
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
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
        handler.post {
            stopRecordingInternal()
            closeSession()
            device?.close()
            device = null
            imageReader?.close()
            imageReader = null
        }
    }

    fun release() {
        close()
        handler.post { thread.quitSafely() }
    }

    private fun closeSession() {
        repeatingBuilder = null
        try { session?.close() } catch (_: Exception) {}
        session = null
    }

    /** Ganti mode foto/video. Preview 4:3 untuk foto, 16:9 untuk video. */
    fun setVideoMode(video: Boolean) {
        videoMode = video
        previewSize = if (video) videoPreview else photoPreview
        handler.post { if (device != null && !isRecording) startPreview() }
    }

    // ---------------------------------------------------------------- preview

    @Suppress("DEPRECATION")
    private fun startPreview() {
        val d = device ?: return
        val tex = textureView.surfaceTexture ?: return
        closeSession()
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val ps = Surface(tex)
        previewSurface = ps

        imageReader?.close()
        val ir = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        ir.setOnImageAvailableListener({ reader ->
            val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                savePhoto(bytes)
            } finally {
                img.close()
            }
        }, handler)
        imageReader = ir

        try {
            d.createCaptureSession(listOf(ps, ir.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    updateRepeating()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onMessage("Konfigurasi preview gagal")
                }
            }, handler)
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

    private fun updateRepeating() {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            // Builder dipakai ulang: update zoom 60x/detik jadi jauh lebih ringan.
            val b = repeatingBuilder ?: d.createCaptureRequest(
                if (isRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            ).also { nb ->
                nb.addTarget(ps)
                if (isRecording) recorderSurface?.let { nb.addTarget(it) }
                repeatingBuilder = nb
            }
            applySettings(b)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (_: Exception) {
            if (isRecording && settings.stab == StabMode.CINEMATIC) {
                settings.stab = if (StabMode.STANDARD in stabModes) StabMode.STANDARD else StabMode.OFF
                repeatingBuilder = null
                onMessage("Stabilizer Sinematik gagal, beralih ke ${settings.stab.label}")
                onVideoConfigChanged()
            }
        }
    }

    private fun applySettings(b: CaptureRequest.Builder) {
        val s = settings
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom.coerceIn(zoomRange.lower, zoomRange.upper))

        val iso = isoRange
        val exp = exposureRange
        if (s.manualExposure && supportsManualSensor && iso != null && exp != null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            var ns = s.exposureNs
            if (isRecording) ns = min(ns, 1_000_000_000L / s.fps)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, s.iso.coerceIn(iso.lower, iso.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns.coerceIn(exp.lower, exp.upper))
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.ev.coerceIn(evRange.lower, evRange.upper))
        }

        val fd = s.focusDiopter
        if (fd != null && minFocusDiopter > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd.coerceIn(0f, minFocusDiopter))
        } else {
            b.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (isRecording) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        }

        b.set(CaptureRequest.CONTROL_AWB_MODE, s.awbMode)

        if (s.contrast != 0f && supportsContrast) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, contrastCurve(s.contrast))
        }

        applyStabilization(b)

        if (isRecording) {
            fpsRanges.filter { it.upper == s.fps }.maxByOrNull { it.lower }?.let {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
        }
    }

    private fun eisValueFor(m: StabMode): Int = when (m) {
        StabMode.STANDARD, StabMode.OIS_EIS ->
            if (eisAvail) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        StabMode.CINEMATIC -> when {
            previewStabAvail -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            eisAvail -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
    }

    /** OIS aktif sejak preview mode video; EIS hanya saat merekam (supaya FOV preview tidak melompat). */
    private fun applyStabilization(b: CaptureRequest.Builder) {
        if (!videoMode) return
        val m = settings.stab
        if (oisAvail) {
            val ois = m == StabMode.OIS || m == StabMode.OIS_EIS || m == StabMode.CINEMATIC
            b.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (ois) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (isRecording && (eisAvail || previewStabAvail)) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisValueFor(m))
        }
    }

    /** Kurva S ringan: c>0 menambah kontras, c<0 menurunkan. Tetap monoton untuk |c| <= 1. */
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

    // ---------------------------------------------------------------- photo

    fun takePhoto() {
        handler.post {
            val d = device ?: return@post
            val s = session ?: return@post
            val ir = imageReader ?: return@post
            if (isRecording) return@post
            try {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(ir.surface)
                applySettings(b)
                b.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                s.capture(b.build(), null, handler)
            } catch (e: Exception) {
                onMessage("Gagal mengambil foto: ${e.message}")
            }
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun savePhoto(bytes: ByteArray) {
        try {
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "VCAM_${timestamp()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Vcam")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("MediaStore menolak")
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            onMessage("Foto tersimpan di DCIM/Vcam")
        } catch (e: Exception) {
            onMessage("Gagal menyimpan foto: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- video

    fun startRecording() {
        handler.post { startRecordingInternal() }
    }

    private fun makeRecorder(pfd: ParcelFileDescriptor, size: Size, fps: Int, audioSource: Int): MediaRecorder {
        val rec = MediaRecorder(ctx)
        try {
            rec.setAudioSource(audioSource)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(pfd.fileDescriptor)
            rec.setVideoEncodingBitRate(
                (size.width.toLong() * size.height * fps * 0.15).toLong().coerceAtMost(100_000_000L).toInt()
            )
            rec.setVideoFrameRate(fps)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(192_000)
            rec.setAudioSamplingRate(48_000)
            rec.setOrientationHint(sensorOrientation)
            rec.prepare()
            return rec
        } catch (e: Exception) {
            rec.release()
            throw e
        }
    }

    private fun startRecordingInternal() {
        val d = device ?: return
        val ps = previewSurface ?: return
        if (isRecording || recorder != null) return
        val opt = videoOptions[settings.videoIndex.coerceIn(videoOptions.indices)]
        val fps = settings.fps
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

            // Mikrofon kamera dulu; kalau perangkat menolak, pakai mikrofon biasa.
            val rec = try {
                makeRecorder(pfd, opt.size, fps, MediaRecorder.AudioSource.CAMCORDER)
            } catch (_: Exception) {
                makeRecorder(pfd, opt.size, fps, MediaRecorder.AudioSource.MIC)
            }
            recorder = rec
            recorderSurface = rec.surface

            closeSession()
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    isRecording = true
                    updateRepeating()
                    try {
                        rec.start()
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
            createRecordingSession(d, ps, rec.surface, callback)
        } catch (e: Exception) {
            onMessage("Gagal mulai rekam: ${e.message}")
            abortRecording()
            startPreview()
        }
    }

    /** Konfigurasi ditolak hardware: turunkan fps dulu, lalu resolusi, lalu coba lagi. */
    private fun fallbackVideoConfig() {
        val idx = settings.videoIndex
        if (settings.fps > 30 && 30 in fpsOptionsFor(idx)) {
            onMessage("${videoLabel()} ${settings.fps}fps tidak didukung, turun ke 30fps")
            settings.fps = 30
        } else if (idx < videoOptions.lastIndex) {
            settings.videoIndex = idx + 1
            val opts = fpsOptionsFor(settings.videoIndex)
            if (settings.fps !in opts) settings.fps = opts.lastOrNull { it <= settings.fps } ?: opts.first()
            onMessage("Resolusi sebelumnya tidak didukung, turun ke ${videoLabel()}")
        } else {
            onMessage("Perangkat tidak mendukung konfigurasi rekaman ini")
            startPreview()
            return
        }
        onVideoConfigChanged()
        startRecordingInternal()
    }

    private fun createRecordingSession(
        d: CameraDevice,
        preview: Surface,
        recSurface: Surface,
        cb: CameraCaptureSession.StateCallback,
    ) {
        val executor = Executor { r -> handler.post(r) }
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(recSurface))
        val sc = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, cb)
        try {
            // Mode stabilisasi sebaiknya sudah ada di session parameters sejak awal.
            if (eisAvail || previewStabAvail) {
                val sp = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                sp.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisValueFor(settings.stab))
                sc.sessionParameters = sp.build()
            }
        } catch (_: Exception) {
        }
        d.createCaptureSession(sc)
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
        val wasRecording = isRecording
        if (rec == null && !wasRecording) return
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
        recordUri?.let { uri ->
            try {
                if (valid) {
                    val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    ctx.contentResolver.update(uri, cv, null, null)
                } else {
                    ctx.contentResolver.delete(uri, null, null)
                }
            } catch (_: Exception) {}
        }
        recordUri = null
        if (wasRecording) {
            onRecordingChanged(false)
            if (valid) onMessage("Video tersimpan di Movies/Vcam")
        }
    }
}
