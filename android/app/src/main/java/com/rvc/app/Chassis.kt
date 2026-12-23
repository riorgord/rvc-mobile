package com.rvc.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * 官方 Shizuku 状态、授权与 Root 能力探测。
 * 只负责客户端：启动 Shizuku 根服务由 Shizuku 自己完成，本 App 不通过 su 拉起 Shizuku。
 */
object ShizukuChassis {
    private const val TAG = "RvcShizukuChassis"
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val HELPER_CLASS = "com.rvc.app.shizuku.ShizukuMicHelper"

    data class Status(
        val installed: Boolean,
        val versionName: String?,
        val binderAlive: Boolean,
        val permission: Int,
    ) {
        val permissionGranted: Boolean get() = permission == PackageManager.PERMISSION_GRANTED
    }

    data class ProbeResult(val ok: Boolean, val message: String)

    fun status(ctx: Context): Status {
        val pm = ctx.packageManager
        var installed = false
        var version: String? = null
        try {
            val pi = pm.getPackageInfo(SHIZUKU_PKG, 0)
            installed = true
            version = pi.versionName
        } catch (_: Throwable) {
        }
        var alive = false
        try {
            alive = Shizuku.pingBinder()
        } catch (_: Throwable) {
        }
        var permission = -1
        if (alive) {
            try {
                permission = Shizuku.checkSelfPermission()
            } catch (_: Throwable) {
                permission = -1
            }
        }
        return Status(installed, version, alive, permission)
    }

    fun requestPermission(requestCode: Int): Boolean = try {
        Shizuku.requestPermission(requestCode)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "requestPermission failed: ${t.javaClass.simpleName}: ${t.message}")
        false
    }

    /** 打开官方 Shizuku App（服务未启动时用户可在其中启动 Root 服务）。 */
    fun openShizuku(ctx: Context): Boolean {
        val app = ctx.applicationContext
        try {
            val launch = app.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
            val intent = launch ?: Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$SHIZUKU_PKG"),
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "openShizuku failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
    }

    /**
     * 通过 Shizuku.newProcess 拉起 APK 内 helper（app_process），仅检查 uid 与
     * MODIFY_AUDIO_ROUTING 权限；不注册音频策略，不影响当前音频。
     */
    fun probe(ctx: Context): ProbeResult {
        val st = status(ctx)
        if (!st.installed) {
            return ProbeResult(false, "未安装官方 Shizuku（$SHIZUKU_PKG）")
        }
        if (!st.binderAlive) {
            return ProbeResult(false, "Shizuku 服务未运行；请打开官方 Shizuku 并启动 Root 服务")
        }
        if (!st.permissionGranted) {
            return ProbeResult(false, "尚未授权本应用使用 Shizuku；请先点「请求授权」")
        }
        var p: java.lang.Process? = null
        try {
            p = launchHelperProcess(ctx, listOf("--probe"))
                ?: return ProbeResult(false, "Shizuku 未能启动 helper 进程")
            val output = Collections.synchronizedList(mutableListOf<String>())
            val outThread = Thread({
                try {
                    p.inputStream.bufferedReader().useLines { seq ->
                        seq.forEach { output.add(it) }
                    }
                } catch (_: Throwable) {
                }
            }, "rvc-shizuku-probe-out").apply { isDaemon = true; start() }
            val errThread = Thread({
                try {
                    p.errorStream.bufferedReader().useLines { seq ->
                        seq.forEach { output.add(it) }
                    }
                } catch (_: Throwable) {
                }
            }, "rvc-shizuku-probe-err").apply { isDaemon = true; start() }

            val done = try {
                p.waitFor(6, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!done) {
                try { p.destroy() } catch (_: Throwable) {}
                return ProbeResult(false, "探测超时（helper 未在 6 秒内返回）")
            }
            try { outThread.join(500) } catch (_: InterruptedException) {}
            try { errThread.join(500) } catch (_: InterruptedException) {}
            val text = synchronized(output) { output.joinToString("\n") }
            val m = Regex("""PROBE\s+uid=(-?\d+)\s+perm=(-?\d+)""").find(text)
            if (m == null) {
                val tail = text.lineSequence()
                    .filter { it.contains("PROBE") || it.contains("FATAL") || it.contains("ERR") }
                    .joinToString(" | ").take(240)
                return ProbeResult(false, "探测 helper 无有效结果${if (tail.isNotEmpty()) "：$tail" else ""}")
            }
            val uid = m.groupValues[1].toIntOrNull() ?: -1
            val perm = m.groupValues[2].toIntOrNull() ?: -1
            return when {
                uid != 0 -> ProbeResult(
                    false,
                    "Shizuku 当前不是 Root 模式（helper uid=$uid）；请在 Shizuku 中启用 Root 模式后重试",
                )
                perm != 0 -> ProbeResult(
                    false,
                    "Root 进程缺少 MODIFY_AUDIO_ROUTING 权限（perm=$perm），无法注入虚拟麦克风",
                )
                else -> ProbeResult(true, "Root 模式正常（uid=0），MODIFY_AUDIO_ROUTING 已授予")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "probe failed: ${t.javaClass.simpleName}: ${t.message}")
            return ProbeResult(false, "探测失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            try { p?.destroy() } catch (_: Throwable) {}
        }
    }

    /** 通过官方 Shizuku 的 newProcess 启动 APK 内 app_process helper（root/shell 身份由 Shizuku 决定）。 */
    fun launchHelperProcess(ctx: Context, helperArgs: List<String>): java.lang.Process? {
        val apk = ctx.applicationInfo.sourceDir
        val q = "'" + apk.replace("'", "'\\''") + "'"
        val argLine = helperArgs.joinToString(" ") { arg ->
            if (arg.any { it.isWhitespace() || it == '\'' }) {
                "'" + arg.replace("'", "'\\''") + "'"
            } else {
                arg
            }
        }
        val cmd = "CLASSPATH=$q exec app_process -Djava.class.path=$q /system/bin " +
            "--nice-name=com.rvc.app.shizuku-mic $HELPER_CLASS $argLine"
        val strArrayClass = arrayOf<String>().javaClass
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            strArrayClass,
            strArrayClass,
            String::class.java,
        )
        m.isAccessible = true
        return m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? java.lang.Process
    }
}
