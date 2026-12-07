package com.poco.procam

import android.os.Build

data class DeviceInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val marketName: String,
    val soc: String,
    val isMediaTek: Boolean,
    val isPocoX8Pro: Boolean,
) {
    fun summary(): String = buildString {
        appendLine("Perangkat : ${marketName.ifBlank { model }} ($model)")
        appendLine("Chipset   : $soc")
        appendLine("Android   : ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine()
        append(
            if (isPocoX8Pro) "Terdeteksi: POCO X8 Pro. Mode optimal aktif."
            else "Perangkat ini bukan POCO X8 Pro. Aplikasi tetap bisa dipakai, tapi tidak dioptimalkan khusus."
        )
        if (isPocoX8Pro && !isMediaTek) {
            append("\nCatatan: chipset tidak terbaca sebagai MediaTek, cek nilai di atas.")
        }
    }
}

object DeviceDetector {

    // Kalau nama pasar tidak terbaca di HP-mu, tambahkan kode model (Build.MODEL) di sini.
    private val extraModelCodes = emptySet<String>()

    fun detect(): DeviceInfo {
        val marketName = getProp("ro.product.marketname")
            .ifBlank { getProp("ro.product.model") }
        val soc = if (Build.VERSION.SDK_INT >= 31) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
        } else {
            Build.HARDWARE
        }
        val platform = getProp("ro.board.platform")
        val isMediaTek = Build.SOC_MANUFACTURER.equals("MediaTek", ignoreCase = true) ||
            Build.HARDWARE.startsWith("mt", ignoreCase = true) ||
            platform.startsWith("mt", ignoreCase = true)

        val haystack = "${Build.BRAND} ${Build.MODEL} $marketName ${Build.DEVICE}"
            .lowercase().replace(" ", "")
        val xiaomiFamily = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("POCO", ignoreCase = true) ||
            Build.BRAND.equals("Xiaomi", ignoreCase = true)
        val isTarget = (xiaomiFamily && haystack.contains("pocox8pro")) ||
            Build.MODEL in extraModelCodes

        return DeviceInfo(
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            model = Build.MODEL,
            marketName = marketName,
            soc = soc.ifBlank { platform },
            isMediaTek = isMediaTek,
            isPocoX8Pro = isTarget,
        )
    }

    private fun getProp(key: String): String = try {
        Runtime.getRuntime().exec(arrayOf("getprop", key))
            .inputStream.bufferedReader().use { it.readText().trim() }
    } catch (_: Exception) {
        ""
    }
}
