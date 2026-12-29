package com.aiotv.boxmanager

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.StrictMode
import android.provider.Settings
import java.io.File

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val versionName: String,
    val apkPath: String,
    val apkSizeBytes: Long,
    val isSystem: Boolean,
    val icon: Drawable?,
)

object AppManagerHelper {

    fun listInstalledApps(context: Context, includeSystem: Boolean): List<InstalledAppItem> {
        val pm = context.packageManager
        val apps = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }
            .getOrDefault(emptyList())
        val out = ArrayList<InstalledAppItem>(apps.size)
        for (ai in apps) {
            val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSys) continue
            val pkg = ai.packageName ?: continue
            val pi = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull()
            val label = runCatching { pm.getApplicationLabel(ai)?.toString() }.getOrNull().orEmpty().ifBlank { pkg }
            val apkPath = ai.sourceDir.orEmpty()
            val size = runCatching { if (apkPath.isNotBlank()) File(apkPath).length() else 0L }.getOrDefault(0L)
            val icon = runCatching { pm.getApplicationIcon(ai) }.getOrNull()
            out += InstalledAppItem(
                packageName = pkg,
                label = label,
                versionName = pi?.versionName.orEmpty().ifBlank { "-" },
                apkPath = apkPath,
                apkSizeBytes = size,
                isSystem = isSys,
                icon = icon,
            )
        }
        return out.sortedBy { it.label.lowercase() }
    }

    fun launchApp(context: Context, packageName: String): Boolean {
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun openAppDetails(context: Context, packageName: String): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun uninstallApp(context: Context, packageName: String): Boolean {
        val intent = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun exportApkToTransferDir(context: Context, item: InstalledAppItem): Result<File> = runCatching {
        val src = File(item.apkPath)
        require(src.isFile) { "找不到原始 APK 文件" }
        val safeName = "${item.label}_${item.versionName}".replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5._-]"), "_") + ".apk"
        val dest = File(SourceAutoImporter.transferDir(context), safeName)
        src.copyTo(dest, overwrite = true)
        dest
    }

    fun installApkFile(context: Context, apkFile: File): Result<String> = runCatching {
        require(apkFile.isFile) { "APK 文件不存在" }
        val uri = resolveInstallUri(context, apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
        "已调起系统安装器：${apkFile.name}"
    }

    private fun resolveInstallUri(context: Context, file: File): Uri {
        if (Build.VERSION.SDK_INT >= 24) {
            val candidates = listOf(
                "${context.packageName}.fileprovider",
                "${context.packageName}.provider",
                "${context.packageName}.FileProvider",
            )
            val fpClz = runCatching { Class.forName("androidx.core.content.FileProvider") }.getOrNull()
            if (fpClz != null) {
                val getUriM = fpClz.getMethod("getUriForFile", Context::class.java, String::class.java, File::class.java)
                for (auth in candidates) {
                    val u = runCatching { getUriM.invoke(null, context, auth, file) as? Uri }.getOrNull()
                    if (u != null) return u
                }
            }
            // 兜底放开 file:// URI 曝光检查以兼容电视盒子安装器
            runCatching {
                StrictMode::class.java.getMethod("disableDeathOnFileUriExposure").invoke(null)
            }
        }
        return Uri.fromFile(file)
    }
}
