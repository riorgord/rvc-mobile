package com.rvc.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * P2.7:变声首页(默认 tab)。
 *
 * - 大开关:开启/关闭实时变声（注入替换线路前台服务）——日常唯一入口
 * - 首次启动弹一次后台无限制引导（之后可在设置页「后台运行设置」再次进入）
 * - 当前角色 + 快速切换卡片(点击切换;运行中切角色自动停止并提示)
 * - 参数面板(key/rms/idx/prot/F0/亮度)直接从首页调,下次开启变声时生效
 */
@Composable
fun HomeScreen(
    contentPadding: PaddingValues,
    vm: RvcViewModel = viewModel(),
) {
    val vcServiceActive by vm.vcServiceActive.collectAsState()
    val vcServiceConnected by vm.vcServiceConnected.collectAsState()
    val vcServiceError by vm.vcServiceError.collectAsState()
    val activeTargetLabel by vm.vcActiveTargetLabel.collectAsState()
    val vcRoute by vm.vcRoute.collectAsState()
    val vcRouteLegacy = vcRoute == VoiceChangeHook.ROUTE_LEGACY
    val targetApps by vm.targetApps.collectAsState()
    val roles by vm.roles.collectAsState()
    val currentRoleId by vm.currentRoleId.collectAsState()
    val notice by vm.notice.collectAsState()
    val showBackgroundGuide by vm.showBackgroundGuide.collectAsState()

    val profile by vm.debugProfile.collectAsState()
    val key by vm.debugKey.collectAsState()
    val rms by vm.debugRms.collectAsState()
    val idx by vm.debugIdx.collectAsState()
    val prot by vm.debugProt.collectAsState()
    val f0 by vm.debugF0.collectAsState()
    val brightness by vm.debugBrightness.collectAsState()

    var showF0Dialog by remember { mutableStateOf(false) }
    var showTargetPicker by remember { mutableStateOf(false) }
    var manageRole by remember { mutableStateOf<RoleInfo?>(null) }

    val context = LocalContext.current

    // 一次性提示:显示 3 秒后自动清除
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(3000)
            vm.consumeNotice()
        }
    }

    // 注意:不嵌套 Scaffold!外层 RvcApp 的 Scaffold 已提供 contentPadding。
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        // ---- 大开关：实时变声（注入替换线路前台服务）----
        item(key = "master-switch") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp).fillMaxWidth(),
                onClick = { vm.setVcServiceActive(!vcServiceActive) },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (vcServiceActive) "实时变声 · 运行中" else "实时变声 · 已关闭",
                        )
                        Text(
                            text = when {
                                vcServiceError != null -> "⚠ $vcServiceError"
                                vcServiceActive && vcServiceConnected ->
                                    "前台服务运行中 · relay 已连接（${VoiceChangeHook.routeLabel(vcRoute)}）"
                                vcServiceActive -> "前台服务运行中 · 等待 relay 连接"
                                else -> "开启后启动注入变声线路（前台服务 + 常驻通知）"
                            },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        if (vcServiceActive) {
                            Text(
                                text = "当前生效：${activeTargetLabel ?: "准备中…"}",
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    Switch(
                        checked = vcServiceActive,
                        onCheckedChange = { vm.setVcServiceActive(it) },
                    )
                }
            }
        }

        // ---- 触发通路选择（m2:3：YouMe / 旧 C++ ABI，同一 RVC 引擎）----
        item(key = "vc-route") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp).fillMaxWidth(),
                onClick = {
                    vm.setVcRoute(
                        if (vcRouteLegacy) VoiceChangeHook.ROUTE_YOUME
                        else VoiceChangeHook.ROUTE_LEGACY,
                    )
                },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (vcRouteLegacy) "旧 C++ ABI 触发 · 已开启"
                            else "旧 C++ ABI 触发 · 已关闭（YouMe）",
                        )
                        Text(
                            text = if (vcRouteLegacy) {
                                "switch=on;mode=men;uid;pkg → ComprehensiveVocoderStereo（16k/640B）"
                            } else {
                                "当前走 YouMe magicVoiceInfo；打开开关切旧 ABI（运行中切换会先停变声）"
                            },
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Switch(
                        checked = vcRouteLegacy,
                        onCheckedChange = {
                            vm.setVcRoute(
                                if (it) VoiceChangeHook.ROUTE_LEGACY
                                else VoiceChangeHook.ROUTE_YOUME,
                            )
                        },
                    )
                }
            }
        }

        // ---- 变声目标 App（多选名单，从设置页挪到首页 ABI 卡片正下方）----
        item(key = "target-apps") {
            val summary = remember(targetApps) {
                if (targetApps.isEmpty()) {
                    "点击选择要变声的 App；支持多选与小米游戏空间同步"
                } else {
                    val labels = targetApps.take(3).joinToString("、") {
                        targetAppLabel(context, it)
                    }
                    val head = if (targetApps.size > 3) {
                        "$labels 等 ${targetApps.size} 个"
                    } else {
                        labels
                    }
                    if (targetApps.size > 1) {
                        "$head\n前台自动切换，同一时刻单 UID 生效；点击管理"
                    } else {
                        "$head\n点击管理名单"
                    }
                }
            }
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp).fillMaxWidth(),
                onClick = { showTargetPicker = true },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(
                        text = if (targetApps.isEmpty()) "变声目标 App · 未选择"
                        else "变声目标 App · 已选 ${targetApps.size} 个",
                    )
                    Text(
                        text = summary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }

        // ---- 一次性提示 ----
        if (notice != null) {
            item(key = "notice") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp).fillMaxWidth(),
                ) {
                    Text(
                        text = notice ?: "",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        // ---- 当前角色 + 快速切换 ----
        item(key = "role-title") {
            SmallTitle(text = "当前角色")
        }
        if (roles.isEmpty()) {
            item(key = "role-empty") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp).fillMaxWidth(),
                ) {
                    Text(
                        text = "还没有角色 → 去「模型包」tab 导入",
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(roles.size, key = { roles[it].modelId }) { i ->
                val role = roles[i]
                val selected = role.modelId == currentRoleId
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp).fillMaxWidth(),
                    onClick = { vm.setCurrentRole(role.modelId) },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (selected) "✓ ${role.name} (${role.modelId})" else "${role.name} (${role.modelId})",
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "管理",
                            onClick = { manageRole = role },
                        )
                    }
                }
            }
        }

        // ---- 参数面板 ----
        item(key = "param-title") {
            SmallTitle(text = "变声参数（修改后需重新开启实时变声）")
        }

        item(key = "param-key") {
            ParamRow(
                label = "变调（半音）",
                hint = "key · -12~12 半音；每 +12 升一个八度，0 为原调",
                value = key,
                onChange = { vm.setDebugKey(it) },
            )
        }
        item(key = "param-rms") {
            ParamRow(
                label = "响度混合",
                hint = "rms_mix_rate · 0~1；越小越跟随原声音量，越大越保留模型响度",
                value = rms,
                onChange = { vm.setDebugRms(it) },
            )
        }
        item(key = "param-idx") {
            ParamRow(
                label = "音色索引",
                hint = "index_rate · 0~1；越高越贴近角色音色，越低越保留模型/原声味道",
                value = idx,
                onChange = { vm.setDebugIdx(it) },
            )
        }
        item(key = "param-prot") {
            ParamRow(
                label = "清辅音保护",
                hint = "protect · 0~0.5；越小越保护清辅音/呼吸，0.5 关闭保护",
                value = prot,
                onChange = { vm.setDebugProt(it) },
            )
        }

        item(key = "param-f0") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp).fillMaxWidth(),
                onClick = { showF0Dialog = true },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(text = "音高检测（F0）", modifier = Modifier.weight(1f))
                        Text(
                            text = f0Label(f0) + " ›",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        text = "F0 提取器 · 快速(FCPE) 更快，标准(RMVPE) 音准更稳；点击切换",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }

        item(key = "param-bright") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp).fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(text = "亮度（高频补偿）", modifier = Modifier.weight(1f))
                        Text(
                            text = "$brightness / 100",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        text = "brightness · 0~100 高频补偿；0 不变，越高高频越亮，过高可能刺耳",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Slider(
                        value = brightness.toFloat(),
                        onValueChange = { vm.setDebugBrightness(it.toInt()) },
                        valueRange = 0f..100f,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                    )
                }
            }
        }
    }

    BackHandler(enabled = showTargetPicker) { showTargetPicker = false }
    if (showTargetPicker) {
        TargetAppPickerDialog(
            selectedTargets = targetApps,
            onDismiss = { showTargetPicker = false },
            onSelectionChange = { vm.setTargetApps(it) },
        )
    }

    // F0 选择弹窗（gf_ref 仅在调试页保留）
    if (showF0Dialog) {
        OverlayDialog(
            show = showF0Dialog,
            title = "选择音高检测（F0）",
            summary = "快速（FCPE）速度更快，音准略逊；标准（RMVPE）音准更稳，速度稍慢",
            onDismissRequest = { showF0Dialog = false },
        ) {
            listOf(
                "fcpe" to "快速（FCPE）",
                "rmvpe" to "标准（RMVPE）",
            ).forEachIndexed { index, (m, desc) ->
                if (index > 0) Spacer(modifier = Modifier.height(12.dp))
                TextButton(
                    text = desc + if (m == f0) "（当前）" else "",
                    onClick = {
                        vm.setDebugF0(m)
                        vm.ensureF0(m)
                        showF0Dialog = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    // 角色管理弹窗
    manageRole?.let { role ->
        RoleManageDialog(
            role = role,
            onDismiss = { manageRole = null },
        )
    }

    // m3:0 首次启动引导：把省电策略设为「无限制」（只弹一次）
    BackHandler(enabled = showBackgroundGuide) { vm.dismissBackgroundGuide() }
    if (showBackgroundGuide) {
        OverlayDialog(
            show = showBackgroundGuide,
            title = "开启后台无限制",
            summary = "为避免锁屏或切到微信等应用后变声被系统冻结或中断，请在系统设置中把 RVC Mobile 的省电策略设为「无限制」：\n\n应用信息 → 省电策略 → 无限制\n\n部分系统还需允许自启动；使用期间请不要从最近任务里划掉 RVC Mobile。设置后请回到 App 重新开启变声。",
            onDismissRequest = { vm.dismissBackgroundGuide() },
        ) {
            TextButton(
                text = "去设置",
                onClick = {
                    vm.dismissBackgroundGuide()
                    openAppDetailsSettings(context)
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                text = "知道了",
                onClick = { vm.dismissBackgroundGuide() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 参数输入行:中文标签 + 输入框，下方一行白话说明。 */
@Composable
private fun ParamRow(label: String, hint: String, value: String, onChange: (String) -> Unit) {
    Card(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 8.dp).fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = label, modifier = Modifier.weight(1f))
                TextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.width(140.dp),
                )
            }
            Text(
                text = hint,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

internal fun f0Label(m: String): String = when (m) {
    "fcpe" -> "快速（FCPE）"
    "rmvpe" -> "标准（RMVPE）"
    else -> m
}
