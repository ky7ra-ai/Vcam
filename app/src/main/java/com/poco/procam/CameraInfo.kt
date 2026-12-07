package com.poco.procam

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class CamMode(val label: String, val video: Boolean) {
    PHOTO("FOTO", false),
    PORTRAIT("POTRET", false),
    NIGHT("MALAM", false),
    VIDEO("VIDEO", true),
    CINEMATIC("SINEMATIK", true),
    PRO("PRO", false),
}

enum class FlashMode { OFF, AUTO, ON, TORCH }

enum class Aspect(val label: String, val w: Int, val h: Int) {
    R43("4:3", 4, 3),
    R169("16:9", 16, 9),
    R11("1:1", 1, 1),
}

enum class StabMode(val label: String) {
    OFF("Mati"),
    STANDARD("Standar"),
    OIS("OIS"),
    OIS_EIS("OIS+EIS"),
    CINEMATIC("Sinematik"),
}

data class VideoOption(val label: String, val size: Size)

/** [capture] = ukuran JPEG dari kamera; [outW]x[outH] = ukuran hasil akhir (setelah crop rasio). */
data class PhotoSize(val capture: Size, val outW: Int, val outH: Int) {
    val mp: Float get() = outW.toLong() * outH / 1_000_000f
    val label: String get() = "${mp.roundToInt().coerceAtLeast(1)}MP"
}

class CameraInfo(val id: String, val chars: CameraCharacteristics) {
    val back = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    val sensorOrientation: Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!

