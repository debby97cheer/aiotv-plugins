package com.aiotv.boxmanager

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

enum class SourceCategory(val label: String) {
    TVBOX("TVBox 影视源"),
    MACCMS("苹果CMS 采集站"),
    LIVE("电视直播源"),
    WEBOX("WeBox 脚本源"),
    EXTENSION("扩展插件/仓库"),
    ZANGETSU("Zangetsu 规则"),
    DRAMA("短剧源"),
    MUSIC("音乐源/音频"),
    ANIME("动漫规则"),
    READER("小说/漫画书源"),
    PLUGIN("AioTV 功能插件"),
    APP_APK("普通应用 APK"),
    UNKNOWN("未识别/已归档"),
}

data class ImportItemResult(
    val sourceName: String,
    val category: SourceCategory,
    val success: Boolean,
    val message: String,
)

data class ImportReport(
    val items: List<ImportItemResult>,
    val elapsedMs: Long,
) {
    val successCount: Int get() = items.count { it.success }
    val failCount: Int get() = items.count { !it.success }

    fun summaryText(): String {
        val byCat = items.groupBy { it.category }
        val sb = StringBuilder()
        sb.append("总计处理 ${items.size} 项：成功 $successCount，失败/跳过 $failCount（耗时 ${elapsedMs}ms）\n")
        byCat.forEach { (cat, list) ->
            val ok = list.count { it.success }
            sb.append("  - ${cat.label}：$ok/${list.size}\n")
        }
        return sb.toString().trimEnd()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("total", items.size)
        put("success", successCount)
        put("failed", failCount)
        put("elapsedMs", elapsedMs)
        put("summary", summaryText())
        val arr = JSONArray()
        items.forEach { it ->
            arr.put(JSONObject().apply {
                put("name", it.sourceName)
                put("category", it.category.label)
                put("success", it.success)
                put("message", it.message)
            })
        }
        put("items", arr)
    }
}

/**
 * 11 类全能自动识别与分发路由引擎。
 * 支持单个文件、递归 ZIP 压缩包、多行 URL / JSON / M3U 文本一键自动导入。
 */
object SourceAutoImporter {

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val audioExts = setOf("mp3", "flac", "wav", "m4a", "ogg", "aac", "opus")
    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp")

    fun transferDir(context: Context): File {
        val ext = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AioTransfer")
        return if (runCatching { ext.mkdirs(); ext.canWrite() }.getOrDefault(false)) ext
        else File(context.filesDir, "AioTransfer").apply { mkdirs() }
    }

    suspend fun importFile(context: Context, file: File, originalName: String = file.name): ImportReport =
        withContext(Dispatchers.IO) {
            val start = System.currentTimeMillis()
            val results = mutableListOf<ImportItemResult>()
            val lower = originalName.lowercase(Locale.ROOT)
            if (lower.endsWith(".zip")) {
                importZipArchive(context, file, originalName, results)
            } else {
                routeSingleFile(context, file, originalName, results)
            }
            ImportReport(results, System.currentTimeMillis() - start)
        }

    suspend fun importRawText(context: Context, rawText: String): ImportReport =
        withContext(Dispatchers.IO) {
            val start = System.currentTimeMillis()
            val results = mutableListOf<ImportItemResult>()
            val trimmed = rawText.trim()
            if (trimmed.isBlank()) {
                results += ImportItemResult("空输入", SourceCategory.UNKNOWN, false, "内容为空")
                return@withContext ImportReport(results, 0)
            }

            // 1. 直接粘贴了 M3U / TXT 直播表
            if (trimmed.startsWith("#EXTM3U", ignoreCase = true) || trimmed.contains(",#genre#")) {
                val liveDir = File(context.filesDir, "boxmanager_live").apply { mkdirs() }
                val f = File(liveDir, "pasted_${System.currentTimeMillis()}.m3u")
                f.writeText(trimmed, Charsets.UTF_8)
                routeLiveFile(context, f, f.name, results)
                return@withContext ImportReport(results, System.currentTimeMillis() - start)
            }

            // 2. 直接粘贴了 JSON 文本
            if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
                (trimmed.startsWith("[") && trimmed.endsWith("]"))
            ) {
                routeJsonText(context, trimmed, "pasted_${System.currentTimeMillis()}.json", null, results)
                return@withContext ImportReport(results, System.currentTimeMillis() - start)
            }

