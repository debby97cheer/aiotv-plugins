package com.aiotv.boxmanager

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 宿主 com.aiotvlauncher.data.* 单例的安全反射桥接层。
 * 全部调用包裹 runCatching，避免宿主未来微调签名导致插件崩溃。
 */
object HostReflectBridge {

    private val localServedFiles = ConcurrentHashMap<String, File>()
    @Volatile
    var loopbackBaseUrl: String = ""

    fun registerLoopbackFile(file: File): String? {
        val base = loopbackBaseUrl.trimEnd('/')
        if (base.isBlank()) return null
        val token = UUID.randomUUID().toString().replace("-", "").take(12) + "_" +
            file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        localServedFiles[token] = file
        return "$base/local-source/$token"
    }

    fun resolveLoopbackFile(token: String): File? = localServedFiles[token]

    private fun hostInstance(className: String): Pair<Class<*>, Any>? = runCatching {
        val clz = Class.forName(className)
        val inst = clz.getField("INSTANCE").get(null) ?: return null
        clz to inst
    }.getOrNull()

    private fun findMethod(
        clz: Class<*>,
        name: String,
        argCount: Int,
        isSuspend: Boolean = false,
    ): Method? {
        val expected = if (isSuspend) argCount + 1 else argCount
        return clz.methods.firstOrNull { m ->
            m.name == name && m.parameterTypes.size == expected &&
                (!isSuspend || Continuation::class.java.isAssignableFrom(m.parameterTypes.last()))
        }
    }

    private suspend fun invokeSuspend(
        instance: Any,
        method: Method,
        vararg args: Any?,
    ): Any? = suspendCancellableCoroutine { cont ->
        try {
            val allArgs = arrayOfNulls<Any?>(args.size + 1)
            for (i in args.indices) allArgs[i] = args[i]
            allArgs[args.size] = cont
            val res = method.invoke(instance, *allArgs)
            if (res !== COROUTINE_SUSPENDED && cont.isActive) {
                cont.resume(res)
            }
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            if (cont.isActive) cont.resumeWithException(cause)
        }
    }

    // 1. TVBox / 影视订阅源
    suspend fun addTvBoxSubscription(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.tvbox.TvBoxStore")
            ?: error("宿主未暴露 TvBoxStore")
        val method = findMethod(clz, "addSubscription", 2, isSuspend = true)
            ?: error("未找到 TvBoxStore.addSubscription")
        val ok = invokeSuspend(inst, method, context, url) as? Boolean ?: false
        if (!ok) {
            val err = runCatching { clz.getMethod("getError").invoke(inst)?.toString() }.getOrNull()
            error(err?.takeIf { it.isNotBlank() } ?: "TvBoxStore.addSubscription 返回 false")
        }
        "已加入影视订阅（TvBoxStore）"
    }

