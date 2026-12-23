package com.rvc.app.overlay

import android.content.Context
import android.util.Log
import com.rvc.app.RvcSnapshot
import org.json.JSONObject

/**
 * 悬浮窗同进程读取 RVC 角色/参数/引擎状态。
 * 在当前 App 进程内直接用 RvcSnapshot.buildJson 生成快照，不依赖旧 LSPosed 侧栏缓存文件。
 */
object OverlayCache {
    private const val TAG = "RvcOverlayCache"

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
            f0 = p.optString("f0", "fcpe").let {
                if (it in setOf("fcpe", "rmvpe", "gf_ref")) it else "fcpe"
            },
            brightness = p.optInt("brightness", 0).coerceIn(0, 100),
        )
    }

    private fun nullableString(j: JSONObject, key: String): String? {
        if (!j.has(key) || j.isNull(key)) return null
        return j.optString(key, "").ifBlank { null }
    }

    fun read(ctx: Context): Data? {
        return try {
            val j = RvcSnapshot.buildJson(ctx)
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
            Data(
                roles = roles,
                params = paramsFromJson(j.optJSONObject("params")) ?: Params(),
                currentRoleId = nullableString(j, "currentRoleId"),
                active = j.optBoolean("active", false),
                activeRole = nullableString(j, "activeRole"),
                lastError = nullableString(j, "lastError"),
                pid = j.optInt("pid", -1),
                updatedAt = j.optLong("updatedAt", 0L),
                earMonitorEnabled = j.optBoolean("earMonitorEnabled", false),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "read failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }
}
