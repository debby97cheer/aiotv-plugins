package com.aiotvlauncher.feature.ltx

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ProviderPlayback
import com.aiotvlauncher.data.providers.ProviderSearch
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.data.tvbox.CmsSearch
import com.aiotvlauncher.data.tvbox.TvBoxStore
import com.aiotvlauncher.feature.player.PlaybackHub
import com.aiotvlauncher.ui.components.FocusableTile
import com.aiotvlauncher.ui.components.TextInputPanel
import com.aiotvlauncher.ui.shell.NavSignals
import com.aiotvlauncher.ui.theme.Metrics
import com.aiotvlauncher.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.roundToInt

private enum class LtxViewMode { NATIVE, WEBVIEW }

private const val PAGE_LIMIT = 36

/** 详情弹窗中展示的统一搜索命中项（扩展源 / WeBox 脚本源 / 采集站）。 */
private sealed class LtxPlayHit {
    abstract val dedupKey: String
    abstract val title: String
    abstract val sourceLabel: String
    abstract val sourceKind: String
    abstract val poster: String?
    abstract val subtitle: String?
    /** 除标题外的辅助匹配文本（条目 id / URL / 副标题），用于部分只显示译名但链接含番号的站点。 */
    abstract val matchHint: String

    data class FromProvider(val hit: ProviderSearch.Hit) : LtxPlayHit() {
        override val dedupKey: String get() = "p:${hit.providerKey}:${hit.entry.id}"
        override val title: String get() = hit.entry.title
        override val sourceLabel: String get() = hit.providerLabel
        override val sourceKind: String get() = hit.sourceKind
        override val poster: String? get() = hit.entry.poster ?: hit.entry.backdrop
        override val subtitle: String? get() = hit.entry.subtitle
        override val matchHint: String get() = "${hit.entry.id} ${hit.entry.subtitle.orEmpty()}"
    }

    data class FromCms(val hit: CmsSearch.Hit) : LtxPlayHit() {
        override val dedupKey: String get() = "c:${hit.siteName}:${hit.item.id}"
        override val title: String get() = hit.item.name
        override val sourceLabel: String get() = hit.siteName
        override val sourceKind: String get() = "采集"
        override val poster: String? get() = hit.item.pic
        override val subtitle: String? get() = hit.item.remarks ?: hit.item.year
        override val matchHint: String get() = hit.item.remarks.orEmpty()
    }
}

