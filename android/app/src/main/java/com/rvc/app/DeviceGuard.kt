package com.rvc.app

import android.os.Build

/**
 * 注入模块安装前的设备兼容性守卫（M3 / 小米变声库替换线路）。
 *
 * 旧 HAL 机架已退役：不再检查 audio.primary.*.so、音频 HAL 代际（AIDL/HIDL/LEGACY）
 * 或内核后缀；新模块直接替换 audioserver 运行时加载的小米变声处理库
 * （libvoicechange / libXiaoMiMagicVoice / libYouMeMagicVoiceEngine），
 * 因此只要求 root + 系统存在目标小米变声库，不再关心音频 HAL 代际。
 *
 * 判定：
 *   红（纯拦截）  = 无 root / 未检测到小米变声库（模块无法生效）
 *   黄（勾选放行）= KernelSU 环境（KSU 挂载路径尚待 K80P 真机验证）/ 非 Android 12
 *   绿（直接放行）= Magisk + 小米变声库存在 + Android 12（基线 K50U / MIUI13）
 *
 * 已验证基线:Redmi K50 Ultra (22081212C) / Android 12 (SDK 31) / MIUI13 (V130) / Magisk。
 */
object DeviceGuard {

    enum class Tier { GREEN, YELLOW, RED }

    data class Check(
        val name: String,
        val detail: String,
        val pass: Boolean,
    )

    data class Result(
        val tier: Tier,
        val checks: List<Check>,
        val redReasons: List<String>,
        val yellowReasons: List<String>,
        val rootType: String,
        val androidRelease: String,
        val miuiVersion: String,
        val targetLibs: String,
    )

    /** 新注入模块的 5 个目标替换路径（与 voicechange-hook/build_zip.py EXPECTED 一致）。 */
    private val TARGET_LIBS = listOf(
        "/system/lib64/libvoicechange.so",
        "/system/lib64/libXiaoMiMagicVoice.so",
        "/system_ext/lib64/libvoicechange.so",
        "/system_ext/lib64/libXiaoMiMagicVoice.so",
        "/system_ext/lib64/libYouMeMagicVoiceEngine.so",
    )

    // ---------------- 原始探测 ----------------

    /** 执行 su 命令（KSU/Magisk su 路径候选），返回 (rc, output)。 */
    private fun suExec(cmd: String): Pair<Int, String> {
        val candidates = listOf(
            "su",
            "/data/adb/ksu/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
        )
        for (su in candidates) {
            try {
                val p = ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                val rc = p.waitFor()
                if (rc == 0 || out.isNotBlank()) return rc to out
            } catch (_: Throwable) {
                // 这个 su 不存在/不可执行，试下一个
            }
        }
        return -1 to ""
    }

    /** root 类型：实际 su 提权成功后才认定；通过 /data/adb/ksu 区分 KSU/Magisk。 */
    fun rootType(): String {
        val (rc, out) = suExec("id")
        if (rc == 0 && out.contains("uid=0")) {
            val (rc2, _) = suExec("ls -d /data/adb/ksu 2>/dev/null")
            return if (rc2 == 0) "ksu" else "magisk"
        }
        return "none"
    }

    private fun readProp(name: String): String = try {
        val p = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
        val value = p.inputStream.bufferedReader().use { it.readText() }.trim()
        p.waitFor()
        value
    } catch (_: Throwable) {
        ""
    }

    private fun miuiLabel(): String {
        val hyper = readProp("ro.mi.os.version.name")
        if (hyper.isNotBlank()) return "HyperOS $hyper"
        val miui = readProp("ro.miui.ui.version.name")
        if (miui.isNotBlank()) return "MIUI $miui"
        return "未知系统"
    }

    /** 检测系统里是否存在目标小米变声库（有 root 后通过 su 列出）。 */
    private fun detectTargetLibs(root: String): List<String> {
        if (root == "none") return emptyList()
        val cmd = "ls " + TARGET_LIBS.joinToString(" ") + " 2>/dev/null"
        val (_, out) = suExec(cmd)
        if (out.isBlank()) return emptyList()
        return out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    // ---------------- 判定 ----------------

    fun evaluate(): Result {
        val rt = rootType()
        val libs = detectTargetLibs(rt)
        val sdk = Build.VERSION.SDK_INT
        val miui = miuiLabel()
        val androidRelease = "Android ${Build.VERSION.RELEASE} (SDK=$sdk)"
        val libsFound = libs.isNotEmpty()
        val libsDetail = if (libsFound) libs.joinToString(", ") else "未检测到（5 个目标路径均缺失）"

        val checks = listOf(
            Check("root", rt, rt != "none"),
            Check("小米变声库", libsDetail, libsFound),
            Check("系统", "$miui / $androidRelease", sdk == 31),
        )

        val red = mutableListOf<String>()
        val yellow = mutableListOf<String>()

        if (rt == "none") {
            red += "未获得 root 授权（需 Magisk 或 KernelSU，并允许本应用）"
        }
        if (rt != "none" && !libsFound) {
            red += "未检测到小米变声库（libvoicechange / libXiaoMiMagicVoice / libYouMeMagicVoiceEngine），注入模块无法生效"
        }
        if (rt == "ksu") {
            yellow += "KernelSU 环境：KSU 挂载路径尚待真机验证（规划 K80P 验证）"
        }
        if (sdk != 31) {
            yellow += "$androidRelease / $miui 未经本机验证（基线为 Android 12 / MIUI 13）"
        }

        val tier = when {
            red.isNotEmpty() -> Tier.RED
            yellow.isNotEmpty() -> Tier.YELLOW
            else -> Tier.GREEN
        }
        return Result(
            tier = tier,
            checks = checks,
            redReasons = red,
            yellowReasons = yellow,
            rootType = rt,
            androidRelease = androidRelease,
            miuiVersion = miui,
            targetLibs = if (libsFound) libs.joinToString(", ") else "未检测到",
        )
    }
}
