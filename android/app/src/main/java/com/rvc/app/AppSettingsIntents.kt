package com.rvc.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** 打开本应用系统详情页（省电策略/后台限制入口）；失败时退回系统设置首页。 */
fun openAppDetailsSettings(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            )
        )
    } catch (_: Throwable) {
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (_: Throwable) {
        }
    }
}
