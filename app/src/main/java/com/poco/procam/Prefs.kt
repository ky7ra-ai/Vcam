package com.poco.procam

import android.app.Application
import android.content.Context
import android.content.SharedPreferences

class VcamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
    }
}

/** Semua pengaturan Vcam. Nilai disimpan di SharedPreferences (cache memori bawaan Android). */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences("vcam", Context.MODE_PRIVATE)
        }
    }

    private fun s(k: String, d: String) = sp.getString(k, d) ?: d
    private fun i(k: String, d: Int) = sp.getInt(k, d)
    private fun b(k: String, d: Boolean) = sp.getBoolean(k, d)
    private fun put(k: String, v: Any) {
        sp.edit().apply {
            when (v) {
                is String -> putString(k, v)
                is Int -> putInt(k, v)
                is Boolean -> putBoolean(k, v)
            }
        }.apply()
    }

    // ---- Foto
    var mainFocalMm: Int get() = i("mainFocalMm", 26); set(v) = put("mainFocalMm", v)
    var rawEnabled: Boolean get() = b("rawEnabled", false); set(v) = put("rawEnabled", v)

    /** 0 = tinggi, 1 = sedang, 2 = rendah */
    var imageQuality: Int get() = i("imageQuality", 0); set(v) = put("imageQuality", v)
    val jpegQuality: Int get() = when (imageQuality) { 0 -> 96; 1 -> 88; else -> 75 }

    /** face | matrix | center | spot */
    var metering: String get() = s("metering", "face"); set(v) = put("metering", v)
    var mirrorSelfie: Boolean get() = b("mirrorSelfie", true); set(v) = put("mirrorSelfie", v)
    var mirrorSelfiePreview: Boolean get() = b("mirrorSelfiePreview", true); set(v) = put("mirrorSelfiePreview", v)

    /** standard | fast */
    var shutterType: String get() = s("shutterType", "standard"); set(v) = put("shutterType", v)
    var trackFocus: Boolean get() = b("trackFocus", true); set(v) = put("trackFocus", v)
    var lensCorrection: Boolean get() = b("lensCorrection", true); set(v) = put("lensCorrection", v)

    /** off | 3x3 | 4x4 | golden */
    var grid: String get() = s("grid", "3x3"); set(v) = put("grid", v)
    var hdrPhoto: Boolean get() = b("hdrPhoto", false); set(v) = put("hdrPhoto", v)
    var aspect: String get() = s("aspect", "R43"); set(v) = put("aspect", v)
    var photoSizeIdx: Int get() = i("photoSizeIdx", 0); set(v) = put("photoSizeIdx", v)

    // ---- Video
    /** h264 | h265 */
    var codec: String get() = s("codec", "h264"); set(v) = put("codec", v)
    var hdrVideo: Boolean get() = b("hdrVideo", false); set(v) = put("hdrVideo", v)
    var autoFps: Boolean get() = b("autoFps", false); set(v) = put("autoFps", v)

    /** auto | camcorder | mic */
    var audioSource: String get() = s("audioSource", "auto"); set(v) = put("audioSource", v)
    var audioBitrateKbps: Int get() = i("audioBitrate", 192); set(v) = put("audioBitrate", v)
    var audioStereo: Boolean get() = b("audioStereo", true); set(v) = put("audioStereo", v)
    var videoRes: Int get() = i("videoRes", 0); set(v) = put("videoRes", v)
    var videoFps: Int get() = i("videoFps", 30); set(v) = put("videoFps", v)
    var stab: String get() = s("stab", ""); set(v) = put("stab", v)

    // ---- Umum
    var shutterSound: Boolean get() = b("shutterSound", true); set(v) = put("shutterSound", v)
    var keepScreenOn: Boolean get() = b("keepScreenOn", true); set(v) = put("keepScreenOn", v)

    /** shutter | zoom | none */
    var volumeKey: String get() = s("volumeKey", "shutter"); set(v) = put("volumeKey", v)
    var lastMode: String get() = s("lastMode", "PHOTO"); set(v) = put("lastMode", v)

    /** Kurva easing zoom "x1,y1,x2,y2" (cubic-bezier) dan level kecepatan 1..10. */
    var zoomCurve: String get() = s("zoomCurve", "0.450,0.000,0.550,1.000"); set(v) = put("zoomCurve", v)
    var zoomSpeed: Int get() = i("zoomSpeed", 5); set(v) = put("zoomSpeed", v)

    /** Kecepatan rata-rata zoom dalam ln-zoom per detik (level 5 = 1.0, sekitar 1,6 dtk untuk 1x ke 5x). */
    fun zoomAvgSpeed(): Float = 0.2f + 0.2f * (zoomSpeed.coerceIn(1, 10) - 1)

    fun reset() {
        sp.edit().clear().apply()
    }
}
