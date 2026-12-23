package com.rvc.app

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 变声目标 App 的本地持久化（uid + package）。
 *
 * Shizuku 虚拟麦按这里保存的名单注册/切换 AudioPolicy 目标；不包含任何系统触发参数。
 */
object RvcTargets {
    private const val TAG = "RvcTargets"
    private const val PREFS = "rvc_prefs"
    private const val PREF_UID = "vc_target_uid"
    private const val PREF_PKG = "vc_target_pkg"
    private const val PREF_TARGETS = "vc_targets"

    data class Target(val uid: Int, val packageName: String)

    fun selfTarget(ctx: Context): Target = Target(android.os.Process.myUid(), ctx.packageName)

    /** 已保存的目标 App；未配置时返回 null（用于让 UI 明确显示「未选择」，不静默回退自身）。 */
    fun loadSavedTarget(ctx: Context): Target? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uid = p.getInt(PREF_UID, -1)
        val pkg = p.getString(PREF_PKG, null)
        return if (uid > 0 && !pkg.isNullOrBlank()) Target(uid, pkg) else null
    }

    /** 已保存的目标 App；未配置时回退自身。 */
    fun loadTarget(ctx: Context): Target = loadSavedTarget(ctx) ?: selfTarget(ctx)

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
}
