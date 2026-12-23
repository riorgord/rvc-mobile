package com.rvc.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import com.rvc.app.overlay.FloatingOverlayService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 通知栏面板常驻开关/悬浮窗权限 + 前台通知服务生命周期。
 * 面板居中弹出; 点击常驻通知由 FloatingOverlayService 在游戏上方打开/收起 S2 面板, 不再有边缘胶囊/热区。
 * 与实时变声开关独立: 关闭本开关只停服务并移除通知; 关闭实时变声也不影响本通知。
 */
object FloatingOverlay {
    private const val TAG = "FloatingOverlay"
    private const val PREFS = "rvc_prefs"
    private const val PREF_ENABLED = "floating_overlay_enabled"

    data class UiState(
        val enabled: Boolean = false,
        val permitted: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun isPrefEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_ENABLED, true)

    private fun setPrefEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_ENABLED, enabled).apply()
    }

    fun hasPermission(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx.applicationContext)
    } catch (_: Throwable) {
        false
    }

    private fun refreshState(ctx: Context) {
        val permitted = hasPermission(ctx)
        val prefEnabled = isPrefEnabled(ctx)
        _state.value = UiState(enabled = prefEnabled && permitted, permitted = permitted)
    }

    /**
     * Activity.onResume / 授权返回后调用: 刷新 UI 状态并按需拉起或停止通知栏面板服务。
     * 服务已常驻时重复 startForegroundService 是幂等的(不会自动弹出面板)。
     */
    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        refreshState(app)
        if (isPrefEnabled(app) && hasPermission(app)) startService(app) else stopService(app)
    }

    /** 首页开关点击。打开前必须先有「显示在其他应用上层」权限,没有则跳到授权页(面板悬浮在游戏上方需要)。 */
    fun setEnabled(ctx: Context, enabled: Boolean) {
        val app = ctx.applicationContext
        setPrefEnabled(app, enabled)
        refreshState(app)
        if (!enabled) {
            stopService(app)
            return
        }
        if (!hasPermission(app)) {
            requestPermission(app)
            return
        }
        startService(app)
    }

    private fun startService(ctx: Context) {
        try {
            ctx.startForegroundService(Intent(ctx, FloatingOverlayService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "start overlay service failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun stopService(ctx: Context) {
        try {
            ctx.stopService(Intent(ctx, FloatingOverlayService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "stop overlay service failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun requestPermission(ctx: Context) {
        val app = ctx.applicationContext
        try {
            val i = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${app.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(i)
        } catch (t: Throwable) {
            Log.w(TAG, "open overlay permission page failed: ${t.javaClass.simpleName}: ${t.message}")
            try {
                app.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (t2: Throwable) {
                Log.w(TAG, "fallback overlay permission page failed: ${t2.javaClass.simpleName}: ${t2.message}")
            }
        }
    }
}
