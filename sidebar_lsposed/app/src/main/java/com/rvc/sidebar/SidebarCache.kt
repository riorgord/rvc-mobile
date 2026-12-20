package com.rvc.sidebar

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 读取 RVC App 通过 root 写入的只读缓存(/data/system/rvc_sidebar_cache.json, 0644,
 * system_data_file 标签;必须放 system_app 可访问的目录,/data/local/tmp 会被 SELinux 拒绝):
 * 角色列表/当前角色/六参数/是否接管中/pid。进入侧栏页面时直接读缓存,
 * 不绑定服务、不拉起 App 进程;只有缓存显示接管中且 App 进程确实存活时才绑定查询实时状态。
 */
object SidebarCache {
    private const val TAG = "RvcSidebarCache"
    const val PATH = "/data/system/rvc_sidebar_cache.json"

    data class Role(val id: String, val name: String)
    data class Params(
        val key: Int = 0,
        val rms: Float = 0.75f,
        val idx: Float = 0.5f,
        val prot: Float = 0.4f,
        val f0: String = "fcpe",
        val brightness: Int = 0,
    )
    data class Data(
        val roles: List<Role>,
        val params: Params,
        val currentRoleId: String?,
        val active: Boolean,
        val activeRole: String?,
        val lastError: String?,
        val pid: Int,
        val updatedAt: Long,
        val earMonitorEnabled: Boolean = false,
    )

    fun paramsFromJson(p: JSONObject?): Params? {
        if (p == null) return null
        return Params(
            key = p.optInt("key", 0).coerceIn(-12, 12),
            rms = p.optDouble("rms", 0.75).toFloat().coerceIn(0f, 1f),
            idx = p.optDouble("idx", 0.5).toFloat().coerceIn(0f, 1f),
            prot = p.optDouble("prot", 0.4).toFloat().coerceIn(0f, 0.5f),
            f0 = p.optString("f0", "fcpe").let { if (it in setOf("fcpe", "rmvpe", "gf_ref")) it else "fcpe" },
            brightness = p.optInt("brightness", 0).coerceIn(0, 100),
        )
    }

    fun read(): Data? {
        return try {
            val f = File(PATH)
            if (!f.isFile) return null
            val j = JSONObject(f.readText())
            val roles = ArrayList<Role>()
            val arr = j.optJSONArray("roles")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    roles.add(Role(id, o.optString("name", id).ifBlank { id }))
                }
            }
            val params = paramsFromJson(j.optJSONObject("params")) ?: Params()
            val activeRole = if (j.has("activeRole") && !j.isNull("activeRole")) {
                j.optString("activeRole", "").ifBlank { null }
            } else null
            val lastError = if (j.has("lastError") && !j.isNull("lastError")) {
                j.optString("lastError", "").ifBlank { null }
            } else null
            Data(
                roles = roles,
                params = params,
                currentRoleId = if (j.has("currentRoleId") && !j.isNull("currentRoleId"))
                    j.optString("currentRoleId", "").ifBlank { null } else null,
                active = j.optBoolean("active", false),
                activeRole = activeRole,
                lastError = lastError,
                pid = j.optInt("pid", -1),
                updatedAt = j.optLong("updatedAt", 0L),
                earMonitorEnabled = j.optBoolean("earMonitorEnabled", false),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "read failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    fun isRvcProcessAlive(ctx: Context, pid: Int): Boolean {
        try {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val procs = am?.runningAppProcesses
            if (procs != null && procs.any { it.processName == "com.rvc.app" }) return true
        } catch (_: Throwable) {}
        if (pid > 0) {
            try {
                val cmd = File("/proc/$pid/cmdline").readText()
                if (cmd.isNotEmpty()) return cmd.contains("com.rvc.app")
            } catch (_: Throwable) {}
            try {
                if (File("/proc/$pid").exists()) {
                    val stat = File("/proc/$pid/stat").readText()
                    if (stat.isNotEmpty()) return true
                }
            } catch (_: Throwable) {}
        }
        return false
    }
}
