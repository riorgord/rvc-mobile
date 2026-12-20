package com.rvc.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import android.util.Log

/**
 * 前台 App 探测（多选目标自动切换用）。
 *
 * - 依赖 PACKAGE_USAGE_STATS；有 root 时用 appops 自动授权；
 * - Tracker 首次查询回看 24h 找最近一个 ACTIVITY_RESUMED，之后增量查询，避免每次全量扫描。
 */
object ForegroundAppWatcher {
    private const val TAG = "RvcForeground"
    private const val INITIAL_LOOKBACK_MS = 24L * 60L * 60L * 1000L

    fun hasUsageAccess(ctx: Context): Boolean {
        return try {
            val appOps = ctx.getSystemService(AppOpsManager::class.java) ?: return false
            val mode = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                ctx.packageName,
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    /** 未授权时尝试通过 root `appops set` 授权；返回最终是否有权限。 */
    fun ensureUsageAccess(ctx: Context): Boolean {
        if (hasUsageAccess(ctx)) return true
        val cmd = "appops set ${ctx.packageName} GET_USAGE_STATS allow"
        for (su in listOf(
            "su",
            "/data/adb/ksu/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
        )) {
            try {
                val p = ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().use { it.readText() }
                val rc = p.waitFor()
                val ok = hasUsageAccess(ctx)
                Log.i(TAG, "ensureUsageAccess su=$su rc=$rc ok=$ok out=${out.trim().take(120)}")
                if (ok) return true
            } catch (_: Throwable) {
                // 换下一个 su 路径
            }
        }
        return hasUsageAccess(ctx)
    }

    class Tracker {
        private var cursor: Long = 0L
        private var lastPackage: String? = null
        private var lastTs: Long = 0L

        fun reset() {
            cursor = 0L
            lastPackage = null
            lastTs = 0L
        }

        /** 增量读取事件并返回最近一个回到前台的包名；无权限/无事件时返回最后一次已知值。 */
        fun poll(ctx: Context): String? {
            val usm = try {
                ctx.getSystemService(UsageStatsManager::class.java)
            } catch (_: Throwable) {
                null
            } ?: return lastPackage
            val now = System.currentTimeMillis()
            val since = if (cursor == 0L) now - INITIAL_LOOKBACK_MS else cursor
            val events = try {
                usm.queryEvents(since, now)
            } catch (_: Throwable) {
                null
            }
            if (events != null) {
                try {
                    val e = UsageEvents.Event()
                    while (events.hasNextEvent()) {
                        events.getNextEvent(e)
                        if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                            e.timeStamp >= lastTs &&
                            !e.packageName.isNullOrBlank()
                        ) {
                            lastPackage = e.packageName
                            lastTs = e.timeStamp
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "poll events failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            cursor = now
            return lastPackage
        }
    }
}
