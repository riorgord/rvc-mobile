package com.rvc.app

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 供 LSPosed 侧栏模块读取的只读缓存:
 * 角色列表/当前角色/六参数/当前引擎参数。写入 /data/system/rvc_sidebar_cache.json(0644),
 * 侧栏模块在进入页面时直接读取,不需要绑定服务或拉起 App 进程。
 * 注意不能放 /data/local/tmp:安全中心 :ui 是 system_app,SELinux 拒绝 search shell_data_file。
 */
object RvcSidebarCache {
    private const val TAG = "RvcSidebarCache"
    private const val PREFS = "rvc_prefs"
    private const val PREF_CLEANUP_DONE = "vc_uninstall_cleanup_done"
    const val CACHE_PATH = "/data/system/rvc_sidebar_cache.json"

    /** 彻底清理/恢复原版后禁用缓存回写，避免残留服务或重启前再次打开 App 时重建缓存。 */
    fun markCleanupDone(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_CLEANUP_DONE, true).commit()
    }

    private fun isCleanupDone(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_CLEANUP_DONE, false)

    fun writeAsync(ctx: Context) {
        val app = ctx.applicationContext
        Thread({
            try {
                if (isCleanupDone(app)) return@Thread
                writeNow(app)
            } catch (t: Throwable) {
                Log.w(TAG, "cache write failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "RvcSidebarCache").apply { isDaemon = true }.start()
    }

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
            .put("connected", HookRvcBridge.isConnected())
            .put("engineReady", VoiceChangeService.engineReady())
            .put("lastError", VoiceChangeService.lastError.value ?: JSONObject.NULL)
            .put("activeRole", VoiceChangeService.currentActiveRole() ?: JSONObject.NULL)
            .put("earMonitorEnabled", RvcEarMonitor.isEnabled(ctx))
            .put("pid", android.os.Process.myPid())
    }

    fun writeNow(ctx: Context) {
        val app = ctx.applicationContext
        if (isCleanupDone(app)) return
        val tmp = File(app.cacheDir, "rvc_sidebar_cache.json")
        tmp.writeText(buildJson(app).toString())
        val cmd = "cp '${tmp.absolutePath}' '$CACHE_PATH' && " +
            "chown system:system '$CACHE_PATH' && chmod 644 '$CACHE_PATH' && " +
            "restorecon '$CACHE_PATH' 2>/dev/null"
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val rc = p.waitFor()
        if (rc != 0) Log.w(TAG, "su cache copy rc=$rc out=$out")
    }
}
