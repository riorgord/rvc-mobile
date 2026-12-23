package com.rvc.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.rvc.app.overlay.FloatingOverlayService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 实时变声前台服务：只编排「机架传输 + RVC 引擎」，不改动引擎内部 DSP。
 *
 * 机架仅有官方 Shizuku 虚拟麦：
 *   App 前台服务经 Root helper 采集原始麦克风 → RVC 引擎 → loopback → helper
 *   注册按目标 UID 的 AudioPolicy 注入目标 App 录音链路。
 *
 * 失败语义：引擎/传输层致命错误或用户停止时释放本机架注入策略，
 * 目标 App 自动恢复原声；异常通过 lastError + 通知告知用户。
 */
class VoiceChangeService : Service() {

    companion object {
        private const val TAG = "RvcVcService"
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
        const val EXTRA_ROLE = "vc_role"
        const val EXTRA_F0 = "vc_f0"
        const val EXTRA_BRIGHTNESS = "vc_brightness"
        private const val TARGET_WATCH_INTERVAL_MS = 500L
        private const val USAGE_GRANT_RETRY_MS = 5_000L

        @Volatile private var instance: VoiceChangeService? = null

        private val _active = MutableStateFlow(false)
        val active: StateFlow<Boolean> = _active.asStateFlow()

        private val _connected = MutableStateFlow(false)
        /** 当前机架注入通道是否已就绪（Shizuku 目标策略启用 / 旧 TCP 已连接）。 */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        /** 当前生效目标显示名：应用名优先，取不到回退包名；不暴露 UID。 */
        private val _activeTargetLabel = MutableStateFlow<String?>(null)
        val activeTargetLabel: StateFlow<String?> = _activeTargetLabel.asStateFlow()

        @Volatile private var engineRef: VoiceChangeRvcEngine? = null
        @Volatile private var retiredEngine: VoiceChangeRvcEngine? = null
        @Volatile private var activeRoleId: String? = null

        fun isRunning(): Boolean = _active.value

        /** 已停止的引擎线程是否仍存活(供试听暂停接管前等待 Python 侧彻底退出)。 */
        fun lastEngineAlive(): Boolean = retiredEngine?.isProcessorAlive() == true

        /** 当前接管角色 id;未运行返回 null。侧栏/面板用。 */
        fun currentActiveRole(): String? = if (_active.value) activeRoleId else null

        fun engineReady(): Boolean = engineRef?.isEngineReady() == true
        fun engineError(): String? = engineRef?.lastEngineError()

        /** 当前机架传输层是否仍在运行。 */
        fun isTransportRunning(): Boolean =
            instance?.transport?.isRunning() == true

        /** 当前生效目标显示名（未运行时 null）。 */
        fun currentTargetLabelOrNull(): String? = _activeTargetLabel.value

        /** 诊断用机架标签。 */
        fun currentRouteLabelOrNull(): String? = if (_active.value) "Shizuku 虚拟麦" else null

        fun currentChassisLabel(): String? = currentRouteLabelOrNull()

        /** 诊断快照。 */
        fun engineState(): String = engineRef?.snapshot() ?: "no-engine"

        /** 由前台 Activity/侧栏/面板/试听恢复显式调用；参数=当前面板值。 */
        fun start(
            ctx: Context,
            key: Int = 0,
            rms: Float = 0.75f,
            idx: Float = 0.5f,
            prot: Float = 0.4f,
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
            if (role != null) i.putExtra(EXTRA_ROLE, role)
            if (f0 != null) i.putExtra(EXTRA_F0, f0)
            if (brightness != null) i.putExtra(EXTRA_BRIGHTNESS, brightness)
            ctx.startForegroundService(i)
        }

        /** 显式停止（UI 开关关闭 / 切换机架 / 角色参数变化）。 */
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, VoiceChangeService::class.java))
        }

        /** 清掉旧错误条。 */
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
    @Volatile private var transport: RvcTransport? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val targetHandler = Handler(Looper.getMainLooper())
    private var foregroundTracker = ForegroundAppWatcher.Tracker()
    private var currentTarget: RvcTargets.Target? = null
    private var pendingTarget: RvcTargets.Target? = null
    @Volatile private var lastUsageGrantAttemptMs = 0L
    private val targetWatchTick = object : Runnable {
        override fun run() {
            if (!_active.value) return
            pollTargetSwitch()
            targetHandler.postDelayed(this, TARGET_WATCH_INTERVAL_MS)
        }
    }

    /** 更新当前生效目标显示状态；切换成功时同步刷新统一常驻通知。 */
    private fun publishActiveTarget(target: RvcTargets.Target?, updateNotification: Boolean) {
        currentTarget = target
        pendingTarget = null
        _activeTargetLabel.value = target?.let { targetAppLabel(this, it) }
        if (updateNotification && _active.value) {
            RvcStatusNotifier.update(this)
        }
    }

    /**
     * 停止本服务的常驻通知状态:
     *  - 面板前台服务仍在时, 仅解除自身前台归属(DETACH)并刷新成面板状态, 保留同一条通知;
     *  - 面板服务不在时直接移除通知。
     */
    private fun stopVoiceForeground() {
        try {
            if (FloatingOverlayService.isServiceAlive) {
                stopForeground(STOP_FOREGROUND_DETACH)
                RvcStatusNotifier.update(this)
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "stopVoiceForeground failed: ${t.javaClass.simpleName}: ${t.message}")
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
                stopRequested()
                return START_NOT_STICKY
            }
            else -> {
                return startRequested(intent, startId)
            }
        }
    }

    private fun stopRequested() {
        targetHandler.removeCallbacks(targetWatchTick)
        shutdownTransportAndEngine()
        currentTarget = null
        pendingTarget = null
        _activeTargetLabel.value = null
        _active.value = false
        activeRoleId = null
        stopVoiceForeground()
        stopSelf()
    }

    private fun failStart(message: String) {
        Log.e(TAG, "start failed: $message")
        targetHandler.removeCallbacks(targetWatchTick)
        shutdownTransportAndEngine()
        _lastError.value = message
        _active.value = false
        activeRoleId = null
        currentTarget = null
        pendingTarget = null
        _activeTargetLabel.value = null
        stopVoiceForeground()
        stopSelf()
    }

    private fun startRequested(intent: Intent, startId: Int): Int {
        targetHandler.removeCallbacks(targetWatchTick)
        shutdownTransportAndEngine()
        currentTarget = null
        pendingTarget = null
        _activeTargetLabel.value = null
        _active.value = true
        _connected.value = false
        _lastError.value = null

        // microphone FGS：Shizuku 机架在后台采集原始麦克风。
        RvcStatusNotifier.startForeground(this, includeMicrophone = true)
        getSystemService(NotificationManager::class.java)?.cancel(ERROR_NOTIFICATION_ID)
        Log.i(TAG, "foreground started action=${intent.action} startId=$startId")

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            failStart("缺少麦克风权限，请先在系统设置允许 RVC Mobile 使用麦克风")
            return START_NOT_STICKY
        }

        val targets = savedTargets()
        if (targets.isEmpty()) {
            failStart("请先在首页选择变声目标 App")
            return START_NOT_STICKY
        }
        val st = ShizukuChassis.status(this)
        if (!st.installed) {
            failStart("未安装官方 Shizuku，请先安装并启动 Root 服务")
            return START_NOT_STICKY
        }
        if (!st.binderAlive) {
            failStart("Shizuku 服务未运行，请打开官方 Shizuku 启动 Root 服务")
            return START_NOT_STICKY
        }
        if (!st.permissionGranted) {
            failStart("尚未授权本应用使用 Shizuku，请在设置页完成授权")
            return START_NOT_STICKY
        }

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

        val target = chooseInitialTarget()
        val tr: RvcTransport = ShizukuMicTransport(this)
        tr.onStateChanged = { connected ->
            mainHandler.post {
                if (transport === tr) {
                    _connected.value = connected
                }
            }
        }
        tr.onError = { msg ->
            mainHandler.post { handleTransportError(tr, msg) }
        }
        transport = tr
        val eng = VoiceChangeRvcEngine(
            this, pKey, pRms, pIdx, pProt, pF0, pBrightness, tr,
        )
        // 致命失败回调：处理线程 → 主线程；handle 内按 engineRef 身份忽略过期回调。
        eng.onFatalError = { msg ->
            mainHandler.post { handleEngineFatalError(eng, msg) }
        }
        engine = eng
        engineRef = eng
        eng.start()
        tr.start(eng)
        Log.i(TAG, "target uid=${target.uid} pkg=${target.packageName} " +
                "params=($pKey,$pRms,$pIdx,$pProt) f0=$pF0 brightness=$pBrightness")
        pendingTarget = target
        tr.setTarget(target) { ok, err ->
            mainHandler.post { onTargetResult(tr, target, ok, err) }
        }
        return START_STICKY
    }

    private fun onTargetResult(
        tr: RvcTransport,
        target: RvcTargets.Target,
        ok: Boolean,
        err: String?,
    ) {
        if (transport !== tr || !_active.value) {
            Log.i(TAG, "ignore stale target result uid=${target.uid} ok=$ok")
            return
        }
        if (ok) {
            publishActiveTarget(target, updateNotification = true)
            Log.i(TAG, "target active uid=${target.uid} pkg=${target.packageName} " +
                    "label=${_activeTargetLabel.value}")
            startTargetWatch()
            return
        }
        pendingTarget = null
        if (err == "busy") {
            Log.w(TAG, "target switch busy; wait next tick uid=${target.uid}")
            return
        }
        val prefix = if (currentTarget == null) "启用变声目标失败" else "切换变声目标失败"
        handleTransportError(tr, "$prefix：${err ?: "unknown"}")
    }

    /** 目标名单；过滤 App 自身（避免截获自身采集链路）。 */
    private fun savedTargets(): List<RvcTargets.Target> {
        val all = RvcTargets.loadSavedTargets(this)
        val selfUid = applicationInfo.uid
        val selfPkg = packageName
        return all.filter { it.uid != selfUid && it.packageName != selfPkg }
    }

    /** 服务启动时的初始目标：优先当前前台且已选中的 App，否则名单第一项。 */
    private fun chooseInitialTarget(): RvcTargets.Target {
        val targets = savedTargets()
        if (targets.isEmpty()) return RvcTargets.selfTarget(this)
        if (ForegroundAppWatcher.hasUsageAccess(this)) {
            val fg = foregroundTracker.poll(this)
            val hit = targets.firstOrNull { it.packageName == fg }
            if (hit != null) return hit
        }
        return targets.first()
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
        val targets = savedTargets()
        if (targets.isEmpty()) return
        if (!ForegroundAppWatcher.hasUsageAccess(this)) {
            maybeGrantUsageAccess()
            return
        }
        val fg = foregroundTracker.poll(this) ?: return
        val match = targets.firstOrNull { it.packageName == fg } ?: return
        if (!sameTarget(match, currentTarget)) switchTarget(match)
    }

    /** 名单变更时立即重算（优先前台命中项，其次保留仍在名单内的当前项，否则第一项）。 */
    private fun applyTargetSelection() {
        if (!_active.value) return
        val targets = savedTargets()
        if (targets.isEmpty()) {
            _lastError.value = "未选择变声目标 App，已停止变声"
            stopRequested()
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

    private fun sameTarget(a: RvcTargets.Target?, b: RvcTargets.Target?): Boolean =
        a != null && b != null && a.uid == b.uid && a.packageName == b.packageName

    private fun switchTarget(target: RvcTargets.Target) {
        if (sameTarget(target, currentTarget) || sameTarget(target, pendingTarget)) return
        val tr = transport ?: return
        pendingTarget = target
        tr.setTarget(target) { ok, err ->
            mainHandler.post { onTargetResult(tr, target, ok, err) }
        }
    }

    /** 释放当前传输层和引擎（幂等）。 */
    private fun shutdownTransportAndEngine() {
        val tr = transport
        transport = null
        _connected.value = false
        if (tr != null) {
            tr.onStateChanged = null
            tr.onError = null
            try {
                tr.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "transport stop failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        val eng = engine
        engine = null
        engineRef = null
        if (eng != null) retiredEngine = eng
        try {
            eng?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "engine stop failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "destroying: stop transport + engine")
        targetHandler.removeCallbacks(targetWatchTick)
        currentTarget = null
        pendingTarget = null
        _activeTargetLabel.value = null
        if (instance === this) instance = null
        shutdownTransportAndEngine()
        _active.value = false
        activeRoleId = null
        stopVoiceForeground()
        super.onDestroy()
    }

    /** 传输层失败（Shizuku helper 退出/权限不足/采集失败）：停止并释放，报错。 */
    private fun handleTransportError(failed: RvcTransport, reason: String) {
        if (transport !== failed) {
            Log.i(TAG, "ignore stale transport failure reason=$reason")
            return
        }
        Log.e(TAG, "transport fatal -> auto stop: reason=$reason")
        handleServiceFailure(reason)
    }

    /** 引擎致命失败：自动停止服务、释放注入策略、报错（UI + 异常通知）。 */
    private fun handleEngineFatalError(failed: VoiceChangeRvcEngine, reason: String) {
        if (engineRef !== failed) {
            Log.i(TAG, "ignore stale engine failure reason=$reason")
            return
        }
        Log.e(TAG, "engine fatal -> auto stop: reason=$reason stats=${failed.snapshot()}")
        handleServiceFailure(reason)
    }

    private fun handleServiceFailure(reason: String) {
        targetHandler.removeCallbacks(targetWatchTick)
        shutdownTransportAndEngine()
        _lastError.value = "变声已停止并恢复原声：$reason"
        _active.value = false
        activeRoleId = null
        currentTarget = null
        pendingTarget = null
        _activeTargetLabel.value = null
        stopVoiceForeground()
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
                .setContentTitle("变声已自动停止，已恢复原声")
                .setContentText("原因：${reason.take(120)}")
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        "变声服务已自动停止并释放虚拟麦克风，目标 App 已恢复原声。\n原因：$reason"
                    ),
                )
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ERROR)
                .build()
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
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
        RvcStatusNotifier.ensureChannel(this)
        val nm = getSystemService(NotificationManager::class.java) ?: return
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
}