            // 3. 逐行识别 URL 或凭证
            val lines = trimmed.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }
            val urls = lines.filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            if (urls.isNotEmpty()) {
                for (u in urls) {
                    routeUrl(context, u, results)
                }
                if (results.any { it.category == SourceCategory.EXTENSION && it.success }) {
                    HostReflectBridge.refreshExtensionReposAsync(context)
                }
            } else if (trimmed.contains("sessionid", true) || trimmed.contains("cookie", true) || trimmed.contains("token=", true)) {
                val res = HostReflectBridge.importDramaCredential(context, trimmed)
                results += ImportItemResult("粘贴凭证", SourceCategory.DRAMA, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            } else {
                results += ImportItemResult("文本内容", SourceCategory.UNKNOWN, false, "未能识别为受支持的 URL、JSON 或直播表")
            }
            ImportReport(results, System.currentTimeMillis() - start)
        }

    private suspend fun importZipArchive(
        context: Context,
        zipFile: File,
        archiveName: String,
        out: MutableList<ImportItemResult>,
    ) {
        // 先判断是不是纯漫画图片包（全部都是图片则当漫画直接导入）
        val workDir = File(context.cacheDir, "box_unzip_${System.currentTimeMillis()}").apply { mkdirs() }.canonicalFile
        try {
            val extracted = extractZipEntriesSmart(zipFile, workDir)
            if (extracted.isEmpty()) {
                out += ImportItemResult(archiveName, SourceCategory.UNKNOWN, false, "压缩包为空")
                return
            }

            // 如果压缩包内绝大多数都是图片，则按本地漫画导入
            val imageFiles = extracted.filter { it.extension.lowercase(Locale.ROOT) in imageExts }
            if (imageFiles.size >= 3 && imageFiles.size == extracted.size) {
                val comicDir = File(context.filesDir, "boxmanager_comics/${archiveName.substringBeforeLast('.')}_${System.currentTimeMillis()}")
                comicDir.mkdirs()
                val sorted = imageFiles.sortedBy { it.name }
                sorted.forEachIndexed { idx, img ->
                    img.copyTo(File(comicDir, String.format(Locale.ROOT, "%04d.%s", idx, img.extension)), overwrite = true)
                }
                val cover = comicDir.listFiles()?.minByOrNull { it.name }?.absolutePath
                val res = HostReflectBridge.importLocalComic(
                    context,
                    archiveName.substringBeforeLast('.'),
                    comicDir.absolutePath,
                    cover,
                    sorted.size,
                )
                out += ImportItemResult(archiveName, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                return
            }

            // 1. 优先处理 WeBox 密钥（webox-script-keys.json / keys.json）与 manifest.txt 映射表
            val weboxTargetDir = HostReflectBridge.weboxDir(context)
            val weboxRenameMap = HashMap<String, String>()
            val consumedPaths = HashSet<String>()

            extracted.filter {
                it.name.equals("webox-script-keys.json", true) || it.name.equals("keys.json", true)
            }.forEach { kf ->
                consumedPaths += kf.absolutePath
                runCatching {
                    kf.copyTo(File(weboxTargetDir, "webox-script-keys.json"), overwrite = true)
                    out += ImportItemResult(kf.name, SourceCategory.WEBOX, true, "已落盘 WeBox 解密密钥 webox-script-keys.json")
                }
            }

            extracted.filter { it.name.equals("manifest.txt", true) }.forEach { mf ->
                val txt = runCatching { mf.readText(Charsets.UTF_8) }.getOrDefault("")
                if (txt.contains(".webox.js|") || txt.contains(".webox.enc|")) {
                    consumedPaths += mf.absolutePath
                    txt.lines().forEach { line ->
                        val t = line.trim()
                        if (t.isNotBlank() && !t.startsWith("#") && t.contains('|')) {
                            val src = t.substringBefore('|').trim()
                            val dst = t.substringAfter('|').trim()
                            if (src.isNotBlank() && dst.isNotBlank()) weboxRenameMap[src] = dst
                        }
                    }
                    out += ImportItemResult(mf.name, SourceCategory.WEBOX, true, "已解析 WeBox 脚本名称映射（${weboxRenameMap.size} 条）")
                }
            }

            // 2. 优先解析洛雪音乐清单 manifest.json（提取各 .js 真实中文名）
            val lxNameMap = HashMap<String, String>()
            extracted.filter { it.name.equals("manifest.json", true) }.forEach { mf ->
                val txt = runCatching { mf.readText(Charsets.UTF_8).trim() }.getOrDefault("")
                if (txt.startsWith("[")) {
                    val arr = runCatching { JSONArray(txt) }.getOrNull()
                    if (arr != null && arr.length() > 0 && arr.optJSONObject(0)?.has("file") == true &&
                        arr.optJSONObject(0)?.has("repo") == true
                    ) {
                        consumedPaths += mf.absolutePath
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val fn = o.optString("file").trim()
                            val nm = o.optString("name").trim()
                            if (fn.isNotBlank() && nm.isNotBlank()) lxNameMap[fn] = nm
                        }
                        out += ImportItemResult(mf.relativeTo(workDir).path.replace('\\', '/'), SourceCategory.MUSIC, true, "已解析洛雪音乐清单（${lxNameMap.size} 个音源）")
                    }
                }
            }

            // 3. 优先识别 Quange 模块目录（含 <id>/manifest.json + <id>/runtime.js + index.json/index.sig）
            val quangeDir = File(context.filesDir, "quange_sources").apply { mkdirs() }
            var quangeTouched = false
            extracted.filter { it.name.equals("runtime.js", true) }.forEach { rt ->
                val parentDir = rt.parentFile ?: return@forEach
                val mf = File(parentDir, "manifest.json")
                if (mf.isFile) {
                    val mfObj = runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull()
                    val modId = mfObj?.optString("id")?.takeIf { it.isNotBlank() } ?: parentDir.name
                    val modName = mfObj?.optString("name")?.takeIf { it.isNotBlank() } ?: modId
                    val targetModDir = File(quangeDir, modId).apply { mkdirs() }
                    runCatching {
                        mf.copyTo(File(targetModDir, "manifest.json"), overwrite = true)
                        rt.copyTo(File(targetModDir, "runtime.js"), overwrite = true)
                    }
                    consumedPaths += mf.absolutePath
                    consumedPaths += rt.absolutePath
                    quangeTouched = true
                    out += ImportItemResult("quange/$modId", SourceCategory.DRAMA, true, "已落盘 Quange 模块源：$modName")
                }
            }
            if (quangeTouched) {
                extracted.filter { it.name.equals("index.json", true) || it.name.equals("index.sig", true) }.forEach { idxFile ->
                    if (idxFile.absolutePath !in consumedPaths) {
                        consumedPaths += idxFile.absolutePath
                        runCatching { idxFile.copyTo(File(quangeDir, idxFile.name), overwrite = true) }
                        out += ImportItemResult(idxFile.name, SourceCategory.DRAMA, true, "已落盘 Quange 索引文件")
                    }
                }
                HostReflectBridge.reloadDramaQuange(context, File(quangeDir, "index.json").apply { if (!exists()) writeText("{}") })
            }

            // 4. 其余文件逐个路由（支持嵌套 zip）
            var weboxTouched = false
            for (f in extracted) {
                if (f.absolutePath in consumedPaths) continue
                val relName = f.relativeTo(workDir).path.replace('\\', '/')
                val lower = f.name.lowercase(Locale.ROOT)
                if (lower.endsWith(".md")) {
                    // 汇总说明文档仅归档不报错
                    continue
                }
                if (lower.endsWith(".zip")) {
                    importZipArchive(context, f, relName, out)
                } else {
                    if (lower.endsWith(".webox.js") || lower.endsWith(".webox.enc") || lower.endsWith(".enc")) weboxTouched = true
                    val mappedWeboxName = weboxRenameMap[f.name]
                    val mappedLxName = lxNameMap[f.name]
                    routeSingleFile(
                        context = context,
                        file = f,
                        displayName = relName,
                        out = out,
                        deferWeboxScan = true,
                        weboxMappedName = mappedWeboxName,
                        lxDisplayName = mappedLxName,
                    )
                }
            }
            if (weboxTouched || weboxRenameMap.isNotEmpty()) {
                val scanRes = HostReflectBridge.scanAndEnableWebox(context, null)
                out += ImportItemResult("WeBox 批量激活", SourceCategory.WEBOX, scanRes.isSuccess, scanRes.getOrElse { it.message ?: "扫描失败" })
            }
            if (out.any { it.category == SourceCategory.EXTENSION && it.success }) {
                HostReflectBridge.refreshExtensionReposAsync(context)
            }
        } catch (e: Exception) {
            out += ImportItemResult(archiveName, SourceCategory.UNKNOWN, false, "解压失败：${e.message}")
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    private suspend fun routeSingleFile(
        context: Context,
        file: File,
        displayName: String,
        out: MutableList<ImportItemResult>,
        deferWeboxScan: Boolean = false,
        weboxMappedName: String? = null,
        lxDisplayName: String? = null,
    ) {
        val baseName = file.name
        val lower = baseName.lowercase(Locale.ROOT)

        // 1. APK / .aiotv-plug / .cs3
        if (lower.endsWith(".apk") || lower.endsWith(".aiotv-plug") || lower.endsWith(".cs3")) {
            routePackageFile(context, file, displayName, out)
            return
        }

        // 2. WeBox 脚本（.webox.js / .webox.enc / .enc）
        if (lower.endsWith(".webox.js") || lower.endsWith(".webox.enc") || lower.endsWith(".enc")) {
            val targetName = weboxMappedName?.takeIf { it.isNotBlank() } ?: baseName
            val dest = File(HostReflectBridge.weboxDir(context), targetName)
            val copied = runCatching { file.copyTo(dest, overwrite = true) }
            if (copied.isFailure) {
                out += ImportItemResult(displayName, SourceCategory.WEBOX, false, "写入失败：${copied.exceptionOrNull()?.message}")
                return
            }
            if (deferWeboxScan) {
                out += ImportItemResult(targetName, SourceCategory.WEBOX, true, "已落盘到 WeBox 目录，等待统一扫描")
            } else {
                val scan = HostReflectBridge.scanAndEnableWebox(context, targetName.substringBefore('.'))
                out += ImportItemResult(targetName, SourceCategory.WEBOX, scan.isSuccess, scan.getOrElse { it.message ?: "扫描失败" })
            }
            return
        }

        // 3. 本地音频
        if (file.extension.lowercase(Locale.ROOT) in audioExts) {
            val res = HostReflectBridge.importLocalAudio(context, file, baseName)
            out += ImportItemResult(displayName, SourceCategory.MUSIC, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }

        // 4. 本地漫画 CBZ
        if (lower.endsWith(".cbz")) {
            importZipArchive(context, file, displayName, out)
            return
        }

        // 5. 本地电子书 EPUB / PDF
        if (lower.endsWith(".epub") || lower.endsWith(".pdf")) {
            val res = HostReflectBridge.importLocalBook(context, baseName.substringBeforeLast('.'), file)
            out += ImportItemResult(displayName, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }

        // 6. 直播源 .m3u / .m3u8
        if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
            routeLiveFile(context, file, displayName, out)
            return
        }

        // 7. JS 脚本（识别 WeBox / 洛雪音乐 / Zangetsu / 短剧 Quange）
        if (lower.endsWith(".js")) {
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            when {
                text.contains("WEBOX_ENC") || (text.contains("module.exports") && (text.contains("search") || text.contains("play"))) -> {
                    val targetName = if (lower.endsWith(".webox.js")) baseName else "${baseName.removeSuffix(".js")}.webox.js"
                    val dest = File(HostReflectBridge.weboxDir(context), targetName)
                    file.copyTo(dest, overwrite = true)
                    if (!deferWeboxScan) {
                        val scan = HostReflectBridge.scanAndEnableWebox(context, targetName.substringBefore('.'))
                        out += ImportItemResult(displayName, SourceCategory.WEBOX, scan.isSuccess, scan.getOrElse { it.message ?: "失败" })
                    } else {
                        out += ImportItemResult(displayName, SourceCategory.WEBOX, true, "识别为 WeBox JS，已落盘")
                    }
                }
                lxDisplayName != null || text.contains("globalThis.lx") || text.contains("EVENT_NAMES") || text.contains("lx.on(") || (text.contains("@name") && text.contains("musicUrl")) -> {
                    val label = lxDisplayName
                        ?: Regex("""@name\s+(.+)""").find(text)?.groupValues?.getOrNull(1)?.trim()
                        ?: baseName.removeSuffix(".js")
                    val localUrl = HostReflectBridge.registerLoopbackFile(persistFile(context, "boxmanager_music", file))
                        ?: "https://local.lx/${baseName}"
                    val res = HostReflectBridge.addMusicSource(context, label, localUrl, localJsContent = text)
                    out += ImportItemResult(label, SourceCategory.MUSIC, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                }
                text.contains("getInfo") && (text.contains("search") || text.contains("getEpisodes")) -> {
                    val id = baseName.removeSuffix(".js").replace(Regex("[^a-zA-Z0-9_-]"), "_")
                    val res = HostReflectBridge.installZangetsu(context, id, id, "https://local.zangetsu/$id.js", text)
                    out += ImportItemResult(displayName, SourceCategory.ZANGETSU, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                }
                else -> {
                    val res = HostReflectBridge.reloadDramaQuange(context, file)
                    out += ImportItemResult(displayName, SourceCategory.DRAMA, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                }
            }
            return
        }

        // 8. JSON 文件（智能识别 Legado / 插件仓库 / TVBox / 扩展仓库 / 苹果CMS / Zangetsu）
        if (lower.endsWith(".json")) {
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            routeJsonText(context, text, displayName, file, out)
            return
        }

        // 9. TXT 文件（区分直播源 ,#genre# / #EXTM3U、URL 列表、还是本地小说）
        if (lower.endsWith(".txt")) {
            val head = runCatching {
                file.bufferedReader(Charsets.UTF_8).use { br ->
                    val buf = CharArray(4096)
                    val n = br.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }
            }.getOrDefault("")
            val nonBlankLines = head.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }
            val urlLineCount = nonBlankLines.count { it.startsWith("http://", true) || it.startsWith("https://", true) }
            if (head.trimStart().startsWith("#EXTM3U", true) || head.contains(",#genre#") ||
                head.lines().take(20).count { it.contains(",http") } >= 3
            ) {
                routeLiveFile(context, file, displayName, out)
            } else if (nonBlankLines.isNotEmpty() && urlLineCount * 2 >= nonBlankLines.size) {
                val allUrls = runCatching { file.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
                    .map { it.trim() }
                    .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
                for (u in allUrls) {
                    routeUrl(context, u, out)
                }
            } else {
                val res = HostReflectBridge.importLocalBook(context, baseName.substringBeforeLast('.'), file)
                out += ImportItemResult(displayName, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            }
            return
        }

        // 10. 其它未知文件归档到快传目录
        val saved = File(transferDir(context), baseName)
        runCatching { file.copyTo(saved, overwrite = true) }
        out += ImportItemResult(displayName, SourceCategory.UNKNOWN, false, "未识别源类型，已保存至快传目录：${saved.name}")
    }

    private suspend fun routePackageFile(
        context: Context,
        file: File,
        displayName: String,
        out: MutableList<ImportItemResult>,
    ) {
        val hasPluginManifest = runCatching {
            ZipFile(file).use { zf -> zf.getEntry("assets/aiotv-plugin.json") != null }
        }.getOrDefault(false)

        if (hasPluginManifest) {
            val res = HostReflectBridge.installLocalFeaturePlugin(context, file)
            out += ImportItemResult(displayName, SourceCategory.PLUGIN, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }

        val lower = file.name.lowercase(Locale.ROOT)
        val isCloudStreamExt = lower.endsWith(".cs3") || runCatching {
            ZipFile(file).use { zf -> zf.getEntry("manifest.json") != null }
        }.getOrDefault(false)

        if (isCloudStreamExt) {
            val persisted = persistFile(context, "boxmanager_ext", file)
            val url = HostReflectBridge.registerLoopbackFile(persisted)
            if (url != null) {
                val res = HostReflectBridge.installExtensionApk(context, url)
                out += ImportItemResult(displayName, SourceCategory.EXTENSION, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            } else {
                out += ImportItemResult(displayName, SourceCategory.EXTENSION, false, "本地环回服务未就绪，请打开快传后再试")
            }
            return
        }

        // 普通 Android 应用 APK，保存到快传目录供一键安装
        val dest = File(transferDir(context), file.name)
        runCatching { file.copyTo(dest, overwrite = true) }
        out += ImportItemResult(displayName, SourceCategory.APP_APK, true, "已保存普通 APK 至快传目录，可在「快传」页点击安装")
    }

    private suspend fun routeLiveFile(
        context: Context,
        file: File,
        displayName: String,
        out: MutableList<ImportItemResult>,
    ) {
        val persisted = persistFile(context, "boxmanager_live", file)
        val url = HostReflectBridge.registerLoopbackFile(persisted) ?: "file://${persisted.absolutePath}"
        val name = file.nameWithoutExtension.ifBlank { "导入直播源" }
        val res = HostReflectBridge.addLiveSource(context, name, url)
        out += ImportItemResult(displayName, SourceCategory.LIVE, res.isSuccess, res.getOrElse { it.message ?: "失败" })
    }

    private fun stripJsonComments(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (line in raw.lines()) {
            val t = line.trimStart()
            if (t.startsWith("//") || t.startsWith("#")) continue
            sb.append(line).append('\n')
        }
        return sb.toString().replace(Regex("""/\*[\s\S]*?\*/"""), "").trim()
    }

    private suspend fun routeJsonText(
        context: Context,
        jsonText: String,
        displayName: String,
        sourceFile: File?,
        out: MutableList<ImportItemResult>,
    ) {
        val noBom = jsonText.trimStart('\uFEFF').trim()
        val trimmed = if (noBom.startsWith("[") || noBom.startsWith("{")) noBom else stripJsonComments(noBom)
        // A. 数组 JSON：Legado 书源 / 扩展仓库
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                ?: runCatching { JSONArray(stripJsonComments(trimmed)) }.getOrNull()
            if (arr == null || arr.length() == 0) {
                out += ImportItemResult(displayName, SourceCategory.UNKNOWN, false, "空 JSON 数组或格式错误")
                return
            }
            val first = arr.optJSONObject(0)
            if (first != null && (first.has("bookSourceUrl") || first.has("bookSourceName"))) {
                val res = HostReflectBridge.importLegadoSources(context, trimmed)
                out += ImportItemResult(displayName, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                return
            }
            if (first != null && first.has("factoryId") && first.has("arguments")) {
                val dir = File(context.filesDir, "anime_rules").apply { mkdirs() }
                val dest = File(dir, displayName.substringAfterLast('/'))
                dest.writeText(trimmed, Charsets.UTF_8)
                out += ImportItemResult(displayName, SourceCategory.ANIME, true, "已导入 Kazumi 动漫规则集（${arr.length()} 条）至 anime_rules/")
                return
            }
            if (first != null && (first.has("apk") || first.has("pkg") || first.has("sources") || first.has("internalName"))) {
                val f = sourceFile ?: File(context.filesDir, "boxmanager_ext/$displayName").apply {
                    parentFile?.mkdirs(); writeText(trimmed, Charsets.UTF_8)
                }
                val url = HostReflectBridge.registerLoopbackFile(persistFile(context, "boxmanager_ext", f))
                if (url != null) {
                    val res = HostReflectBridge.saveExtensionRepo(context, url)
                    out += ImportItemResult(displayName, SourceCategory.EXTENSION, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                } else {
                    out += ImportItemResult(displayName, SourceCategory.EXTENSION, false, "本地环回服务未就绪")
                }
                return
            }
            out += ImportItemResult(displayName, SourceCategory.UNKNOWN, false, "未识别的 JSON 数组结构")
            return
        }

        // B. 对象 JSON
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: runCatching { JSONObject(stripJsonComments(trimmed)) }.getOrNull()
        if (obj == null) {
            out += ImportItemResult(displayName, SourceCategory.UNKNOWN, false, "JSON 解析失败")
            return
        }

        // B1. 插件仓库 registry.json
        val pluginsArr = obj.optJSONArray("plugins")
        if (pluginsArr != null && pluginsArr.length() > 0) {
            val firstP = pluginsArr.optJSONObject(0)
            if (firstP != null && (firstP.has("tabLabel") || firstP.has("apkFile") || firstP.has("entryClass"))) {
                val f = persistText(context, "boxmanager_reg", displayName, trimmed)
                val url = HostReflectBridge.registerLoopbackFile(f)
                if (url != null) {
                    val res = HostReflectBridge.setFeaturePluginRegistry(context, url)
                    out += ImportItemResult(displayName, SourceCategory.PLUGIN, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                } else {
                    out += ImportItemResult(displayName, SourceCategory.PLUGIN, false, "本地环回未就绪")
                }
                return
            }
        }

        // B2. TVBox 配置（sites / urls / spider / lives）
        if (obj.has("sites") || obj.has("urls") || obj.has("spider") || obj.has("lives")) {
            val f = persistText(context, "boxmanager_tvbox", displayName, trimmed)
            val url = HostReflectBridge.registerLoopbackFile(f)
            if (url != null) {
                val res = HostReflectBridge.addTvBoxSubscription(context, url)
                out += ImportItemResult(displayName, SourceCategory.TVBOX, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            } else {
                out += ImportItemResult(displayName, SourceCategory.TVBOX, false, "本地环回未就绪")
            }
            return
        }

        // B3. 单个 Legado 书源对象
        if (obj.has("bookSourceUrl") || obj.has("bookSourceName")) {
            val res = HostReflectBridge.importLegadoSources(context, "[$trimmed]")
            out += ImportItemResult(displayName, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }

        // B4. 动漫单站规则（girigiri / xfdmnext 等，含 searchMode / searchList / baseUrl）
        if (obj.has("baseUrl") && (obj.has("searchMode") || obj.has("searchList") || obj.has("chapterMode"))) {
            val dir = File(context.filesDir, "anime_rules").apply { mkdirs() }
            val dest = File(dir, displayName.substringAfterLast('/'))
            dest.writeText(trimmed, Charsets.UTF_8)
            val ruleName = obj.optString("name").ifBlank { dest.nameWithoutExtension }
            out += ImportItemResult(displayName, SourceCategory.ANIME, true, "已导入动漫规则：$ruleName")
            return
        }

        // B5. 扩展仓库（pluginLists）
        if (obj.has("pluginLists")) {
            val f = persistText(context, "boxmanager_ext", displayName, trimmed)
            val url = HostReflectBridge.registerLoopbackFile(f)
            if (url != null) {
                val res = HostReflectBridge.saveExtensionRepo(context, url)
                out += ImportItemResult(displayName, SourceCategory.EXTENSION, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            } else {
                out += ImportItemResult(displayName, SourceCategory.EXTENSION, false, "本地环回未就绪")
            }
            return
        }

        out += ImportItemResult(displayName, SourceCategory.UNKNOWN, false, "未识别的 JSON 对象字段")
    }

    private suspend fun routeUrl(
        context: Context,
        url: String,
        out: MutableList<ImportItemResult>,
    ) {
        val lower = url.lowercase(Locale.ROOT)
        // 1. 苹果CMS 接口
        if (lower.contains("/api.php/provide/vod")) {
            val hostName = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("苹果CMS")
            val isDrama = lower.contains("duanju") || lower.contains("drama") || lower.contains("short")
            if (isDrama) {
                val res = HostReflectBridge.addDramaMacCms(context, hostName, url)
                out += ImportItemResult(url, SourceCategory.DRAMA, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            } else {
                // 包装为单站 TVBox JSON 订阅
                val tvboxJson = JSONObject().apply {
                    put("sites", JSONArray().put(JSONObject().apply {
                        put("key", "mac_${System.currentTimeMillis()}")
                        put("name", hostName)
                        put("type", 1)
                        put("api", url)
                        put("searchable", 1)
                        put("quickSearch", 1)
                    }))
                }.toString()
                val f = persistText(context, "boxmanager_tvbox", "maccms_${System.currentTimeMillis()}.json", tvboxJson)
                val localUrl = HostReflectBridge.registerLoopbackFile(f)
                val res = if (localUrl != null) HostReflectBridge.addTvBoxSubscription(context, localUrl)
                else Result.failure(IllegalStateException("本地环回未就绪"))
                out += ImportItemResult(url, SourceCategory.MACCMS, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            }
            return
        }

        // 2. 插件 / 扩展包直链
        if (lower.endsWith(".apk") || lower.endsWith(".aiotv-plug") || lower.endsWith(".cs3")) {
            val tmp = File(context.cacheDir, "dl_${System.currentTimeMillis()}_${url.substringAfterLast('/').substringBefore('?')}")
            val dl = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "AioTV-BoxManager/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    resp.body.byteStream().use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    }
                }
            }
            if (dl.isFailure) {
                out += ImportItemResult(url, SourceCategory.PLUGIN, false, "下载失败：${dl.exceptionOrNull()?.message}")
                return
            }
            val isPlugin = runCatching { ZipFile(tmp).use { it.getEntry("assets/aiotv-plugin.json") != null } }.getOrDefault(false)
            if (isPlugin) {
                val res = HostReflectBridge.installFeaturePluginFromUrl(context, url)
                    .recoverCatching { HostReflectBridge.installLocalFeaturePlugin(context, tmp).getOrThrow() }
                out += ImportItemResult(url, SourceCategory.PLUGIN, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            } else {
                val res = HostReflectBridge.installExtensionApk(context, url)
                out += ImportItemResult(url, SourceCategory.EXTENSION, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            }
            runCatching { tmp.delete() }
            return
        }

        // 3. 明确后缀：直播源 / 音乐脚本 / LNReader / 扩展仓库 / 插件仓库
        if (lower.endsWith(".m3u") || lower.endsWith(".m3u8")) {
            val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "在线直播源" }
            val res = HostReflectBridge.addLiveSource(context, name, url)
            out += ImportItemResult(url, SourceCategory.LIVE, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }
        if (lower.endsWith(".webox.js") || lower.endsWith(".webox.enc")) {
            val tmp = File(HostReflectBridge.weboxDir(context), url.substringAfterLast('/').substringBefore('?'))
            val res = runCatching {
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    tmp.writeBytes(resp.body.bytes())
                }
                HostReflectBridge.scanAndEnableWebox(context, tmp.name.substringBefore('.')).getOrThrow()
            }
            out += ImportItemResult(url, SourceCategory.WEBOX, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }
        if (lower.contains("registry.json")) {
            val res = HostReflectBridge.setFeaturePluginRegistry(context, url)
            out += ImportItemResult(url, SourceCategory.PLUGIN, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }
        if (lower.contains("lnreader") || lower.contains("plugins.min.json")) {
            val res = HostReflectBridge.saveLnReaderRepo(context, url)
            out += ImportItemResult(url, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }
        if (isExtensionRepoUrl(lower)) {
            val res = HostReflectBridge.saveExtensionRepo(context, url, triggerRefresh = false)
            out += ImportItemResult(url, SourceCategory.EXTENSION, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }
        if (lower.endsWith(".js")) {
            val name = url.substringAfterLast('/').substringBefore('?').removeSuffix(".js")
            val res = HostReflectBridge.addMusicSource(context, name, url)
            out += ImportItemResult(url, SourceCategory.MUSIC, res.isSuccess, res.getOrElse { it.message ?: "失败" })
            return
        }

        // 4. 拉取内容智能探测（区分直播、Legado、TVBox）
        val body = runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                resp.body.string()
            }
        }.getOrNull()

        if (body != null) {
            val t = body.trim()
            if (t.startsWith("#EXTM3U", true) || t.contains(",#genre#")) {
                val res = HostReflectBridge.addLiveSource(context, url.substringAfterLast('/').ifBlank { "在线直播源" }, url)
                out += ImportItemResult(url, SourceCategory.LIVE, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                return
            }
            if (t.startsWith("[") && t.contains("bookSourceUrl")) {
                val res = HostReflectBridge.importLegadoSources(context, t)
                out += ImportItemResult(url, SourceCategory.READER, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                return
            }
            if (t.startsWith("{") && t.contains("\"plugins\"") && t.contains("\"tabLabel\"")) {
                val res = HostReflectBridge.setFeaturePluginRegistry(context, url)
                out += ImportItemResult(url, SourceCategory.PLUGIN, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                return
            }
            if ((t.startsWith("{") && (t.contains("\"pluginLists\"") || t.contains("\"providers\""))) ||
                (t.startsWith("[") && (t.contains("\"internalName\"") || (t.contains("\"apk\"") && t.contains("\"pkg\""))))
            ) {
                val res = HostReflectBridge.saveExtensionRepo(context, url, triggerRefresh = false)
                out += ImportItemResult(url, SourceCategory.EXTENSION, res.isSuccess, res.getOrElse { it.message ?: "失败" })
                return
            }
        }

        // 5. 默认走 TVBox 订阅（兼容各类加密/无后缀 TVBox 接口，10秒超时防失效线路卡死整批导入）
        val res = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            HostReflectBridge.addTvBoxSubscription(context, url)
        } ?: Result.failure(IllegalStateException("拉取超时（10s）"))
        out += ImportItemResult(url, SourceCategory.TVBOX, res.isSuccess, res.getOrElse { it.message ?: "失败" })
    }

    /** 精准识别 CloudStream / Aniyomi / Mihon / Keiyoushi / Yuzono / Zangetsu / CopyManga 扩展多仓 URL。 */
    private fun isExtensionRepoUrl(lower: String): Boolean {
        val clean = lower.substringBefore('?').trimEnd('/')
        if (clean.endsWith(".pb") || clean.endsWith("index.min.json") ||
            clean.endsWith("plugins.json") || clean.endsWith("repo.json")
        ) return true
        if (clean.contains("cloudstream") || clean.contains("cloud-stream") ||
            clean.contains("aniyomi") || clean.contains("mihon") ||
            clean.contains("keiyoushi") || clean.contains("yuzono") ||
            clean.contains("zangetsu") || clean.contains("tachiyomi") ||
            clean.contains("copymanga-copy20") || clean.contains("cncverse")
        ) return true
        if ((clean.contains("githubusercontent.com") || clean.contains("github.com")) &&
            clean.endsWith("/repo")
        ) return true
        return false
    }

    /**
     * 兼容 Windows GBK/CP936 中文文件名与重复 entry 名的智能解压：
     * 1. 先按 UTF-8 试读（校验是否出现乱码替换符 `\uFFFD` 或 `Duplicate entry name`）；
     * 2. 若包含非 UTF-8 中文名（常见于 Windows 自带压缩/WinRAR/360 压缩），自动切换 GBK 编码流式解压；
     * 3. 遇到重名文件自动追加序号，绝不抛 Duplicate entry name。
     */
    private fun extractZipEntriesSmart(zipFile: File, workDir: File): MutableList<File> {
        val gbk = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
        val useGbk = runCatching {
            var hasGarbled = false
            ZipFile(zipFile).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val n = en.nextElement().name
                    if (n.indexOf('\uFFFD') >= 0) {
                        hasGarbled = true
                        break
                    }
                }
            }
            hasGarbled
        }.getOrDefault(true)

        val charset = if (useGbk) gbk else Charsets.UTF_8
        val extracted = mutableListOf<File>()
        val usedPaths = HashSet<String>()

        fun extractWithStream(cs: Charset) {
            val zis = if (android.os.Build.VERSION.SDK_INT >= 24) {
                ZipInputStream(FileInputStream(zipFile), cs)
            } else {
                ZipInputStream(FileInputStream(zipFile))
            }
            zis.use { stream ->
                var idx = 0
                while (true) {
                    val entry = stream.nextEntry ?: break
                    idx++
                    val rawName = entry.name.replace('\\', '/')
                    if (entry.isDirectory || rawName.startsWith("__MACOSX/") || rawName.contains("/.") || rawName.startsWith(".")) {
                        stream.closeEntry()
                        continue
                    }
                    // 清理异常控制字符，保证可落盘
                    val safeRel = rawName.split('/').filter { it.isNotBlank() && it != ".." && it != "." }
                        .joinToString("/") { seg -> seg.replace('\uFFFD', '_') }
                    if (safeRel.isBlank()) {
                        stream.closeEntry()
                        continue
                    }
                    var target = File(workDir, safeRel).canonicalFile
                    if (!target.path.startsWith(workDir.canonicalPath)) {
                        stream.closeEntry()
                        continue
                    }
                    if (!usedPaths.add(target.path.lowercase(Locale.ROOT))) {
                        val dot = target.name.indexOf('.')
                        val newName = if (dot > 0) {
                            "${target.name.substring(0, dot)}_$idx${target.name.substring(dot)}"
                        } else {
                            "${target.name}_$idx"
                        }
                        target = File(target.parentFile, newName).canonicalFile
                        usedPaths.add(target.path.lowercase(Locale.ROOT))
                    }
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { output -> stream.copyTo(output) }
                    extracted += target
                    stream.closeEntry()
                }
            }
        }

        try {
            extractWithStream(charset)
        } catch (_: Throwable) {
            extracted.clear()
            usedPaths.clear()
            extractWithStream(gbk)
        }
        return extracted
    }

    private fun persistFile(context: Context, dirName: String, src: File): File {
        val dir = File(context.filesDir, dirName).apply { mkdirs() }
        val dest = File(dir, src.name)
        if (src.absolutePath != dest.absolutePath) src.copyTo(dest, overwrite = true)
        return dest
    }

    private fun persistText(context: Context, dirName: String, fileName: String, content: String): File {
        val dir = File(context.filesDir, dirName).apply { mkdirs() }
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, safeName).apply { writeText(content, Charsets.UTF_8) }
    }
}
