package com.rvc.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import com.rvc.app.overlay.FloatingOverlayService

/**
 * 统一常驻通知(整个 App 只保留一条):
 *  - channel `rvc_status`, id 4101; 由 VoiceChangeService 与 FloatingOverlayService 共用;
 *  - 实时变声运行 + 面板常驻: 一条通知同时表达变声运行状态和面板入口/收起;
 *  - 仅面板常驻: 面板通知(点击打开/收起面板);
 *  - 仅实时变声运行: 原语音通知(点击返回 App + 停止按钮);
 *  - 两个前台服务共享同一通知 id/channel, 停止任一方时协调 detach/update 避免误删共同通知。
 * 只改通知壳层, 不改变声引擎/触发逻辑。
 */
object RvcStatusNotifier {
    private const val TAG = "RvcStatusNotif"
    const val NOTIFICATION_ID = 4101
    private const val LEGACY_PANEL_NOTIFICATION_ID = 4104
    const val CHANNEL_ID = "rvc_status"

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "RVC 状态",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "变声服务与悬浮面板共用的常驻状态通知"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun panelAvailable(ctx: Context): Boolean =
        FloatingOverlayService.isServiceAlive &&
            FloatingOverlay.isPrefEnabled(ctx) &&
            FloatingOverlay.hasPermission(ctx)

    private fun openAppIntent(ctx: Context): PendingIntent =
        PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, RvcComposeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun togglePanelIntent(ctx: Context): PendingIntent =
        PendingIntent.getService(
            ctx,
            0,
            Intent(ctx, FloatingOverlayService::class.java)
                .setAction(FloatingOverlayService.ACTION_SHOW_PANEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun stopVoiceIntent(ctx: Context): PendingIntent =
        PendingIntent.getService(
            ctx,
            1,
            Intent(ctx, VoiceChangeService::class.java).setAction(VoiceChangeService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun build(ctx: Context): Notification {
        val voice = VoiceChangeService.isRunning()
        val panel = panelAvailable(ctx)
        val panelShown = panel && FloatingOverlayService.isPanelVisible
        val title: String
        val text: String
        val contentIntent: PendingIntent
        if (voice) {
            val target = VoiceChangeService.currentTargetLabelOrNull()
                ?.takeIf { it.isNotBlank() } ?: "准备中…"
            val route = VoiceChangeService.currentRouteLabelOrNull().orEmpty()
            val suffix = if (route.isNotEmpty()) " · $route" else ""
            title = "RVC 变声服务运行中"
            text = if (panel) {
                "当前生效：$target$suffix · 点击${if (panelShown) "收起面板" else "打开面板"}"
            } else {
                "当前生效：$target$suffix · 点击返回 App"
            }
            contentIntent = if (panel) togglePanelIntent(ctx) else openAppIntent(ctx)
        } else {
            title = if (panelShown) "RVC 变声面板 · 已展开" else "RVC 变声面板"
            text = if (panelShown) "点击收起面板" else "点击打开控制面板"
            contentIntent = togglePanelIntent(ctx)
        }

        val builder = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(
                if (voice) android.R.drawable.ic_media_play else android.R.drawable.ic_menu_view
            )
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (voice) {
            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause,
                    "停止",
                    stopVoiceIntent(ctx),
                ).build(),
            )
        }
        return builder.build()
    }

    /** 两个前台服务统一调用: 启动/更新同一条前台通知. */
    fun startForeground(service: Service, includeMicrophone: Boolean = false) {
        ensureChannel(service)
        try {
            service.getSystemService(NotificationManager::class.java)
                ?.cancel(LEGACY_PANEL_NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        val notif = build(service)
        if (Build.VERSION.SDK_INT >= 34) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (includeMicrophone) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            service.startForeground(NOTIFICATION_ID, notif, types)
        } else if (includeMicrophone && Build.VERSION.SDK_INT >= 30) {
            service.startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            service.startForeground(NOTIFICATION_ID, notif)
        }
    }

    /** 面板展开/收起、变声状态或当前目标变化时刷新同一条通知. */
    fun update(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (!VoiceChangeService.isRunning() && !FloatingOverlayService.isServiceAlive) {
            cancel(ctx)
            return
        }
        try {
            ensureChannel(ctx)
            nm.notify(NOTIFICATION_ID, build(ctx))
        } catch (t: Throwable) {
            Log.w(TAG, "update failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun cancel(ctx: Context) {
        try {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
    }
}
