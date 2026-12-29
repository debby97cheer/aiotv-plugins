package com.aiotv.boxmanager

import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

enum class FileSortMode(val label: String) {
    NAME("按名称"),
    SIZE("按大小"),
    TIME("按时间"),
}

data class ManagedFileItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val permissions: String = "",
    val isSymlink: Boolean = false,
) {
    val ext: String get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val isImage: Boolean get() = !isDir && ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
    val isVideo: Boolean get() = !isDir && ext in setOf("mp4", "mkv", "avi", "mov", "flv", "ts", "m2ts", "wmv", "webm", "rmvb")
    val isAudio: Boolean get() = !isDir && ext in setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus")
    val isApk: Boolean get() = !isDir && (ext == "apk" || ext == "aiotv-plug")
    val isArchive: Boolean get() = !isDir && ext in setOf("zip", "cbz", "jar")
    val isTextDoc: Boolean
        get() = !isDir && ext in setOf(
            "txt", "json", "xml", "md", "log", "conf", "cfg", "ini", "prop", "properties",
            "sh", "js", "kt", "java", "py", "m3u", "m3u8", "yml", "yaml", "csv", "html", "css",
        )

    fun typeBadge(): String = when {
        isDir -> if (isSymlink) "链接目录" else "文件夹"
        isVideo -> "视频"
        isAudio -> "音频"
        isImage -> "图片"
        isApk -> "安装包"
        isArchive -> "压缩包"
        isTextDoc -> "文档"
        else -> ext.uppercase().ifBlank { "文件" }
    }
}

data class FileProperties(
    val path: String,
    val sizeBytes: Long,
    val modifiedText: String,
    val permissions: String,
    val canRead: Boolean,
    val canWrite: Boolean,
    val md5: String,
    val sha256: String,
    val childCount: Int = 0,
)

/**
 * 本地文件管理引擎：支持标准存储与 Root (su) 深层根文件系统。
 */
