package com.rvc.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.basic.Text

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
 * - 变声机架（官方 Shizuku 虚拟麦状态/授权）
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
    val soc by vm.soc.collectAsState()
    val shizukuStatus by vm.shizukuStatus.collectAsState()
    val appVersion = remember { vm.core.appVersionName() }

    // 版本号连击计数(5 次进调试页)
    var versionTaps by remember { mutableIntStateOf(0) }
    var showSocDialog by remember { mutableStateOf(false) }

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
        item(key = "chassis-title") { SmallTitle(text = "变声机架") }

        item(key = "shizuku-service") {
            ArrowPreference(
                title = "Shizuku 服务",
                summary = shizukuServiceSummary(shizukuStatus),
                onClick = {
                    val st = shizukuStatus
                    if (st == null || !st.installed) {
                        vm.postNotice("请先安装官方 Shizuku（moe.shizuku.privileged.api）")
                    } else if (!st.binderAlive) {
                        vm.openShizukuApp()
                    } else {
                        vm.refreshShizukuStatus()
                    }
                },
            )
        }

        item(key = "shizuku-permission") {
            ArrowPreference(
                title = "Shizuku 授权",
                summary = shizukuPermissionSummary(shizukuStatus),
                onClick = { vm.requestShizukuPermission() },
            )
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
    }

    BackHandler(enabled = showSocDialog) {
        showSocDialog = false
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
}

private fun shizukuServiceSummary(st: ShizukuChassis.Status?): String = when {
    st == null -> "检测中…"
    !st.installed -> "未安装官方 Shizuku（moe.shizuku.privileged.api）"
    !st.binderAlive -> "已安装 ${st.versionName ?: ""} · 服务未运行（点击打开官方 Shizuku）"
    else -> "已安装 ${st.versionName ?: ""} · 服务运行中"
}

private fun shizukuPermissionSummary(st: ShizukuChassis.Status?): String = when {
    st == null -> "检测中…"
    !st.installed -> "需先安装官方 Shizuku"
    !st.binderAlive -> "需先启动官方 Shizuku 服务"
    st.permissionGranted -> "已授权 · 点击可重新检查"
    else -> "未授权 · 点击请求授权（弹窗中选择允许）"
}
