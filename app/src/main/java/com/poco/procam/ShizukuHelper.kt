package com.poco.procam

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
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
            out + err
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }
}

object ShizukuHelper {
    const val REQUEST_CODE = 4242
    private var service: IShellService? = null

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

    fun bind(pkg: String, onReady: (IShellService) -> Unit, onLost: () -> Unit = {}) {
        val args = Shizuku.UserServiceArgs(ComponentName(pkg, ShellService::class.java.name))
            .daemon(false)
            .processNameSuffix("shell")
            .version(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) {
                    val s = IShellService.Stub.asInterface(binder)
                    service = s
                    onReady(s)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
                onLost()
            }
        }
        Shizuku.bindUserService(args, conn)
    }

    /** Jalankan di thread background. Mengembalikan log hasil tiap perintah. */
    fun applyTweaks(s: IShellService, pkg: String): String {
        val cmds = listOf(
            "pm grant $pkg android.permission.CAMERA",
            "pm grant $pkg android.permission.RECORD_AUDIO",
            "dumpsys deviceidle whitelist +$pkg",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
        )
        return cmds.joinToString("\n") { cmd ->
            val r = try { s.exec(cmd).trim() } catch (e: Exception) { "error: ${e.message}" }
            "$cmd -> ${r.ifEmpty { "ok" }}"
        }
    }
}
