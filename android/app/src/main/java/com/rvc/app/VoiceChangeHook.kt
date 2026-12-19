package com.rvc.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Process
import android.util.Log
import java.util.Locale

/**
 * m1:0 系统变声触发层（AudioManager.setParameters，不依赖 root/模块）。
 *
 * - 目标 App 由 uid + package 指定；未配置时默认指向本 App 自身；
 * - 路线可选 YouMe（magicVoiceInfo）或旧 C++ ABI（switch/mode）；
 * - enable/clear 只发参数，不涉及音频采集与处理。
 *
 * 注意：触发参数是全局 AudioFlinger 状态，需要跨 App 生效时由调用方传入目标 uid/pkg。
 */
object VoiceChangeHook {

    private const val TAG = "RvcVcHook"
    const val PERMISSION = Manifest.permission.MODIFY_AUDIO_SETTINGS
    const val DEFAULT_MAGIC = "testparam123"
    const val DEFAULT_LEGACY_MODE = "men"

    private const val PREFS = "rvc_prefs"
    private const val PREF_UID = "vc_target_uid"
    private const val PREF_PKG = "vc_target_pkg"
    private const val PREF_ROUTE = "vc_hook_route"

    /** 替换线路触发通路：YouMe（默认）或旧 C++ ABI（ComprehensiveVocoderStereo）。 */
    const val ROUTE_YOUME = "youme"
    const val ROUTE_LEGACY = "legacy"

    data class Target(val uid: Int, val packageName: String)

    data class Result(val ok: Boolean, val params: String, val error: String? = null)

    /** MODIFY_AUDIO_SETTINGS 是 normal 权限；这里检查 manifest 声明与安装授权是否生效。 */
    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun selfTarget(ctx: Context): Target = Target(Process.myUid(), ctx.packageName)

    /** 已保存的目标 App；未配置时回退自身。 */
    fun loadTarget(ctx: Context): Target {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uid = p.getInt(PREF_UID, -1)
        val pkg = p.getString(PREF_PKG, null)
        return if (uid > 0 && !pkg.isNullOrBlank()) Target(uid, pkg) else selfTarget(ctx)
    }

    fun saveTarget(ctx: Context, target: Target) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(PREF_UID, target.uid)
            .putString(PREF_PKG, target.packageName)
            .apply()
    }

    /** 规范化为两种已知通路之一；未知值回退 YouMe。 */
    fun normalizeRoute(route: String?): String =
        if (route == ROUTE_LEGACY) ROUTE_LEGACY else ROUTE_YOUME

    fun routeLabel(route: String?): String =
        if (normalizeRoute(route) == ROUTE_LEGACY) "旧 C++ ABI" else "YouMe"

    /** 已保存的触发通路；默认 YouMe（K50U 已验收路径）。 */
    fun loadRoute(ctx: Context): String =
        normalizeRoute(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_ROUTE, ROUTE_YOUME))

    fun saveRoute(ctx: Context, route: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_ROUTE, normalizeRoute(route))
            .apply()
    }

    /**
     * YouMe 参数串（K50U/MIUI13 最小已验证组合的超集）：
     * uid + package + magicVoiceInfo + fsadjust + semitonesadjust。
     */
    fun youMeParams(
        targetUid: Int,
        targetPackage: String,
        fsAdjust: Float = 1.0f,
        semitonesAdjust: Float = 0.0f,
        magic: String = DEFAULT_MAGIC,
    ): String = buildString {
        append("misound_voice_change_uid=").append(targetUid)
        if (targetPackage.isNotBlank()) {
            append(";misound_voice_change_pcakge=").append(targetPackage)
        }
        append(";magicVoiceInfo=").append(magic)
        append(";fsadjust=").append(fmt(fsAdjust))
        append(";semitonesadjust=").append(fmt(semitonesAdjust))
    }

    /** 旧 C++ ABI（ComprehensiveVocoderStereo）触发参数，m2:3 使用。 */    fun legacyParams(
        targetUid: Int,
        targetPackage: String,
        mode: String = DEFAULT_LEGACY_MODE,
    ): String = "misound_voice_change_switch=on" +
        ";misound_voice_change_mode=$mode" +
        ";misound_voice_change_uid=$targetUid" +
        ";misound_voice_change_pcakge=$targetPackage"

    fun enableYouMe(
        ctx: Context,
        target: Target = selfTarget(ctx),
        fsAdjust: Float = 1.0f,
        semitonesAdjust: Float = 0.0f,
        magic: String = DEFAULT_MAGIC,
    ): Result = send(ctx, youMeParams(target.uid, target.packageName, fsAdjust, semitonesAdjust, magic))

    /** 旧 C++ ABI 路线（ComprehensiveVocoderStereo；m2:3）。 */
    fun enableLegacy(
        ctx: Context,
        target: Target = selfTarget(ctx),
        mode: String = DEFAULT_LEGACY_MODE,
    ): Result = send(ctx, legacyParams(target.uid, target.packageName, mode))

    /** 按已选通路发送触发参数；未知值回退 YouMe。 */
    fun enableRoute(
        ctx: Context,
        target: Target,
        route: String,
    ): Result = if (normalizeRoute(route) == ROUTE_LEGACY) {
        enableLegacy(ctx, target)
    } else {
        enableYouMe(ctx, target)
    }

    /**
     * 统一入口（YouMe 优先）；preferYouMe=false 走预留旧 ABI。
     */
    fun enable(
        ctx: Context,
        target: Target,
        preferYouMe: Boolean = true,
        fsAdjust: Float = 1.0f,
        semitonesAdjust: Float = 0.0f,
        magic: String = DEFAULT_MAGIC,
        legacyMode: String = DEFAULT_LEGACY_MODE,
    ): Result = if (preferYouMe) {
        enableYouMe(ctx, target, fsAdjust, semitonesAdjust, magic)
    } else {
        enableLegacy(ctx, target, legacyMode)
    }

    /**
     * 复位 YouMe 与旧 ABI 开关。
     * 依据 device/RESULTS.md：clearMagicVoiceInfo=true 与 misound_voice_change_switch=off。
     */
    fun clear(ctx: Context): Result {
        val a = send(ctx, "clearMagicVoiceInfo=true")
        val b = send(ctx, "misound_voice_change_switch=off")
        val errs = listOfNotNull(a.error, b.error)
        return Result(
            ok = a.ok && b.ok,
            params = "clearMagicVoiceInfo=true;misound_voice_change_switch=off",
            error = errs.joinToString("; ").ifEmpty { null },
        )
    }

    private fun send(ctx: Context, params: String): Result {
        if (!hasPermission(ctx)) {
            Log.w(TAG, "setParameters skipped: missing $PERMISSION params=$params")
            return Result(false, params, "缺少 $PERMISSION（manifest 未声明或未授权）")
        }
        return try {
            val am = ctx.getSystemService(AudioManager::class.java)
                ?: return Result(false, params, "AudioManager 不可用")
            am.setParameters(params)
            Log.i(TAG, "setParameters OK: $params")
            Result(true, params)
        } catch (t: Throwable) {
            Log.e(TAG, "setParameters FAIL: $params", t)
            Result(false, params, t.toString())
        }
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.4f", v)
}
