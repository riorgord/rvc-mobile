package com.rvc.app.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.RelativeLayout
import com.rvc.app.FloatingOverlay
import com.rvc.app.RvcComposeActivity
import com.rvc.app.RvcStatusNotifier
import com.rvc.app.VoiceChangeService

/**
 * 通知栏面板常驻服务:
 *  - 仅一条前台通知(4104)常驻保活; 通知文案随面板状态切换, 点击通知在「打开/收起」之间切换;
 *  - 面板居中弹出(alpha + scale + 轻微回弹动画), 不再贴边/不再换边;
 *  - 不再有边缘胶囊/热区/S0/S1 状态机: 入口只有用户主动点击常驻通知, 避开 MIUI 边缘手势条;
 *  - 面板外触摸穿透给游戏; 点「—」或设置页收起 → 缩放淡出后移除窗口, 通知继续常驻;
 *  - 面板内角色/参数/试听沿用原实现, 不改动变声逻辑。
 */
class FloatingOverlayService : Service() {

    companion object {
        private const val TAG = "FloatingOverlaySvc"
        private const val CHANNEL_ID = "rvc_floating_overlay"
        private const val NOTIFICATION_ID = 4104
        const val ACTION_SHOW_PANEL = "com.rvc.app.action.SHOW_OVERLAY_PANEL"

        private const val MAIN_W_DP = 344f
        private const val MAIN_H_DP = 375f
        private const val SETTINGS_W_DP = 373f
        private const val SETTINGS_H_DP = 546f
        private const val PANEL_MARGIN_DP = 8f

        private const val SHOW_ANIM_MS = 210L
        private const val HIDE_ANIM_MS = 140L
        private const val SHOW_START_SCALE = 0.92f
        private const val HIDE_END_SCALE = 0.94f

        /** 供统一通知 RvcStatusNotifier 判断面板入口是否常驻. */
        @Volatile var isServiceAlive: Boolean = false
        @Volatile var isPanelVisible: Boolean = false
    }

    private lateinit var windowManager: WindowManager

    private var foregroundStarted = false

    private var panelRoot: RelativeLayout? = null
    private var panelController: OverlayPanelController? = null
    private var panelAttached = false
    private var panelClosing = false
    private var panelLp: WindowManager.LayoutParams? = null
    private var panelSettingsOpen = false

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        isServiceAlive = true
        isPanelVisible = false
        RvcStatusNotifier.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (!FloatingOverlay.isPrefEnabled(this)) {
            Log.i(TAG, "panel entry disabled; stopSelf")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!FloatingOverlay.hasPermission(this)) {
            Log.i(TAG, "overlay permission missing; stopSelf action=$action")
            if (action == ACTION_SHOW_PANEL) openAppFallback()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!foregroundStarted) {
            RvcStatusNotifier.startForeground(this)
            foregroundStarted = true
        }
        if (action == ACTION_SHOW_PANEL) {
            togglePanelFromNotification()
        } else {
            Log.i(TAG, "notification service started")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (panelAttached && !panelClosing) updatePanelGeometry()
    }