object FileManagerEngine {

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    suspend fun checkRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        val out = execSu("id")
        out.first == 0 && out.second.contains("uid=0")
    }

    private fun execSu(cmd: String): Pair<Int, String> = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { br ->
            var line: String?
            while (br.readLine().also { line = it } != null) {
                sb.append(line).append('\n')
            }
        }
        val code = p.waitFor()
        code to sb.toString().trim()
    }.getOrElse { -1 to (it.message ?: "su 执行失败") }

    suspend fun listDir(
        path: String,
        useRoot: Boolean,
        showHidden: Boolean,
        sortMode: FileSortMode,
    ): Result<List<ManagedFileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val f = File(path)
            val raw = if (!useRoot || (f.canRead() && f.listFiles() != null)) {
                val arr = f.listFiles()
                if (arr != null) {
                    arr.map { child ->
                        ManagedFileItem(
                            name = child.name,
                            path = child.absolutePath,
                            isDir = child.isDirectory,
                            sizeBytes = if (child.isDirectory) 0L else child.length(),
                            lastModifiedMs = child.lastModified(),
                            permissions = buildString {
                                append(if (child.isDirectory) 'd' else '-')
                                append(if (child.canRead()) 'r' else '-')
                                append(if (child.canWrite()) 'w' else '-')
                                append(if (child.canExecute()) 'x' else '-')
                            },
                        )
                    }
                } else if (useRoot) {
                    listDirViaRoot(path)
                } else {
                    error("无权限读取目录：$path（可尝试开启顶部 Root 模式）")
                }
            } else {
                listDirViaRoot(path)
            }

            val filtered = if (showHidden) raw else raw.filterNot { it.name.startsWith(".") }
            val comparator = when (sortMode) {
                FileSortMode.NAME -> compareByDescending<ManagedFileItem> { it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) }
                FileSortMode.SIZE -> compareByDescending<ManagedFileItem> { it.isDir }.thenByDescending { it.sizeBytes }
                FileSortMode.TIME -> compareByDescending<ManagedFileItem> { it.isDir }.thenByDescending { it.lastModifiedMs }
            }
            filtered.sortedWith(comparator)
        }
    }

    private fun listDirViaRoot(dirPath: String): List<ManagedFileItem> {
        val clean = if (dirPath == "/") "/" else dirPath.trimEnd('/')
        val (code, out) = execSu("ls -la ${shQuote(clean)}")
        if (code != 0) error("Root 读取失败：$out")
        val items = mutableListOf<ManagedFileItem>()
        for (line in out.lines()) {
            val t = line.trim()
            if (t.isBlank() || t.startsWith("total ")) continue
            // 标准 toybox/busybox ls -la: perms links owner group size date time name [-> target]
            val parts = t.split(Regex("\\s+"), limit = 8)
            if (parts.size < 8) continue
            val perms = parts[0]
            val rawName = parts[7]
            val name = rawName.substringBefore(" -> ").trim()
            if (name == "." || name == ".." || name.isBlank()) continue
            val isLink = perms.startsWith("l")
            val isDir = perms.startsWith("d") || (isLink && rawName.contains("-> /"))
            val size = parts[4].toLongOrNull() ?: 0L
            val fullPath = if (clean == "/") "/$name" else "$clean/$name"
            items += ManagedFileItem(
                name = name,
                path = fullPath,
                isDir = isDir,
                sizeBytes = size,
                lastModifiedMs = 0L,
                permissions = perms,
                isSymlink = isLink,
            )
        }
        return items
    }

    suspend fun mkdir(parentPath: String, name: String, useRoot: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(name.isNotBlank() && !name.contains('/')) { "名称无效" }
            val target = File(parentPath, name)
            if (target.mkdirs()) return@runCatching "已新建文件夹：$name"
            if (useRoot) {
                val (c, o) = execSu("mkdir -p ${shQuote(target.absolutePath)}")
                if (c == 0) return@runCatching "已通过 Root 新建文件夹：$name"
                error("Root 新建失败：$o")
            }
            error("新建文件夹失败（无写入权限）")
        }
    }

    suspend fun createFile(parentPath: String, name: String, useRoot: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(name.isNotBlank() && !name.contains('/')) { "文件名无效" }
            val target = File(parentPath, name)
            if (runCatching { target.createNewFile() }.getOrDefault(false)) return@runCatching "已新建文件：$name"
            if (useRoot) {
                val (c, o) = execSu("touch ${shQuote(target.absolutePath)}")
                if (c == 0) return@runCatching "已通过 Root 新建文件：$name"
                error("Root 新建失败：$o")
            }
            error("新建文件失败（无写入权限）")
        }
    }

    suspend fun copyTo(srcPath: String, destDirPath: String, useRoot: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val src = File(srcPath)
            val dest = File(destDirPath, src.name)
            if (src.absolutePath == dest.absolutePath) error("目标路径与源路径相同")
            val normalOk = runCatching {
                if (src.isDirectory) src.copyRecursively(dest, overwrite = true)
                else src.copyTo(dest, overwrite = true)
                true
            }.getOrDefault(false)
            if (normalOk) return@runCatching "已复制到 ${dest.absolutePath}"
            if (useRoot) {
                val (c, o) = execSu("cp -rf ${shQuote(srcPath)} ${shQuote(dest.absolutePath)}")
                if (c == 0) return@runCatching "已通过 Root 复制到 ${dest.absolutePath}"
                error("Root 复制失败：$o")
            }
            error("复制失败（请检查权限或开启 Root 模式）")
        }
    }

    suspend fun moveTo(srcPath: String, destDirPath: String, useRoot: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val src = File(srcPath)
            val dest = File(destDirPath, src.name)
            if (src.absolutePath == dest.absolutePath) error("目标路径与源路径相同")
            if (src.renameTo(dest)) return@runCatching "已移动到 ${dest.absolutePath}"
            val normalOk = runCatching {
                if (src.isDirectory) {
                    src.copyRecursively(dest, overwrite = true)
                    src.deleteRecursively()
                } else {
                    src.copyTo(dest, overwrite = true)
                    src.delete()
                }
                true
            }.getOrDefault(false)
            if (normalOk) return@runCatching "已移动到 ${dest.absolutePath}"
            if (useRoot) {
                val (c, o) = execSu("mv -f ${shQuote(srcPath)} ${shQuote(dest.absolutePath)}")
                if (c == 0) return@runCatching "已通过 Root 移动到 ${dest.absolutePath}"
                error("Root 移动失败：$o")
            }
            error("移动失败（请检查权限或开启 Root 模式）")
        }
    }

    suspend fun rename(srcPath: String, newName: String, useRoot: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(newName.isNotBlank() && !newName.contains('/')) { "新名称无效" }
            val src = File(srcPath)
            val dest = File(src.parentFile, newName)
            if (src.renameTo(dest)) return@runCatching "已重命名为 $newName"
            if (useRoot) {
                val (c, o) = execSu("mv -f ${shQuote(srcPath)} ${shQuote(dest.absolutePath)}")
                if (c == 0) return@runCatching "已通过 Root 重命名为 $newName"
                error("Root 重命名失败：$o")
            }
            error("重命名失败（无写入权限）")
        }
    }

    suspend fun delete(path: String, useRoot: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val f = File(path)
            if (runCatching { f.deleteRecursively() }.getOrDefault(false) && !f.exists()) {
                return@runCatching "已删除：${f.name}"
            }
            if (useRoot) {
                val (c, o) = execSu("rm -rf ${shQuote(path)}")
                if (c == 0) return@runCatching "已通过 Root 删除：${f.name}"
                error("Root 删除失败：$o")
            }
            error("删除失败（无权限）")
        }
    }

    suspend fun chmod(path: String, modeOctal: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(modeOctal.matches(Regex("^[0-7]{3,4}$"))) { "权限格式应为 3~4 位八进制，如 0644 或 0755" }
            val (c, o) = execSu("chmod $modeOctal ${shQuote(path)}")
            if (c != 0) error("chmod 失败：$o")
            "已修改权限为 $modeOctal"
        }
    }

    suspend fun readTextPreview(path: String, useRoot: Boolean, maxBytes: Int = 256 * 1024): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val f = File(path)
                if (f.canRead()) {
                    FileInputStream(f).use { fis ->
                        val buf = ByteArray(minOf(f.length(), maxBytes.toLong()).toInt().coerceAtLeast(0))
                        val n = fis.read(buf)
                        val txt = if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                        if (f.length() > maxBytes) "$txt\n\n... [文件较大，仅展示前 ${maxBytes / 1024}KB]" else txt
                    }
                } else if (useRoot) {
                    val (c, o) = execSu("head -c $maxBytes ${shQuote(path)}")
                    if (c == 0) o else error("Root 读取失败：$o")
                } else {
                    error("无权限读取该文档")
                }
            }
        }

    suspend fun writeTextFile(path: String, content: String, useRoot: Boolean): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val f = File(path)
                if (runCatching { f.writeText(content, Charsets.UTF_8); true }.getOrDefault(false)) {
                    return@runCatching "已保存文档"
                }
                if (useRoot) {
                    val tmp = File.createTempFile("fn_edit_", ".tmp")
                    tmp.writeText(content, Charsets.UTF_8)
                    val (c, o) = execSu("cp -f ${shQuote(tmp.absolutePath)} ${shQuote(path)}")
                    tmp.delete()
                    if (c == 0) return@runCatching "已通过 Root 保存文档"
                    error("Root 保存失败：$o")
                }
                error("保存失败（无写入权限）")
            }
        }

    suspend fun inspectZipEntries(zipPath: String): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val out = mutableListOf<String>()
            ZipFile(File(zipPath)).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements() && out.size < 200) {
                    val e = en.nextElement()
                    val label = if (e.isDirectory) "[目录] ${e.name}" else "${e.name}  (${DeviceMonitor.formatBytes(e.size)})"
                    out += label
                }
            }
            out
        }
    }

    suspend fun extractZip(zipPath: String, destDirPath: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val zfFile = File(zipPath)
            val targetRoot = File(destDirPath, zfFile.nameWithoutExtension).apply { mkdirs() }.canonicalFile
            var count = 0
            ZipFile(zfFile).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    val dest = File(targetRoot, e.name).canonicalFile
                    if (!dest.path.startsWith(targetRoot.path)) continue
                    if (e.isDirectory) {
                        dest.mkdirs()
                    } else {
                        dest.parentFile?.mkdirs()
                        zf.getInputStream(e).use { input ->
                            FileOutputStream(dest).use { output -> input.copyTo(output) }
                        }
                        count++
                    }
                }
            }
            "已解压 $count 个文件到 ${targetRoot.name}/"
        }
    }

    suspend fun compressToZip(srcPath: String, destDirPath: String): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val src = File(srcPath)
            require(src.exists() && src.canRead()) { "源文件不可读" }
            val outZip = File(destDirPath, "${src.name}.zip")
            ZipOutputStream(FileOutputStream(outZip)).use { zos ->
                fun addRec(f: File, base: String) {
                    val entryName = if (base.isEmpty()) f.name else "$base/${f.name}"
                    if (f.isDirectory) {
                        f.listFiles()?.forEach { addRec(it, entryName) }
                    } else {
                        zos.putNextEntry(ZipEntry(entryName))
                        FileInputStream(f).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
                addRec(src, "")
            }
            outZip
        }
    }

    suspend fun computeProperties(item: ManagedFileItem): FileProperties = withContext(Dispatchers.IO) {
        val f = File(item.path)
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        val modStr = if (f.lastModified() > 0) fmt.format(Date(f.lastModified())) else "未知"
        var md5 = "-"
        var sha256 = "-"
        var count = 0
        if (item.isDir) {
            count = f.listFiles()?.size ?: 0
        } else if (f.canRead() && f.length() <= 128L * 1024 * 1024) {
            runCatching {
                val md5D = MessageDigest.getInstance("MD5")
                val shaD = MessageDigest.getInstance("SHA-256")
                FileInputStream(f).use { fis ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        md5D.update(buf, 0, n)
                        shaD.update(buf, 0, n)
                    }
                }
                md5 = md5D.digest().joinToString("") { "%02x".format(it) }
                sha256 = shaD.digest().joinToString("") { "%02x".format(it) }
            }
        }
        FileProperties(
            path = item.path,
            sizeBytes = if (item.isDir) 0L else f.length().coerceAtLeast(item.sizeBytes),
            modifiedText = modStr,
            permissions = item.permissions.ifBlank { "-" },
            canRead = f.canRead(),
            canWrite = f.canWrite(),
            md5 = md5,
            sha256 = sha256,
            childCount = count,
        )
    }

    suspend fun scanLargeFiles(minSizeBytes: Long = 20L * 1024 * 1024, limit: Int = 30): List<ManagedFileItem> =
        withContext(Dispatchers.IO) {
            val root = Environment.getExternalStorageDirectory()
            val found = mutableListOf<ManagedFileItem>()
            fun walk(dir: File, depth: Int) {
                if (depth > 6 || !dir.canRead()) return
                val list = dir.listFiles() ?: return
                for (f in list) {
                    if (f.isDirectory) {
                        if (f.name == "Android" && depth == 0) continue
                        walk(f, depth + 1)
                    } else if (f.length() >= minSizeBytes) {
                        found += ManagedFileItem(
                            name = f.name,
                            path = f.absolutePath,
                            isDir = false,
                            sizeBytes = f.length(),
                            lastModifiedMs = f.lastModified(),
                        )
                    }
                }
            }
            walk(root, 0)
            found.sortedByDescending { it.sizeBytes }.take(limit)
        }
}
