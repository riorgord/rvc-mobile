package com.rvc.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import android.util.Log
import java.io.File
import java.text.Collator
import java.util.Locale

/**
 * 小米游戏空间（游戏加速）游戏名单读取。
 *
 * 只读：root 执行 base64 读取 gamebooster.db，解码到 App 私有 cache 快照后
 * 用 SQLite 只读打开；查询 package_name != 'none' 的真实游戏（排除云推荐行），
 * 最后用 PackageManager 过滤为当前仍安装的包，绝不写回游戏空间数据库。
 */
object GameSpaceSync {
    private const val TAG = "RvcGameSpace"
    private const val GAMEBOOSTER_PKG = "com.miui.securitycenter"

    private val DB_PATHS = listOf(
        "/data/data/$GAMEBOOSTER_PKG/databases/gamebooster.db",
        "/data/user/0/$GAMEBOOSTER_PKG/databases/gamebooster.db",
        "/data/user_de/0/$GAMEBOOSTER_PKG/databases/gamebooster.db",
    )

    data class Game(
        val packageName: String,
        val label: String,
        val uid: Int,
    )

    data class Result(
        val games: List<Game>,
        val error: String? = null,
    )

    fun loadInstalledGames(ctx: Context): Result {
        val appCtx = ctx.applicationContext
        val core = RvcCore(appCtx)
        val rootOk = try {
            core.hasRoot()
        } catch (t: Throwable) {
            Log.w(TAG, "hasRoot failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        Log.i(TAG, "loadInstalledGames rootOk=$rootOk")
        if (!rootOk) {
            return Result(emptyList(), "未获得 root 权限（请在 KernelSU / Magisk 中允许本应用）")
        }
        val bytes = readDatabaseBytes(core)
            ?: return Result(emptyList(), "已获取 root，但未找到或无法读取游戏空间数据库")

        val snapshot = File(appCtx.cacheDir, "gamespace_snapshot.db")
        var db: SQLiteDatabase? = null
        try {
            snapshot.writeBytes(bytes)
            db = SQLiteDatabase.openDatabase(
                snapshot.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            val hasIsDel = tableColumns(db, "gamebooster_table").contains("is_del")
            val sql = if (hasIsDel) {
                "SELECT package_name FROM gamebooster_table WHERE IFNULL(is_del, 0) = 0"
            } else {
                "SELECT package_name FROM gamebooster_table"
            }
            val packages = LinkedHashSet<String>()
            db.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val pkg = c.getString(0)?.trim().orEmpty()
                    // package_name='none' 是游戏空间云推荐行，不是用户安装/加入的游戏
                    if (pkg.isEmpty() || pkg == "none") continue
                    packages.add(pkg)
                }
            }
            val pm = appCtx.packageManager
            val games = ArrayList<Game>(packages.size)
            for (pkg in packages) {
                try {
                    val ai = pm.getApplicationInfo(pkg, 0)
                    val label = pm.getApplicationLabel(ai).toString().ifBlank { pkg }
                    games.add(Game(pkg, label, ai.uid))
                } catch (_: Throwable) {
                    // 游戏空间里的残留记录：手机上已经卸载，不导入
                }
            }
            val collator = Collator.getInstance(Locale.CHINA)
            games.sortWith { a, b -> collator.compare(a.label, b.label) }
            Log.i(TAG, "dbPackages=${packages.size} installedGames=${games.size}")
            return Result(games, null)
        } catch (t: Throwable) {
            Log.e(TAG, "loadInstalledGames failed: ${t.javaClass.simpleName}: ${t.message}", t)
            return Result(emptyList(), "读取失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {
            }
            snapshot.delete()
        }
    }

    private fun readDatabaseBytes(core: RvcCore): ByteArray? {
        for (path in DB_PATHS) {
            try {
                // su -M：切到全局 mount namespace，App 自身 namespace 看不到其它 App 的 /data/data。
                // 绝对路径避免 su 子 shell PATH 差异；stderr 丢弃，只保留 stdout base64。
                val (rc, out) = core.runSuWithMountMaster("/system/bin/base64 \"$path\" 2>/dev/null")
                Log.i(TAG, "read path=$path rc=$rc outLen=${out.length}")
                if (rc != 0 || out.isBlank()) continue
                // 某些 su 可能往合并输出里混入提示文本：只保留 base64 字符再解码，最后用 SQLite 头校验。
                val clean = buildString(out.length) {
                    for (ch in out) {
                        if (ch.isLetterOrDigit() || ch == '+' || ch == '/' || ch == '=') append(ch)
                    }
                }
                val decoded = try {
                    Base64.decode(clean, Base64.DEFAULT)
                } catch (t: Throwable) {
                    Log.w(TAG, "base64 decode failed path=$path: ${t.message}")
                    continue
                }
                if (decoded.size > 16 &&
                    decoded[0] == 'S'.code.toByte() &&
                    decoded[1] == 'Q'.code.toByte() &&
                    decoded[2] == 'L'.code.toByte() &&
                    decoded[3] == 'i'.code.toByte()
                ) {
                    Log.i(TAG, "read gamebooster snapshot bytes=${decoded.size} path=$path")
                    return decoded
                }
                Log.w(TAG, "decoded bytes not SQLite header path=$path size=${decoded.size}")
            } catch (t: Throwable) {
                Log.w(TAG, "read path=$path failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return null
    }

    private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = HashSet<String>()
        try {
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                if (nameIdx >= 0) {
                    while (c.moveToNext()) {
                        c.getString(nameIdx)?.let { cols.add(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return cols
    }
}