/**
 * NSFW 资源库（`https://ltxlib.dpdns.org/`）原生 TV 遥控器界面 + 扩展源实时搜片一键直连播放。
 *
 * - 受「设置 → 界面模式 → NSFW 开关」控制，默认关闭不显示；
 * - 首次/会话过期时展示真实 WebView 供用户正常完成人机验证（绝不绕过 Turnstile）；
 * - 验证通过后自动切入纯原生 Compose 界面：左侧女优列表 + 顶部排序/搜索 + 右侧 4 列高清海报网格；
 * - 点击海报封面打开详情弹窗，自动以番号并发搜索内置扩展源（WeBox 脚本源 / CloudStream / 采集站等），
 *   弹窗内实时列出结果，点选任意一条直接解析并拉起主播放器播放（也支持一键跳入全局搜索页）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LtxScreen(
    modifier: Modifier = Modifier,
    onGlobalSearch: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val reqSeq = remember { AtomicInteger(0) }

    var viewMode by remember { mutableStateOf(LtxViewMode.NATIVE) }
    var cursorMode by remember { mutableStateOf(false) }
    var searchInputOpen by remember { mutableStateOf(false) }
    var actorFilterInputOpen by remember { mutableStateOf(false) }
    var selectedItem by remember { mutableStateOf<LtxItem?>(null) }

    // WebView 状态（仅用于正常完成人机验证与维持加密会话 Cookie）
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webPageReady by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var pageTitle by remember { mutableStateOf("资源库") }
    var needVerifyHint by remember { mutableStateOf(false) }
    var boxW by remember { mutableIntStateOf(1280) }
    var boxH by remember { mutableIntStateOf(600) }
    var cursorX by remember { mutableFloatStateOf(480f) }
    var cursorY by remember { mutableFloatStateOf(260f) }
    val cursorFocus = remember { FocusRequester() }

    // 原生目录状态：优先从内存/磁盘离线缓存 0ms 秒开回放，免去每次进页都重新等待加载
    val initialCache = remember { LtxCatalogCache.load(context, LtxSortMode.LATEST_ADDED, null, 0) }
    var loadingCatalog by remember { mutableStateOf(initialCache == null) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf(initialCache?.page?.snapshot.orEmpty()) }
    var allActors by remember { mutableStateOf(initialCache?.page?.actors.orEmpty()) }
    var actorSearchKeyword by remember { mutableStateOf("") }
    var selectedActor by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(LtxSortMode.LATEST_ADDED) }
    var pageOffset by remember { mutableIntStateOf(initialCache?.page?.offset ?: 0) }
    var totalItems by remember { mutableIntStateOf(initialCache?.page?.total ?: 0) }
    var catalogItems by remember { mutableStateOf(initialCache?.page?.items.orEmpty()) }
    var activeReqId by remember { mutableIntStateOf(0) }
    var lastLoadedAtMs by remember { mutableLongStateOf(initialCache?.savedAtMs ?: 0L) }
    var activeReqKey by remember { mutableStateOf(Triple(LtxSortMode.LATEST_ADDED, null as String?, 0)) }
    var activeReqQuery by remember { mutableStateOf("") }

    val gridState = rememberLazyGridState()

    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("ltx_code", text))
        Toast.makeText(context, "已复制「$text」", Toast.LENGTH_SHORT).show()
    }

    fun openExternalBrowser() {
        val target = webViewRef?.url?.takeIf { it.startsWith("http", ignoreCase = true) } ?: LTX_HOME_URL
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(context, "未检测到外部浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    fun requestCatalog(
        initial: Boolean = false,
        actor: String? = selectedActor,
        q: String = searchQuery,
        sort: LtxSortMode = sortMode,
        offset: Int = pageOffset,
        forceNetwork: Boolean = false,
    ) {
        val cleanQ = q.trim()
        // 离线优先：非搜索且非手动点击「刷新」时，只要命中本地缓存即直接秒开展示（不再因 15 分钟过期强行连网），
        // 方便关闭代理后离线浏览，需要实时更新时开代理点右上角「刷新」即可。
        if (cleanQ.isEmpty() && !forceNetwork) {
            val cached = LtxCatalogCache.load(context, sort, actor, offset)
            if (cached != null) {
                catalogItems = cached.page.items
                if (cached.page.actors.isNotEmpty()) allActors = cached.page.actors
                if (cached.page.snapshot.isNotBlank()) snapshot = cached.page.snapshot
                totalItems = cached.page.total
                pageOffset = cached.page.offset
                lastLoadedAtMs = cached.savedAtMs
                catalogError = null
                loadingCatalog = false
                return
            }
        }
        val wv = webViewRef ?: return
        val id = reqSeq.incrementAndGet()
        activeReqId = id
        activeReqKey = Triple(sort, actor, offset)
        activeReqQuery = cleanQ
        loadingCatalog = true
        catalogError = null

        val payload = JSONObject().apply {
            if (snapshot.isNotBlank()) put("snapshot", snapshot)
            put("q", cleanQ)
            put("actor", if (actor.isNullOrBlank()) JSONObject.NULL else actor)
            put("status", "all")
            put("genres", org.json.JSONArray())
            put("offset", offset.coerceAtLeast(0))
            put("limit", PAGE_LIMIT)
            put("metadata", allActors.isEmpty())
            put("sort", JSONObject().put("field", sort.field).put("dir", "desc"))
            if (sort.trendWindow != null) put("trendWindow", sort.trendWindow)
        }.toString()

        val escaped = JSONObject.quote(payload)
        wv.evaluateJavascript(
            "if(window.__nextTvLtx){window.__nextTvLtx.query($id, ${if (initial) "true" else "false"}, $escaped);}",
            null,
        )
    }

    val toolbarFocus = remember { FocusRequester() }
    DisposableEffect(toolbarFocus) {
        NavSignals.registerContentFocus(toolbarFocus)
        onDispose { NavSignals.unregisterContentFocus(toolbarFocus) }
    }
    LaunchedEffect(viewMode) {
        if (viewMode == LtxViewMode.WEBVIEW) {
            delay(80)
            runCatching { toolbarFocus.requestFocus() }
        }
    }

    LaunchedEffect(cursorMode) {
        if (cursorMode) {
            cursorX = (boxW * 0.5f).coerceAtLeast(80f)
            cursorY = (boxH * 0.45f).coerceAtLeast(80f)
            delay(60)
            runCatching { cursorFocus.requestFocus() }
        }
    }

    LaunchedEffect(pageOffset, selectedActor, searchQuery, sortMode) {
        if (catalogItems.isNotEmpty()) {
            runCatching { gridState.scrollToItem(0) }
        }
    }

    BackHandler(
        enabled = selectedItem != null ||
            searchInputOpen ||
            actorFilterInputOpen ||
            cursorMode ||
            (viewMode == LtxViewMode.WEBVIEW && (webViewRef?.canGoBack() == true || !needVerifyHint)) ||
            (viewMode == LtxViewMode.NATIVE && (selectedActor != null || searchQuery.isNotBlank())),
    ) {
        when {
            selectedItem != null -> selectedItem = null
            searchInputOpen -> searchInputOpen = false
            actorFilterInputOpen -> actorFilterInputOpen = false
            cursorMode -> cursorMode = false
            viewMode == LtxViewMode.WEBVIEW && webViewRef?.canGoBack() == true -> webViewRef?.goBack()
            viewMode == LtxViewMode.WEBVIEW && !needVerifyHint -> viewMode = LtxViewMode.NATIVE
            viewMode == LtxViewMode.NATIVE && searchQuery.isNotBlank() -> {
                searchQuery = ""
                pageOffset = 0
                requestCatalog(initial = false, q = "", offset = 0)
            }
            viewMode == LtxViewMode.NATIVE && selectedActor != null -> {
                selectedActor = null
                pageOffset = 0
                requestCatalog(initial = false, actor = null, offset = 0)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
                webViewRef = null
            }
        }
    }

    val filteredActors = remember(allActors, actorSearchKeyword) {
        val kw = actorSearchKeyword.trim()
        val list = if (kw.isBlank()) allActors else allActors.filter { it.name.contains(kw, ignoreCase = true) }
        list.take(180)
    }

    val cookieHeader = remember(webPageReady, viewMode) {
        runCatching { CookieManager.getInstance().getCookie(LTX_ORIGIN).orEmpty() }.getOrDefault("")
    }

    val compact = Metrics.compact()
    Column(
        modifier
            .fillMaxSize()
            .background(Palette.Ink)
            .padding(horizontal = Metrics.pagePad(), vertical = 8.dp),
    ) {
        // 顶部紧凑工具栏（竖屏支持横滑，避免按钮裁切）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .let { if (compact) it.horizontalScroll(rememberScrollState()) else it },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                if (viewMode == LtxViewMode.WEBVIEW) "资源库 · 网页验证" else "资源库",
                color = Palette.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            if (viewMode == LtxViewMode.NATIVE && totalItems > 0) {
                Text("$totalItems 部", color = Palette.TextMuted, fontSize = 11.5.sp)
            } else if (viewMode == LtxViewMode.WEBVIEW && loadProgress in 1..99) {
                Text("$loadProgress%", color = Palette.Accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.width(4.dp))

            if (viewMode == LtxViewMode.NATIVE) {
                LtxSortMode.entries.forEachIndexed { idx, sm ->
                    ActionPill(
                        label = sm.label,
                        strong = sortMode == sm,
                        modifier = if (idx == 0) Modifier.focusRequester(toolbarFocus) else Modifier,
                    ) {
                        if (sortMode != sm) {
                            sortMode = sm
                            pageOffset = 0
                            requestCatalog(initial = false, sort = sm, offset = 0)
                        }
                    }
                }
                ActionPill(
                    if (searchQuery.isBlank()) "站内搜索" else "搜索：${searchQuery.take(6)}",
                    strong = searchQuery.isNotBlank(),
                ) { searchInputOpen = true }
                if (!compact) Spacer(Modifier.weight(1f))
                ActionPill("刷新", strong = false) {
                    requestCatalog(initial = allActors.isEmpty(), offset = pageOffset, forceNetwork = true)
                }
                ActionPill("原站网页", strong = false) { viewMode = LtxViewMode.WEBVIEW }
            } else {
                ActionPill("← 后退", strong = false, modifier = Modifier.focusRequester(toolbarFocus)) { webViewRef?.goBack() }
                ActionPill("刷新", strong = false) { webViewRef?.reload() }
                ActionPill(if (cursorMode) "遥控光标 开" else "遥控光标", strong = cursorMode) {
                    cursorMode = !cursorMode
                }
                ActionPill("原生遥控界面", strong = true) {
                    viewMode = LtxViewMode.NATIVE
                    cursorMode = false
                    requestCatalog(initial = allActors.isEmpty(), offset = 0)
                }
                if (!compact) Spacer(Modifier.weight(1f))
                ActionPill("浏览器打开", strong = false) { openExternalBrowser() }
            }
        }

        Spacer(Modifier.height(6.dp))

        // 主体区域：WebView 常驻维持验证 Cookie 与加密会话
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(12.dp))
                .onSizeChanged {
                    boxW = it.width.coerceAtLeast(1)
                    boxH = it.height.coerceAtLeast(1)
                },
        ) {
            val showWeb = viewMode == LtxViewMode.WEBVIEW
            val webViewBlocked = remember { com.aiotvlauncher.data.js.WebViewGuard.blockReason(context) }
            if (webViewBlocked != null) {
                if (showWeb) {
                    Box(Modifier.fillMaxSize().background(Palette.Ink), contentAlignment = Alignment.Center) {
                        Text(
                            "$webViewBlocked\n请稍候重试或在系统设置中更新 Android System WebView。",
                            color = Palette.TextSecondary,
                            fontSize = 14.sp,
                        )
                    }
                }
            } else {
            AndroidView(
                modifier = (if (showWeb) Modifier.fillMaxSize() else Modifier.size(1.dp).alpha(0f))
                    .focusProperties { canFocus = showWeb },
                update = { wv ->
                    wv.isFocusable = showWeb
                    wv.isFocusableInTouchMode = showWeb
                    wv.descendantFocusability = if (showWeb) {
                        ViewGroup.FOCUS_AFTER_DESCENDANTS
                    } else {
                        ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    }
                },
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setBackgroundColor(0xFF0F1013.toInt())
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            builtInZoomControls = false
                            displayZoomControls = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            // 仅剔除 "; wv)" 嵌套标记并保留真实 Chromium 版本号，避免与 Sec-CH-UA 冲突的同时提升 Turnstile 自动通过率
                            val rawUa = userAgentString.orEmpty()
                            if (rawUa.contains("; wv)")) {
                                userAgentString = rawUa.replace("; wv)", ")")
                            }
                        }
                        runCatching {
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            cm.setAcceptThirdPartyCookies(this, true)
                        }
                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun onVerified() {
                                    runCatching { CookieManager.getInstance().flush() }
                                    mainHandler.post {
                                        needVerifyHint = false
                                        cursorMode = false
                                        viewMode = LtxViewMode.NATIVE
                                        requestCatalog(initial = true, offset = 0)
                                    }
                                }

                                @JavascriptInterface
                                fun onNeedVerify(reqId: Int, reason: String) {
                                    mainHandler.post {
                                        if (reqId != activeReqId) return@post
                                        loadingCatalog = false
                                        needVerifyHint = true
                                        if (viewMode == LtxViewMode.NATIVE) {
                                            viewMode = LtxViewMode.WEBVIEW
                                        }
                                    }
                                }

                                @JavascriptInterface
                                fun onPageData(reqId: Int, json: String) {
                                    val parsed = parseLtxPageJson(json)
                                    runCatching { CookieManager.getInstance().flush() }
                                    mainHandler.post {
                                        if (reqId != activeReqId) return@post
                                        loadingCatalog = false
                                        if (parsed == null) {
                                            catalogError = "数据解析失败，请重试"
                                            return@post
                                        }
                                        needVerifyHint = false
                                        if (parsed.snapshot.isNotBlank()) snapshot = parsed.snapshot
                                        if (parsed.actors.isNotEmpty()) allActors = parsed.actors
                                        catalogItems = parsed.items
                                        totalItems = parsed.total
                                        pageOffset = parsed.offset
                                        lastLoadedAtMs = System.currentTimeMillis()
                                        if (activeReqQuery.isEmpty()) {
                                            val (s, a, off) = activeReqKey
                                            LtxCatalogCache.save(context, s, a, off, json, parsed)
                                        }
                                    }
                                }

                                @JavascriptInterface
                                fun onError(reqId: Int, msg: String) {
                                    mainHandler.post {
                                        if (reqId != activeReqId) return@post
                                        loadingCatalog = false
                                        val clean = msg.ifBlank { "请求失败" }
                                        catalogError = clean
                                        Toast.makeText(context, "资源库查询失败：$clean", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            "NextTvLtx",
                        )
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                            }

                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                if (!title.isNullOrBlank()) {
                                    pageTitle = title
                                    if (title.contains("Attention Required", ignoreCase = true) ||
                                        title.contains("blocked", ignoreCase = true)
                                    ) {
                                        needVerifyHint = true
                                        loadingCatalog = false
                                        if (viewMode == LtxViewMode.NATIVE) {
                                            viewMode = LtxViewMode.WEBVIEW
                                        }
                                    }
                                }
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onReceivedError(
                                view: WebView?,
                                errorCode: Int,
                                description: String?,
                                failingUrl: String?,
                            ) {
                                super.onReceivedError(view, errorCode, description, failingUrl)
                                if (failingUrl?.startsWith(LTX_ORIGIN, ignoreCase = true) == true) {
                                    loadingCatalog = false
                                    catalogError = "代理网络无法连接资源库（${description ?: "ERR $errorCode"}），请检查代理节点是否可用"
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                webPageReady = true
                                val titleNow = view?.title.orEmpty()
                                val blocked = titleNow.contains("Attention Required", ignoreCase = true) ||
                                    titleNow.contains("blocked", ignoreCase = true)
                                if (blocked) {
                                    needVerifyHint = true
                                    loadingCatalog = false
                                    viewMode = LtxViewMode.WEBVIEW
                                    return
                                }
                                if (url.isNullOrBlank() || !url.startsWith("https://", ignoreCase = true)) {
                                    loadingCatalog = false
                                    catalogError = "资源库未建立有效 HTTPS 安全连接（当前页：${url ?: "空"}），请检查代理节点或点击「打开原站网页」查看"
                                    return
                                }
                                view?.evaluateJavascript("(function(){return !!(window.crypto && window.crypto.subtle);})()") { hasSubtle ->
                                    if (hasSubtle?.trim() != "true") {
                                        loadingCatalog = false
                                        catalogError = "当前设备 WebView 未启用 WebCrypto（crypto.subtle 不可用，常见于系统 WebView 版本过旧或代理证书异常），请更新 Android System WebView 或点击「打开原站网页」直接浏览"
                                        return@evaluateJavascript
                                    }
                                    view.evaluateJavascript(LTX_BRIDGE_JS) {
                                        if (url.startsWith(LTX_ORIGIN, ignoreCase = true) &&
                                            viewMode == LtxViewMode.NATIVE
                                        ) {
                                            val cacheExpired = lastLoadedAtMs == 0L ||
                                                (System.currentTimeMillis() - lastLoadedAtMs) >= LtxCatalogCache.FRESH_MS
                                            if (catalogItems.isEmpty() || cacheExpired) {
                                                requestCatalog(
                                                    initial = allActors.isEmpty(),
                                                    offset = pageOffset,
                                                    forceNetwork = true,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        loadUrl(LTX_HOME_URL)
                        webViewRef = this
                    }
                },
            )
            }

            // 原生 Compose 电视/竖屏界面
            if (viewMode == LtxViewMode.NATIVE) {
                val catalogContent: @Composable (Modifier) -> Unit = { contentMod ->
                    Column(modifier = contentMod) {
                        if (selectedActor != null || searchQuery.isNotBlank() || catalogError != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .let { if (compact) it.horizontalScroll(rememberScrollState()) else it }
                                    .padding(bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                selectedActor?.let { act ->
                                    Text("当前女优：$act", color = Palette.FocusGreen, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                                if (searchQuery.isNotBlank()) {
                                    Text("关键词：$searchQuery", color = Palette.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                                catalogError?.let { err ->
                                    Text("查询失败：$err", color = Color(0xFFFF8A80), fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (!compact) Spacer(Modifier.weight(1f))
                                if (catalogError != null) {
                                    ActionPill("重试", strong = true) {
                                        requestCatalog(initial = false, offset = pageOffset)
                                    }
                                }
                                if (selectedActor != null || searchQuery.isNotBlank()) {
                                    ActionPill("清除筛选", strong = false) {
                                        selectedActor = null
                                        searchQuery = ""
                                        pageOffset = 0
                                        requestCatalog(initial = false, actor = null, q = "", offset = 0)
                                    }
                                }
                            }
                        }

                        when {
                            loadingCatalog && catalogItems.isEmpty() -> {
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("正在加载资源库目录…", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            "若站点要求人机验证将自动切至网页端；验证通过后自动回到本界面",
                                            color = Palette.TextMuted,
                                            fontSize = 12.sp,
                                        )
                                    }
                                }
                            }
                            catalogError != null && catalogItems.isEmpty() -> {
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("加载失败：$catalogError", color = Color(0xFFFF8A80), fontSize = 14.sp)
                                        Spacer(Modifier.height(10.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            ActionPill("重试加载", strong = true) {
                                                requestCatalog(initial = allActors.isEmpty(), offset = pageOffset)
                                            }
                                            ActionPill("打开原站网页", strong = false) {
                                                viewMode = LtxViewMode.WEBVIEW
                                            }
                                        }
                                    }
                                }
                            }
                            catalogItems.isEmpty() -> {
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Text("没有匹配的作品，试试切换女优或清空搜索词", color = Palette.TextMuted, fontSize = 14.sp)
                                }
                            }
                            else -> {
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    LazyVerticalGrid(
                                        state = gridState,
                                        columns = if (compact) GridCells.Fixed(2) else GridCells.Adaptive(minSize = 152.dp),
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(bottom = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        items(catalogItems, key = { it.code }) { item ->
                                            LtxPosterCard(
                                                item = item,
                                                cookieHeader = cookieHeader,
                                                onClick = { selectedItem = item },
                                            )
                                        }
                                    }
                                    if (loadingCatalog) {
                                        Text(
                                            "正在加载…",
                                            color = Palette.Ink,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(8.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Palette.FocusGreen)
                                                .padding(horizontal = 10.dp, vertical = 4.dp),
                                        )
                                    }
                                }

                                val curPage = (pageOffset / PAGE_LIMIT) + 1
                                val totalPages = ceil(totalItems.coerceAtLeast(1).toDouble() / PAGE_LIMIT).toInt().coerceAtLeast(1)
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    if (curPage > 1) {
                                        ActionPill("← 上一页", strong = false) {
                                            val nextOff = (pageOffset - PAGE_LIMIT).coerceAtLeast(0)
                                            pageOffset = nextOff
                                            requestCatalog(initial = false, offset = nextOff)
                                        }
                                        Spacer(Modifier.width(12.dp))
                                    }
                                    Text("第 $curPage / $totalPages 页（共 $totalItems 部）", color = Palette.TextSecondary, fontSize = 12.sp)
                                    if (curPage < totalPages) {
                                        Spacer(Modifier.width(12.dp))
                                        ActionPill("下一页 →", strong = true) {
                                            val nextOff = pageOffset + PAGE_LIMIT
                                            pageOffset = nextOff
                                            requestCatalog(initial = false, offset = nextOff)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (compact) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF0B0D12))
                            .padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            item(key = "__filter__") {
                                ActionPill(
                                    if (actorSearchKeyword.isBlank()) "女优筛选(${allActors.size})" else "清除筛选",
                                    strong = actorSearchKeyword.isNotBlank(),
                                ) {
                                    if (actorSearchKeyword.isNotBlank()) actorSearchKeyword = ""
                                    else actorFilterInputOpen = true
                                }
                            }
                            item(key = "__all__") {
                                ActionPill(
                                    "全部作品",
                                    strong = selectedActor == null,
                                ) {
                                    if (selectedActor != null) {
                                        selectedActor = null
                                        pageOffset = 0
                                        requestCatalog(initial = false, actor = null, offset = 0)
                                    }
                                }
                            }
                            items(filteredActors, key = { it.name }) { actor ->
                                ActionPill(
                                    if (actor.count > 0) "${actor.name}(${actor.count})" else actor.name,
                                    strong = selectedActor == actor.name,
                                ) {
                                    val next = if (selectedActor == actor.name) null else actor.name
                                    selectedActor = next
                                    pageOffset = 0
                                    requestCatalog(initial = false, actor = next, offset = 0)
                                }
                            }
                        }
                        catalogContent(Modifier.weight(1f).fillMaxWidth())
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF0B0D12))
                            .padding(6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // 左侧紧凑女优筛选栏（由 205dp 收窄为 142dp，把更多视野让给右侧海报墙）
                        Column(
                            modifier = Modifier
                                .width(142.dp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF13161E))
                                .border(1.dp, Color(0x18FFFFFF), RoundedCornerShape(10.dp))
                                .padding(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "女优(${allActors.size})",
                                    color = Palette.TextPrimary,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                )
                                ActionPill(
                                    if (actorSearchKeyword.isBlank()) "筛选" else "清除",
                                    strong = actorSearchKeyword.isNotBlank(),
                                ) {
                                    if (actorSearchKeyword.isNotBlank()) actorSearchKeyword = ""
                                    else actorFilterInputOpen = true
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            LazyColumn(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                item(key = "__all__") {
                                    ActorSidebarRow(
                                        name = "全部作品",
                                        count = if (selectedActor == null && totalItems > 0) totalItems else 0,
                                        selected = selectedActor == null,
                                        onClick = {
                                            if (selectedActor != null) {
                                                selectedActor = null
                                                pageOffset = 0
                                                requestCatalog(initial = false, actor = null, offset = 0)
                                            }
                                        },
                                    )
                                }
                                items(filteredActors, key = { it.name }) { actor ->
                                    ActorSidebarRow(
                                        name = actor.name,
                                        count = actor.count,
                                        selected = selectedActor == actor.name,
                                        onClick = {
                                            val next = if (selectedActor == actor.name) null else actor.name
                                            selectedActor = next
                                            pageOffset = 0
                                            requestCatalog(initial = false, actor = next, offset = 0)
                                        },
                                    )
                                }
                            }
                        }

                        // 右侧海报宫格 + 分页栏
                        catalogContent(Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }

            // 网页验证模式下的虚拟光标覆层
            if (viewMode == LtxViewMode.WEBVIEW && cursorMode) {
                val stepPx = 36f
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusRequester(cursorFocus)
                        .focusable()
                        .onPreviewKeyEvent { ev ->
                            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (ev.key) {
                                Key.DirectionLeft -> {
                                    cursorX = (cursorX - stepPx).coerceIn(8f, boxW - 12f)
                                    true
                                }
                                Key.DirectionRight -> {
                                    cursorX = (cursorX + stepPx).coerceIn(8f, boxW - 12f)
                                    true
                                }
                                Key.DirectionUp -> {
                                    if (cursorY <= 72f) webViewRef?.scrollBy(0, -180)
                                    cursorY = (cursorY - stepPx).coerceIn(8f, boxH - 12f)
                                    true
                                }
                                Key.DirectionDown -> {
                                    if (cursorY >= boxH - 72f) webViewRef?.scrollBy(0, 180)
                                    cursorY = (cursorY + stepPx).coerceIn(8f, boxH - 12f)
                                    true
                                }
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                    dispatchSyntheticTap(webViewRef, cursorX, cursorY)
                                    true
                                }
                                Key.Menu -> {
                                    cursorMode = false
                                    true
                                }
                                else -> false
                            }
                        },
                ) {
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(cursorX.roundToInt() - 10, cursorY.roundToInt() - 10) }
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC2CE26B))
                            .border(2.dp, Color.White, CircleShape),
                    )
                    Text(
                        "遥控光标：方向键移动 · OK 点击人机验证 · 返回键退出光标",
                        color = Palette.TextPrimary,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xCC0F1013))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            // 网页模式下提示条（Cloudflare 地区拦截或 Turnstile 验证指引）
            if (viewMode == LtxViewMode.WEBVIEW) {
                val cfBlocked = pageTitle.contains("Attention Required", ignoreCase = true) ||
                    pageTitle.contains("blocked", ignoreCase = true)
                if (cfBlocked) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xF0221616))
                            .border(1.dp, Color(0xFFFF6B6B), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("站点防火墙拦截了当前网络出口", color = Color(0xFFFF8A8A), fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "该站 Cloudflare 屏蔽国内直连 IP：请在设备/路由器开启境外代理后点「刷新」",
                                color = Palette.TextPrimary,
                                fontSize = 11.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ActionPill("刷新", strong = true) { webViewRef?.reload() }
                    }
                } else if (needVerifyHint) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xF0151A22))
                            .border(1.dp, Palette.Accent, RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("请完成页面中的人机验证", color = Palette.Accent, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "验证通过后将自动切换为无卡顿「原生遥控器海报界面」；无鼠标可先点上方「遥控光标」完成勾选",
                                color = Palette.TextPrimary,
                                fontSize = 11.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ActionPill("已验证，进原生界面", strong = true) {
                            viewMode = LtxViewMode.NATIVE
                            cursorMode = false
                            requestCatalog(initial = true, offset = 0)
                        }
                    }
                }
            }
        }
    }

    // 点击海报封面 → 详情弹窗内实时展示扩展源/片源搜索结果，点击即直接播放
    selectedItem?.let { item ->
        LtxItemSearchPlayDialog(
            item = item,
            cookieHeader = cookieHeader,
            onSelectActor = { actorName ->
                selectedItem = null
                selectedActor = actorName
                pageOffset = 0
                viewMode = LtxViewMode.NATIVE
                requestCatalog(initial = false, actor = actorName, offset = 0)
            },
            onOpenGlobalSearch = { query ->
                selectedItem = null
                onGlobalSearch(query)
            },
            onCopyCode = { copyToClipboard(item.code) },
            onClose = { selectedItem = null },
        )
    }

    // 站内搜索弹窗
    if (searchInputOpen) {
        TextInputPanel(
            title = "搜索资源库（番号 / 标题 / 女优 / 片商）",
            hint = "例如：SSIS-573 或女优名（支持手机扫码输入）",
            label = "搜索",
            initial = searchQuery,
            onDismiss = { searchInputOpen = false },
            onSubmit = { raw ->
                searchInputOpen = false
                searchQuery = raw.trim()
                pageOffset = 0
                viewMode = LtxViewMode.NATIVE
                requestCatalog(initial = false, q = searchQuery, offset = 0)
            },
        )
    }

    // 女优栏快速筛选弹窗
    if (actorFilterInputOpen) {
        TextInputPanel(
            title = "筛选左侧女优列表",
            hint = "输入女优名关键字（留空显示全部）",
            label = "筛选",
            initial = actorSearchKeyword,
            onDismiss = { actorFilterInputOpen = false },
            onSubmit = { raw ->
                actorFilterInputOpen = false
                actorSearchKeyword = raw.trim()
            },
        )
    }
}

@Composable
private fun ActorSidebarRow(
    name: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 8.dp,
        focusedScale = 1.02f,
        baseColor = if (selected) Color(0x382CE26B) else Color(0x0DFFFFFF),
        focusedColor = if (selected) Color(0x552CE26B) else Color(0x28FFFFFF),
        borderColor = if (selected) Palette.FocusGreen else Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 7.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                name,
                color = if (selected) Palette.FocusGreen else Palette.TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (count > 0) {
                Text(
                    "$count",
                    color = if (selected) Palette.FocusGreen else Palette.TextMuted,
                    fontSize = 10.sp,
                )
            }
        }
    }
}

@Composable
private fun LtxPosterCard(
    item: LtxItem,
    cookieHeader: String,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val imgReq = remember(item.cover, cookieHeader) {
        ImageRequest.Builder(context)
            .data(item.cover)
            .diskCacheKey(item.cover)
            .memoryCacheKey(item.cover)
            .diskCachePolicy(coil.request.CachePolicy.ENABLED)
            .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
            .apply {
                addHeader("Referer", LTX_HOME_URL)
                if (cookieHeader.isNotBlank()) addHeader("Cookie", cookieHeader)
            }
            .crossfade(120)
            .build()
    }

    FocusableTile(
        modifier = Modifier.fillMaxWidth(),
        corner = 10.dp,
        focusedScale = 1.03f,
        baseColor = Color(0xFF151821),
        focusedColor = Color(0xFF1E2330),
        borderColor = Color(0x18FFFFFF),
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10.5f)
                    .background(Color(0xFF0E1016)),
            ) {
                if (item.cover.isNotBlank()) {
                    AsyncImage(
                        model = imgReq,
                        contentDescription = item.code,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                0.65f to Color.Transparent,
                                1f to Color(0xCC0D1016),
                            ),
                        ),
                )
                Text(
                    item.code,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xB3000000))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
                if (item.score > 0.0) {
                    Text(
                        "%.1f".format(item.score),
                        color = Palette.Ink,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Palette.FocusGreen)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            Column(Modifier.padding(horizontal = 6.dp, vertical = 5.dp)) {
                Text(
                    item.displayTitle,
                    color = Palette.TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 14.sp,
                )
                Spacer(Modifier.height(2.dp))
                val sub = buildString {
                    if (item.actors.isNotEmpty()) append(item.actors.take(2).joinToString(" / "))
                    if (item.date.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(item.date)
                    }
                }
                Text(
                    sub.ifBlank { item.maker },
                    color = Palette.TextMuted,
                    fontSize = 9.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 作品详情 + 扩展源实时搜索结果直连播放弹窗。
 * 打开即用番号并发查询所有已启用扩展源（WeBox 脚本源 / CloudStream / Stremio / 飞牛 / 采集站等），
 * 命中后点击任意一条直接解析流地址并拉起 NextTV 主播放器播放。
 */
