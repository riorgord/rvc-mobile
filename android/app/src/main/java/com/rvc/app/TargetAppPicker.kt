package com.rvc.app

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.Collator
import java.util.Locale

private data class InstalledAppOption(
    val uid: Int,
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val icon: ImageBitmap?,
)

internal fun targetAppLabel(ctx: Context, target: RvcTargets.Target): String {
    return try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(target.packageName, 0)).toString()
            .ifBlank { target.packageName }
    } catch (_: Throwable) {
        target.packageName
    }
}

/**
 * 目标 App 选择弹窗：可搜索应用列表，多选即保存。
 *
 * 多选：勾选即保存；运行时由 VoiceChangeService 跟随前台自动切换触发的目标 UID。
 * 支持「从游戏空间同步」：读取小米游戏空间的已安装游戏并合并进当前名单。
 */
@Composable
fun TargetAppPickerDialog(
    selectedTargets: List<RvcTargets.Target>,
    onDismiss: () -> Unit,
    onSelectionChange: (List<RvcTargets.Target>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<List<InstalledAppOption>>(emptyList()) }
    var selected by remember { mutableStateOf(selectedTargets) }
    // 本次打开时的快照：分组与顺序冻结，勾选/取消/同步都只改复选框，关掉重开才按新名单置顶。
    val openedSelected = remember { selectedTargets.toList() }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { loadInstalledApps(context.applicationContext) }
        loading = false
    }

    // 打开时：已选组按名单顺序置顶，未选组保持原排序；弹窗内不随勾选实时重排。
    val groups = remember(apps, query, openedSelected) {
        val byPackage = apps.associateBy { it.packageName }
        val selectedApps = openedSelected.mapNotNull { byPackage[it.packageName] }
        val openedPackages = openedSelected.mapTo(HashSet()) { it.packageName }
        val unselectedApps = apps.filter { it.packageName !in openedPackages }
        val q = query.trim()
        fun matches(app: InstalledAppOption): Boolean =
            q.isEmpty() ||
                app.label.contains(q, ignoreCase = true) ||
                app.packageName.contains(q, ignoreCase = true) ||
                app.uid.toString() == q
        buildList {
            selectedApps.filter(::matches).takeIf { it.isNotEmpty() }?.let { add("已选" to it) }
            unselectedApps.filter(::matches).takeIf { it.isNotEmpty() }?.let { add("未选" to it) }
        }
    }

    fun toggleApp(app: InstalledAppOption) {
        val checked = selected.any { it.packageName == app.packageName }
        val next = if (checked) {
            selected.filterNot { it.packageName == app.packageName }
        } else {
            selected + RvcTargets.Target(app.uid, app.packageName)
        }
        selected = next
        onSelectionChange(next)
    }

    fun syncFromGameSpace() {
        if (syncing) return
        syncing = true
        syncMessage = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    GameSpaceSync.loadInstalledGames(context.applicationContext)
                }
                if (result.error != null) {
                    syncMessage = result.error
                    return@launch
                }
                if (result.games.isEmpty()) {
                    syncMessage = "游戏空间里没有仍安装的游戏"
                    return@launch
                }
                val currentApps = apps
                val known = currentApps.mapTo(HashSet()) { it.packageName }
                val missing = result.games.filter {
                    it.packageName !in known && it.packageName != context.packageName
                }
                if (missing.isNotEmpty()) {
                    val extra = withContext(Dispatchers.IO) {
                        missing.mapNotNull { g ->
                            val icon = try {
                                drawableToImageBitmap(
                                    context.packageManager.getApplicationIcon(g.packageName),
                                )
                            } catch (_: Throwable) {
                                null
                            }
                            InstalledAppOption(
                                uid = g.uid,
                                packageName = g.packageName,
                                label = g.label,
                                isSystem = false,
                                icon = icon,
                            )
                        }
                    }
                    if (extra.isNotEmpty()) {
                        // 弹窗内顺序冻结：缺失的游戏 App 追加到末尾，下次打开才参与排序/置顶。
                        apps = apps + sortInstalledApps(extra)
                    }
                }
                val merged = selected.toMutableList()
                var added = 0
                for (g in result.games) {
                    if (merged.none { it.packageName == g.packageName }) {
                        merged.add(RvcTargets.Target(g.uid, g.packageName))
                        added++
                    }
                }
                if (added > 0) {
                    selected = merged
                    onSelectionChange(merged)
                    syncMessage = "已从游戏空间加入 $added 个（游戏空间共 ${result.games.size} 个已装游戏）"
                } else {
                    syncMessage = "游戏空间共 ${result.games.size} 个已装游戏，均已在名单中"
                }
            } catch (t: Throwable) {
                syncMessage = "同步失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                syncing = false
            }
        }
    }

    OverlayDialog(
        show = true,
        title = "选择变声目标 App（多选）",
        summary = "勾选即保存；已选 ${selected.size} 个。变声运行时跟随前台自动切换，同一时刻仅一个 UID 生效",
        onDismissRequest = onDismiss,
    ) {
        TextButton(
            text = if (syncing) "正在读取游戏空间…" else "从游戏空间同步",
            enabled = !syncing,
            onClick = { syncFromGameSpace() },
            modifier = Modifier.fillMaxWidth(),
        )
        syncMessage?.let { msg ->
            Text(
                text = msg,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        TextField(
            value = query,
            onValueChange = { query = it.replace("\n", "") },
            modifier = Modifier.fillMaxWidth(),
            label = "搜索应用名称 / 包名 / UID",
        )
        Spacer(modifier = Modifier.height(12.dp))
        when {
            loading -> {
                Text(
                    text = "正在加载应用列表…",
                    modifier = Modifier.padding(16.dp),
                )
            }
            groups.isEmpty() -> {
                Text(
                    text = "没有匹配的应用",
                    modifier = Modifier.padding(16.dp),
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 340.dp),
                ) {
                    groups.forEach { (title, list) ->
                        item(key = "header-$title") {
                            Text(
                                text = title,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(
                                    start = 4.dp,
                                    end = 4.dp,
                                    top = if (title == "已选") 0.dp else 12.dp,
                                    bottom = 8.dp,
                                ),
                            )
                        }
                        items(list, key = { it.packageName }) { app ->
                            TargetAppRow(
                                app = app,
                                selected = selected.any { it.packageName == app.packageName },
                                onClick = { toggleApp(app) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetAppRow(
    app: InstalledAppOption,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (app.icon != null) {
                Image(
                    bitmap = app.icon,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                )
            } else {
                Box(
                    modifier = Modifier.size(40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = app.label.take(1))
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp, end = 8.dp),
            ) {
                Text(
                    text = app.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${app.packageName} · UID ${app.uid}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Checkbox(
                state = ToggleableState(selected),
                onClick = onClick,
            )
        }
    }
}

private fun loadInstalledApps(context: Context): List<InstalledAppOption> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved: List<ResolveInfo> = try {
        pm.queryIntentActivities(intent, 0)
    } catch (_: Throwable) {
        emptyList()
    }
    val byPackage = LinkedHashMap<String, InstalledAppOption>()
    for (ri in resolved) {
        val ai = ri.activityInfo?.applicationInfo ?: continue
        val pkg = ai.packageName ?: continue
        if (pkg.isBlank() || byPackage.containsKey(pkg)) continue
        // Shizuku 虚拟麦按目标 UID 注入；把自己当目标会截获自身麦克风采集链路，禁止选择。
        if (pkg == context.packageName) continue
        val label = try {
            val rawLabel: CharSequence? = ri.loadLabel(pm)
            rawLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: pm.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            pkg
        }
        val icon = try {
            drawableToImageBitmap(ri.loadIcon(pm))
        } catch (_: Throwable) {
            null
        }
        byPackage[pkg] = InstalledAppOption(
            uid = ai.uid,
            packageName = pkg,
            label = label,
            isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            icon = icon,
        )
    }
    return sortInstalledApps(byPackage.values.toList())
}

private fun sortInstalledApps(list: List<InstalledAppOption>): List<InstalledAppOption> {
    val collator = Collator.getInstance(Locale.CHINA)
    return list.sortedWith { a, b ->
        when {
            a.isSystem != b.isSystem -> if (a.isSystem) 1 else -1
            else -> collator.compare(a.label, b.label)
        }
    }
}

private fun drawableToImageBitmap(drawable: Drawable, sizePx: Int = 112): ImageBitmap? {
    return try {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        bitmap.asImageBitmap()
    } catch (_: Throwable) {
        null
    }
}
