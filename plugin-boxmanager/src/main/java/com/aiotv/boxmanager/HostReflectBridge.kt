package com.aiotv.boxmanager

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.launch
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
        // 使用稳定文件名 token，避免重复导入同一本地文件时生成不同 URL 导致重复订阅
        val token = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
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

    // 1. TVBox / 影视订阅源（支持重复导入时先移旧再覆盖刷新，避免重复条目）
    suspend fun addTvBoxSubscription(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.tvbox.TvBoxStore")
            ?: error("宿主未暴露 TvBoxStore")
        val targetFileName = url.substringAfterLast('/').substringBefore('?')
        var replaced = false
        runCatching {
            val subs = clz.getMethod("getSubs").invoke(inst) as? List<*> ?: emptyList<Any>()
            val removeM = findMethod(clz, "removeSubscription", 2, isSuspend = false)
            for (sub in subs) {
                if (sub == null) continue
                val subUrl = runCatching { sub.javaClass.getMethod("getUrl").invoke(sub)?.toString() }.getOrNull().orEmpty()
                val sameUrl = subUrl == url
                val sameLocalFile = url.contains("/local-source/") && subUrl.contains("/local-source/") &&
                    subUrl.substringAfterLast('/') == targetFileName
                if ((sameUrl || sameLocalFile) && removeM != null) {
                    removeM.invoke(inst, context, subUrl)
                    replaced = true
                }
            }
        }
        val method = findMethod(clz, "addSubscription", 2, isSuspend = true)
            ?: error("未找到 TvBoxStore.addSubscription")
        val ok = invokeSuspend(inst, method, context, url) as? Boolean ?: false
        if (!ok) {
            val err = runCatching { clz.getMethod("getError").invoke(inst)?.toString() }.getOrNull()
            error(err?.takeIf { it.isNotBlank() } ?: "TvBoxStore.addSubscription 返回 false")
        }
        if (replaced) "已覆盖更新影视订阅（TvBoxStore，无重复）" else "已加入影视订阅（TvBoxStore）"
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

    // 通用多仓前向兼容调用：优先 addCustomRepo(context, url)，旧版空壳自动回退 fallbackMethod
    private suspend fun invokeRepoAdd(
        clz: Class<*>,
        inst: Any,
        context: Context,
        url: String,
        fallbackMethod: String,
    ): Boolean {
        val multiSync = findMethod(clz, "addCustomRepo", 2, isSuspend = false)
        if (multiSync != null) {
            multiSync.invoke(inst, context, url)
            return true
        }
        val multiSuspend = findMethod(clz, "addCustomRepo", 2, isSuspend = true)
        if (multiSuspend != null) {
            invokeSuspend(inst, multiSuspend, context, url)
            return true
        }
        val fbSync = findMethod(clz, fallbackMethod, 2, isSuspend = false)
        if (fbSync != null) {
            fbSync.invoke(inst, context, url)
            return false
        }
        val fbSuspend = findMethod(clz, fallbackMethod, 2, isSuspend = true)
            ?: error("未找到 ${clz.simpleName}.addCustomRepo 或 $fallbackMethod")
        invokeSuspend(inst, fbSuspend, context, url)
        return false
    }

    // 4. CloudStream / Aniyomi / Mihon / Kazumi / Zangetsu 扩展仓库与单包（优先多仓 addCustomRepo）
    suspend fun saveExtensionRepo(
        context: Context,
        url: String,
        triggerRefresh: Boolean = false,
    ): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.ext.ExtensionStore")
            ?: error("宿主未暴露 ExtensionStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        val usedMulti = invokeRepoAdd(clz, inst, context, url, "saveRepo")
        if (triggerRefresh) {
            runCatching {
                val refreshM = findMethod(clz, "refresh", 1, isSuspend = true)
                if (refreshM != null) invokeSuspend(inst, refreshM, context)
            }
        }
        if (usedMulti) "已追加至片源扩展多仓：$url" else "已写入片源扩展仓库：$url"
    }

    /** 批量导入扩展多仓后在后台异步刷新一次索引，避免逐条同步刷新导致界面长时间卡在「正在导入」。 */
    fun refreshExtensionReposAsync(context: Context) {
        val app = context.applicationContext
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                val (clz, inst) = hostInstance("com.aiotvlauncher.data.ext.ExtensionStore") ?: return@runCatching
                val refreshM = findMethod(clz, "refresh", 1, isSuspend = true)
                if (refreshM != null) invokeSuspend(inst, refreshM, app)
            }
        }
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

    // 6. 短剧源（苹果CMS / 自定义 JSON / Quange JS / Cookie 凭证，自动去重）
    fun addDramaMacCms(context: Context, name: String, apiUrl: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.drama.DramaHub")
            ?: error("宿主未暴露 DramaHub")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }
        // 去重检查：避免重复导入同一苹果CMS短剧站
        val alreadyExists = runCatching {
            val list = clz.getMethod("getSources").invoke(inst) as? List<*> ?: emptyList<Any>()
            list.any { entry ->
                entry != null && (entry.toString().contains(apiUrl, ignoreCase = true) ||
                    runCatching { entry.javaClass.getMethod("getName").invoke(entry)?.toString().equals(name, true) }.getOrDefault(false))
            }
        }.getOrDefault(false)
        if (alreadyExists) return@runCatching "已存在短剧采集站：$name（已跳过重复）"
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

    // 7. 音乐源（洛雪 JS / 线上 API / 本地音频，支持同名原地覆盖去重）
    fun addMusicSource(context: Context, name: String, url: String, localJsContent: String? = null): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.music.MusicSourceStore")
            ?: error("宿主未暴露 MusicSourceStore")
        runCatching { clz.getMethod("init", Context::class.java).invoke(inst, context) }

        // 先检查 defs 中是否已存在同名或同 URL 的音乐源，存在则原地覆盖脚本而不新增重复条目
        val existingKey = runCatching {
            val defs = clz.getMethod("getDefs").invoke(inst) as? List<*> ?: emptyList<Any>()
            defs.firstNotNullOfOrNull { def ->
                if (def == null) return@firstNotNullOfOrNull null
                val dName = runCatching { def.javaClass.getMethod("getName").invoke(def)?.toString() }.getOrNull().orEmpty()
                val dUrl = runCatching { def.javaClass.getMethod("getUrl").invoke(def)?.toString() }.getOrNull().orEmpty()
                if (dName.equals(name.trim(), ignoreCase = true) || dUrl.equals(url.trim(), ignoreCase = true)) {
                    runCatching { def.javaClass.getMethod("getKey").invoke(def)?.toString() }.getOrNull()
                } else null
            }
        }.getOrNull()

        if (!existingKey.isNullOrBlank()) {
            if (!localJsContent.isNullOrBlank()) {
                val lxDir = File(context.filesDir, "lx_scripts").apply { mkdirs() }
                File(lxDir, "$existingKey.js").writeText(localJsContent, Charsets.UTF_8)
            }
            return@runCatching "已覆盖更新音乐源：$name（$existingKey，无重复）"
        }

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

    suspend fun saveLnReaderRepo(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.reader.ln.LnRepo")
            ?: error("宿主未暴露 LnRepo")
        val usedMulti = invokeRepoAdd(clz, inst, context, url, "saveRepo")
        if (usedMulti) "已追加至 LNReader 多仓列表：$url" else "已保存 LNReader 仓库：$url"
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

    suspend fun setFeaturePluginRegistry(context: Context, url: String): Result<String> = runCatching {
        val (clz, inst) = hostInstance("com.aiotvlauncher.data.plugin.FeaturePluginManager")
            ?: error("宿主未暴露 FeaturePluginManager")
        val usedMulti = invokeRepoAdd(clz, inst, context, url, "setRegistryUrl")
        if (usedMulti) "已追加至插件多仓列表：$url" else "已切换插件仓库：$url"
    }
}
