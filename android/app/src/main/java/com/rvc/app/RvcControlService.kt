package com.rvc.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import com.rvc.control.IRvcControl
import org.json.JSONArray
import org.json.JSONObject

/**
 * m3:2 小米游戏加速侧栏 ↔ RVC App 控制通道。
 *
 * - 绑定式 AIDL:角色列表/选角色写 prefs/六参数/状态与错误/试听控制/停止接管;
 *   只接受本应用、system uid(1000) 与 adb shell(2000),其他调用者返回错误。
 * - 试听使用 microphone 类型前台服务(ACTION_AUDITION_RECORD / STOP),
 *   由侧栏模块(system uid)直接 startForegroundService 拉起,不触发变声接管。
 * - 进入侧栏页面不会绑定本服务;仅首次点角色卡/长按试听才拉起 App 进程。
 */
class RvcControlService : Service() {
    companion object {
        private const val TAG = "RvcControlService"
        const val ACTION_AUDITION_RECORD = "com.rvc.app.action.SIDEBAR_AUDITION_RECORD"
        const val ACTION_AUDITION_STOP = "com.rvc.app.action.SIDEBAR_AUDITION_STOP"
        const val EXTRA_ROLE = "role_id"
        const val CHANNEL_ID = "rvc_sidebar_audition"
        const val NOTIFICATION_ID = 4103
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var auditionForeground = false
    private var stopping = false

    private val watcher = object : Runnable {
        override fun run() {
            val st = AuditionManager.snapshot()
            if (st.state == "recording" || st.state == "processing" || st.state == "playing") {
                stopping = false
                updateAuditionNotification(notificationText(st))
                mainHandler.postDelayed(this, 300)
            } else if (AuditionManager.isResumePending()) {
                stopping = false
                updateAuditionNotification("试听结束，正在恢复变声接管…")
                mainHandler.postDelayed(this, 300)
            } else {
                updateAuditionNotification(if (st.state == "error") "试听失败" else "试听完成")
                if (!stopping) {
                    stopping = true
                    mainHandler.postDelayed({ stopAuditionForegroundIfIdle() }, 1500)
                }
            }
        }
    }

    private val binder = object : IRvcControl.Stub() {
        override fun ping(): String {
            checkCaller()
            return "pong"
        }

        override fun getStatus(): String {
            checkCaller()
            return buildStatus().toString()
        }

        override fun getRoles(): String {
            checkCaller()
            return buildRoles().toString()
        }

        override fun prepareRole(roleId: String?): String {
            checkCaller()
            val id = roleId?.trim().orEmpty()
            if (id.isEmpty() || id == "original") {
                return JSONObject().put("ok", true).put("role", JSONObject.NULL).toString()
            }
            if (RoleManager.roleDirFor(filesDir, id) == null) {
                return JSONObject().put("ok", false).put("error", "角色未安装").toString()
            }
            RoleManager.setCurrentRole(getSharedPreferences("rvc_prefs", MODE_PRIVATE), id)
            RvcSidebarCache.writeAsync(this@RvcControlService)
            return JSONObject().put("ok", true).put("role", id).toString()
        }

        override fun startTakeover(
            roleId: String?, key: Int, rms: Float, idx: Float, prot: Float,
            f0: String?, brightness: Int,
        ): String {
            checkCaller()
            val id = roleId?.trim().orEmpty()
            if (id.isEmpty() || id == "original") {
                VoiceChangeService.stop(applicationContext)
                RvcSidebarCache.writeAsync(this@RvcControlService)
                return JSONObject().put("ok", true).put("role", JSONObject.NULL).toString()
            }
            if (RoleManager.roleDirFor(filesDir, id) == null) {
                return JSONObject().put("ok", false).put("error", "角色未安装").toString()
            }
            val prefs = getSharedPreferences("rvc_prefs", MODE_PRIVATE)
            RoleManager.setCurrentRole(prefs, id)
            val saved = RvcParamsStore.save(
                prefs,
                RvcParams(
                    key = key, rms = rms, idx = idx, prot = prot,
                    f0 = f0 ?: "fcpe", brightness = brightness,
                ),
            )
            RvcParamsBus.notifyChanged(saved)
            return try {
                // 由 App 进程自行拉起前台变声服务：侧栏(uid 1000)在 Android 12 后台直接
                // startForegroundService 会被 Background start not allowed 拦截。
                VoiceChangeService.start(
                    applicationContext,
                    key = saved.key,
                    rms = saved.rms,
                    idx = saved.idx,
                    prot = saved.prot,
                    route = VoiceChangeHook.ROUTE_YOUME,
                    role = id,
                    f0 = saved.f0,
                    brightness = saved.brightness,
                )
                RvcSidebarCache.writeAsync(this@RvcControlService)
                JSONObject().put("ok", true).put("role", id).put("params", saved.toJson()).toString()
            } catch (t: Throwable) {
                Log.w(TAG, "startTakeover failed: ${t.javaClass.simpleName}: ${t.message}")
                JSONObject().put("ok", false)
                    .put("error", t.message ?: t.javaClass.simpleName).toString()
            }
        }

        override fun setParams(
            key: Int, rms: Float, idx: Float, prot: Float, f0: String?, brightness: Int,
        ): String {
            checkCaller()
            val prefs = getSharedPreferences("rvc_prefs", MODE_PRIVATE)
            val saved = RvcParamsStore.save(
                prefs,
                RvcParams(
                    key = key, rms = rms, idx = idx, prot = prot,
                    f0 = f0 ?: "fcpe", brightness = brightness,
                ),
            )
            RvcParamsBus.notifyChanged(saved)
            RvcSidebarCache.writeAsync(this@RvcControlService)
            return JSONObject().put("ok", true).put("params", saved.toJson()).toString()
        }

        override fun getParams(): String {
            checkCaller()
            val p = RvcParamsStore.load(getSharedPreferences("rvc_prefs", MODE_PRIVATE))
            return JSONObject().put("ok", true).put("params", p.toJson()).toString()
        }

        override fun setEarMonitor(enabled: Boolean): String {
            checkCaller()
            RvcEarMonitor.setEnabled(this@RvcControlService, enabled)
            val hp = RvcEarMonitor.findHeadphone(this@RvcControlService)
            Log.i(TAG, "setEarMonitor enabled=$enabled saved=${RvcEarMonitor.isEnabled(this@RvcControlService)} " +
                    "headphone=${hp?.type}/${hp?.productName}/id=${hp?.id}")
            RvcSidebarCache.writeAsync(this@RvcControlService)
            return JSONObject()
                .put("ok", true)
                .put("earMonitorEnabled", RvcEarMonitor.isEnabled(this@RvcControlService))
                .put("earMonitorAvailable", hp != null)
                .toString()
        }

        override fun startAudition(roleId: String?): String {
            checkCaller()
            val role = roleId?.trim().orEmpty().ifEmpty { "original" }
            val st = AuditionManager.snapshot()
            if (st.state in setOf("recording", "processing", "playing")) {
                return JSONObject().put("ok", true).put("state", st.state).toString()
            }
            return try {
                val i = Intent(this@RvcControlService, RvcControlService::class.java)
                    .setAction(ACTION_AUDITION_RECORD)
                    .putExtra(EXTRA_ROLE, role)
                startForegroundService(i)
                JSONObject().put("ok", true).put("state", "starting").toString()
            } catch (t: Throwable) {
                JSONObject().put("ok", false)
                    .put("error", "无法启动试听服务: ${t.message ?: t.javaClass.simpleName}")
                    .toString()
            }
        }

        override fun stopAudition(): String {
            checkCaller()
            AuditionManager.requestStop()
            startWatching()
            return JSONObject().put("ok", true).put("audition", AuditionManager.statusJson()).toString()
        }

        override fun cancelAudition(): String {
            checkCaller()
            AuditionManager.cancel(this@RvcControlService)
            stopAuditionForegroundIfIdle()
            return JSONObject().put("ok", true).put("audition", AuditionManager.statusJson()).toString()
        }

        override fun stopTakeover(): String {
            checkCaller()
            VoiceChangeHook.clear(applicationContext)
            VoiceChangeService.clearLastError()
            VoiceChangeService.stop(applicationContext)
            RvcSidebarCache.writeAsync(this@RvcControlService)
            return JSONObject().put("ok", true).toString()
        }

        override fun openApp(): String {
            checkCaller()
            return try {
                val i = Intent().setClassName(packageName, "com.rvc.app.RvcComposeActivity").apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivity(i)
                JSONObject().put("ok", true).toString()
            } catch (t: Throwable) {
                JSONObject().put("ok", false)
                    .put("error", t.message ?: t.javaClass.simpleName).toString()
            }
        }
    }

    private fun checkCaller() {
        val uid = Binder.getCallingUid()
        if (uid != Process.myUid() && uid != 1000 && uid != 2000) {
            Log.w(TAG, "reject control caller uid=$uid")
            throw SecurityException("RvcControlService: caller uid $uid not allowed")
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        val uid = Binder.getCallingUid()
        if (uid != Process.myUid() && uid != 1000 && uid != 2000) {
            Log.w(TAG, "reject bind caller uid=$uid")
            return null
        }
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_AUDITION_RECORD -> {
                val role = intent.getStringExtra(EXTRA_ROLE)?.trim().orEmpty().ifEmpty { "original" }
                beginAudition(role)
            }
            ACTION_AUDITION_STOP -> {
                AuditionManager.requestStop()
                startWatching()
            }
            else -> {
                // 无动作的启动(通常不该发生):自停,避免残留。
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun beginAudition(roleId: String) {
        if (!auditionForeground) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    buildAuditionNotification("试听录音中…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                auditionForeground = true
            } catch (t: Throwable) {
                Log.e(TAG, "startForeground(mic) failed: ${t.javaClass.simpleName}: ${t.message}", t)
                AuditionManager.markError("无法启动试听麦克风前台服务: ${t.message ?: t.javaClass.simpleName}")
                stopping = true
                mainHandler.postDelayed({ stopAuditionForegroundIfIdle() }, 1000)
                return
            }
        }
        val res = AuditionManager.start(this, roleId) {
            mainHandler.post { startWatching() }
        }
        if (!res.optBoolean("ok", false)) {
            val err = res.optString("error", "试听不可用")
            AuditionManager.markError(err)
            updateAuditionNotification("试听不可用")
            stopping = false
            startWatching()
            return
        }
        Log.i(TAG, "audition recording role=$roleId")
        startWatching()
    }

    private fun startWatching() {
        stopping = false
        mainHandler.removeCallbacks(watcher)
        mainHandler.post(watcher)
    }

    private fun stopAuditionForegroundIfIdle() {
        val st = AuditionManager.snapshot()
        if (st.state in setOf("recording", "processing", "playing") ||
            AuditionManager.isResumePending()
        ) return
        if (auditionForeground) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {}
            auditionForeground = false
        }
        // 若当前没有绑定客户端则会销毁;被侧栏绑定时保持 AIDL 可用。
        stopSelf()
    }

    private fun notificationText(st: AuditionManager.Status): String = when (st.state) {
        "recording" -> "试听录音中 ${(st.recordedMs / 100).coerceAtMost(99) / 10}.${(st.recordedMs / 100) % 10}s / 10s"
        "processing" -> "试听处理中…"
        "playing" -> "试听播放中…"
        "error" -> "试听失败：${st.error ?: "未知错误"}"
        else -> "试听完成"
    }

    private fun buildStatus(): JSONObject {
        val appCtx = applicationContext
        val prefs = getSharedPreferences("rvc_prefs", MODE_PRIVATE)
        val bridge = HookRvcBridge.stateSnapshot()
        return JSONObject()
            .put("ok", true)
            .put("active", VoiceChangeService.isRunning() || VoiceChangeService.active.value)
            .put("connected", HookRvcBridge.isConnected())
            .put("engineReady", VoiceChangeService.engineReady())
            .put("engineError", VoiceChangeService.engineError() ?: JSONObject.NULL)
            .put("lastError", VoiceChangeService.lastError.value ?: JSONObject.NULL)
            .put("activeRole", VoiceChangeService.currentActiveRole() ?: JSONObject.NULL)
            .put("engineState", VoiceChangeService.engineState())
            .put("bridgeState", bridge.toString())
            .put("audition", AuditionManager.statusJson())
            .put("params", RvcParamsStore.load(prefs).toJson())
            .put("earMonitorEnabled", RvcEarMonitor.isEnabled(appCtx))
            .put("earMonitorAvailable", RvcEarMonitor.findHeadphone(appCtx) != null)
            .put("currentRoleId", RoleManager.currentRoleId(prefs) ?: JSONObject.NULL)
            .put("appVersion", RvcCore(appCtx).appVersionName())
            .put("pid", Process.myPid())
    }

    private fun buildRoles(): JSONObject {
        val arr = JSONArray()
        for (r in RoleManager.scanRoles(filesDir)) {
            arr.put(JSONObject().put("id", r.modelId).put("name", r.name))
        }
        return JSONObject().put("ok", true).put("roles", arr)
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "RVC 试听",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "侧栏长按试听录音/播放状态"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildAuditionNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 10,
            Intent(this, RvcComposeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 11,
            Intent(this, RvcControlService::class.java).setAction(ACTION_AUDITION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("RVC 试听")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause, "停止", stop,
                ).build(),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun updateAuditionNotification(text: String) {
        if (!auditionForeground) return
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildAuditionNotification(text))
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        AuditionManager.cancel(this)
        if (auditionForeground) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {}
            auditionForeground = false
        }
        super.onDestroy()
    }
}
