package com.rvc.app

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File

/**
 * P2:Compose 新 UI 的 ViewModel。
 *
 * 持有 RvcCore(纯业务,applicationContext,无泄漏),把 UI 需要的状态
 * 暴露为 StateFlow;动作方法内部开后台线程调 RvcCore/RoleManager/Catalog。
 *
 * 生命周期:AndroidViewModel(持 Application,随 Activity 销毁重建)。
 */
class RvcViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val PREF_BG_GUIDE_SHOWN = "vc_bg_guide_shown"
        private const val SHIZUKU_REQ_CODE = 4501
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQ_CODE) {
            refreshShizukuStatus()
            _notice.value = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                "Shizuku 授权成功"
            } else {
                "Shizuku 授权未通过，请重新请求授权"
            }
        }
    }
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizukuStatus()
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        refreshShizukuStatus()
    }

    val core = RvcCore(application)

    // ---------------- 角色(① 转化脚本角色:本地已导入) ----------------

    private val _roles = MutableStateFlow<List<RoleInfo>>(emptyList())
    val roles: StateFlow<List<RoleInfo>> = _roles.asStateFlow()

    private val _currentRoleId = MutableStateFlow<String?>(null)
    val currentRoleId: StateFlow<String?> = _currentRoleId.asStateFlow()

    /** SAF 导入后的回调结果(成功/失败消息,UI 弹 toast/日志)。 */
    private val _importResult = MutableStateFlow<String?>(null)
    val importResult: StateFlow<String?> = _importResult.asStateFlow()

    // ---------------- 自己的角色库(② 对接 catalog.roles) ----------------

    private val _catalogRoles = MutableStateFlow<List<Catalog.RoleEntry>>(emptyList())
    val catalogRoles: StateFlow<List<Catalog.RoleEntry>> = _catalogRoles.asStateFlow()

    private val _catalogLoading = MutableStateFlow(false)
    val catalogLoading: StateFlow<Boolean> = _catalogLoading.asStateFlow()

    private val _catalogError = MutableStateFlow<String?>(null)
    val catalogError: StateFlow<String?> = _catalogError.asStateFlow()

    /** m3:0 首次启动后台无限制引导弹窗（仅弹一次，关闭/去设置后持久化）。 */
    private val _showBackgroundGuide = MutableStateFlow(
        !core.prefs.getBoolean(PREF_BG_GUIDE_SHOWN, false)
    )
    val showBackgroundGuide: StateFlow<Boolean> = _showBackgroundGuide.asStateFlow()

    fun dismissBackgroundGuide() {
        core.prefs.edit().putBoolean(PREF_BG_GUIDE_SHOWN, true).apply()
        _showBackgroundGuide.value = false
    }

    init {
        refreshRoles()
        refreshCatalogRoles()
        refreshShizukuStatus()
        registerShizukuListeners()
    }

    // ---------------- 动作 ----------------

    /** 重扫本地已导入角色 + 当前选中。 */
    fun refreshRoles() {
        _roles.value = RoleManager.scanRoles(core.filesDir)
        _currentRoleId.value = RoleManager.currentRoleId(core.prefs)
    }

    /** 切换当前角色。若有变声线路运行中:自动停止并提示重新开启。 */
    fun setCurrentRole(id: String) {
        RoleManager.setCurrentRole(core.prefs, id)
        _currentRoleId.value = id
        if (stopAllActiveRoutesForChange()) {
            _notice.value = "角色已切换,变声已停止,请重新开启变声"
        }
    }

    /** 删除角色。若删除的是当前角色且任一变声线路运行中 → 停止并清除触发参数、提示。 */
    fun deleteRole(modelId: String) {
        val ok = RoleManager.deleteRole(core.filesDir, core.prefs, modelId)
        refreshRoles()
        if (ok) {
            if (stopAllActiveRoutesForChange()) {
                _notice.value = "角色已删除,变声已停止"
            } else {
                _notice.value = "角色已删除"
            }
        } else {
            _notice.value = "删除失败"
        }
    }

    private fun isAnyVcRouteActive(): Boolean =
        VoiceChangeService.isRunning() ||
            VoiceChangeService.active.value || VoiceChangeService.isTransportRunning()

    /** 参数/角色变化：停实时变声；返回是否有活动线路被停止。 */
    private fun stopAllActiveRoutesForChange(): Boolean {
        if (!isAnyVcRouteActive()) return false
        val ctx = getApplication<Application>()
        try {
            VoiceChangeService.stop(ctx)
        } catch (t: Throwable) {
            android.util.Log.w("RvcVM", "stop service for route change failed: $t")
        }
        return true
    }

    /** 重命名角色。成功返回 true(UI 关弹窗)。 */
    fun renameRole(modelId: String, newName: String): Boolean {
        val ok = RoleManager.renameRole(core.filesDir, modelId, newName)
        if (ok) refreshRoles()
        return ok
    }

    // ---------------- 一次性提示(跨页全局,如首页/模型包共用) ----------------

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** 发一条一次性提示(UI 展示后调 consumeNotice 清除)。 */
    fun postNotice(msg: String) {
        _notice.value = msg
    }

    fun consumeNotice() {
        _notice.value = null
    }

    /** SAF 导入角色包(content:// uri)。成功/失败经 importResult 回调。 */
    fun importRole(uri: Uri) {
        viewModelScope.launch {
            _importResult.value = null
            val msg = try {
                val id = withContext(Dispatchers.IO) {
                    RoleManager.importUri(getApplication(), uri, core.filesDir)
                }
                refreshRoles()
                "角色导入成功: $id"
            } catch (e: Throwable) {
                "角色导入失败: ${e.message ?: e}"
            }
            _importResult.value = msg
        }
    }

    /** 拉取 catalog.roles(自己的角色库)。 */
    fun refreshCatalogRoles() {
        if (_catalogLoading.value) return
        _catalogLoading.value = true
        _catalogError.value = null
        viewModelScope.launch {
            val (roles, err) = withContext(Dispatchers.IO) {
                try {
                    val c = Catalog.fetch()
                    if (c == null) emptyList<Catalog.RoleEntry>() to "在线目录不可达"
                    else c.roles to null
                } catch (e: Throwable) {
                    emptyList<Catalog.RoleEntry>() to (e.message ?: "拉取失败")
                }
            }
            _catalogRoles.value = roles
            _catalogError.value = err
            _catalogLoading.value = false
        }
    }

    /** 清除 importResult(UI 消费后调用,防止重复 toast)。 */
    fun consumeImportResult() {
        _importResult.value = null
    }

    // ---------------- 在线库(共享件 + 在线角色) ----------------

    /** 共享件状态:已就绪/缺失 + 已装版本。 */
    data class SharedStatus(val ready: Boolean, val version: Int)

    private val _sharedStatus = MutableStateFlow(SharedStatus(false, 0))
    val sharedStatus: StateFlow<SharedStatus> = _sharedStatus.asStateFlow()

    private val _downloadState = MutableStateFlow<String?>(null)   // 状态文案
    private val _downloadProgress = MutableStateFlow(0)            // 0..100
    private val _downloading = MutableStateFlow(false)
    val downloadState: StateFlow<String?> = _downloadState.asStateFlow()
    val downloadProgress: StateFlow<Int> = _downloadProgress.asStateFlow()
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    /** SAF 导入 shared.zip 后的结果消息。 */
    private val _sharedImportResult = MutableStateFlow<String?>(null)
    val sharedImportResult: StateFlow<String?> = _sharedImportResult.asStateFlow()

    /** 在线授权角色(compatibleRoles:catalog 里 permission=authorized 且匹配本机 SoC)。 */
    private val _onlineRoles = MutableStateFlow<List<Pair<Catalog.RoleEntry, Catalog.RoleFile>>>(emptyList())
    val onlineRoles: StateFlow<List<Pair<Catalog.RoleEntry, Catalog.RoleFile>>> = _onlineRoles.asStateFlow()

    fun refreshSharedStatus() {
        _sharedStatus.value = SharedStatus(
            ready = RoleManager.isSharedReady(core.filesDir),
            version = RoleManager.installedSharedVersion(core.filesDir),
        )
    }

    /** 从 catalog 下载共享件(自动选源,带进度)。 */
    fun downloadSharedFromCatalog() {
        if (_downloading.value) return
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "拉取目录并确认 SoC…"
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val catalog = Catalog.fetch()
                        ?: return@withContext "在线目录不可达 → 请用 SAF 导入 shared.zip"
                    val soc = RoleManager.effectiveSoc()
                    if (soc.isEmpty()) return@withContext "未识别到 SoC → 请用 SAF 导入 shared.zip"
                    val shared = Catalog.compatibleShared(catalog, soc)
                        ?: return@withContext "软件暂不支持 $soc(目录里没有对应共享件)"
                    if (shared.version < RoleManager.MIN_MODEL_VERSION) {
                        return@withContext "该共享件版本过低(v${shared.version} < v${RoleManager.MIN_MODEL_VERSION}),请升级 App"
                    }
                    if (RoleManager.isSharedReady(core.filesDir) &&
                        RoleManager.installedSharedVersion(core.filesDir) >= shared.version
                    ) {
                        return@withContext "共享件已是最新(v${shared.version}),无需下载"
                    }
                    val src = SharedDownloader.probeAndPick(
                        shared.mirrors.map { SharedDownloader.Source(it.key, it.value) }
                    ) ?: return@withContext "共享件源不可达 → 请用 SAF 导入"
                    val dest = File(core.filesDir, "shared.zip")
                    val ok = SharedDownloader.download(src, dest) { done, total ->
                        val pct = if (total != null && total > 0) ((done * 100) / total).toInt() else 0
                        _downloadProgress.value = pct
                        _downloadState.value = "下载 ${done / 1048576}MB / ${(total ?: 0) / 1048576}MB"
                    }
                    if (!ok) return@withContext "共享件下载失败 → 请用 SAF 导入"
                    try {
                        RoleManager.importZipFile(dest, core.filesDir)
                        dest.delete()
                        "共享件下载+解压完成 ✔"
                    } catch (e: Throwable) {
                        "共享件解压/校验失败: ${e.message ?: e}"
                    }
                } catch (e: Throwable) {
                    "下载失败: ${e.message ?: e}"
                }
            }
            _downloadState.value = result
            _downloading.value = false
            refreshSharedStatus()
        }
    }

    /** SAF 导入 shared.zip(content:// uri)。 */
    fun importShared(uri: Uri) {
        viewModelScope.launch {
            _sharedImportResult.value = null
            val msg = try {
                withContext(Dispatchers.IO) {
                    RoleManager.importUri(getApplication(), uri, core.filesDir)
                }
                refreshSharedStatus()
                "共享件导入成功"
            } catch (e: Throwable) {
                "共享件导入失败: ${e.message ?: e}"
            }
            _sharedImportResult.value = msg
        }
    }

    fun consumeSharedImportResult() {
        _sharedImportResult.value = null
    }

    /** 拉取在线授权角色(catalog.roles 中 permission=authorized 且匹配本机 SoC)。 */
    fun refreshOnlineRoles() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val c = Catalog.fetch()
                    if (c != null) {
                        _onlineRoles.value = Catalog.compatibleRoles(c, RoleManager.effectiveSoc())
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 从 catalog 下载在线角色(自动选源)。 */
    fun downloadOnlineRole(role: Catalog.RoleEntry, file: Catalog.RoleFile) {
        if (_downloading.value) return
        _downloading.value = true
        _downloadProgress.value = 0
        _downloadState.value = "探测角色源…"
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    if (file.mirrors.isEmpty()) return@withContext "角色 ${role.name} 没有可用镜像"
                    val src = SharedDownloader.probeAndPick(
                        file.mirrors.map { SharedDownloader.Source(it.key, it.value) }
                    ) ?: return@withContext "角色源不可达"
                    val dest = File(core.filesDir, "role_${role.id}.zip")
                    val ok = SharedDownloader.download(src, dest) { done, total ->
                        val pct = if (total != null && total > 0) ((done * 100) / total).toInt() else 0
                        _downloadProgress.value = pct
                        _downloadState.value = "下载 ${done / 1048576}MB / ${(total ?: 0) / 1048576}MB"
                    }
                    if (!ok) return@withContext "角色下载失败"
                    try {
                        RoleManager.importZipFile(dest, core.filesDir)
                        dest.delete()
                        refreshRoles()
                        "角色 ${role.name} 安装完成 ✔"
                    } catch (e: Throwable) {
                        "角色解压/校验失败: ${e.message ?: e}"
                    }
                } catch (e: Throwable) {
                    "下载失败: ${e.message ?: e}"
                }
            }
            _downloadState.value = result
            _downloading.value = false
        }
    }

    // ---------------- 设置(注入模块 / SoC) ----------------

    /** m1:2 替换线路前台服务开关状态（直接由 VoiceChangeService.active 驱动）。 */
    val vcServiceActive: StateFlow<Boolean> = VoiceChangeService.active
    val vcServiceConnected: StateFlow<Boolean> = VoiceChangeService.connected
    val vcServiceError: StateFlow<String?> = VoiceChangeService.lastError

    /** 当前生效目标显示名（应用名优先，取不到回退包名；不含 UID）。 */
    val vcActiveTargetLabel: StateFlow<String?> = VoiceChangeService.activeTargetLabel

    // ---------------- 机架（Shizuku 虚拟麦）与目标 App ----------------

    private val _shizukuStatus = MutableStateFlow<ShizukuChassis.Status?>(null)
    val shizukuStatus: StateFlow<ShizukuChassis.Status?> = _shizukuStatus.asStateFlow()

    private val _shizukuProbing = MutableStateFlow(false)
    val shizukuProbing: StateFlow<Boolean> = _shizukuProbing.asStateFlow()

    private val _shizukuProbeResult = MutableStateFlow<String?>(null)
    val shizukuProbeResult: StateFlow<String?> = _shizukuProbeResult.asStateFlow()

    private fun registerShizukuListeners() {
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        } catch (t: Throwable) {
            android.util.Log.w("RvcVM", "add Shizuku permission listener failed: ${t.message}")
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        } catch (t: Throwable) {
            android.util.Log.w("RvcVM", "add Shizuku binder listener failed: ${t.message}")
        }
        try {
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        } catch (t: Throwable) {
            android.util.Log.w("RvcVM", "add Shizuku dead listener failed: ${t.message}")
        }
    }

    private fun unregisterShizukuListeners() {
        try { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) } catch (_: Throwable) {}
        try { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) } catch (_: Throwable) {}
        try { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) } catch (_: Throwable) {}
    }

    /** 刷新官方 Shizuku 安装/服务/授权状态（只在主线程更新 UI StateFlow）。 */
    fun refreshShizukuStatus() {
        viewModelScope.launch {
            val st = withContext(Dispatchers.IO) {
                try {
                    ShizukuChassis.status(getApplication())
                } catch (_: Throwable) {
                    ShizukuChassis.Status(false, null, false, -1)
                }
            }
            _shizukuStatus.value = st
        }
    }

    fun openShizukuApp() {
        if (!ShizukuChassis.openShizuku(getApplication())) {
            _notice.value = "无法打开官方 Shizuku，请手动打开"
        }
    }

    fun requestShizukuPermission() {
        val st = _shizukuStatus.value ?: try {
            ShizukuChassis.status(getApplication())
        } catch (_: Throwable) {
            null
        }
        when {
            st == null || !st.installed -> _notice.value = "请先安装官方 Shizuku（moe.shizuku.privileged.api）"
            !st.binderAlive -> {
                _notice.value = "Shizuku 服务未运行，请先打开官方 Shizuku 并启动 Root 服务"
                openShizukuApp()
            }
            st.permissionGranted -> _notice.value = "Shizuku 已授权"
            ShizukuChassis.requestPermission(SHIZUKU_REQ_CODE) -> {
                _notice.value = "请在 Shizuku 弹窗中允许本应用使用 Shizuku"
            }
            else -> _notice.value = "请求 Shizuku 授权失败，请打开官方 Shizuku 后重试"
        }
    }

    fun runShizukuProbe() {
        if (_shizukuProbing.value) return
        _shizukuProbing.value = true
        _shizukuProbeResult.value = "正在探测 Shizuku Root 音频路由权限…"
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    ShizukuChassis.probe(getApplication())
                }
                _shizukuProbeResult.value = (if (res.ok) "✓ " else "✗ ") + res.message
            } catch (t: Throwable) {
                _shizukuProbeResult.value = "✗ 探测失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _shizukuProbing.value = false
            }
        }
    }

    /** 变声目标 App 名单（多选；Shizuku 机架要求至少选择一个目标）。 */
    private val _targetApps = MutableStateFlow(sanitizeTargets(RvcTargets.loadSavedTargets(application)))
    val targetApps: StateFlow<List<RvcTargets.Target>> = _targetApps.asStateFlow()

    /** 去除本 App 自身（Shizuku 目标策略若命中自己会截获采集链路）。 */
    private fun sanitizeTargets(list: List<RvcTargets.Target>): List<RvcTargets.Target> {
        val app = getApplication<Application>()
        val selfPkg = app.packageName
        val selfUid = app.applicationInfo.uid
        return list
            .map { RvcTargets.Target(it.uid, it.packageName.trim()) }
            .filter { it.uid > 0 && it.packageName.isNotEmpty() }
            .filter { it.packageName != selfPkg && it.uid != selfUid }
            .distinctBy { it.packageName }
    }

    /** 保存多选名单；运行中即时重算当前目标（不重启引擎，Shizuku 清空目标时会安全停止）。 */
    fun setTargetApps(targets: List<RvcTargets.Target>) {
        val clean = sanitizeTargets(targets)
        if (clean == _targetApps.value) return
        val ctx = getApplication<Application>()
        RvcTargets.saveTargets(ctx, clean)
        _targetApps.value = clean
        android.util.Log.i(
            "RvcVM",
            "setTargetApps n=${clean.size} pkgs=${clean.joinToString { it.packageName }}",
        )
        if (VoiceChangeService.isRunning() || VoiceChangeService.active.value) {
            VoiceChangeService.onTargetsChanged()
        }
    }

    /** 显式开关：启动/停止实时变声前台服务（Shizuku 虚拟麦）。 */
    fun setVcServiceActive(active: Boolean) {
        if (active == VoiceChangeService.active.value) return
        android.util.Log.d("RvcVM", "setVcServiceActive($active)")
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            try {
                if (active) {
                    if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        _notice.value = "缺少麦克风权限，请先允许 RVC Mobile 使用麦克风"
                        return@launch
                    }
                    if (_targetApps.value.isEmpty()) {
                        _notice.value = "请先在首页选择变声目标 App"
                        return@launch
                    }
                    val st = try {
                        ShizukuChassis.status(ctx)
                    } catch (_: Throwable) {
                        null
                    }
                    if (st != null) _shizukuStatus.value = st
                    when {
                        st == null || !st.installed -> {
                            _notice.value = "未安装官方 Shizuku，请先在设置页查看机架状态"
                            return@launch
                        }
                        !st.binderAlive -> {
                            _notice.value = "Shizuku 服务未运行；请打开官方 Shizuku 并启动 Root 服务"
                            return@launch
                        }
                        !st.permissionGranted -> {
                            _notice.value = "尚未授权本应用使用 Shizuku；请到设置页请求授权"
                            return@launch
                        }
                    }
                    val vp = params()
                    android.util.Log.i("RvcVM", "start VoiceChangeService")
                    VoiceChangeService.start(
                        ctx, vp.key, vp.rms, vp.idx, vp.prot,
                        role = RoleManager.currentRoleId(core.prefs),
                        f0 = _debugF0.value,
                        brightness = _debugBrightness.value,
                    )
                } else {
                    VoiceChangeService.stop(ctx)
                }
            } catch (t: Throwable) {
                android.util.Log.e("RvcVM", "setVcServiceActive fail", t)
                _notice.value = "前台服务操作失败: ${t.javaClass.simpleName}"
            }
        }
    }

    private val _soc = MutableStateFlow<String?>(null)
    val soc: StateFlow<String?> = _soc.asStateFlow()

    fun refreshState() {
        _soc.value = RoleManager.effectiveSoc().ifEmpty { null }
        _targetApps.value = sanitizeTargets(RvcTargets.loadSavedTargets(getApplication()))
        refreshShizukuStatus()
    }

    /** 手动选择本机 SoC(设置页弹窗)。null = 恢复自动检测。 */
    fun setSocOverride(soc: String?) {
        if (soc == null) {
            core.prefs.edit().remove("soc_override").apply()
        } else {
            core.prefs.edit().putString("soc_override", soc).apply()
        }
        RoleManager.setManualSoc(soc)
        _soc.value = RoleManager.effectiveSoc().ifEmpty { null }
    }

    // ---------------- 调试页(P2.5) ----------------

    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

    /** 调试日志:追加一行(带时间戳),cap 200 行。线程安全(StateFlow.update)。 */
    fun debugLog(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        _logLines.update { (it + "[$ts] $msg").takeLast(200) }
    }

    /** 清空调试日志。 */
    fun clearLog() {
        _logLines.value = emptyList()
    }

    // 调试参数(持久化到 rvc_prefs,与悬浮面板共用默认值)
    private val initialParams = RvcParamsStore.load(core.prefs)
    private val _debugProfile = MutableStateFlow(false)
    val debugProfile: StateFlow<Boolean> = _debugProfile.asStateFlow()
    private val _debugKey = MutableStateFlow(initialParams.key.toString())
    val debugKey: StateFlow<String> = _debugKey.asStateFlow()
    private val _debugRms = MutableStateFlow(initialParams.rms.toString())
    val debugRms: StateFlow<String> = _debugRms.asStateFlow()
    private val _debugIdx = MutableStateFlow(initialParams.idx.toString())
    val debugIdx: StateFlow<String> = _debugIdx.asStateFlow()
    private val _debugProt = MutableStateFlow(initialParams.prot.toString())
    val debugProt: StateFlow<String> = _debugProt.asStateFlow()
    private val _debugF0 = MutableStateFlow(initialParams.f0)
    val debugF0: StateFlow<String> = _debugF0.asStateFlow()
    private val _debugBrightness = MutableStateFlow(initialParams.brightness)
    val debugBrightness: StateFlow<Int> = _debugBrightness.asStateFlow()

    /** 开发者模式专用 F0（仅 iSTFT 调试动作使用，允许 gf_ref；不影响实时变声）。 */
    private val _debugTestF0 = MutableStateFlow("fcpe")
    val debugTestF0: StateFlow<String> = _debugTestF0.asStateFlow()

    // 侧栏经 AIDL 修改参数时，同步刷新正在运行的 App UI 状态（仅改显示状态，
    // 不触发 persistParams/onParamsChanged，避免回调成环或额外停掉变声服务）。
    private val externalParamsListener = RvcParamsBus.Listener { p ->
        _debugKey.value = p.key.coerceIn(-12, 12).toString()
        _debugRms.value = p.rms.coerceIn(0f, 1f).toString()
        _debugIdx.value = p.idx.coerceIn(0f, 1f).toString()
        _debugProt.value = p.prot.coerceIn(0f, 0.5f).toString()
        _debugF0.value = if (p.f0 in setOf("fcpe", "rmvpe")) p.f0 else "fcpe"
        _debugBrightness.value = p.brightness.coerceIn(0, 100)
    }

    init {
        RvcParamsBus.addListener(externalParamsListener)
    }

    override fun onCleared() {
        RvcParamsBus.removeListener(externalParamsListener)
        unregisterShizukuListeners()
        super.onCleared()
    }

    // 实测延迟(prefs 持久化,杀后台不丢)
    private val _latencyMs = MutableStateFlow<String?>(null)
    val latencyMs: StateFlow<String?> = _latencyMs.asStateFlow()

    fun setDebugProfile(v: Boolean) { _debugProfile.value = v }
    fun setDebugKey(v: String) { _debugKey.value = v; persistParams(); onParamsChanged() }
    fun setDebugRms(v: String) { _debugRms.value = v; persistParams(); onParamsChanged() }
    fun setDebugIdx(v: String) { _debugIdx.value = v; persistParams(); onParamsChanged() }
    fun setDebugProt(v: String) { _debugProt.value = v; persistParams(); onParamsChanged() }
    fun setDebugF0(v: String) {
        if (v !in setOf("fcpe", "rmvpe")) return
        _debugF0.value = v; persistParams(); onParamsChanged()
    }
    fun setDebugBrightness(v: Int) { _debugBrightness.value = v; persistParams(); onParamsChanged() }
    fun setDebugTestF0(v: String) {
        if (v in setOf("fcpe", "rmvpe", "gf_ref")) _debugTestF0.value = v
    }

    /** 六个参数持久化到 rvc_prefs（悬浮面板与 App 共用）。 */
    private fun persistParams() {
        RvcParamsStore.save(
            core.prefs,
            RvcParams(
                key = _debugKey.value.toIntOrNull() ?: 0,
                rms = _debugRms.value.toFloatOrNull() ?: 0.75f,
                idx = _debugIdx.value.toFloatOrNull() ?: 0.5f,
                prot = _debugProt.value.toFloatOrNull() ?: 0.4f,
                f0 = _debugF0.value,
                brightness = _debugBrightness.value,
            ),
        )
    }

    // 参数一变立刻触发:若任一变声线路运行中自动停止,
    // 提示重新开启变声;改完由用户自己点开开关。
    private fun onParamsChanged() {
        if (!isAnyVcRouteActive()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            if (VoiceChangeService.isRunning() || VoiceChangeService.active.value ||
                VoiceChangeService.isTransportRunning()
            ) {
                VoiceChangeService.stop(ctx)
            }
            _notice.value = "参数已修改,变声已停止,请重新开启变声"
        }
    }

    /** 调试页打开时:恢复上次实测延迟。 */
    fun refreshLatency() {
        _latencyMs.value = core.prefs.getString("latency_measured_ms", null)
    }

    // F0 提取器加载去重(fcpe/rmvpe/gf_ref)
    private val f0Loading = mutableMapOf<String, Boolean>()
    private val f0Loaded = mutableMapOf<String, Boolean>()

    fun ensureF0(m: String) {
        if (f0Loaded[m] == true || f0Loading[m] == true) return
        f0Loading[m] = true
        debugLog("加载 F0 提取器 $m …")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { core.pyInitF0(m) }
                f0Loaded[m] = true
                debugLog("F0 $m 已就绪")
            } catch (e: Throwable) {
                f0Loaded.remove(m)
                debugLog("F0 加载失败: $e")
            } finally {
                f0Loading[m] = false
            }
        }
    }

    /** 解析调试参数面板(非法输入回默认值)。 */
    private data class DebugParams(val key: Int, val rms: Float, val idx: Float, val prot: Float)

    private fun params(): DebugParams = DebugParams(
        key = _debugKey.value.toIntOrNull() ?: 0,
        rms = _debugRms.value.toFloatOrNull() ?: 0.75f,
        idx = _debugIdx.value.toFloatOrNull() ?: 0.5f,
        prot = _debugProt.value.toFloatOrNull() ?: 0.4f,
    )

    /** 通用后台跑 Python 自检:日志前缀 + 结果标签。 */
    private fun runPy(tag: String, resTag: String, block: () -> String) {
        debugLog("$tag (profile=${_debugProfile.value})…")
        viewModelScope.launch {
            try {
                debugLog("$resTag: " + withContext(Dispatchers.IO) { block() })
            } catch (e: Throwable) {
                debugLog("PY FAIL: $e")
            }
        }
    }

    /** 3 模型全检。 */
    fun runAllModels() = runPy("3 模型全检", "RESULT_ALL") { core.pySelfTestAll(_debugProfile.value) }

    /** 全链路自检。 */
    fun runFullChain() = runPy("全链路", "RESULT_FULL") { core.pySelfTestFull(_debugProfile.value) }

    /** ② 拆分测速(z_producer + dec_short 滑窗)。 */
    fun runRoute2() = runPy("② 拆分测速", "RESULT_ROUTE2") { core.pySelfTestRoute2(_debugProfile.value) }

    /** iSTFT dec 块级流式自测（开发者模式可单独选 gf_ref 调试参考输入）。 */
    fun runRoute2Istft() {
        val f0m = _debugTestF0.value
        val br = _debugBrightness.value / 100f
        runPy("iSTFT 拆分测速 (f0=$f0m b=$br)", "RESULT_ROUTE2_ISTFT") {
            core.pySelfTestRoute2Istft(_debugProfile.value, f0m, br)
        }
    }

    /** M2 内存链路验证(process_audio vs PC 参考)。 */
    fun runLiveIo() = runPy("内存链路验证", "RESULT_LIVE") { core.pySelfTestLiveIo(_debugProfile.value) }

    /** 模拟实时:参考音频 → 实时链路 → AudioTrack 播放(40k)。 */
    fun runSim() {
        val p = params()
        val f0m = _debugF0.value
        debugLog("模拟实时:参考音频→实时链路→播放 key=%d rms=%.2f idx=%.2f prot=%.2f f0=%s"
            .format(p.key, p.rms, p.idx, p.prot, f0m))
        viewModelScope.launch {
            try {
                val outBytes = withContext(Dispatchers.IO) {
                    core.pyProcessStreamV2Ref(_debugProfile.value, p.key, p.rms, p.idx, p.prot, f0m)
                }
                val outF = FloatArray(outBytes.size / 4)
                java.nio.ByteBuffer.wrap(outBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer().get(outF)
                playFloatPcm(outF)
                debugLog("模拟播放 %d samples @40k (%.2fs)".format(outF.size, outF.size / 40000.0))
            } catch (e: Throwable) {
                debugLog("SIM FAIL: $e")
            }
        }
    }

    /** M2 实时:录音 2.24s(16k)→ 变声 → AudioTrack 播放(40k)。调用前需已授权麦克风。 */
    fun runLive() {
        val p = params()
        val f0m = _debugF0.value
        debugLog("实时:录音→变声→播放 key=%d rms=%.2f idx=%.2f prot=%.2f f0=%s"
            .format(p.key, p.rms, p.idx, p.prot, f0m))
        viewModelScope.launch {
            try {
                val outBytes = withContext(Dispatchers.IO) {
                    val sr = 16000
                    val n = 35840   // 2.24s
                    val minBuf = android.media.AudioRecord.getMinBufferSize(
                        sr, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_FLOAT)
                    val rec = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, sr,
                        android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_FLOAT,
                        minBuf * 2)
                    if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
                        return@withContext ByteArray(0)
                    }
                    rec.startRecording()
                    val buf = FloatArray(n)
                    var rd = 0
                    while (rd < n) {
                        val r = rec.read(buf, rd, n - rd, android.media.AudioRecord.READ_BLOCKING)
                        if (r > 0) rd += r else break
                    }
                    rec.stop(); rec.release()
                    debugLog("录音完成 $rd samples")
                    if (rd < n) return@withContext ByteArray(0)
                    val inBytes = ByteArray(n * 4)
                    java.nio.ByteBuffer.wrap(inBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer().put(buf)
                    core.pyProcessAudio(_debugProfile.value, inBytes, p.key, p.rms, p.idx, p.prot, f0m)
                }
                if (outBytes.isEmpty()) {
                    debugLog("LIVE FAIL: 录音不足或处理失败")
                    return@launch
                }
                val outF = FloatArray(outBytes.size / 4)
                java.nio.ByteBuffer.wrap(outBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer().get(outF)
                playFloatPcm(outF)
                debugLog("变声播放 %d samples @40k (%.2fs)".format(outF.size, outF.size / 40000.0))
            } catch (e: Throwable) {
                debugLog("LIVE FAIL: $e")
            }
        }
    }

    /** 播放 40k float PCM(AudioTrack MODE_STATIC)。 */
    private fun playFloatPcm(outF: FloatArray) {
        val tr = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(android.media.AudioFormat.Builder()
                .setSampleRate(40000)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(outF.size * 4)
            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
            .build()
        tr.write(outF, 0, outF.size, android.media.AudioTrack.WRITE_BLOCKING)
        tr.play()
    }

    /** 延迟自测:合成音频推入测稳态 T_proc,结果持久化。
     * 测延迟固定 idx=0(纯 NPU T_proc,不依赖索引资源)。 */
    fun runLatencyTest() {
        val p = params()
        debugLog("测延迟 (key=${p.key} rms=%.2f idx=0 prot=%.2f)…".format(p.rms, p.prot))
        viewModelScope.launch {
            try {
                val ms = withContext(Dispatchers.IO) {
                    core.pyStreamCreate(
                        _debugProfile.value, p.key, p.rms, 0f, p.prot, 64, 12,
                        _debugF0.value, _debugBrightness.value / 100f,
                    )
                    core.pyStreamMeasureLatency()
                }
                val s = "%.0f".format(ms)
                core.prefs.edit().putString("latency_measured_ms", s).apply()
                _latencyMs.value = s
                val thermal = core.readThermalSummary()
                debugLog("实测延迟 = $s ms (块时长预算 370ms, 实时需 <=370) | $thermal")
            } catch (e: Throwable) {
                debugLog("测延迟失败: $e")
            }
        }
    }
}
