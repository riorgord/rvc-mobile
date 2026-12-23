package com.rvc.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * App 内悬浮面板与控制通道共用的只读状态快照（角色/参数/引擎状态）。
 * 仅在进程内构建 JSON，不再写 /data/system 侧栏缓存，也不依赖旧 LSPosed 侧栏模块。
 */
object RvcSnapshot {
    fun buildJson(ctx: Context): JSONObject {
        val prefs = ctx.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
        val roles = JSONArray()
        for (r in RoleManager.scanRoles(ctx.filesDir)) {
            roles.put(JSONObject().put("id", r.modelId).put("name", r.name))
        }
        val p = RvcParamsStore.load(prefs)
        return JSONObject()
            .put("version", 1)
            .put("updatedAt", System.currentTimeMillis())
            .put("appVersion", RvcCore(ctx).appVersionName())
            .put("roles", roles)
            .put("currentRoleId", RoleManager.currentRoleId(prefs) ?: JSONObject.NULL)
            .put("params", p.toJson())
            .put("active", VoiceChangeService.isRunning() || VoiceChangeService.active.value)
            .put("connected", VoiceChangeService.connected.value)
            .put("chassis", VoiceChangeService.currentChassisLabel() ?: JSONObject.NULL)
            .put("engineReady", VoiceChangeService.engineReady())
            .put("lastError", VoiceChangeService.lastError.value ?: JSONObject.NULL)
            .put("activeRole", VoiceChangeService.currentActiveRole() ?: JSONObject.NULL)
            .put("earMonitorEnabled", RvcEarMonitor.isEnabled(ctx))
            .put("pid", android.os.Process.myPid())
    }
}