    override fun onDestroy() {
        val voiceActive = VoiceChangeService.isRunning()
        val hadForeground = foregroundStarted
        isServiceAlive = false
        isPanelVisible = false
        panelRoot?.animate()?.cancel()
        panelClosing = false
        if (panelAttached) {
            try {
                panelController?.onOverlayHidden()
                windowManager.removeView(panelRoot)
            } catch (_: Throwable) {
            }
            panelAttached = false
        }
        try {
            panelController?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "release panel failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        panelController = null
        panelRoot = null
        panelLp = null
        panelSettingsOpen = false
        foregroundStarted = false
        try {
            if (hadForeground) {
                if (voiceActive) {
                    // 语音服务仍在前台且共用同一通知 id: 只摘除本服务的前台归属, 通知改回语音单条
                    stopForeground(STOP_FOREGROUND_DETACH)
                    RvcStatusNotifier.update(this)
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
            } else if (!voiceActive) {
                RvcStatusNotifier.cancel(this)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "stop foreground failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        Log.i(TAG, "overlay service destroyed")
        super.onDestroy()
    }

    // ===================== 通知触发面板 =====================

    /** 点击常驻通知: 面板未显示则弹出, 已显示则收起; 同一条通知按状态切换文案。 */
    private fun togglePanelFromNotification() {
        if (panelClosing) {
            Log.i(TAG, "panel closing; ignore notification toggle")
            return
        }
        if (panelAttached && panelRoot?.isAttachedToWindow == true) {
            hidePanel(animated = true)
            return
        }
        if (panelAttached) {
            // 权限被撤回或窗口被系统移除时复位, 避免一直认为面板还在
            panelAttached = false
            panelLp = null
        }
        ensurePanelAttached(animate = true)
        Log.i(TAG, "panel shown by notification")
    }

    private fun hidePanel(animated: Boolean) {
        if (!panelAttached || panelClosing) return
        val root = panelRoot ?: return
        panelClosing = true
        if (animated && root.isAttachedToWindow) {
            root.animate().cancel()
            root.animate()
                .alpha(0f)
                .scaleX(HIDE_END_SCALE)
                .scaleY(HIDE_END_SCALE)
                .setDuration(HIDE_ANIM_MS)
                .setInterpolator(DecelerateInterpolator())
                .setListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        root.animate().setListener(null)
                        if (!cancelled) finishHidePanel(root)
                    }
                })
                .start()
        } else {
            finishHidePanel(root)
        }
    }

    private fun finishHidePanel(root: RelativeLayout) {
        try {
            panelController?.onOverlayHidden()
        } catch (t: Throwable) {
            Log.w(TAG, "panel hide callback failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        try {
            windowManager.removeView(root)
        } catch (t: Throwable) {
            Log.w(TAG, "panel remove failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        panelAttached = false
        panelClosing = false
        panelSettingsOpen = false
        isPanelVisible = false
        root.animate().cancel()
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
        updateNotification()
        Log.i(TAG, "panel hidden")
    }

    // ===================== 面板窗口 =====================

    private fun ensurePanelAttached(animate: Boolean) {
        if (panelController == null) {
            val container = RelativeLayout(this).apply {
                background = UiKit.roundRect(
                    this@FloatingOverlayService,
                    0xF21B2435.toInt(),
                    18f,
                    0x33FFFFFF,
                    1f,
                )
                clipToOutline = true
                isClickable = true
            }
            panelRoot = container
            val controller = OverlayPanelController(
                ctx = this,
                container = container,
                onCollapseRequested = { hidePanel(animated = true) },
                onSettingsVisibilityChanged = { settings ->
                    panelSettingsOpen = settings
                    if (panelAttached && !panelClosing) updatePanelGeometry()
                },
            )
            controller.setDragTouchListener(null)
            panelController = controller
        }
        val root = panelRoot ?: return
        if (!panelAttached) {
            panelSettingsOpen = false
            val lp = panelLp ?: WindowManager.LayoutParams(
                dp(MAIN_W_DP),
                dp(MAIN_H_DP),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            updatePanelLayout(lp)
            root.animate().cancel()
            root.alpha = if (animate) 0f else 1f
            root.scaleX = if (animate) SHOW_START_SCALE else 1f
            root.scaleY = if (animate) SHOW_START_SCALE else 1f
            try {
                windowManager.addView(root, lp)
                panelLp = lp
                panelAttached = true
                panelClosing = false
                isPanelVisible = true
            } catch (t: Throwable) {
                Log.w(TAG, "panel add failed: ${t.javaClass.simpleName}: ${t.message}")
                isPanelVisible = false
                root.alpha = 1f
                root.scaleX = 1f
                root.scaleY = 1f
                return
            }
        }
        panelController?.showMain()
        if (animate && panelAttached) {
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(SHOW_ANIM_MS)
                .setInterpolator(OvershootInterpolator(1.05f))
                .start()
        } else {
            root.alpha = 1f
            root.scaleX = 1f
            root.scaleY = 1f
        }
        updateNotification()
    }

    private fun updatePanelGeometry() {
        val lp = panelLp ?: return
        updatePanelLayout(lp)
        if (panelAttached) {
            try {
                panelRoot?.let { windowManager.updateViewLayout(it, lp) }
            } catch (t: Throwable) {
                Log.w(TAG, "panel update failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun updatePanelLayout(lp: WindowManager.LayoutParams) {
        val screen = screenSize()
        val margin = dp(PANEL_MARGIN_DP)
        val maxW = (screen.x - margin * 2).coerceAtLeast(dp(200f))
        val maxH = (screen.y - margin * 2).coerceAtLeast(dp(200f))
        val baseW = dp(if (panelSettingsOpen) SETTINGS_W_DP else MAIN_W_DP)
        val baseH = dp(if (panelSettingsOpen) SETTINGS_H_DP else MAIN_H_DP)
        val w = baseW.coerceAtMost(maxW)
        val h = baseH.coerceAtMost(maxH)
        lp.width = w
        lp.height = h
        // 相对整个屏幕水平、垂直居中
        lp.x = ((screen.x - w) / 2).coerceAtLeast(0)
        lp.y = ((screen.y - h) / 2).coerceAtLeast(0)
    }

    // ===================== 工具 =====================

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun screenSize(): Point {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            Point(b.width(), b.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Point(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun openAppFallback() {
        try {
            startActivity(
                Intent(this, RvcComposeActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "open app fallback failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        RvcStatusNotifier.update(this)
    }
}
