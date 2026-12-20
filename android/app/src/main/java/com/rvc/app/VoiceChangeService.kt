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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * m1:2/m1:4/m1:6 替换线路前台服务。
 *
 * 生命周期:
 *   - 显式开关/START_STICKY: startForeground(常驻通知) → 启动 HookRvcBridge 连接
 *     relay(127.0.0.1:24682) → 按已选触发通路调用 VoiceChangeHook.enableRoute
 *     （YouMe / 旧 C++ ABI，目标 uid/pkg）触发原版门控；
 *   - 停止/销毁: 停桥 + VoiceChangeHook.clear(clearMagicVoiceInfo + switch=off)；
 *   - 引擎致命失败(m3:0): 引擎先保持 fail-open 透传原声，服务收到回调后自动停止、
 *     清除触发参数、移除常驻通知，并通过 lastError + 异常通知向用户报错；
 *   - 常驻通知带「停止」入口，内容 Intent 返回 App；不隐藏运行状态。
 */
class VoiceChangeService : Service() {

    companion object {
        private const val TAG = "RvcVcService"
        private const val TAG_ENGINE = "RvcVcEngine"
        const val CHANNEL_ID = "rvc_voice_change"
        const val NOTIFICATION_ID = 4101
        const val ERROR_CHANNEL_ID = "rvc_voice_change_error"
        const val ERROR_NOTIFICATION_ID = 4102
        const val ACTION_START = "com.rvc.app.action.VOICE_CHANGE_START"
        const val ACTION_STOP = "com.rvc.app.action.VOICE_CHANGE_STOP"
        const val EXTRA_KEY = "vc_key"
        const val EXTRA_RMS = "vc_rms"
        const val EXTRA_IDX = "vc_idx"
        const val EXTRA_PROT = "vc_prot"
        const val EXTRA_ROUTE = "vc_route"
        const val EXTRA_ROLE = "vc_role"
        const val EXTRA_F0 = "vc_f0"
        const val EXTRA_BRIGHTNESS = "vc_brightness"
        private const val TARGET_WATCH_INTERVAL_MS = 500L
        private const val USAGE_GRANT_RETRY_MS = 5_000L

        @Volatile private var instance: VoiceChangeService? = null

        private val _active = MutableStateFlow(false)
        val active: StateFlow<Boolean> = _active.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        /** HookRvcBridge TCP 连接状态（供 UI/诊断观察）。 */
        val connected: StateFlow<Boolean> = HookRvcBridge.connectedFlow

        /** 当前生效目标显示名：应用名优先，取不到回退包名；不暴露 UID。 */
        private val _activeTargetLabel = MutableStateFlow<String?>(null)
        val activeTargetLabel: StateFlow<String?> = _activeTargetLabel.asStateFlow()

        @Volatile private var engineRef: VoiceChangeRvcEngine? = null
        @Volatile private var retiredEngine: VoiceChangeRvcEngine? = null
        @Volatile private var activeRoleId: String? = null

        fun isRunning(): Boolean = _active.value

        /** 已停止的引擎线程是否仍存活(供试听暂停接管前等待 Python 侧彻底退出)。 */
        fun lastEngineAlive(): Boolean = retiredEngine?.isProcessorAlive() == true

        /** 当前接管角色 id;未运行返回 null。侧栏用。 */
        fun currentActiveRole(): String? = if (_active.value) activeRoleId else null

        fun engineReady(): Boolean = engineRef?.isEngineReady() == true
        fun engineError(): String? = engineRef?.lastEngineError()

        /** 诊断快照（m2 调试用）。 */
        fun engineState(): String = engineRef?.snapshot() ?: "no-engine"

        /** 由前台 Activity/侧栏显式用户操作调用；参数=当前面板值。 */
        fun start(
            ctx: Context,
            key: Int = 0,
            rms: Float = 0.75f,
            idx: Float = 0.5f,
            prot: Float = 0.4f,
            route: String = VoiceChangeHook.ROUTE_YOUME,
            role: String? = null,
            f0: String? = null,
            brightness: Int? = null,
        ) {
            val i = Intent(ctx, VoiceChangeService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_KEY, key)
                .putExtra(EXTRA_RMS, rms)
                .putExtra(EXTRA_IDX, idx)
                .putExtra(EXTRA_PROT, prot)
                .putExtra(EXTRA_ROUTE, VoiceChangeHook.normalizeRoute(route))
            if (role != null) i.putExtra(EXTRA_ROLE, role)
            if (f0 != null) i.putExtra(EXTRA_F0, f0)
            if (brightness != null) i.putExtra(EXTRA_BRIGHTNESS, brightness)
            ctx.startForegroundService(i)
        }

        /** 显式停止（UI 开关关闭 / 切换路由 / 角色参数变化）。 */
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, VoiceChangeService::class.java))
        }

        /** 供侧栏回到原声时清掉旧错误条。 */
        fun clearLastError() {
            _lastError.value = null
        }

        /** 目标名单变更（ViewModel 保存后调用）：主线程即时重算当前目标，不重启引擎。 */
        fun onTargetsChanged() {
            val svc = instance ?: return
            svc.targetHandler.post { svc.applyTargetSelection() }
        }
    }

    @Volatile private var engine: VoiceChangeRvcEngine? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val targetHandler = Handler(Looper.getMainLooper())
    private var foregroundTracker = ForegroundAppWatcher.Tracker()
    private var activeRoute = VoiceChangeHook.ROUTE_YOUME
    private var currentTarget: VoiceChangeHook.Target? = null
    @Volatile private var lastUsageGrantAttemptMs = 0L
    private val targetWatchTick = object : Runnable {
        override fun run() {
            if (!_active.value) return
            pollTargetSwitch()
            targetHandler.postDelayed(this, TARGET_WATCH_INTERVAL_MS)
        }
    }

    /** 更新当前生效目标显示状态；切换成功时同步刷新常驻通知。 */
    private fun publishActiveTarget(target: VoiceChangeHook.Target?, updateNotification: Boolean) {
        currentTarget = target
        _activeTargetLabel.value = target?.let { targetAppLabel(this, it) }
        if (updateNotification && _active.value) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(activeRoute, _activeTargetLabel.value))
            } catch (t: Throwable) {
                Log.w(TAG, "update notification failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY 重建时 intent 可能为 null：没有显式参数/用户开关就不自动触发。
        if (intent == null) {
            Log.w(TAG, "sticky restart with null intent -> stopSelf")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                Log.i(TAG, "stop requested via intent")
                targetHandler.removeCallbacks(targetWatchTick)
                currentTarget = null
                _activeTargetLabel.value = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                _active.value = false
                activeRoleId = null
                RvcSidebarCache.writeAsync(this)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val route = VoiceChangeHook.normalizeRoute(intent.getStringExtra(EXTRA_ROUTE))
                activeRoute = route
                targetHandler.removeCallbacks(targetWatchTick)
                currentTarget = null
                _activeTargetLabel.value = null
                val notif = buildNotification(route)
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(
                        NOTIFICATION_ID, notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                _active.value = true
                _lastError.value = null
                getSystemService(NotificationManager::class.java)?.cancel(ERROR_NOTIFICATION_ID)
                Log.i(TAG, "foreground started action=${intent.action} startId=$startId route=$route")

                // m2: 启动引擎适配层（RVCStream，后台预热）+ 桥接 + 按通路触发原版门控。
                // 旧引擎停止后可能仍有正在进行的 Python 分片;保留引用供试听暂停等待其退出。
                val prevEngine = engine ?: engineRef
                if (prevEngine != null) retiredEngine = prevEngine
                HookRvcBridge.stop()
                prevEngine?.stop()
                engine = null
                engineRef = null
                val pKey = intent.getIntExtra(EXTRA_KEY, 0)
                val pRms = intent.getFloatExtra(EXTRA_RMS, 0.75f)
                val pIdx = intent.getFloatExtra(EXTRA_IDX, 0.5f)
                val pProt = intent.getFloatExtra(EXTRA_PROT, 0.4f)
                // 角色:显式传入优先,缺省沿用 App 当前选中;预写 prefs 供引擎读取。
                val prefs = getSharedPreferences("rvc_prefs", MODE_PRIVATE)
                val curParams = RvcParamsStore.load(prefs)
                val pF0 = (intent.getStringExtra(EXTRA_F0) ?: curParams.f0)
                    .let { if (it in setOf("fcpe", "rmvpe")) it else "fcpe" }
                val pBrightness = (
                    if (intent.hasExtra(EXTRA_BRIGHTNESS)) {
                        intent.getIntExtra(EXTRA_BRIGHTNESS, curParams.brightness)
                    } else {
                        curParams.brightness
                    }
                    ).coerceIn(0, 100)
                val requestedRole = intent.getStringExtra(EXTRA_ROLE)?.trim().orEmpty()
                val resolvedRole = when {
                    requestedRole.isNotEmpty() && RoleManager.roleDirFor(filesDir, requestedRole) != null -> {
                        RoleManager.setCurrentRole(prefs, requestedRole)
                        requestedRole
                    }
                    else -> RoleManager.currentRoleId(prefs)
                }
                activeRoleId = resolvedRole
                if (intent.hasExtra(EXTRA_F0) || intent.hasExtra(EXTRA_BRIGHTNESS)) {
                    val savedParams = RvcParamsStore.save(prefs, curParams.copy(
                        key = pKey, rms = pRms, idx = pIdx, prot = pProt,
                        f0 = pF0, brightness = pBrightness,
                    ))
                    RvcParamsBus.notifyChanged(savedParams)
                }
                val eng = VoiceChangeRvcEngine(
                    this, pKey, pRms, pIdx, pProt, pF0, pBrightness,
                )
                // m3:0 致命失败回调：处理线程 → 主线程；handle 内按 engineRef 身份忽略过期回调。
                eng.onFatalError = { msg ->
                    mainHandler.post { handleEngineFatalError(eng, msg) }
                }
                engine = eng
                engineRef = eng
                eng.start()
                HookRvcBridge.start(eng)
                val target = chooseInitialTarget()
                Log.i(TAG, "target uid=${target.uid} pkg=${target.packageName} route=$route " +
                        "params=($pKey,$pRms,$pIdx,$pProt) f0=$pF0 brightness=$pBrightness " +
                        "bridge=${HookRvcBridge.stateSnapshot()}")
                // m2:3 互斥：无论当前是哪种通路，先清掉旧触发参数（YouMe magic + 旧 switch），
                // 再只下发本次选择的通路；避免 App/服务异常退出残留的另一通路同时生效。
                val preClear = VoiceChangeHook.clear(this)
                Log.i(TAG, "pre-trigger clear ok=${preClear.ok} err=${preClear.error}")
                val trigger = VoiceChangeHook.enableRoute(this, target, route)
                if (!trigger.ok) {
                    val err = trigger.error ?: "enableRoute($route) failed"
                    Log.e(TAG, "trigger failed: $err; stopping service")
                    _lastError.value = "触发原版变声失败(${VoiceChangeHook.routeLabel(route)}): $err"
                    HookRvcBridge.stop()
                    retiredEngine = eng
                    eng.stop()
                    engine = null
                    engineRef = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    _active.value = false
                    activeRoleId = null
                    currentTarget = null
                    _activeTargetLabel.value = null
                    RvcSidebarCache.writeAsync(this)
                    stopSelf()
                    return START_NOT_STICKY
                }
                Log.i(TAG, "trigger ok route=$route role=$resolvedRole params=${trigger.params}")
                publishActiveTarget(target, updateNotification = true)
                startTargetWatch()
                RvcSidebarCache.writeAsync(this)
            }
        }
        return START_STICKY
    }

    /** 服务启动时的初始目标：优先当前前台且已选中的 App，否则旧单目标/名单第一项，空名单回退自身。 */
    private fun chooseInitialTarget(): VoiceChangeHook.Target {
        val targets = VoiceChangeHook.loadSavedTargets(this)
        if (targets.isEmpty()) return VoiceChangeHook.selfTarget(this)
        if (ForegroundAppWatcher.hasUsageAccess(this)) {
            val fg = foregroundTracker.poll(this)
            val hit = targets.firstOrNull { it.packageName == fg }
            if (hit != null) return hit
        }
        val legacy = VoiceChangeHook.loadSavedTarget(this)
        return legacy?.let { l ->
            targets.firstOrNull { it.packageName == l.packageName }
        } ?: targets.first()
    }

    private fun startTargetWatch() {
        targetHandler.removeCallbacks(targetWatchTick)
        foregroundTracker = ForegroundAppWatcher.Tracker()
        lastUsageGrantAttemptMs = 0L
        maybeGrantUsageAccess()
        targetHandler.postDelayed(targetWatchTick, TARGET_WATCH_INTERVAL_MS)
    }

    private fun maybeGrantUsageAccess() {
        if (ForegroundAppWatcher.hasUsageAccess(this)) return
        val now = SystemClock.elapsedRealtime()
        if (lastUsageGrantAttemptMs != 0L &&
            now - lastUsageGrantAttemptMs < USAGE_GRANT_RETRY_MS
        ) {
            return
        }
        lastUsageGrantAttemptMs = now
        Thread({
            val ok = ForegroundAppWatcher.ensureUsageAccess(applicationContext)
            Log.i(TAG, "usage access ensure ok=$ok")
        }, "rvc-usage-grant").start()
    }

    /** 500ms 轮询：前台切进名单内 App 时切换目标 UID；非名单 App 保持当前目标。 */
    private fun pollTargetSwitch() {
        if (!_active.value) return
        val targets = VoiceChangeHook.loadSavedTargets(this)
        if (targets.isEmpty()) {
            val self = VoiceChangeHook.selfTarget(this)
            if (!sameTarget(self, currentTarget)) switchTarget(self)
            return
        }
        if (!ForegroundAppWatcher.hasUsageAccess(this)) {
            maybeGrantUsageAccess()
            return
        }
        val fg = foregroundTracker.poll(this) ?: return
        val match = targets.firstOrNull { it.packageName == fg } ?: return
        if (!sameTarget(match, currentTarget)) switchTarget(match)
    }

    /** 名单变更时立即重算（优先前台命中项，其次保留仍在名单内的当前项，否则第一项 / 自身）。 */
    private fun applyTargetSelection() {
        if (!_active.value) return
        val targets = VoiceChangeHook.loadSavedTargets(this)
        if (targets.isEmpty()) {
            val self = VoiceChangeHook.selfTarget(this)
            if (!sameTarget(self, currentTarget)) switchTarget(self)
            return
        }
        if (ForegroundAppWatcher.hasUsageAccess(this)) {
            val fg = foregroundTracker.poll(this)
            val hit = targets.firstOrNull { it.packageName == fg }
            if (hit != null) {
                if (!sameTarget(hit, currentTarget)) switchTarget(hit)
                return
            }
        }
        val cur = currentTarget
        val keep = cur?.let { c -> targets.firstOrNull { it.packageName == c.packageName } }
        val desired = keep ?: targets.first()
        if (!sameTarget(desired, currentTarget)) switchTarget(desired)
    }

    private fun sameTarget(a: VoiceChangeHook.Target?, b: VoiceChangeHook.Target?): Boolean =
        a != null && b != null && a.uid == b.uid && a.packageName == b.packageName

    private fun switchTarget(target: VoiceChangeHook.Target) {
        if (sameTarget(target, currentTarget)) return
        val route = activeRoute
        val res = VoiceChangeHook.enableRoute(this, target, route)
        if (res.ok) {
            publishActiveTarget(target, updateNotification = true)
            Log.i(TAG, "target switched uid=${target.uid} pkg=${target.packageName} route=$route label=${_activeTargetLabel.value}")
            RvcSidebarCache.writeAsync(this)
        } else {
            Log.e(
                TAG,
                "target switch failed uid=${target.uid} pkg=${target.packageName} " +
                    "err=${res.error ?: "unknown"}",
            )
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "destroying: stop bridge + engine + clear trigger params")
        targetHandler.removeCallbacks(targetWatchTick)
        currentTarget = null
        _activeTargetLabel.value = null
        if (instance === this) instance = null
        HookRvcBridge.stop()
        val eng = engine
        engine = null
        engineRef = null
        retiredEngine = eng
        eng?.stop()
        val cleared = VoiceChangeHook.clear(this)
        Log.i(TAG, "onDestroy clear ok=${cleared.ok} err=${cleared.error} bridge=${HookRvcBridge.stateSnapshot()}")
        _active.value = false
        activeRoleId = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        RvcSidebarCache.writeAsync(this)
        super.onDestroy()
    }

    /** m3:0 引擎致命失败：自动停止服务、清除触发参数、报错（UI + 异常通知）。 */
    private fun handleEngineFatalError(failed: VoiceChangeRvcEngine, reason: String) {
        if (engineRef !== failed) {
            Log.i(TAG, "ignore stale engine failure reason=$reason")
            return
        }
        Log.e(TAG, "engine fatal -> auto stop: reason=$reason stats=${failed.snapshot()}")
        engineRef = null
        val eng = engine
        engine = null
        retiredEngine = eng
        HookRvcBridge.stop()
        eng?.stop()
        val cleared = VoiceChangeHook.clear(this)
        Log.i(TAG, "auto-stop clear trigger ok=${cleared.ok} err=${cleared.error} " +
                "bridge=${HookRvcBridge.stateSnapshot()}")
        _lastError.value = "变声引擎失效，已自动停止并回退原声：$reason"
        _active.value = false
        activeRoleId = null
        currentTarget = null
        _activeTargetLabel.value = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        RvcSidebarCache.writeAsync(this)
        postEngineFailureNotification(reason)
        stopSelf()
    }

    private fun postEngineFailureNotification(reason: String) {
        try {
            val open = PendingIntent.getActivity(
                this, 0,
                Intent(this, RvcComposeActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = Notification.Builder(this, ERROR_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("变声引擎失效，已自动停止")
                .setContentText("已回退原声：${reason.take(120)}")
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        "变声引擎失效，已自动停止并回退原声。\n原因：$reason"
                    ),
                )
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ERROR)
                .build()
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "engine failure notification skipped: POST_NOTIFICATIONS not granted")
                return
            }
            nm?.notify(ERROR_NOTIFICATION_ID, notif)
        } catch (t: Throwable) {
            Log.e(TAG, "postEngineFailureNotification failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "变声引擎",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "替换线路变声服务运行状态"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(ERROR_CHANNEL_ID) == null) {
            val err = NotificationChannel(
                ERROR_CHANNEL_ID,
                "变声异常提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "变声引擎失效、自动停止等异常提醒"
                setShowBadge(true)
            }
            nm.createNotificationChannel(err)
        }
    }

    private fun buildNotification(route: String, targetLabel: String? = null): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, RvcComposeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, VoiceChangeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val targetText = targetLabel?.takeIf { it.isNotBlank() } ?: "准备中…"
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("RVC 变声服务运行中")
            .setContentText(
                "当前生效：$targetText · ${VoiceChangeHook.routeLabel(route)} · 点击返回 App",
            )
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
}