    // 2. 直播源（ProviderHub.upsertCustomLive + LiveRepository 刷新）
    suspend fun addLiveSource(context: Context, name: String, url: String, ua: String = ""): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.providers.ProviderHub")
            ?: error("宿主未暴露 ProviderHub")
        val m4 = findMethod(clz, "upsertCustomLive", 4, isSuspend = false)
        if (m4 != null) {
            m4.invoke(inst, context, name, url, ua)
        } else {
            val mSave = findMethod(clz, "saveLiveUrl", 2, isSuspend = false)
                ?: error("未找到 ProviderHub 直播源写入方法")
            mSave.invoke(inst, context, url)
        }
        // 同步触发一次 LiveRepository 缓存清理/加载（非阻塞失败）
        runCatching {
            val (lClz, lInst) = hostInstance("com.aiotvlauncher.data.providers.LiveRepository") ?: return@runCatching
            val loadM = lClz.methods.firstOrNull {
                it.name == "load" && it.parameterTypes.isNotEmpty() &&
                    Continuation::class.java.isAssignableFrom(it.parameterTypes.last())
            }
            if (loadM != null && loadM.parameterTypes.size == 1) {
                invokeSuspend(lInst, loadM)
            }
        }
        "已写入直播源：$name"
    }

    // 3. WeBox 脚本目录与扫描激活
    fun weboxDir(context: Context): File {
        val fromHost = runCatching {
            val (clz, inst) = hostInstance("com.aiotvlauncher.data.webox.WeboxStore") ?: return@runCatching null
            clz.getMethod("init", Context::class.java).invoke(inst, context)
            clz.getMethod("dir").invoke(inst) as? File
        }.getOrNull()
        if (fromHost != null) return fromHost.apply { mkdirs() }
        val ext = File(Environment.getExternalStorageDirectory(), "aiotvlauncher/webox")
        return if (runCatching { ext.mkdirs(); ext.canWrite() }.getOrDefault(false)) ext
        else File(context.filesDir, "webox").apply { mkdirs() }
    }

    fun scanAndEnableWebox(context: Context, targetFileName: String? = null): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.webox.WeboxStore")
            ?: error("宿主未暴露 WeboxStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val scripts = clz.getMethod("scan").invoke(inst) as? List<*> ?: emptyList<Any>()
        val setEnabled = clz.methods.firstOrNull { it.name == "setEnabled" && it.parameterTypes.size == 2 }
        var enabledCount = 0
        if (setEnabled != null) {
            for (s in scripts) {
                if (s == null) continue
                val matched = targetFileName == null || s.toString().contains(targetFileName, ignoreCase = true)
                if (matched) {
                    runCatching {
                        setEnabled.invoke(inst, s, true)
                        enabledCount++
                    }
                }
            }
        }
        "WeBox 已扫描 ${scripts.size} 个脚本（激活 $enabledCount 个）"
    }

    // 4. CloudStream / Aniyomi / Mihon / Kazumi 扩展仓库与单包
    suspend fun saveExtensionRepo(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.ext.ExtensionStore")
            ?: error("宿主未暴露 ExtensionStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val saveM = findMethod(clz, "saveRepo", 2, isSuspend = false)
            ?: error("未找到 ExtensionStore.saveRepo")
        saveM.invoke(inst, context, url)
        runCatching {
            val refreshM = findMethod(clz, "refresh", 1, isSuspend = true)
            if (refreshM != null) invokeSuspend(inst, refreshM, context)
        }
        "已写入扩展仓库：$url"
    }

    suspend fun installExtensionApk(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.ext.ExtensionStore")
            ?: error("宿主未暴露 ExtensionStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val instM = findMethod(clz, "installApk", 2, isSuspend = true)
            ?: error("未找到 ExtensionStore.installApk")
        invokeSuspend(inst, instM, context, url)
        runCatching {
            val (hClz, hInst) = hostInstance("com.aiotvlauncher.data.ext.ExtensionHub") ?: return@runCatching
            val loadAll = findMethod(hClz, "loadAll", 1, isSuspend = true)
            if (loadAll != null) invokeSuspend(hInst, loadAll, context)
        }
        "已安装扩展包并触发 ExtensionHub.loadAll"
    }

    // 5. Zangetsu（斩月）规则源
    suspend fun installZangetsu(
        context: Context,
        id: String,
        name: String,
        url: String,
        code: String?,
    ): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.zangetsu.ZangetsuStore")
            ?: error("宿主未暴露 ZangetsuStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val installM = findMethod(clz, "install", 5, isSuspend = true)
            ?: error("未找到 ZangetsuStore.install")
        val safeUrl = if (url.startsWith("http")) url else "https://local.zangetsu/$id.js"
        invokeSuspend(inst, installM, context, id, name, safeUrl, code)
        runCatching {
            val loadAll = findMethod(clz, "loadAll", 1, isSuspend = true)
            if (loadAll != null) invokeSuspend(inst, loadAll, context)
        }
        "已安装 Zangetsu 规则：$name"
    }

    // 6. 短剧源（苹果CMS / 自定义 JSON / Quange JS / Cookie 凭证）
    fun addDramaMacCms(context: Context, name: String, apiUrl: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.drama.DramaHub")
            ?: error("宿主未暴露 DramaHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val cfgClz = Class.forName("com.aiotvlauncher.data.drama.DramaConfig")
        val kindClz = Class.forName("com.aiotvlauncher.data.drama.DramaSourceKind")
        val maccmsEnum = kindClz.enumConstants?.firstOrNull { it.toString() == "MACCMS" }
            ?: kindClz.enumConstants?.firstOrNull()
            ?: error("无法获取 DramaSourceKind")
        // 尝试用 DramaConfig.fromJson 构造，兼容任意默认参数变化
        val companionField = cfgClz.getField("Companion").get(null)
        val fromJson = companionField?.javaClass?.methods?.firstOrNull {
            it.name == "fromJson" && it.parameterTypes.size == 1 && it.parameterTypes[0] == JSONObject::class.java
        }
        val cfg = if (fromJson != null) {
            val obj = JSONObject().apply {
                put("baseUrl", apiUrl)
                put("apiUrl", apiUrl)
                put("url", apiUrl)
            }
            fromJson.invoke(companionField, obj)
        } else {
            // 兜底查找带 String 参数的构造函数
            val ctor = cfgClz.constructors.firstOrNull { it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == String::class.java }
                ?: error("无法构造 DramaConfig")
            val params = ctor.parameterTypes.mapIndexed { idx, t ->
                when {
                    idx == 0 -> apiUrl
                    t == String::class.java -> ""
                    t == Boolean::class.javaPrimitiveType -> false
                    t == Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }.toTypedArray()
            ctor.newInstance(*params)
        } ?: error("DramaConfig 构造结果为空")

        val addM = clz.methods.firstOrNull { it.name == "addCustom" && it.parameterTypes.size == 4 }
            ?: error("未找到 DramaHub.addCustom")
        addM.invoke(inst, context, name, cfg, maccmsEnum)
        "已添加短剧采集站：$name"
    }

    fun reloadDramaQuange(context: Context, jsFile: File): Result<String> = runCatching {
        val dir = File(context.filesDir, "quange_drama").apply { mkdirs() }
        jsFile.copyTo(File(dir, jsFile.name), overwrite = true)
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.drama.DramaHub")
            ?: error("宿主未暴露 DramaHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        clz.getMethod("reloadQuangeSources", Context::class.java).invoke(inst, context)
        "已写入短剧 JS 并刷新 DramaHub"
    }

    fun importDramaCredential(context: Context, raw: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.drama.DramaHub")
            ?: error("宿主未暴露 DramaHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val ok = clz.getMethod("importCredential", String::class.java).invoke(inst, raw) as? Boolean ?: false
        if (!ok) error("短剧凭证格式无效")
        "已导入短剧凭证"
    }

    // 7. 音乐源（洛雪 JS / 线上 API / 本地音频）
    fun addMusicSource(context: Context, name: String, url: String, localJsContent: String? = null): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.music.MusicSourceStore")
            ?: error("宿主未暴露 MusicSourceStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val addM = findMethod(clz, "add", 3, isSuspend = false)
            ?: error("未找到 MusicSourceStore.add")
        val key = addM.invoke(inst, name, url, "netease") as? String
            ?: error("MusicSourceStore.add 返回 null")
        if (!localJsContent.isNullOrBlank()) {
            val lxDir = File(context.filesDir, "lx_scripts").apply { mkdirs() }
            File(lxDir, "$key.js").writeText(localJsContent, Charsets.UTF_8)
        }
        runCatching {
            val setActive = findMethod(clz, "setActive", 1, isSuspend = false)
            setActive?.invoke(inst, key)
        }
        "已添加音乐源：$name（$key）"
    }

    fun importLocalAudio(context: Context, file: File, originalName: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.music.MusicLibrary")
            ?: error("宿主未暴露 MusicLibrary")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val m = clz.methods.firstOrNull { it.name == "importLocalAudio" && it.parameterTypes.size == 3 }
            ?: error("未找到 MusicLibrary.importLocalAudio")
        m.invoke(inst, context, file, originalName)
        "已导入本地音频：$originalName"
    }

    // 8. 小说 / 漫画书源（Legado、LNReader、本地 TXT / CBZ）
    fun importLegadoSources(context: Context, jsonText: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.reader.ReaderHub")
            ?: error("宿主未暴露 ReaderHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val res = clz.getMethod("importLegado", Context::class.java, String::class.java)
            .invoke(inst, context, jsonText)
        runCatching {
            val reload = clz.methods.firstOrNull { it.name == "reloadSource" && it.parameterTypes.isEmpty() }
            reload?.invoke(inst)
        }
        "已导入 Legado 书源（${res ?: "完成"}）"
    }

    fun saveLnReaderRepo(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.reader.ln.LnRepo")
            ?: error("宿主未暴露 LnRepo")
        clz.getMethod("saveRepo", Context::class.java, String::class.java).invoke(inst, context, url)
        "已保存 LNReader 仓库：$url"
    }

    fun importLocalBook(context: Context, displayName: String, file: File): Result<String> = runCatching {
        val destDir = File(context.filesDir, "boxmanager_books").apply { mkdirs() }
        val dest = File(destDir, file.name)
        if (file.absolutePath != dest.absolutePath) file.copyTo(dest, overwrite = true)
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.reader.ReaderHub")
            ?: error("宿主未暴露 ReaderHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        clz.getMethod("importTxtBook", Context::class.java, String::class.java, String::class.java)
            .invoke(inst, context, displayName, dest.absolutePath)
        "已导入本地书籍到书架：$displayName"
    }

    fun importLocalComic(
        context: Context,
        displayName: String,
        dirPath: String,
        coverPath: String?,
        chapterCount: Int,
    ): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.reader.ReaderHub")
            ?: error("宿主未暴露 ReaderHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val m = clz.methods.firstOrNull { it.name == "importLocalComic" && it.parameterTypes.size == 5 }
            ?: error("未找到 ReaderHub.importLocalComic")
        m.invoke(inst, context, displayName, dirPath, coverPath, chapterCount)
        "已导入本地漫画：$displayName（$chapterCount 页）"
    }

    // 9. AioTVLauncher 功能扩展插件与仓库
    suspend fun installFeaturePluginFromUrl(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.plugin.FeaturePluginManager")
            ?: error("宿主未暴露 FeaturePluginManager")
        val m = findMethod(clz, "installFromUrl", 2, isSuspend = true)
            ?: error("未找到 FeaturePluginManager.installFromUrl")
        invokeSuspend(inst, m, context, url)
        "已安装 AioTV 功能插件"
    }

    fun installLocalFeaturePlugin(context: Context, apkFile: File): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.plugin.FeaturePluginManager")
            ?: error("宿主未暴露 FeaturePluginManager")
        val targetDir = runCatching {
            clz.getMethod("internalPluginDir", Context::class.java).invoke(inst, context) as? File
        }.getOrNull() ?: File(context.filesDir, "feature_plugins")
        targetDir.mkdirs()
        val dest = File(targetDir, apkFile.name)
        apkFile.copyTo(dest, overwrite = true)
        val scanM = clz.getMethod("scanExternalPlugins", Context::class.java)
        val list = scanM.invoke(inst, context) as? List<*>
        "已安装功能插件 ${apkFile.name}（当前外部插件 ${list?.size ?: 1} 个）"
    }

    fun setFeaturePluginRegistry(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.plugin.FeaturePluginManager")
            ?: error("宿主未暴露 FeaturePluginManager")
        clz.getMethod("setRegistryUrl", Context::class.java, String::class.java).invoke(inst, context, url)
        "已切换插件仓库：$url"
    }
}
