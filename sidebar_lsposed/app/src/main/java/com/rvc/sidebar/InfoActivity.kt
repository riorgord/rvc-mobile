package com.rvc.sidebar

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** 模块说明页(无系统注入逻辑);真正功能在 LSPosed 加载到 com.miui.securitycenter:ui 后生效。 */
class InfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setBackgroundColor(0xFF101722.toInt())
        }
        root.addView(TextView(this).apply {
            text = "RVC 侧栏注入"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
        })
        root.addView(TextView(this).apply {
            text = "LSPosed 模块：为小米游戏加速语音变声侧栏添加「RVC变声」第三页。"
            setTextColor(0xFFB8C2D1.toInt())
            textSize = 14f
            setPadding(0, dp(12), 0, 0)
        })
        root.addView(TextView(this).apply {
            text = "使用步骤：\n1. 在 LSPosed 管理器启用本模块，作用域勾选「小米安全中心」(com.miui.securitycenter)。\n2. 重启/强制停止小米安全中心进程，进入游戏加速侧栏。\n3. 同时安装新版 RVC Mobile（提供控制通道与试听）。"
            setTextColor(0xFFD6DEEA.toInt())
            textSize = 14f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(20), 0, 0)
        })
        setContentView(root)
    }
}
