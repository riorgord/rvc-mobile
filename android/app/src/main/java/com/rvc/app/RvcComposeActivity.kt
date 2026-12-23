package com.rvc.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.ContactsCircle
import top.yukonga.miuix.kmp.icon.extended.Mic
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * P2.1:Compose + Miuix 新 UI 入口(launcher)。
 * P2.7:三 tab 改为 变声(首页默认)/ 模型包 / 设置。
 *
 * 主题跟随系统(Miuix ColorSchemeMode.System)。
 * 业务逻辑全部走 RvcCore(经 ViewModel),本文件只负责壳。
 */
class RvcComposeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // m3:2 侧栏长按试听需要录音权限:首次打开 App 时请求一次(已授权不弹)。
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            val req = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
            req.launch(Manifest.permission.RECORD_AUDIO)
        }
        setContent {
            val controller = remember { ThemeController(colorSchemeMode = ColorSchemeMode.System) }
            MiuixTheme(controller = controller) {
                RvcApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 通知栏面板常驻: 授权后/首页开关为 ON 时拉起前台通知服务(不自动弹出面板, 点击通知才弹出)
        FloatingOverlay.refresh(this)
    }
}

/** 三个 tab 的枚举。 */
private enum class RvcTab(val label: String, val icon: ImageVector) {
    HOME("变声", MiuixIcons.Mic),
    MODEL_PACK("模型包", MiuixIcons.ContactsCircle),
    SETTINGS("设置", MiuixIcons.Settings),
}

@Composable
private fun RvcApp() {
    var current by rememberSaveable { mutableIntStateOf(0) }
    // 调试页:全屏叠在三 tab 之上;返回(左上箭头)即退出,计数重置由 SettingsScreen 处理
    var showDebug by rememberSaveable { mutableStateOf(false) }
    val tabs = RvcTab.entries

    // Miuix 0.9.3 Overlay 组件(OverlayDialog 等)内部 NavigationBackHandler 需要
    // LocalNavigationEventDispatcherOwner;此处根部提供(手写导航,无 navigation3 宿主)。
    val navOwner = rememberNavigationEventDispatcherOwner(enabled = true, parent = null)
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides navOwner) {
        if (showDebug) {
            DebugScreen(
                onClose = { showDebug = false },
            )
            return@CompositionLocalProvider
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = tabs[current].label,
                )
            },
            bottomBar = {
                NavigationBar {
                    tabs.forEachIndexed { index, tab ->
                        NavigationBarItem(
                            selected = current == index,
                            onClick = { current = index },
                            icon = tab.icon,
                            label = tab.label,
                        )
                    }
                }
            },
        ) { contentPadding ->
            when (tabs[current]) {
                RvcTab.HOME -> HomeScreen(contentPadding)
                RvcTab.MODEL_PACK -> ModelPackScreen(contentPadding)
                RvcTab.SETTINGS -> SettingsScreen(
                    contentPadding = contentPadding,
                    onOpenDebug = {
                        showDebug = true
                    },
                )
            }
        }
    }
}
