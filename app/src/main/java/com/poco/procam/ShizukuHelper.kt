package com.poco.procam

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import rikka.shizuku.Shizuku

/** Dijalankan di proses Shizuku (UID shell). Dipanggil lewat AIDL. */
class ShellService : IShellService.Stub() {
    override fun destroy() {
        System.exit(0)
    }

    override fun exec(command: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            // Batas ukuran supaya tidak melebihi batas transaksi binder (~1MB).
            (out + err).take(200_000)
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }
}

object ShizukuHelper {
    const val REQUEST_CODE = 4242
    const val MANAGER_PKG = "moe.shizuku.privileged.api"

    @Volatile
    var service: IShellService? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var tweakLog: String = ""
        private set

    private var binding = false
    private val main = Handler(Looper.getMainLooper())

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(MANAGER_PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun isAvailable(): Boolean = try {
        Shizuku.pingBinder() && !Shizuku.isPreV11()
    } catch (_: Throwable) {
        false
    }

    fun granted(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun requestPermission(): Boolean = try {
        Shizuku.requestPermission(REQUEST_CODE)
        true
    } catch (e: Throwable) {
        lastError = "requestPermission: ${e.message}"
        false
    }

    /**
     * Hubungkan ke layanan shell lewat Shizuku. Selalu memanggil salah satu dari
     * [onReady] / [onFail] (ada batas waktu), supaya UI tidak menggantung.
     */
    fun bind(
        pkg: String,
        onReady: (IShellService) -> Unit,
        onFail: (String) -> Unit,
        timeoutMs: Long = 8000,
    ) {
        service?.let { if (it.asBinder().pingBinder()) { onReady(it); return } }
        if (binding) return
        binding = true
        val done = AtomicBoolean(false)
        fun finish(err: String?, svc: IShellService?) {
            if (!done.compareAndSet(false, true)) return
            binding = false
            main.removeCallbacksAndMessages(null)
            if (svc != null) onReady(svc) else {
                lastError = err
                onFail(err ?: "gagal")
            }
        }
        main.postDelayed({
            finish("Layanan Shizuku tidak merespons dalam ${timeoutMs / 1000} dtk", null)
        }, timeoutMs)
        try {
            val args = Shizuku.UserServiceArgs(ComponentName(pkg, ShellService::class.java.name))
                .daemon(false)
                .processNameSuffix("shell")
                .version(1)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (binder != null && binder.pingBinder()) {
                        val s = IShellService.Stub.asInterface(binder)
                        service = s
                        main.post { finish(null, s) }
                    } else {
                        main.post { finish("Binder layanan tidak valid", null) }
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    service = null
                }
            }
            Shizuku.bindUserService(args, conn)
        } catch (e: Throwable) {
            finish("bindUserService: ${e.message}", null)
        }
    }

    /** Jalankan di thread background. */
    fun applyTweaks(s: IShellService, pkg: String): String {
        val cmds = listOf(
            "pm grant $pkg android.permission.CAMERA",
            "pm grant $pkg android.permission.RECORD_AUDIO",
            "dumpsys deviceidle whitelist +$pkg",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
        )
        val log = cmds.joinToString("\n") { cmd ->
            val r = try { s.exec(cmd).trim() } catch (e: Exception) { "error: ${e.message}" }
            "$cmd -> ${r.ifEmpty { "ok" }}"
        }
        tweakLog = log
        return log
    }

    /** Baca info kamera dari sistem (hanya bisa lewat shell). Jalankan di thread background. */
    fun cameraDump(): String {
        val s = service ?: return "Layanan Shizuku belum tersambung."
        return try {
            s.exec(
                "dumpsys media.camera | grep -i -E " +
                    "'aeAvailableTargetFpsRanges|availableHighSpeedVideoConfigurations|" +
                    "maxFrameDuration|Device .* information|facing' | head -n 80"
            ).ifBlank { "(kosong)" }
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }

    fun diagnostics(ctx: Context): String = buildString {
        val inst = installed(ctx)
        val ping = isAvailable()
        appendLine("Aplikasi Shizuku terpasang : ${if (inst) "ya" else "tidak / tidak terbaca"}")
        appendLine("Layanan Shizuku berjalan    : ${if (ping) "ya" else "tidak"}")
        if (ping) {
            try {
                appendLine("Versi / UID                 : ${Shizuku.getVersion()} / ${Shizuku.getUid()}")
            } catch (_: Throwable) {
            }
            appendLine("Izin untuk Vcam             : ${if (granted()) "diberikan" else "belum"}")
        }
        appendLine(
            "Layanan shell               : " +
                if (service?.asBinder()?.pingBinder() == true) "tersambung" else "belum tersambung"
        )
        lastError?.let { appendLine("Error terakhir              : $it") }
    }.trimEnd()
}
