package com.aiotv.boxmanager

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Environment
import java.io.File

data class CleanResult(
    val title: String,
    val freedBytes: Long,
    val count: Int,
    val detail: String,
)

/**
 * 盒子一键优化清理工具：
 * 1. 清理运行内存（释放后台进程 + GC 回收）；
 * 2. 清理应用与插件缓存垃圾（cacheDir / externalCacheDir / 临时解压与日志）；
 * 3. 清理残留安装包（Download / AioTransfer 下的 .apk / .tmp / .log）。
 */
object SystemCleaner {

    fun cleanMemory(context: Context): CleanResult {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val before = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val myPkg = context.packageName
        var killed = 0
        if (am != null) {
            // 尝试清理用户级后台进程（保留当前宿主与系统核心进程）
            val pkgs = runCatching {
                context.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                    .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && it.packageName != myPkg }
                    .map { it.packageName }
            }.getOrDefault(emptyList())
            for (pkg in pkgs) {
                runCatching {
                    am.killBackgroundProcesses(pkg)
                    killed++
                }
            }
        }
        runCatching {
            System.gc()
            Runtime.getRuntime().gc()
        }
        Thread.sleep(250)
        val after = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val freed = (after.availMem - before.availMem).coerceAtLeast(0L)
        return CleanResult(
            title = "内存加速完成",
            freedBytes = freed,
            count = killed,
            detail = "已释放后台进程 $killed 个，回收内存 ${DeviceMonitor.formatBytes(freed)}（当前可用 ${DeviceMonitor.formatBytes(after.availMem)}）",
        )
    }

    fun cleanAppCaches(context: Context): CleanResult {
        var freed = 0L
        var files = 0
        val dirs = listOfNotNull(
            context.cacheDir,
            context.externalCacheDir,
            runCatching { context.codeCacheDir }.getOrNull(),
        ).distinctBy { it.absolutePath }

        for (dir in dirs) {
            if (!dir.exists()) continue
            val (b, c) = deleteChildrenSafely(dir)
            freed += b
            files += c
        }
        return CleanResult(
            title = "缓存清理完成",
            freedBytes = freed,
            count = files,
            detail = "共清理 $files 个缓存文件，释放空间 ${DeviceMonitor.formatBytes(freed)}",
        )
    }

    fun cleanJunkAndTempFiles(context: Context): CleanResult {
        var freed = 0L
        var files = 0
        val junkExts = setOf("tmp", "temp", "log", "bak", "old", "cache")
        val scanDirs = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SourceAutoImporter.transferDir(context),
            File(Environment.getExternalStorageDirectory(), "NextTV/logs"),
            File(context.filesDir, "logs"),
        ).distinctBy { it.absolutePath }

        for (d in scanDirs) {
            if (!d.isDirectory) continue
            d.listFiles()?.forEach { f ->
                val lower = f.name.lowercase()
                val isJunk = (f.isFile && (f.extension.lowercase() in junkExts || lower.startsWith("imp_") || lower.startsWith("dl_"))) ||
                    (f.isDirectory && f.name.startsWith("box_unzip_"))
                if (isJunk) {
                    val sz = dirSize(f)
                    if (runCatching { f.deleteRecursively() }.getOrDefault(false)) {
                        freed += sz
                        files++
                    }
                }
            }
        }
        // 同时清一次缓存
        val cacheRes = cleanAppCaches(context)
        freed += cacheRes.freedBytes
        files += cacheRes.count
        return CleanResult(
            title = "垃圾清理完成",
            freedBytes = freed,
            count = files,
            detail = "已清理临时垃圾与缓存共 $files 项，释放 ${DeviceMonitor.formatBytes(freed)}",
        )
    }

    fun cleanResidualApks(context: Context): CleanResult {
        var freed = 0L
        var count = 0
        val dirs = listOf(
            SourceAutoImporter.transferDir(context),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        ).distinctBy { it.absolutePath }
        for (d in dirs) {
            if (!d.isDirectory) continue
            d.listFiles()?.forEach { f ->
                if (f.isFile && f.extension.equals("apk", ignoreCase = true)) {
                    val sz = f.length()
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        freed += sz
                        count++
                    }
                }
            }
        }
        return CleanResult(
            title = "安装包清理完成",
            freedBytes = freed,
            count = count,
            detail = if (count > 0) "已删除 $count 个残留 APK，释放 ${DeviceMonitor.formatBytes(freed)}" else "Download 与快传目录暂无残留 APK",
        )
    }

    private fun deleteChildrenSafely(dir: File): Pair<Long, Int> {
        var freed = 0L
        var count = 0
        dir.listFiles()?.forEach { child ->
            // 保留 WebView/Dex 优化核心目录避免异常
            if (child.name.contains("oat", true) || child.name.contains("webview", true)) return@forEach
            val sz = dirSize(child)
            if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                freed += sz
                count++
            }
        }
        return freed to count
    }

    private fun dirSize(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        var sum = 0L
        f.listFiles()?.forEach { sum += dirSize(it) }
        return sum
    }
}
