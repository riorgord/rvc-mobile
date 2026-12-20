package com.rvc.app

import android.app.Application
import android.content.Intent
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
        refreshInstallState()
        RvcSidebarCache.writeAsync(getApplication())
    }

    // ---------------- 动作 ----------------

    /** 重扫本地已导入角色 + 当前选中。 */
    fun refreshRoles() {
        _roles.value = RoleManager.scanRoles(core.filesDir)
        _currentRoleId.value = RoleManager.currentRoleId(core.prefs)
        RvcSidebarCache.writeAsync(getApplication())
    }

    /** 切换当前角色。若有任一变声线路运行中:自动停止并清除触发参数,提示重新开启。 */
    fun setCurrentRole(id: String) {
        RoleManager.setCurrentRole(core.prefs, id)
        _currentRoleId.value = id
        RvcSidebarCache.writeAsync(getApplication())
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
            VoiceChangeService.active.value || HookRvcBridge.isRunning()

    /** m1:5 参数/角色变化：停替换线路 + 清除系统触发参数；返回是否有活动线路被停止。 */
    private fun stopAllActiveRoutesForChange(): Boolean {
        if (!isAnyVcRouteActive()) return false
        val ctx = getApplication<Application>()
        if (VoiceChangeService.isRunning() || VoiceChangeService.active.value || HookRvcBridge.isRunning()) {
            try {
                VoiceChangeService.stop(ctx)
            } catch (t: Throwable) {
                android.util.Log.w("RvcVM", "stop service for route change failed: $t")
            }
            HookRvcBridge.stop()
        }
        viewModelScope.launch(Dispatchers.IO) { VoiceChangeHook.clear(ctx) }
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

    /** m2:3 替换线路触发通路：VoiceChangeHook.ROUTE_YOUME（默认）/ ROUTE_LEGACY（旧 C++ ABI）。 */
    private val _vcRoute = MutableStateFlow(VoiceChangeHook.loadRoute(application))
    val vcRoute: StateFlow<String> = _vcRoute.asStateFlow()

    /** 变声目标 App 名单（多选；空名单时服务回退本 App 自身）。 */
    private val _targetApps = MutableStateFlow(VoiceChangeHook.loadSavedTargets(application))
    val targetApps: StateFlow<List<VoiceChangeHook.Target>> = _targetApps.asStateFlow()

    /** 保存多选名单；运行中即时重算当前目标（不重启引擎，空名单回退自身）。 */
    fun setTargetApps(targets: List<VoiceChangeHook.Target>) {
        val clean = targets
            .map { VoiceChangeHook.Target(it.uid, it.packageName.trim()) }
            .filter { it.uid > 0 && it.packageName.isNotEmpty() }
            .distinctBy { it.packageName }
        if (clean == _targetApps.value) return
        val ctx = getApplication<Application>()
        VoiceChangeHook.saveTargets(ctx, clean)
        _targetApps.value = clean
        android.util.Log.i(
            "RvcVM",
            "setTargetApps n=${clean.size} pkgs=${clean.joinToString { it.packageName }}",
        )
        if (VoiceChangeService.isRunning() || VoiceChangeService.active.value) {
            VoiceChangeService.onTargetsChanged()
        }
    }

    /** m2:3 切换触发通路；若替换线路正在运行，先停止并清参数，需用户重新开启。 */
    fun setVcRoute(route: String) {
        val normalized = VoiceChangeHook.normalizeRoute(route)
        if (normalized == _vcRoute.value) return
        val ctx = getApplication<Application>()
        _vcRoute.value = normalized
        VoiceChangeHook.saveRoute(ctx, normalized)
        val running = VoiceChangeService.isRunning() ||
            VoiceChangeService.active.value || HookRvcBridge.isRunning()
        android.util.Log.i("RvcVM", "setVcRoute($normalized) serviceRunning=$running")
        if (running) {
            VoiceChangeService.stop(ctx)
            HookRvcBridge.stop()
            viewModelScope.launch(Dispatchers.IO) { VoiceChangeHook.clear(ctx) }
            _notice.value = "触发通路已切换为${VoiceChangeHook.routeLabel(normalized)},变声已停止,请重新开启变声"
        }
    }

    /** m1:2/m1:5 显式开关：启动/停止替换线路前台服务（旧 HAL 桥接已退役）。 */
    fun setVcServiceActive(active: Boolean) {
        if (active == VoiceChangeService.active.value) return
        android.util.Log.d("RvcVM", "setVcServiceActive($active)")
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            try {
                if (active) {
                    if (!VoiceChangeHook.hasPermission(ctx)) {
                        _notice.value = "缺少 MODIFY_AUDIO_SETTINGS 权限,无法启动替换线路"
                        return@launch
                    }
                    val vp = params()
                    val route = VoiceChangeHook.normalizeRoute(_vcRoute.value)
                    android.util.Log.i("RvcVM", "start VoiceChangeService route=$route")
                    VoiceChangeService.start(
                        ctx, vp.key, vp.rms, vp.idx, vp.prot, route,
                        RoleManager.currentRoleId(core.prefs),
                        _debugF0.value, _debugBrightness.value,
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

    /** 设备检测结果(安装变声注入模块前的档位判定)。null = 未检测。 */
    private val _guard = MutableStateFlow<DeviceGuard.Result?>(null)
    val guard: StateFlow<DeviceGuard.Result?> = _guard.asStateFlow()

    /** 模块安装流程状态文案(操作记录,UI 展示)。 */
    private val _installLog = MutableStateFlow<String?>(null)
    val installLog: StateFlow<String?> = _installLog.asStateFlow()

    /** 是否已提交安装等待重启。 */
    private val _installPendingReboot = MutableStateFlow(false)
    val installPendingReboot: StateFlow<Boolean> = _installPendingReboot.asStateFlow()

    private val _soc = MutableStateFlow<String?>(null)
    val soc: StateFlow<String?> = _soc.asStateFlow()

    /** 已安装版本检测：null = 未安装（或尚未完成检测）。 */
    private val _voiceModuleVersion = MutableStateFlow<String?>(null)
    val voiceModuleVersion: StateFlow<String?> = _voiceModuleVersion.asStateFlow()

    private val _sidebarModuleVersion = MutableStateFlow<String?>(null)
    val sidebarModuleVersion: StateFlow<String?> = _sidebarModuleVersion.asStateFlow()

    /** 刷新注入模块 + 侧栏 APK 的已安装状态（root 读取可能耗时，放 IO）。 */
    fun refreshInstallState() {
        viewModelScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val module = try {
                    core.moduleInstalledVersion()
                } catch (_: Throwable) {
                    null
                }
                val sidebar = try {
                    core.sidebarInstalledVersion()
                } catch (_: Throwable) {
                    null
                }
                module to sidebar
            }
            _voiceModuleVersion.value = pair.first
            _sidebarModuleVersion.value = pair.second
            android.util.Log.i(
                "RvcVM",
                "refreshInstallState module=${pair.first} sidebar=${pair.second}",
            )
        }
    }

    fun refreshState() {
        _soc.value = RoleManager.effectiveSoc().ifEmpty { null }
        _targetApps.value = VoiceChangeHook.loadSavedTargets(getApplication())
        refreshInstallState()
    }

    /** 设备兼容性检测(DeviceGuard.evaluate,后台线程)。 */
    fun runDeviceCheck() {
        viewModelScope.launch {
            _installLog.value = "① 设备兼容性检测…"
            val guard = withContext(Dispatchers.IO) { DeviceGuard.evaluate() }
            _guard.value = guard
            _installLog.value = "检测结果: tier=${guard.tier} root=${guard.rootType} " +
                "libs=${guard.targetLibs} miui=${guard.miuiVersion} android=${guard.androidRelease}"
        }
    }

    /** 安装/更新变声注入模块(后台线程;档位 RED/YELLOW 由 UI 层弹窗处理)。 */
    fun installVoiceChangeModule() {
        viewModelScope.launch {
            _installLog.value = "① 设备兼容性检测…"
            val guard = withContext(Dispatchers.IO) { DeviceGuard.evaluate() }
            _guard.value = guard
            when (guard.tier) {
                DeviceGuard.Tier.RED -> _installLog.value = "✗ 设备不满足注入模块安装条件,已拦截安装"
                DeviceGuard.Tier.YELLOW -> _installLog.value = "⚠ 设备条件有风险,需用户确认后放行"
                DeviceGuard.Tier.GREEN -> doInstallVoiceChangeModule()
            }
        }
    }

    /** YELLOW 弹窗确认后继续安装。 */
    fun confirmInstallVoiceChangeModule() {
        doInstallVoiceChangeModule()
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

    private fun doInstallVoiceChangeModule() {
        viewModelScope.launch {
            val log = withContext(Dispatchers.IO) {
                val sb = StringBuilder("✓ 用户已确认风险,继续安装\n")
                sb.append("① 检查 root…\n")
                if (!core.hasRoot()) {
                    return@withContext "✗ 未获得 root 授权:请先在 Magisk/KernelSU 中允许本应用"
                }
                sb.append("✓ root 正常\n② 检查已装注入模块版本…\n")
                val cur = core.moduleInstalledVersion()
                sb.append(if (cur != null) "当前模块版本: $cur\n" else "未检测到已装注入模块\n")
                sb.append("③ 解出内置注入模块包…\n")
                val zip = core.copyBundledModuleZip()
                if (zip == null) return@withContext "✗ 内置注入模块包读取失败"
                sb.append("✓ 已解出: ${zip.absolutePath}\n④ 执行 magisk --install-module …\n")
                var (rc, out) = core.runSu("magisk --install-module \"${zip.absolutePath}\"")
                if (rc == 0) {
                    sb.append("✓ Magisk 安装成功\n")
                } else {
                    sb.append("magisk 失败(rc=$rc),试 ksud module install …\n$out\n")
                    val (rc2, out2) = core.runSu("/data/adb/ksud module install \"${zip.absolutePath}\"")
                    if (rc2 == 0) {
                        rc = 0
                        sb.append("✓ KernelSU 安装成功\n")
                    } else {
                        sb.append("✗ KernelSU 也失败(rc=$rc2)\n$out2\n")
                    }
                }
                if (rc != 0) return@withContext "✗ 自动安装失败,请用 Magisk/KernelSU 应用手动刷 voicechange_hook_replacer.zip"
                sb.append("⑤ 安装/更新已提交,重启后生效\n")
                sb.toString()
            }
            _installLog.value = log
            refreshInstallState()
            if (log.contains("⑤ 安装/更新已提交")) {
                _installPendingReboot.value = true
            }
        }
    }

    /** 立即重启(安装变声注入模块后)。 */
    fun rebootNow() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { core.runSu("reboot") }
        }
    }

    /** 清除安装结果状态(UI 消费后)。 */
    fun consumeInstallState() {
        _installLog.value = null
        _installPendingReboot.value = false
    }

    // ---------------- 侧栏 LSPosed 模块安装 ----------------

    /** 侧栏模块安装结果(操作记录,UI 展示)。 */
    private val _sidebarInstallLog = MutableStateFlow<String?>(null)
    val sidebarInstallLog: StateFlow<String?> = _sidebarInstallLog.asStateFlow()
    private val _sidebarInstalling = MutableStateFlow(false)

    /** 安装/更新 APK 内置侧栏 LSPosed 模块(Magisk/KernelSU 通用 root pm install)。 */
    fun installSidebarModule() {
        if (_sidebarInstalling.value) return
        _sidebarInstalling.value = true
        _sidebarInstallLog.value = "正在安装侧栏模块…"
        viewModelScope.launch {
            try {
                val log = withContext(Dispatchers.IO) {
                    if (!core.hasRoot()) {
                        return@withContext "✗ 未获得 root 授权:请先在 Magisk/KernelSU 中允许本应用"
                    }
                    val apk = core.copyBundledSidebarApk()
                        ?: return@withContext "✗ 内置侧栏 APK 读取失败"
                    try {
                        // /sdcard 路径会被 SELinux 拒绝给 system_server 读取;先 root 拷到 /data/local/tmp。
                        val cmd = "cp \"${apk.absolutePath}\" /data/local/tmp/rvc_sidebar.apk && " +
                            "chmod 644 /data/local/tmp/rvc_sidebar.apk && " +
                            "pm install -r /data/local/tmp/rvc_sidebar.apk; rc=\$?; " +
                            "rm -f /data/local/tmp/rvc_sidebar.apk; exit \$rc"
                        val (rc, out) = core.runSu(cmd)
                        val tail = out.lineSequence()
                            .map { it.trim() }
                            .lastOrNull { it.isNotEmpty() }
                            .orEmpty()
                        if (rc == 0 && out.contains("Success", ignoreCase = true)) {
                            buildString {
                                appendLine("✓ 侧栏模块已安装/更新")
                                appendLine("② 请在 LSPosed 中启用本模块并勾选作用域:")
                                appendLine("   小爱安全中心 / 手机管家 (com.miui.securitycenter)")
                                append("③ 强制停止安全中心或重启后生效")
                            }
                        } else {
                            buildString {
                                append("✗ 侧栏模块安装失败 (rc=$rc)")
                                if (tail.isNotEmpty()) append(": $tail")
                                if (out.isNotBlank()) {
                                    append("\n")
                                    append(out.trim().takeLast(300))
                                }
                            }
                        }
                    } finally {
                        apk.delete()
                    }
                }
                _sidebarInstallLog.value = log
                refreshInstallState()
            } finally {
                _sidebarInstalling.value = false
            }
        }
    }

    fun consumeSidebarInstallState() {
        _sidebarInstallLog.value = null
    }

    // ---------------- 恢复原版 / 完全卸载 ----------------

    private val _uninstallLog = MutableStateFlow<String?>(null)
    val uninstallLog: StateFlow<String?> = _uninstallLog.asStateFlow()

    private val _uninstallFinished = MutableStateFlow(false)
    val uninstallFinished: StateFlow<Boolean> = _uninstallFinished.asStateFlow()

    private val _uninstallNeedReboot = MutableStateFlow(false)
    val uninstallNeedReboot: StateFlow<Boolean> = _uninstallNeedReboot.asStateFlow()

    private val _uninstalling = MutableStateFlow(false)
    val uninstalling: StateFlow<Boolean> = _uninstalling.asStateFlow()

    /**
     * 面向手机端用户的「完全卸载 / 恢复原版变声」清理：
     * 1) 停止变声/试听并复位系统触发参数；
     * 2) 卸载侧栏 LSPosed 模块 com.rvc.sidebar；
     * 3) 运行注入模块 uninstall.sh 清理运行状态，写入 remove 标记（重启后由 Magisk/KernelSU 移除）；
     * 4) 删除 /data/system/rvc_sidebar_cache.json，并禁用缓存回写；
     * 5) 提示重启恢复原版系统变声库，之后可在系统设置正常卸载 RVC Mobile。
     * 注：Android 无法在系统设置卸载 App 时回调清理，所以系统级清洁必须在 App 内先执行。
     */
    fun completeUninstall() {
        if (_uninstalling.value) return
        _uninstalling.value = true
        _uninstallFinished.value = false
        _uninstallNeedReboot.value = false
        _uninstallLog.value = "正在清理变声组件…"
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            try {
                // 先禁用缓存回写，再停服务，避免服务 onDestroy / 页面重建时回写缓存。
                RvcSidebarCache.markCleanupDone(ctx)
                try { AuditionManager.cancel() } catch (_: Throwable) {}
                try { VoiceChangeService.stop(ctx) } catch (_: Throwable) {}
                try { ctx.stopService(Intent(ctx, RvcControlService::class.java)) } catch (_: Throwable) {}
                try { HookRvcBridge.stop() } catch (_: Throwable) {}
                try { VoiceChangeHook.clear(ctx) } catch (_: Throwable) {}
                delay(300)
                val (log, needReboot) = withContext(Dispatchers.IO) { performUninstallCleanup(ctx) }
                _uninstallLog.value = log
                _uninstallNeedReboot.value = needReboot
            } catch (t: Throwable) {
                _uninstallLog.value = "✗ 清理过程出错: ${t.message ?: t.javaClass.simpleName}"
                _uninstallNeedReboot.value = false
            } finally {
                _uninstalling.value = false
                _uninstallFinished.value = true
            }
        }
    }

    /** 清除卸载结果状态(UI 消费后)。 */
    fun consumeUninstallState() {
        _uninstallLog.value = null
        _uninstallFinished.value = false
        _uninstallNeedReboot.value = false
    }

    private fun performUninstallCleanup(ctx: Application): Pair<String, Boolean> {
        val sb = StringBuilder()
        sb.appendLine("① 已停止变声服务并恢复原声")
        if (!core.hasRoot()) {
            sb.appendLine("✗ 未获得 root 授权，无法移除注入模块与侧栏模块")
            sb.appendLine("请在 Magisk/KernelSU 中允许本应用后重试")
            return sb.toString().trim() to false
        }
        sb.appendLine("✓ root 正常")

        // ② 侧栏 LSPosed 模块 APK（先 pm path 判断是否安装，避免未安装被误报为卸载失败）
        val sidebarCmd = "if pm path com.rvc.sidebar 2>/dev/null | grep -q '^package:'; then " +
            "pm uninstall com.rvc.sidebar 2>&1; else echo NOT_INSTALLED; fi"
        val (sidebarRc, sidebarOut) = core.runSu(sidebarCmd)
        val sidebarText = sidebarOut.lineSequence()
            .map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
        when {
            sidebarText == "NOT_INSTALLED" ||
                sidebarText.contains("not installed", ignoreCase = true) ||
                sidebarText.contains("unknown package", ignoreCase = true) ||
                sidebarText.contains("does not exist", ignoreCase = true) ||
                sidebarText.contains("未安装") ->
                sb.appendLine("○ 侧栏模块未安装，已跳过")
            sidebarRc == 0 && sidebarText.contains("Success", ignoreCase = true) ->
                sb.appendLine("✓ 已卸载侧栏模块 com.rvc.sidebar")
            else ->
                sb.appendLine("⚠ 侧栏模块自动卸载失败，请到系统设置手动卸载 com.rvc.sidebar" +
                    if (sidebarText.isNotEmpty()) "（${sidebarText.take(120)}）" else "")
        }

        // ③ 注入模块：先同步清理运行状态，再写入 remove 标记（Magisk/KernelSU 下次重启移除模块目录）
        val moduleDir = "/data/adb/modules/voicechange_hook_replacer"
        val moduleCmd = "rm -rf /data/adb/modules_update/voicechange_hook_replacer; " +
            "if [ -d $moduleDir ]; then " +
            "if [ -f $moduleDir/uninstall.sh ]; then sh $moduleDir/uninstall.sh >/dev/null 2>&1 || true; fi; " +
            "touch $moduleDir/remove; echo marked; else echo absent; fi"
        val (modRc, modOut) = core.runSu(moduleCmd)
        val modText = modOut.trim()
        val needReboot: Boolean
        when {
            modRc == 0 && modText.lineSequence().any { it.trim() == "marked" } -> {
                needReboot = true
                sb.appendLine("✓ 已清理注入模块运行状态，并标记重启后移除")
            }
            modRc == 0 && modText.lineSequence().any { it.trim() == "absent" } -> {
                needReboot = false
                sb.appendLine("○ 注入模块未安装，已跳过")
            }
            else -> {
                needReboot = false
                sb.appendLine("⚠ 注入模块清理失败（rc=$modRc），请在 Magisk/KernelSU 中手动移除" +
                    " voicechange_hook_replacer" + if (modText.isNotEmpty()) "（${modText.takeLast(120)}）" else "")
            }
        }

        // ④ 侧栏只读缓存
        val (cacheRc, cacheOut) = core.runSu(
            "rm -f /data/system/rvc_sidebar_cache.json; " +
                "if [ -e /data/system/rvc_sidebar_cache.json ]; then echo exists; else echo absent; fi"
        )
        if (cacheRc == 0 && cacheOut.lineSequence().any { it.trim() == "absent" }) {
            sb.appendLine("✓ 已删除侧栏缓存 /data/system/rvc_sidebar_cache.json")
        } else {
            sb.appendLine("⚠ 侧栏缓存删除失败，请手动删除 /data/system/rvc_sidebar_cache.json")
        }

        // ⑤ 本应用自己的临时文件（其余私有数据由系统卸载 RVC Mobile 时自动清除）
        try {
            File(ctx.cacheDir, "rvc_sidebar_cache.json").delete()
            ctx.getExternalFilesDir(null)?.let { File(it, "voicechange_hook_replacer.zip").delete() }
            sb.appendLine("✓ 已清理本地临时文件")
        } catch (_: Throwable) {
        }

        sb.appendLine()
        if (needReboot) {
            sb.appendLine("重启后注入模块移除、原版系统变声库恢复；重启后可在系统设置正常卸载 RVC Mobile。")
        } else {
            sb.appendLine("系统级清理已完成；重启后可在系统设置正常卸载 RVC Mobile。")
        }
        return sb.toString().trim() to needReboot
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

    // 调试参数(持久化到 rvc_prefs,与侧栏设置页共用默认值)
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

    /** 六个参数持久化到 rvc_prefs + 侧栏缓存(侧栏与 App 调试页共用)。 */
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
        RvcSidebarCache.writeAsync(getApplication())
    }

    // 参数一变立刻触发:若任一线路运行中自动停止 + 清除触发参数(和切模型一样),
    // 提示需重新开启变声;改完由用户自己点开开关。
    private fun onParamsChanged() {
        if (!isAnyVcRouteActive()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            if (VoiceChangeService.isRunning() || VoiceChangeService.active.value || HookRvcBridge.isRunning()) {
                VoiceChangeService.stop(ctx)
            }
            withContext(Dispatchers.IO) { VoiceChangeHook.clear(ctx) }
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

    /** 设备兼容性检测(调试页版,结果进日志流)。 */
    fun runDeviceCheckDebug() {
        debugLog("① 设备兼容性检测…")
        viewModelScope.launch {
            val guard = withContext(Dispatchers.IO) { DeviceGuard.evaluate() }
            debugLog("检测结果: tier=${guard.tier} root=${guard.rootType} libs=${guard.targetLibs} " +
                "miui=${guard.miuiVersion} android=${guard.androidRelease}")
            debugLog("检查项: " + guard.checks.joinToString { "${it.name}=${it.detail}(${if (it.pass) "pass" else "warn"})" })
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
