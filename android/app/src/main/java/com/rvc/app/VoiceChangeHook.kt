package com.rvc.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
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
    private const val PREF_TARGETS = "vc_targets"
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

    /** 已保存的目标 App；未配置时返回 null（用于让 UI 明确显示「未选择」，不静默回退自身）。 */
    fun loadSavedTarget(ctx: Context): Target? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uid = p.getInt(PREF_UID, -1)
        val pkg = p.getString(PREF_PKG, null)
        return if (uid > 0 && !pkg.isNullOrBlank()) Target(uid, pkg) else null
    }

    /** 已保存的目标 App；未配置时回退自身。 */
    fun loadTarget(ctx: Context): Target {
        return loadSavedTarget(ctx) ?: selfTarget(ctx)
    }

    fun saveTarget(ctx: Context, target: Target) {
        saveTargets(ctx, listOf(target))
    }

    /**
     * 多选目标名单；旧版单目标 prefs 自动迁移为 1 项列表。
     * 若应用仍安装，返回当前真实 UID（覆盖包重装后的旧 UID）；卸载的应用保留旧值，由调用方过滤。
     */
    fun loadSavedTargets(ctx: Context): List<Target> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(PREF_TARGETS, null)
        val parsed = ArrayList<Target>()
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val uid = o.optInt("uid", -1)
                    val pkg = o.optString("pkg", "").trim()
                    if (uid > 0 && pkg.isNotEmpty()) parsed.add(Target(uid, pkg))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "loadSavedTargets: parse failed: ${t.message}")
            }
        } else {
            loadSavedTarget(ctx)?.let { parsed.add(it) }
        }
        val pm = ctx.packageManager
        val seen = HashSet<String>()
        val out = ArrayList<Target>(parsed.size)
        for (t in parsed) {
            if (!seen.add(t.packageName)) continue
            val uid = try {
                pm.getApplicationInfo(t.packageName, 0).uid
            } catch (_: Throwable) {
                t.uid
            }
            out.add(Target(uid, t.packageName))
        }
        return out
    }

    fun saveTargets(ctx: Context, targets: List<Target>) {
        val clean = targets
            .map { Target(it.uid, it.packageName.trim()) }
            .filter { it.uid > 0 && it.packageName.isNotEmpty() }
            .distinctBy { it.packageName }
        val arr = JSONArray()
        for (t in clean) {
            arr.put(JSONObject().apply {
                put("uid", t.uid)
                put("pkg", t.packageName)
            })
        }
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_TARGETS, arr.toString())
        // 旧单目标字段镜像第一项；名单为空时移除，loadTarget 回退本 App 自身。
        if (clean.isEmpty()) {
            e.remove(PREF_UID).remove(PREF_PKG)
        } else {
            e.putInt(PREF_UID, clean.first().uid).putString(PREF_PKG, clean.first().packageName)
        }
        e.apply()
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
