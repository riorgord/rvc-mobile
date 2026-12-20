package com.rvc.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 内部 SoC 代号仅用于匹配；界面显示改用商品名，未知代号原样显示。 */
private fun socDisplayName(soc: String): String = when (soc.lowercase()) {
    "sm8450" -> "骁龙 8 Gen 1"
    "sm8475" -> "骁龙 8+ Gen 1"
    "sm8550" -> "骁龙 8 Gen 2"
    "sm8650" -> "骁龙 8 Gen 3"
    "sm8750" -> "骁龙 8 Elite"
    "sm8850" -> "骁龙 8 Elite Gen 5"
    else -> soc
}

/**
 * 设置 tab:
 * - 安装/更新变声注入模块(红/黄守卫弹窗)
 * - 后台运行设置(省电策略引导)
 * - 本机 SoC
 * - 关于(版本号,连击 5 次进隐藏调试页)
 */
@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = viewModel(),
    onOpenDebug: () -> Unit,
) {
    val context = LocalContext.current
    val guard by vm.guard.collectAsState()
    val installLog by vm.installLog.collectAsState()
    val installPendingReboot by vm.installPendingReboot.collectAsState()
    val sidebarInstallLog by vm.sidebarInstallLog.collectAsState()
    val voiceModuleVersion by vm.voiceModuleVersion.collectAsState()
    val sidebarModuleVersion by vm.sidebarModuleVersion.collectAsState()
    val uninstallLog by vm.uninstallLog.collectAsState()
    val uninstallFinished by vm.uninstallFinished.collectAsState()
    val uninstallNeedReboot by vm.uninstallNeedReboot.collectAsState()
    val soc by vm.soc.collectAsState()
    val appVersion = remember { vm.core.appVersionName() }

    // 版本号连击计数(5 次进调试页)
    var versionTaps by remember { mutableIntStateOf(0) }

    // 弹窗状态
    var showRedDialog by remember { mutableStateOf(false) }
    var showYellowDialog by remember { mutableStateOf(false) }
    var showRebootDialog by remember { mutableStateOf(false) }
    var showSocDialog by remember { mutableStateOf(false) }
    var showUninstallConfirm by remember { mutableStateOf(false) }
    var showUninstallResult by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.refreshState()
    }

    // 注意:不嵌套 Scaffold!外层 RvcApp 的 Scaffold 已提供 contentPadding
    // (含 TopAppBar 高度),这里直接用,否则内容会被 TopAppBar 盖住。
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        item(key = "vc-module") {
            val installedVersion = voiceModuleVersion
            if (installedVersion != null) {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp)
                        .fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(text = "变声注入模块")
                        Text(
                            text = "✓ 已安装 $installedVersion",
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            } else {
                ArrowPreference(
                    title = "安装 / 更新变声注入模块",
                    summary = "替换小米音频变声库（Magisk/KernelSU，需 root）；重启后生效",
                    onClick = { vm.installVoiceChangeModule() },
                )
            }
        }

        if (installLog != null) {
            item(key = "install-log") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = installLog ?: "",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        item(key = "sidebar-module") {
            val installedVersion = sidebarModuleVersion
            if (installedVersion != null) {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp)
                        .fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(text = "侧栏模块")
                        Text(
                            text = "✓ 已安装 $installedVersion",
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            } else {
                ArrowPreference(
                    title = "安装 / 更新侧栏模块",
                    summary = "小米游戏加速侧栏的注入变声（LSPosed 模块，需已装 LSPosed）",
                    onClick = { vm.installSidebarModule() },
                )
            }
        }

        if (sidebarInstallLog != null) {
            item(key = "sidebar-install-log") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = sidebarInstallLog ?: "",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        item(key = "bg-restrict") {
            ArrowPreference(
                title = "后台运行设置",
                summary = "省电策略设为「无限制」，避免锁屏或切后台后被冻结",
                bottomAction = {
                    Text(
                        text = "墓碑 / NoActive 等冻结工具也需放行 RVC Mobile",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.75f),
                        modifier = Modifier.padding(top = 5.dp),
                    )
                },
                onClick = { openAppDetailsSettings(context) },
            )
        }

        item(key = "device-title") { SmallTitle(text = "设备") }

            item(key = "soc") {
                ArrowPreference(
                    title = "本机 SoC",
                    summary = soc?.let(::socDisplayName) ?: "未知(需手动选择)",
                    onClick = { showSocDialog = true },
                )
            }

            item(key = "about-title") { SmallTitle(text = "关于") }

            item(key = "about") {
                ArrowPreference(
                    title = "RVC Mobile",
                    summary = "版本 $appVersion",
                    onClick = {
                        versionTaps++
                        if (versionTaps >= 5) {
                            versionTaps = 0
                            onOpenDebug()
                        }
                    },
                )
            }

            item(key = "uninstall-title") { SmallTitle(text = "恢复原版 / 卸载") }

            item(key = "uninstall") {
                ArrowPreference(
                    title = "完全卸载 / 恢复原版变声",
                    summary = "移除侧栏模块、变声注入模块与缓存；重启后即可卸载 RVC Mobile",
                    onClick = { showUninstallConfirm = true },
                )
            }

            if (uninstallLog != null) {
                item(key = "uninstall-log") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Text(
                            text = uninstallLog ?: "",
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
        }

    // ---- 守卫弹窗 ----
    // 检测完成且为 RED 档 → 红色拦截弹窗
    LaunchedEffect(guard) {
        guard?.let { g ->
            if (g.tier == DeviceGuard.Tier.RED) showRedDialog = true
            else if (g.tier == DeviceGuard.Tier.YELLOW) showYellowDialog = true
        }
    }

    // 安装完成等重启 → 重启弹窗
    LaunchedEffect(installPendingReboot) {
        if (installPendingReboot) showRebootDialog = true
    }

    // 卸载清理完成 → 结果/重启弹窗
    LaunchedEffect(uninstallFinished) {
        if (uninstallFinished) showUninstallResult = true
    }

    // 弹窗显示时,返回键只关弹窗(不退出 Activity)。
    // 注:miuix 0.9.3 OverlayDialog 的返回键处理依赖导航宿主喂 back 事件,
    // 本项目手写导航无宿主,故用 activity-compose 的 BackHandler 兜底。
    BackHandler(
        enabled = showRedDialog || showYellowDialog || showRebootDialog || showSocDialog ||
            showUninstallConfirm || showUninstallResult
    ) {
        showRedDialog = false
        showYellowDialog = false
        showRebootDialog = false
        showSocDialog = false
        showUninstallConfirm = false
        showUninstallResult = false
        vm.consumeInstallState()
        vm.consumeUninstallState()
    }

    if (showRedDialog) {
        val reasons = guard?.redReasons?.joinToString("\n• ", "• ") ?: ""
        OverlayDialog(
            show = showRedDialog,
            title = "⚠ 无法安装变声注入模块",
            summary = "本注入模块目前仅验证于:\n" +
                "K50U（MIUI13 / Android 12）+ Magisk + 小米变声库\n\n" +
                "检测到以下不兼容项:\n$reasons\n\n" +
                "为避免无声/变声失败或系统异常,已禁止安装。",
            onDismissRequest = {
                showRedDialog = false
                vm.consumeInstallState()
            },
        ) {
            TextButton(
                text = "退出",
                onClick = {
                    showRedDialog = false
                    vm.consumeInstallState()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showYellowDialog) {
        // 勾选框立即可勾;「继续安装」10 秒倒计时(开屏广告样式)后才可点
        var confirmed by remember { mutableStateOf(false) }
        var remaining by remember { mutableStateOf(10) }
        val risks = guard?.yellowReasons?.joinToString("\n• ", "• ") ?: ""
        LaunchedEffect(showYellowDialog) {
            remaining = 10
            while (remaining > 0) {
                kotlinx.coroutines.delay(1000)
                remaining--
            }
        }
        OverlayDialog(
            show = showYellowDialog,
            title = "⚠ 设备条件与已验证基线不完全一致",
            summary = "检测到以下条件未完全符合已验证基线:\n$risks\n\n" +
                "安装后可能出现:无声、变声失败、系统音频异常。\n" +
                "请阅读并勾选确认;「继续安装」将在 10 秒倒计时后可用。",
            onDismissRequest = {
                showYellowDialog = false
                vm.consumeInstallState()
            },
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                onClick = { confirmed = !confirmed },
            ) {
                Text(
                    text = if (confirmed) "✓ 我已阅读并理解上述风险" else "☐ 我已阅读并理解上述风险",
                    modifier = Modifier.padding(16.dp),
                )
            }
            TextButton(
                text = if (remaining > 0) "继续安装 ($remaining)" else "继续安装",
                enabled = confirmed && remaining <= 0,
                onClick = {
                    showYellowDialog = false
                    vm.confirmInstallVoiceChangeModule()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showSocDialog) {
        val socOptions = listOf("sm8475", "sm8450", "sm8550", "sm8650", "sm8750", "sm8850")
        OverlayDialog(
            show = showSocDialog,
            title = "选择本机 SoC",
            summary = "手动选择后优先于自动探测;QNN 产物绑死架构,选错将无法变声",
            onDismissRequest = { showSocDialog = false },
        ) {
            TextButton(
                text = "自动检测(推荐)",
                onClick = {
                    vm.setSocOverride(null)
                    showSocDialog = false
                },
                modifier = Modifier.fillMaxWidth(),
            )
            socOptions.forEach { s ->
                TextButton(
                    text = socDisplayName(s) + if (s == soc) "(当前)" else "",
                    onClick = {
                        vm.setSocOverride(s)
                        showSocDialog = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (showRebootDialog) {
        OverlayDialog(
            show = showRebootDialog,
            title = "变声注入模块已更新",
            summary = "重启后新的变声注入模块才会生效。现在重启吗?",
            onDismissRequest = {
                showRebootDialog = false
                vm.consumeInstallState()
            },
        ) {
            TextButton(
                text = "立即重启",
                onClick = {
                    showRebootDialog = false
                    vm.rebootNow()
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(12.dp))
            TextButton(
                text = "稍后",
                onClick = {
                    showRebootDialog = false
                    vm.consumeInstallState()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showUninstallConfirm) {
        OverlayDialog(
            show = showUninstallConfirm,
            title = "完全卸载并恢复原版变声？",
            summary = "将停止当前变声，并清理：\n" +
                "• 侧栏 LSPosed 模块（com.rvc.sidebar）\n" +
                "• Magisk/KernelSU 注入模块 voicechange_hook_replacer（重启后移除）\n" +
                "• 侧栏缓存 /data/system/rvc_sidebar_cache.json 与系统触发参数\n\n" +
                "完成后需要重启手机恢复原版系统变声库；重启后可在系统设置正常卸载 RVC Mobile。\n\n" +
                "此操作不可撤销。",
            onDismissRequest = { showUninstallConfirm = false },
        ) {
            TextButton(
                text = "确认清理",
                onClick = {
                    showUninstallConfirm = false
                    vm.completeUninstall()
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(12.dp))
            TextButton(
                text = "取消",
                onClick = { showUninstallConfirm = false },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showUninstallResult) {
        OverlayDialog(
            show = showUninstallResult,
            title = "清理结果",
            summary = (uninstallLog ?: "清理已完成") +
                if (uninstallNeedReboot) "\n\n现在重启手机恢复原版系统变声吗？" else "",
            onDismissRequest = {
                showUninstallResult = false
                vm.consumeUninstallState()
            },
        ) {
            if (uninstallNeedReboot) {
                TextButton(
                    text = "立即重启",
                    onClick = {
                        showUninstallResult = false
                        vm.consumeUninstallState()
                        vm.rebootNow()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            TextButton(
                text = if (uninstallNeedReboot) "稍后" else "完成",
                onClick = {
                    showUninstallResult = false
                    vm.consumeUninstallState()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