    val zoomRange: Range<Float> = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    val isoRange: Range<Int>? = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val exposureRange: Range<Long>? = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val evRange: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    val minFocusDiopter: Float = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val awbModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        ?: intArrayOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)

    private val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
    val supportsManualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val supportsContrast = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        ?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true

    val flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val sceneModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
    val hasSceneHdr = sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR)
    val hasSceneNight = sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_NIGHT)
    val hasScenePortrait = sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_PORTRAIT)
    val hasSceneFace = sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY)

    val distortionModes: IntArray =
        chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
    val nrModes: IntArray =
        chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
    val faceModes: IntArray =
        chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: IntArray(0)
    val maxAeRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    val maxAfRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0

    // ---------------------------------------------------------------- stabilizer
    private val videoStabModes: IntArray =
        chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
    val eisAvail = videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
    val previewStabAvail = Build.VERSION.SDK_INT >= 33 &&
        videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
    val oisAvail = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

    val stabModes: List<StabMode> = buildList {
        add(StabMode.OFF)
        if (eisAvail) add(StabMode.STANDARD)
        if (oisAvail) add(StabMode.OIS)
        if (eisAvail && oisAvail) add(StabMode.OIS_EIS)
        if (previewStabAvail) add(StabMode.CINEMATIC)
    }

    // ---------------------------------------------------------------- fokus / focal length
    /** Panjang fokus setara 35mm dari lensa utama (perkiraan). */
    val focalEquivMm: Float = run {
        val f = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sz = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (f != null && sz != null && sz.width > 0f) {
            f * 43.27f / hypot(sz.width, sz.height)
        } else 0f
    }

    // ---------------------------------------------------------------- RAW
    val rawSize: Size? = if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
        map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
    } else null
    val rawAvail = rawSize != null

    // ---------------------------------------------------------------- HDR video (10-bit)
    /** Urut dari paling disukai: HDR10+, HDR10, HLG10. */
    val hdrProfiles: List<Long> = if (Build.VERSION.SDK_INT >= 33) {
        val p = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
        val set = p?.supportedProfiles ?: emptySet()
        listOf(
            DynamicRangeProfiles.HDR10_PLUS,
            DynamicRangeProfiles.HDR10,
            DynamicRangeProfiles.HLG10,
        ).filter { it in set }
    } else emptyList()

    // ---------------------------------------------------------------- video
    val fpsRanges: Array<Range<Int>> =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()

    val videoOptions: List<VideoOption> = run {
        val all = map.getOutputSizes(MediaRecorder::class.java).orEmpty()
        val s169 = all.filter { it.width * 9 == it.height * 16 }
        val list = listOf(3840 to "4K", 1920 to "1080p", 1280 to "720p").mapNotNull { (w, label) ->
            s169.firstOrNull { it.width == w }?.let { VideoOption(label, it) }
        }
        list.ifEmpty {
            val best = s169.maxByOrNull { it.width } ?: all.maxByOrNull { it.width * it.height }!!
            listOf(VideoOption("${best.height}p", best))
        }
    }

    /**
     * Opsi fps. Daftar range dari HAL sering tidak mencantumkan 60 fps untuk aplikasi pihak
     * ketiga walau hardware mampu, jadi 24/30/60 selalu ditawarkan. Jika HP menolak, fallback
     * otomatis dan fps nyata ditampilkan saat merekam.
     */
    val fpsOptions: List<Int> = buildList {
        add(24); add(30); add(60)
        if (fpsRanges.any { it.upper >= 120 }) add(120)
    }

    /** Range AE untuk [fps]. Jika [autoLow], batas bawah dilonggarkan (laju bingkai otomatis). */
    fun fpsRangeFor(fps: Int, autoLow: Boolean): Range<Int> {
        val exact = fpsRanges.filter { it.upper == fps }
        if (exact.isNotEmpty()) {
            return if (autoLow) exact.minByOrNull { it.lower }!! else exact.maxByOrNull { it.lower }!!
        }
        return Range(fps, fps)
    }

    /** Info min frame duration (untuk diagnostik). */
    fun maxFpsHint(size: Size): Float {
        val d = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        return if (d > 0) 1_000_000_000f / d else 0f
    }

    // ---------------------------------------------------------------- foto
    private val jpegAll: List<Size> =
        (map.getOutputSizes(ImageFormat.JPEG).orEmpty().toList() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty().toList()).distinct()

    private fun ratioMatch(s: Size, w: Int, h: Int) = abs(s.width.toLong() * h - s.height.toLong() * w) <= s.width / 50

    /** Opsi resolusi foto untuk [aspect]; [capMp] membatasi ukuran (HDR software, potret). */
    fun photoSizes(aspect: Aspect, capMp: Float? = null): List<PhotoSize> {
        val cap = capMp?.let { it * 1_000_000f }
        val all: List<PhotoSize> = when (aspect) {
            Aspect.R43 -> jpegAll.filter { ratioMatch(it, 4, 3) }.map { PhotoSize(it, it.width, it.height) }
            Aspect.R169 -> {
                val native = jpegAll.filter { ratioMatch(it, 16, 9) }
                if (native.isNotEmpty()) native.map { PhotoSize(it, it.width, it.height) }
                else jpegAll.filter { ratioMatch(it, 4, 3) }
                    .map { PhotoSize(it, it.width, it.width * 9 / 16) }
            }
            Aspect.R11 -> jpegAll.filter { ratioMatch(it, 4, 3) }
                .map { val side = minOf(it.width, it.height); PhotoSize(it, side, side) }
        }
        val usable = all.filter { cap == null || it.capture.width.toLong() * it.capture.height <= cap }
            .sortedByDescending { it.outW.toLong() * it.outH }
        if (usable.isEmpty()) {
            return listOf(jpegAll.minByOrNull { it.width.toLong() * it.height }!!.let { PhotoSize(it, it.width, it.height) })
        }
        // Ambil ukuran terbesar, lalu yang paling dekat 12MP dan 8MP.
        val picks = LinkedHashSet<PhotoSize>()
        picks += usable.first()
        for (target in listOf(12.5f, 8f)) {
            usable.minByOrNull { abs(it.mp - target) }?.let { picks += it }
        }
        return picks.sortedByDescending { it.mp }.distinctBy { it.label }
    }

    // ---------------------------------------------------------------- preview
    fun previewFor(ratioW: Int, ratioH: Int, maxWidth: Int): Size {
        val all = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        return all.filter { ratioMatch(it, ratioW, ratioH) && it.width <= maxWidth }
            .maxByOrNull { it.width }
            ?: all.filter { it.width <= maxWidth }.minByOrNull {
                abs(it.width.toFloat() / it.height - ratioW.toFloat() / ratioH)
            }
            ?: all.first()
    }

    /** Ringkasan kemampuan, ditampilkan di Pengaturan > Umum > Info kamera. */
    fun report(): String = buildString {
        fun f(v: Float) = String.format(Locale.US, "%.1f", v)
        appendLine("Kamera ${if (back) "belakang" else "depan"} (id $id)")
        appendLine("Zoom: ${f(zoomRange.lower)}x - ${f(zoomRange.upper)}x")
        appendLine("Fokus setara: ${f(focalEquivMm)} mm")
        appendLine("Manual sensor: ${if (supportsManualSensor) "ya" else "tidak"}")
        appendLine("Flash: ${if (flashAvailable) "ya" else "tidak"}")
        appendLine("RAW: ${if (rawAvail) "ya" else "tidak"}")
        appendLine("Scene HDR/Malam/Potret: $hasSceneHdr / $hasSceneNight / ${hasScenePortrait || hasSceneFace}")
        appendLine("Stabilizer: ${stabModes.joinToString { it.label }}")
        appendLine("HDR video: ${if (hdrProfiles.isEmpty()) "tidak ada" else hdrProfiles.joinToString { hdrName(it) }}")
        appendLine()
        appendLine("AE target FPS dari HAL:")
        appendLine(fpsRanges.joinToString("  ") { "[${it.lower},${it.upper}]" })
        appendLine()
        appendLine("Video (batas fps dari HAL per resolusi):")
        for (o in videoOptions) appendLine("${o.label} ${o.size.width}x${o.size.height}: maks ~${f(maxFpsHint(o.size))} fps")
        appendLine()
        appendLine("Catatan: jika 4K60 hanya tersedia di aplikasi kamera bawaan, itu karena " +
            "pabrikan membatasinya untuk aplikasi lain. Vcam tetap mencoba 60 fps dan memberi tahu fps nyata.")
    }

    companion object {
        fun hdrName(p: Long): String = when (p) {
            DynamicRangeProfiles.HDR10_PLUS -> "HDR10+"
            DynamicRangeProfiles.HDR10 -> "HDR10"
            DynamicRangeProfiles.HLG10 -> "HLG10"
            else -> "?"
        }

        /** Pilih kamera logical terbaik (zoom terlebar) untuk sisi [back]. */
        fun pick(manager: CameraManager, back: Boolean): CameraInfo {
            val want = if (back) CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            val ids = manager.cameraIdList.filter { id ->
                val c = manager.getCameraCharacteristics(id)
                c.get(CameraCharacteristics.LENS_FACING) == want &&
                    c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                        ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true
            }
            val best = ids.maxByOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f
            } ?: error(if (back) "Kamera belakang tidak ditemukan" else "Kamera depan tidak ditemukan")
            return CameraInfo(best, manager.getCameraCharacteristics(best))
        }

        fun hasFront(manager: CameraManager): Boolean = manager.cameraIdList.any {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        }
    }
}