@Composable
private fun LtxItemSearchPlayDialog(
    item: LtxItem,
    cookieHeader: String,
    onSelectActor: (String) -> Unit,
    onOpenGlobalSearch: (String) -> Unit,
    onCopyCode: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val firstResultFocus = remember { FocusRequester() }
    val globalBtnFocus = remember { FocusRequester() }

    var searchQueryUsed by remember(item.code) { mutableStateOf(item.code) }
    var searchNonce by remember(item.code) { mutableIntStateOf(0) }
    var searching by remember(item.code) { mutableStateOf(true) }
    var hits by remember(item.code) { mutableStateOf<List<LtxPlayHit>>(emptyList()) }
    var filteredOutCount by remember(item.code) { mutableIntStateOf(0) }
    val droppedKeys = remember(item.code) { HashSet<String>() }
    var resolvingKey by remember(item.code) { mutableStateOf<String?>(null) }
    var statusTip by remember(item.code) { mutableStateOf<String?>(null) }

    val imgReq = remember(item.cover, cookieHeader) {
        ImageRequest.Builder(context)
            .data(item.cover)
            .diskCacheKey(item.cover)
            .memoryCacheKey(item.cover)
            .diskCachePolicy(coil.request.CachePolicy.ENABLED)
            .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
            .apply {
                addHeader("Referer", LTX_HOME_URL)
                if (cookieHeader.isNotBlank()) addHeader("Cookie", cookieHeader)
            }
            .crossfade(120)
            .build()
    }

    fun mergeHits(incoming: List<LtxPlayHit>) {
        if (incoming.isEmpty()) return
        val combined = LinkedHashMap<String, LtxPlayHit>()
        hits.forEach { combined[it.dedupKey] = it }
        for (h in incoming) {
            if (matchesLtxCode(h.title, item.code, h.matchHint)) {
                combined.putIfAbsent(h.dedupKey, h)
            } else {
                droppedKeys.add(h.dedupKey)
            }
        }
        filteredOutCount = droppedKeys.size
        hits = combined.values.sortedWith(
            compareByDescending<LtxPlayHit> { matchesLtxCode(it.title, item.code) }
                .thenByDescending { it is LtxPlayHit.FromProvider },
        )
    }

    LaunchedEffect(item.code, searchQueryUsed, searchNonce) {
        searching = true
        hits = emptyList()
        droppedKeys.clear()
        filteredOutCount = 0
        statusTip = null
        val q = searchQueryUsed.trim()
        if (q.isBlank()) {
            searching = false
            return@LaunchedEffect
        }
        val provJob = launch {
            runCatching {
                ProviderSearch.search(
                    query = q,
                    limitPerSource = 6,
                    firstWaveMs = 8_000L,
                    includeCms = false,
                    context = context,
                    onPartial = { partial ->
                        mergeHits(partial.map { LtxPlayHit.FromProvider(it) })
                    },
                )
            }.onSuccess { all ->
                mergeHits(all.map { LtxPlayHit.FromProvider(it) })
            }
        }
        val cmsJob = launch {
            runCatching {
                CmsSearch.search(q) { partial ->
                    mergeHits(partial.map { LtxPlayHit.FromCms(it) })
                }
            }.onSuccess { all ->
                mergeHits(all.map { LtxPlayHit.FromCms(it) })
            }
        }
        provJob.join()
        cmsJob.join()
        searching = false

        // 若带横杠番号（如 SSIS-573）未命中，自动尝试无横杠番号（SSIS573）补搜一次
        if (hits.isEmpty() && q == item.code && item.compactCode.isNotBlank() && item.compactCode != item.code) {
            searchQueryUsed = item.compactCode
        }
    }

    // 首批结果到达时自动将遥控器焦点移到第一条结果，否则落在全局搜索按钮
    var focusedOnce by remember(item.code) { mutableStateOf(false) }
    LaunchedEffect(hits.size, searching) {
        if (!focusedOnce && hits.isNotEmpty()) {
            focusedOnce = true
            delay(60)
            runCatching { firstResultFocus.requestFocus() }
        } else if (!focusedOnce && !searching && hits.isEmpty()) {
            focusedOnce = true
            delay(60)
            runCatching { globalBtnFocus.requestFocus() }
        }
    }

    fun playHit(hit: LtxPlayHit) {
        if (resolvingKey != null) return
        resolvingKey = hit.dedupKey
        statusTip = "正在从「${hit.sourceLabel}」解析播放地址…"
        scope.launch {
            val errMsg = withContext(Dispatchers.IO) {
                when (hit) {
                    is LtxPlayHit.FromProvider -> {
                        val provider = ProviderSearch.providers(includeCms = true, context = context)
                            .firstOrNull { it.key == hit.hit.providerKey }
                            ?: return@withContext "未找到来源「${hit.sourceLabel}」"
                        val expanded = runCatching { provider.expand(hit.hit.entry) }.getOrDefault(emptyList())
                        val targetEntry = expanded.firstOrNull() ?: hit.hit.entry
                        val streams = runCatching { provider.streams(targetEntry) }.getOrElse {
                            return@withContext "解析失败：${it.message ?: "网络异常"}"
                        }
                        if (streams.isEmpty()) return@withContext "该条目暂未返回可播放地址"
                        val opened = withContext(Dispatchers.Main) {
                            ProviderPlayback.open(
                                title = hit.title.ifBlank { item.code },
                                backdrop = hit.poster ?: item.cover,
                                streams = streams.sortedByDescending { it.playable },
                            )
                        }
                        if (opened <= 0) "未找到可直接播放的线路" else null
                    }
                    is LtxPlayHit.FromCms -> {
                        val site = TvBoxStore.playSites.firstOrNull { it.name == hit.hit.siteName }
                        val detail = if (hit.hit.item.lines.isNotEmpty()) {
                            hit.hit.item
                        } else if (site != null) {
                            runCatching { CmsApi.detail(site, hit.hit.item.id) }.getOrNull()
                        } else null
                        val lines = detail?.lines.orEmpty().filter { it.episodes.isNotEmpty() }
                        if (lines.isEmpty()) return@withContext "该采集站条目暂无可播放线路"
                        withContext(Dispatchers.Main) {
                            PlaybackHub.open(
                                PlaybackHub.Request(
                                    title = detail?.name?.ifBlank { item.code } ?: item.code,
                                    overview = item.displayTitle,
                                    backdrop = detail?.pic ?: item.cover,
                                    lines = lines,
                                    lineIndex = 0,
                                    episodeIndex = 0,
                                    libraryId = "cms:${detail?.id ?: hit.hit.item.id}",
                                    kind = MediaKind.VIDEO,
                                ),
                            )
                        }
                        null
                    }
                }
            }
            resolvingKey = null
            if (errMsg == null) {
                statusTip = null
                onClose()
            } else {
                statusTip = errMsg
                Toast.makeText(context, errMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    val compactDialog = Metrics.compact()
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .let {
                    if (compactDialog) it.fillMaxWidth(0.95f)
                    else it.widthIn(min = 660.dp, max = 960.dp)
                }
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF141720))
                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(16.dp))
                .padding(if (compactDialog) 14.dp else 18.dp),
        ) {
            val detailInfo: @Composable (Modifier) -> Unit = { infoMod ->
                Column(infoMod) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (compactDialog) it.horizontalScroll(rememberScrollState()) else it },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            item.code,
                            color = Palette.FocusGreen,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = if (compactDialog) Modifier else Modifier.weight(1f),
                        )
                        ActionPill("全局搜索", strong = false, modifier = Modifier.focusRequester(globalBtnFocus)) {
                            onOpenGlobalSearch(item.code)
                        }
                        ActionPill("复制番号", strong = false, onClick = onCopyCode)
                        ActionPill("关闭", strong = false, onClick = onClose)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        item.displayTitle,
                        color = Palette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(5.dp))
                    val meta = buildList {
                        if (item.date.isNotBlank()) add(item.date)
                        if (item.maker.isNotBlank()) add(item.maker)
                        if (item.score > 0.0) add("评分 ${"%.2f".format(item.score)}")
                    }.joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(meta, color = Palette.TextSecondary, fontSize = 12.sp)
                    }
                    if (item.actors.isNotEmpty()) {
                        Spacer(Modifier.height(7.dp))
                        Row(
                            modifier = if (compactDialog) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("女优：", color = Palette.TextMuted, fontSize = 11.5.sp)
                            item.actors.take(4).forEach { act ->
                                ActionPill(act, strong = false) { onSelectActor(act) }
                            }
                        }
                    }
                    if (item.genres.isNotEmpty()) {
                        Spacer(Modifier.height(5.dp))
                        Text(
                            item.genres.take(8).joinToString(" · "),
                            color = Palette.TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (compactDialog) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B0D12)),
                ) {
                    if (item.cover.isNotBlank()) {
                        AsyncImage(
                            model = imgReq,
                            contentDescription = item.code,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                detailInfo(Modifier.fillMaxWidth())
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .width(280.dp)
                            .aspectRatio(16f / 10.5f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0B0D12)),
                    ) {
                        if (item.cover.isNotBlank()) {
                            AsyncImage(
                                model = imgReq,
                                contentDescription = item.code,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    detailInfo(Modifier.weight(1f))
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val headerText = when {
                    searching && hits.isEmpty() -> "正在扩展源与片源中搜索「$searchQueryUsed」…"
                    searching -> "已找到 ${hits.size} 条结果（仍在继续搜索更多源…）"
                    hits.isNotEmpty() -> "搜索结果（${hits.size} 条，点击直接播放）"
                    else -> "未在已启用扩展源/片源中搜到「$searchQueryUsed」"
                }
                Text(
                    headerText,
                    color = if (hits.isNotEmpty()) Palette.FocusGreen else Palette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (item.compactCode != item.code && item.compactCode.isNotBlank()) {
                    val alt = if (searchQueryUsed == item.code) item.compactCode else item.code
                    ActionPill("改搜 $alt", strong = false) {
                        searchQueryUsed = alt
                        searchNonce++
                    }
                }
                ActionPill("重搜", strong = false) { searchNonce++ }
            }

            statusTip?.let { tip ->
                Spacer(Modifier.height(6.dp))
                Text(tip, color = Palette.Accent, fontSize = 12.sp)
            }

            Spacer(Modifier.height(8.dp))

            when {
                hits.isEmpty() && searching -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF1B202C)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("正在并发检索 WeBox 脚本源、扩展源与采集站…", color = Palette.TextSecondary, fontSize = 13.sp)
                    }
                }
                hits.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF1B202C))
                            .padding(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "暂未搜到匹配「${item.code}」的可播条目" +
                                    if (filteredOutCount > 0) "（已过滤 $filteredOutCount 条无关结果）" else "",
                                color = Palette.TextSecondary,
                                fontSize = 13.sp,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "请确认「设置 → 片源接入」中已启用相关脚本源/扩展源（如 MissAV / SupJAV 等），或点上方「全局搜索」",
                                color = Palette.TextMuted,
                                fontSize = 11.5.sp,
                            )
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height((hits.size.coerceAtMost(5) * 62).dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(hits, key = { _, h -> h.dedupKey }) { idx, hit ->
                            val isResolving = resolvingKey == hit.dedupKey
                            val exact = matchesLtxCode(hit.title, item.code)
                            FocusableTile(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (idx == 0) Modifier.focusRequester(firstResultFocus) else Modifier),
                                corner = 10.dp,
                                focusedScale = 1.02f,
                                baseColor = Color(0xFF1B202C),
                                focusedColor = Color(0xFF283144),
                                borderColor = if (exact) Color(0x442CE26B) else Color(0x1FFFFFFF),
                                focusedBorderColor = Palette.FocusRing,
                                onClick = { playHit(hit) },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        "${hit.sourceKind} · ${hit.sourceLabel}",
                                        color = Palette.Ink,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .widthIn(max = 150.dp)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (exact) Palette.FocusGreen else Palette.Accent)
                                            .padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            hit.title,
                                            color = Palette.TextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        hit.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                                            Text(
                                                sub,
                                                color = Palette.TextMuted,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Text(
                                        if (isResolving) "解析中…" else "▶\uFE0E 直接播放",
                                        color = if (isResolving) Palette.Accent else Palette.FocusGreen,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ActionPill(
    label: String,
    strong: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FocusableTile(
        modifier = modifier,
        corner = 9.dp,
        focusedScale = 1.04f,
        baseColor = if (strong) Palette.TextPrimary else Color(0x1FFFFFFF),
        focusedColor = if (strong) Palette.FocusGreen else Palette.SurfaceFocus,
        borderColor = Color.Transparent,
        focusedBorderColor = Palette.FocusRing,
        onClick = onClick,
    ) {
        Text(
            label,
            color = if (strong) Palette.Ink else Palette.TextPrimary,
            fontSize = 12.sp,
            fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
        )
    }
}

private fun dispatchSyntheticTap(webView: WebView?, x: Float, y: Float) {
    val wv = webView ?: return
    val downTime = SystemClock.uptimeMillis()
    val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
    val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x, y, 0)
    wv.dispatchTouchEvent(down)
    wv.dispatchTouchEvent(up)
    down.recycle()
    up.recycle()
}
