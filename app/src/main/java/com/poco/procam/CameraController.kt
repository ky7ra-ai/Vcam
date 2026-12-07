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
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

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
    var stabilize = true
    var fps = 30
    var video4k = true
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

    @Volatile
    var isRecording = false
        private set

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
    val supportsStabilization: Boolean =
        chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

    private val fpsRanges: Array<Range<Int>> =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
    val fpsOptions: List<Int> =
        listOf(24, 30, 60).filter { f -> fpsRanges.any { it.upper == f } }.ifEmpty { listOf(30) }

    private val photoPreview: Size = (map.getOutputSizes(SurfaceTexture::class.java).orEmpty())
        .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
        .maxByOrNull { it.width }
        ?: map.getOutputSizes(SurfaceTexture::class.java).first()
    private val videoPreview: Size = (map.getOutputSizes(SurfaceTexture::class.java).orEmpty())
        .filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
        .maxByOrNull { it.width }
        ?: photoPreview
    private val jpegSize: Size = (map.getOutputSizes(ImageFormat.JPEG).orEmpty())
        .filter { it.width * 3 == it.height * 4 }
        .maxByOrNull { it.width * it.height }
        ?: map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width * it.height }!!

    @Volatile
    var previewSize: Size = photoPreview
        private set
    private var videoMode = false

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var recordUri: Uri? = null
    private var recordPfd: ParcelFileDescriptor? = null
    private val updatePending = AtomicBoolean(false)

    init {
        settings.iso = isoRange?.lower ?: 100
        settings.fps = if (30 in fpsOptions) 30 else fpsOptions.first()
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

    /** Dipanggil dari UI (berkali-kali per frame boleh). Dikoalesi jadi satu update. */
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
            val b = d.createCaptureRequest(
                if (isRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            )
            b.addTarget(ps)
            if (isRecording) recorderSurface?.let { b.addTarget(it) }
            applySettings(b)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (_: Exception) {
            // Session sedang ditutup / diganti; update berikutnya akan menyusul.
        }
    }

    private fun applySettings(b: CaptureRequest.Builder) {
        val s = settings
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(
            CaptureRequest.CONTROL_ZOOM_RATIO,
            s.zoom.coerceIn(zoomRange.lower, zoomRange.upper)
        )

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

        if (isRecording) {
            if (supportsStabilization && s.stabilize) {
                b.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
            }
            fpsRanges.filter { it.upper == s.fps }.maxByOrNull { it.lower }?.let {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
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
                put(MediaStore.Images.Media.DISPLAY_NAME, "POCO_${timestamp()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/PocoProCam")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("MediaStore menolak")
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            onMessage("Foto tersimpan di DCIM/PocoProCam")
        } catch (e: Exception) {
            onMessage("Gagal menyimpan foto: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- video

    private fun pickVideoSize(): Size {
        val sizes = map.getOutputSizes(MediaRecorder::class.java).orEmpty()
            .filter { it.width * 9 == it.height * 16 }
        val want = if (settings.video4k) 3840 else 1920
        return sizes.firstOrNull { it.width == want }
            ?: sizes.filter { it.width <= want }.maxByOrNull { it.width }
            ?: sizes.first()
    }

    @Suppress("DEPRECATION")
    fun startRecording() {
        handler.post {
            val d = device ?: return@post
            val ps = previewSurface ?: return@post
            if (isRecording) return@post
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "POCO_${timestamp()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/PocoProCam")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                    ?: throw IllegalStateException("MediaStore menolak")
                recordUri = uri
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IllegalStateException("Tidak bisa membuka file")
                recordPfd = pfd

                val vs = pickVideoSize()
                val fps = settings.fps
                val rec = MediaRecorder(ctx).apply {
                    setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                    setVideoSource(MediaRecorder.VideoSource.SURFACE)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setOutputFile(pfd.fileDescriptor)
                    setVideoEncodingBitRate(
                        (vs.width.toLong() * vs.height * fps * 0.15).toLong().coerceAtMost(100_000_000L).toInt()
                    )
                    setVideoFrameRate(fps)
                    setVideoSize(vs.width, vs.height)
                    setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(192_000)
                    setAudioSamplingRate(48_000)
                    setOrientationHint(sensorOrientation)
                    prepare()
                }
                recorder = rec
                recorderSurface = rec.surface

                closeSession()
                d.createCaptureSession(listOf(ps, rec.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        isRecording = true
                        updateRepeating()
                        try {
                            rec.start()
                            onRecordingChanged(true)
                        } catch (e: Exception) {
                            onMessage("Rekaman gagal mulai: ${e.message}")
                            stopRecordingInternal()
                            startPreview()
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        onMessage("Konfigurasi rekaman gagal (resolusi/fps tidak didukung?)")
                        stopRecordingInternal()
                        startPreview()
                    }
                }, handler)
            } catch (e: Exception) {
                onMessage("Gagal mulai rekam: ${e.message}")
                stopRecordingInternal()
                startPreview()
            }
        }
    }

    fun stopRecording() {
        handler.post {
            stopRecordingInternal()
            startPreview()
        }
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
        if (rec != null) {
            try {
                rec.stop()
            } catch (_: RuntimeException) {
                onMessage("Rekaman terlalu singkat")
            }
            try { rec.reset() } catch (_: Exception) {}
            rec.release()
        }
        recorder = null
        recorderSurface = null
        try { recordPfd?.close() } catch (_: Exception) {}
        recordPfd = null
        recordUri?.let { uri ->
            val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            try { ctx.contentResolver.update(uri, cv, null, null) } catch (_: Exception) {}
        }
        recordUri = null
        if (wasRecording) {
            onRecordingChanged(false)
            onMessage("Video tersimpan di Movies/PocoProCam")
        }
    }
}
