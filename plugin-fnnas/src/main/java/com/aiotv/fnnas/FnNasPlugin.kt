package com.aiotv.fnnas

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aiotvlauncher.plugin.sdk.AioEpisode
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.aiotvlauncher.plugin.sdk.AioPlayRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 飞牛 NAS（fnOS）AioTVLauncher 大屏客户端插件（SDK v1）。
 *
 * - 自动扫描局域网飞牛设备（5666/5667/8005/5005），支持遥控器直登与手机扫码极速登录；
 * - 三大内容中心：飞牛影视（海报墙/多集连播/Media3原画）、飞牛相册（画廊/幻灯片）、飞牛文件（WebDAV目录/直播）；
 * - 蓝白经典日间主题 & 蓝黑夜间影院主题一键切换。
 */
class FnNasPlugin : AioFeaturePlugin {

    override val id: String = "com.aiotv.fnnas"
    override val tabLabel: String = "飞牛"
    override val version: String = "1.2.0"
    override val author: String = "Community"
    override val description: String =
        "飞牛 fnOS 私有云大屏客户端：Authx签名直连影视/相册/缩略图文件、官方扫码与手机配网、全屏画廊切图轮播、蓝白/蓝黑透明沉浸双主题"

    private enum class Section(val title: String) {
        MEDIA("飞牛影视"),
        PHOTOS("飞牛相册"),
        FILES("飞牛文件"),
        CONNECT("设备连接"),
    }

    private var scope: CoroutineScope? = null
    private var slideshowJob: Job? = null
    private var qrPollJob: Job? = null
    private var configServer: FnConfigServer? = null

    private var appContext: Context? = null
    private var hostRef: AioHostContext? = null

    private var rootFrame: FrameLayout? = null
    private var contentContainer: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private val tabButtons = HashMap<Section, TextView>()

    private var isDarkMode: Boolean = false
    private var palette: FnPalette = FnTheme.LIGHT
    private var currentSection: Section = Section.CONNECT
    private var account: FnAccountConfig = FnAccountConfig()
    private var savedAccounts: List<FnAccountConfig> = emptyList()

    private var discoveredDevices: List<DiscoveredFnDevice> = emptyList()
    private var isScanningLan: Boolean = false
    private var scanStatusText: String = "点击「扫描局域网」自动发现飞牛 fnOS 设备"

    // 影视状态
    private var mediaLibs: List<FnMediaLib> = emptyList()
    private var activeLibGuid: String = ""
    private var mediaItems: List<FnMediaItem> = emptyList()

    // 相册状态
    private var albums: List<FnAlbum> = emptyList()
    private var activeAlbumIndex: Int = 0
    private var albumPhotos: List<FnPhotoItem> = emptyList()

    // 文件浏览状态 + 目录级焦点记忆（进入子文件夹聚焦首项，返回上级还原到原文件夹焦点）
    private val filePathStack = ArrayDeque<String>()
    private var currentFiles: List<FnFileEntry> = emptyList()
    private val fileFocusMemory = HashMap<String, String>() // dirPath -> lastFocusedHref
    private var shouldRestoreFileFocus: Boolean = false

    // 相册子目录栈与焦点记忆
    private val albumPathStack = ArrayDeque<String>()
    private val albumFocusMemory = HashMap<String, String>()

    // 全屏图片查看器状态
    private var galleryPhotos: List<FnPhotoItem> = emptyList()
    private var galleryIndex: Int = 0
    private var galleryHeaders: Map<String, String> = emptyMap()
    private var galleryPlaying: Boolean = false

    // 顶栏沉浸状态防抖
    private var topBarHiddenState: Boolean = false
    private var suppressHideUntilMs: Long = 0L

    override fun createView(context: Context, host: AioHostContext): View {
        appContext = context.applicationContext
        hostRef = host
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        FnApiClient.ensureImageCache(host.isLowEndDevice)

        isDarkMode = host.getPreference("fn_theme", "dark") == "dark"
        palette = if (isDarkMode) FnTheme.DARK else FnTheme.LIGHT
        account = FnAccountConfig.fromJson(host.getPreference("fn_account", ""))
        savedAccounts = loadSavedAccounts(host)
        if (account.isConfigured) rememberAccount(host, account)
        FnApiClient.onTokenRefreshed = { refreshed ->
            account = refreshed
            host.putPreference("fn_account", refreshed.toJson())
            rememberAccount(host, refreshed)
        }
        currentSection = if (account.isConfigured) Section.MEDIA else Section.CONNECT
        if (filePathStack.isEmpty()) filePathStack.addLast("/")
        setHostTopBarHidden(false)

        if (configServer == null) {
            configServer = FnConfigServer(
                currentConfigProvider = { account },
                discoveredProvider = { discoveredDevices },
                onLoginSubmitted = { candidate ->
                    val res = FnApiClient.login(candidate)
                    if (res.isSuccess) {
                        val logged = res.getOrThrow()
                        account = logged
                        host.putPreference("fn_account", logged.toJson())
                        rememberAccount(host, logged)
                        scope?.launch {
                            host.showToast("已连接飞牛 NAS：${logged.hostUrl}")
                            currentSection = Section.MEDIA
                            rebuildEntireUi()
                        }
                    }
                    res
                },
            ).apply { start() }
        }

        val frame = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootFrame = frame
        rebuildEntireUi()

        if (!account.isConfigured && discoveredDevices.isEmpty()) {
            triggerLanScan(context)
        }
        return frame
    }

    override fun onBackPressed(): Boolean {
        val ov = overlayContainer
        if (ov != null && ov.visibility == View.VISIBLE) {
            closeOverlay()
            return true
        }
        if (currentSection == Section.FILES && filePathStack.size > 1) {
            filePathStack.removeLast()
            shouldRestoreFileFocus = true
            renderSection(Section.FILES)
            return true
        }
        if (currentSection == Section.PHOTOS && albumPathStack.size > 1) {
            albumPathStack.removeLast()
            renderSection(Section.PHOTOS)
            return true
        }
        setHostTopBarHidden(false)
        return false
    }

    override fun onDestroy() {
        setHostTopBarHidden(false)
        slideshowJob?.cancel()
        slideshowJob = null
        qrPollJob?.cancel()
        qrPollJob = null
        scope?.cancel()
        scope = null
        configServer?.stop()
        configServer = null
        FnApiClient.clearImageCache()
        rootFrame = null
        contentContainer = null
        overlayContainer = null
        tabButtons.clear()
    }

    private fun rebuildEntireUi() {
        val frame = rootFrame ?: return
        val ctx = frame.context
        val host = hostRef ?: return
        palette = if (isDarkMode) FnTheme.DARK else FnTheme.LIGHT
        frame.removeAllViews()
        tabButtons.clear()
        frame.background = FnTheme.rootBackground(palette)

        val mainCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val padH = FnTheme.dp(ctx, if (host.isCompactUi) 12 else 40)
            val padV = FnTheme.dp(ctx, if (host.isCompactUi) 8 else 14)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 顶部品牌与导航行
        val navRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = FnTheme.dp(ctx, 12) }
        }

        val brand = TextView(ctx).apply {
            text = "fnOS"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            val ph = FnTheme.dp(ctx, 10)
            val pv = FnTheme.dp(ctx, 6)
            setPadding(ph, pv, ph, pv)
            background = FnTheme.rounded(ctx, palette.primaryBg, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = FnTheme.dp(ctx, 12) }
        }
        navRow.addView(brand)

        Section.values().forEachIndexed { idx, sec ->
            val btn = FnTheme.makePillButton(
                context = ctx,
                p = palette,
                text = sec.title,
                active = sec == currentSection,
                onUp = {
                    restoreTopBarSafely(null)
                    host.returnToTopNav()
                },
                onFocusGained = { restoreTopBarSafely(tabButtons[sec]) },
                onClick = { switchSection(sec) },
            ).apply {
                id = View.generateViewId()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = FnTheme.dp(ctx, 8) }
            }
            tabButtons[sec] = btn
            navRow.addView(btn)
        }

        // 弹性间距
        navRow.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        // 主题一键切换胶囊（蓝白日间 <-> 蓝黑夜间）
        val themeBtn = FnTheme.makePillButton(
            context = ctx,
            p = palette,
            text = if (isDarkMode) "夜间·蓝黑" else "日间·蓝白",
            active = false,
            onUp = {
                restoreTopBarSafely(null)
                host.returnToTopNav()
            },
            onFocusGained = { restoreTopBarSafely(null) },
            onClick = {
                isDarkMode = !isDarkMode
                host.putPreference("fn_theme", if (isDarkMode) "dark" else "light")
                rebuildEntireUi()
                host.showToast(if (isDarkMode) "已切换：飞牛蓝黑夜间模式" else "已切换：飞牛蓝白日间模式")
            },
        )
        navRow.addView(themeBtn)
        mainCol.addView(navRow)

        val content = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        contentContainer = content
        mainCol.addView(content)
        frame.addView(mainCol)

        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(palette.overlayScrim)
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        overlayContainer = overlay
        frame.addView(overlay)

        renderSection(currentSection)
    }

    private fun switchSection(sec: Section) {
        currentSection = sec
        val ctx = rootFrame?.context ?: return
        tabButtons.forEach { (s, btn) ->
            val act = s == sec
            btn.setTextColor(if (act) palette.textOnPrimary else palette.textPrimary)
            btn.background = FnTheme.focusableBg(
                ctx,
                palette,
                normalColor = if (act) palette.primaryBg else palette.cardAltBg,
                focusedColor = if (act) palette.primaryFocusBg else palette.cardFocusBg,
                radiusDp = 20,
            )
        }
        renderSection(sec)
    }

    private fun renderSection(sec: Section) {
        val container = contentContainer ?: return
        val ctx = container.context
        container.removeAllViews()
        val view = when (sec) {
            Section.MEDIA -> buildMediaView(ctx)
            Section.PHOTOS -> buildPhotosView(ctx)
            Section.FILES -> buildFilesView(ctx)
            Section.CONNECT -> buildConnectView(ctx)
        }
        container.addView(view)
    }

    // ──────────────────────── 1. 飞牛影视页 ────────────────────────
    private fun buildMediaView(ctx: Context): View {
        if (!account.isConfigured) {
            return buildEmptyPrompt(ctx, "尚未连接飞牛 NAS", "前往「设备连接」自动扫描局域网飞牛并登录，即可畅看飞牛影视海报墙与 4K 原画。") {
                switchSection(Section.CONNECT)
            }
        }
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 3 else 5
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val libBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = FnTheme.dp(ctx, 10) }
        }
        val navUpId = activeNavButtonId()
        val statusTv = FnTheme.makeWallpaperText(ctx, palette, "正在连接飞牛影视库...", 13f)
        libBar.addView(statusTv)
        root.addView(libBar)

        val scroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val gridCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(gridCol)
        root.addView(scroll)

        fun loadItemsForLib(libGuid: String) {
            activeLibGuid = libGuid
            gridCol.removeAllViews()
            gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "正在加载影视列表...", 13f))
            scope?.launch {
                val realLibGuids = mediaLibs.map { it.guid }.filter { it.isNotBlank() }
                val res = FnApiClient.fetchMediaItems(account, libGuid, fallbackLibGuids = realLibGuids)
                gridCol.removeAllViews()
                res.onSuccess { list ->
                    mediaItems = list
                    if (list.isEmpty()) {
                        gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "当前媒体库暂无影片，可在飞牛影视后台添加媒体文件夹后刷新。", 13f))
                    } else {
                        val cards = list.map { buildPosterCard(ctx, it) }
                        addGridRows(ctx, gridCol, cards, cols, gapDp = 12)
                    }
                }.onFailure { err ->
                    gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "加载失败：${err.message}\n当前地址：${account.hostUrl}（可点击右上角「设备连接」检查端口 5666/5667/8005）", 13f))
                }
            }
        }

        scope?.launch {
            val libsRes = FnApiClient.fetchMediaLibs(account)
            libBar.removeAllViews()
            val libs = libsRes.getOrDefault(listOf(FnMediaLib("", "全部影视", "ALL")))
            mediaLibs = libs
            libs.take(7).forEachIndexed { idx, lib ->
                libBar.addView(FnTheme.makePillButton(ctx, palette, lib.name, active = lib.guid == activeLibGuid) {
                    loadItemsForLib(lib.guid)
                }.apply {
                    nextFocusUpId = navUpId
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { if (idx > 0) marginStart = FnTheme.dp(ctx, 8) }
                })
            }
            libBar.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            libBar.addView(FnTheme.makePillButton(ctx, palette, "刷新") {
                loadItemsForLib(activeLibGuid)
            }.apply { nextFocusUpId = navUpId })
            loadItemsForLib(activeLibGuid)
        }
        return root
    }

    private fun buildPosterCard(ctx: Context, item: FnMediaItem): View {
        val card = FnTheme.makeCard(ctx, palette, paddingDp = 8, focusable = true).apply {
            setOnClickListener { openMediaItem(ctx, item) }
        }
        val posterH = FnTheme.dp(ctx, if (hostRef?.isCompactUi == true) 140 else 195)
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = FnTheme.rounded(ctx, palette.cardAltBg, 10)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, posterH)
        }
        card.addView(iv)
        card.addView(FnTheme.makeTitle(ctx, palette, item.title, 13.5f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(FnTheme.dp(ctx, 2), FnTheme.dp(ctx, 7), FnTheme.dp(ctx, 2), 0)
        })
        card.addView(FnTheme.makeSub(ctx, palette, item.subtitle.ifBlank { item.type }, 11f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(FnTheme.dp(ctx, 2), FnTheme.dp(ctx, 2), FnTheme.dp(ctx, 2), 0)
        })

        if (item.posterUrl.isNotBlank()) {
            scope?.launch {
                val bmp = FnApiClient.loadBitmap(item.posterUrl, FnApiClient.authHeaders(account), maxDim = 360)
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }
        return card
    }

    private fun openMediaItem(ctx: Context, item: FnMediaItem) {
        if (item.type.equals("TV", true) || item.type.equals("Series", true)) {
            hostRef?.showToast("正在加载剧集列表...")
            scope?.launch {
                val eps = FnApiClient.fetchEpisodes(account, item)
                if (eps.isEmpty()) {
                    playSingleMedia(item.title, item.guid, item.mediaGuid, item.overview, item.backdropUrl)
                } else {
                    showEpisodeDialog(ctx, item, eps)
                }
            }
        } else {
            playSingleMedia(item.title, item.guid, item.mediaGuid, item.overview, item.backdropUrl)
        }
    }

    private fun showEpisodeDialog(ctx: Context, item: FnMediaItem, eps: List<FnEpisodeItem>) {
        showOverlayDialog(ctx, "${item.title}（共 ${eps.size} 集）") { box ->
            if (item.overview.isNotBlank()) {
                box.addView(FnTheme.makeSub(ctx, palette, item.overview, 12f).apply {
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, 0, 0, FnTheme.dp(ctx, 10))
                })
            }
            val btns = eps.mapIndexed { idx, ep ->
                FnTheme.makePillButton(ctx, palette, ep.name) {
                    closeOverlay()
                    scope?.launch {
                        val playUrl = FnApiClient.resolveMediaStreamUrl(account, ep.guid, ep.mediaGuid)
                            .getOrNull() ?: return@launch
                        val base = account.hostUrl.trimEnd('/')
                        val aioEps = eps.map { e ->
                            AioEpisode(e.name, "$base/v/api/v1/media/range/${e.mediaGuid.ifBlank { e.guid }}")
                        }
                        hostRef?.openPlayer(
                            AioPlayRequest(
                                title = "${item.title} · ${ep.name}",
                                url = playUrl,
                                overview = item.overview,
                                backdropUrl = item.backdropUrl.ifBlank { item.posterUrl },
                                headers = FnApiClient.authHeaders(account),
                                episodes = aioEps,
                                startEpisodeIndex = idx,
                                lineName = "飞牛原画直连",
                            )
                        )
                    }
                }
            }
            addGridRows(ctx, box, btns, 3, gapDp = 8)
        }
    }

    private fun playSingleMedia(title: String, guid: String, mediaGuid: String, overview: String, backdrop: String) {
        scope?.launch {
            val res = FnApiClient.resolveMediaStreamUrl(account, guid, mediaGuid)
            res.onSuccess { url ->
                hostRef?.openPlayer(
                    AioPlayRequest(
                        title = title,
                        url = url,
                        overview = overview.ifBlank { null },
                        backdropUrl = backdrop.ifBlank { null },
                        headers = FnApiClient.authHeaders(account),
                        lineName = "飞牛原画直连",
                    )
                )
            }.onFailure { err ->
                hostRef?.showToast("取流失败：${err.message}")
            }
        }
    }

    // ──────────────────────── 2. 飞牛相册页 ────────────────────────
    private fun buildPhotosView(ctx: Context): View {
        if (!account.isConfigured) {
            return buildEmptyPrompt(ctx, "尚未连接飞牛 NAS", "登录飞牛 NAS 后即可大屏浏览飞牛相册与幻灯片播放。") {
                switchSection(Section.CONNECT)
            }
        }
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 2 else 4
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val navUpId = activeNavButtonId()

        val albumBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = FnTheme.dp(ctx, 10) }
        }
        albumBar.addView(FnTheme.makeWallpaperText(ctx, palette, "正在加载飞牛相册...", 13f))
        root.addView(albumBar)

        val scroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val gridCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(gridCol)
        root.addView(scroll)

        fun loadAlbum(index: Int, customDavPath: String? = null) {
            val album = albums.getOrNull(index) ?: return
            activeAlbumIndex = index
            val effectiveAlbum = if (customDavPath != null) album.copy(davPath = customDavPath) else album
            gridCol.removeAllViews()
            gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "正在加载「${effectiveAlbum.name}」...", 13f))
            scope?.launch {
                if (effectiveAlbum.isWebDavFallback) {
                    val dirRes = FnApiClient.listWebDavDir(account, effectiveAlbum.davPath)
                    gridCol.removeAllViews()
                    dirRes.onSuccess { entries ->
                        val subDirs = entries.filter { it.isDir }
                        val media = entries.filter { it.isImage || it.isVideo }.map { e ->
                            FnPhotoItem(e.href, e.name, e.fullUrl, e.fullUrl, e.isVideo, e.lastModified)
                        }
                        albumPhotos = media
                        val hdrs = FnApiClient.webDavAuthHeaders(account)
                        val tiles = mutableListOf<View>()
                        subDirs.forEach { d ->
                            val dirCard = FnTheme.makeCard(ctx, palette, 12, focusable = true).apply {
                                setOnClickListener { loadAlbum(index, customDavPath = d.href) }
                            }
                            dirCard.addView(FnTheme.makeBadge(ctx, palette, "子相册 / 文件夹"))
                            dirCard.addView(FnTheme.makeTitle(ctx, palette, d.name, 14f).apply {
                                maxLines = 2
                                ellipsize = TextUtils.TruncateAt.END
                                setPadding(0, FnTheme.dp(ctx, 8), 0, 0)
                            })
                            tiles += dirCard
                        }
                        media.forEachIndexed { idx, photo -> tiles += buildPhotoCard(ctx, photo, idx, media, hdrs) }
                        if (tiles.isEmpty()) {
                            gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "该目录下暂无图片或子相册。", 13f))
                        } else {
                            addGridRows(ctx, gridCol, tiles, cols, gapDp = 10)
                        }
                    }.onFailure { err ->
                        gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "相册加载失败：${err.message}", 13f))
                    }
                    return@launch
                }

                val res = FnApiClient.fetchAlbumPhotos(account, effectiveAlbum)
                gridCol.removeAllViews()
                val hdrs = FnApiClient.authHeaders(account)
                res.onSuccess { list ->
                    albumPhotos = list
                    if (list.isEmpty()) {
                        gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "该相册暂无图片或视频文件。", 13f))
                    } else {
                        val cards = list.mapIndexed { idx, photo -> buildPhotoCard(ctx, photo, idx, list, hdrs) }
                        addGridRows(ctx, gridCol, cards, cols, gapDp = 10)
                    }
                }.onFailure { err ->
                    gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "相册加载失败：${err.message}", 13f))
                }
            }
        }

        scope?.launch {
            val res = FnApiClient.fetchAlbums(account)
            albumBar.removeAllViews()
            res.onSuccess { list ->
                albums = list
                if (list.isEmpty()) {
                    gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "未发现相册，请在飞牛相册创建相册或开启 WebDAV。", 13f))
                    return@onSuccess
                }
                list.take(6).forEachIndexed { idx, al ->
                    val label = if (al.count > 0) "${al.name} (${al.count})" else al.name
                    albumBar.addView(FnTheme.makePillButton(ctx, palette, label, active = idx == activeAlbumIndex) {
                        loadAlbum(idx)
                    }.apply {
                        nextFocusUpId = navUpId
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { if (idx > 0) marginStart = FnTheme.dp(ctx, 8) }
                    })
                }
                loadAlbum(activeAlbumIndex.coerceIn(0, list.lastIndex))
            }.onFailure { err ->
                gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "相册读取失败：${err.message}", 13f))
            }
        }
        return root
    }

    private fun buildPhotoCard(
        ctx: Context,
        photo: FnPhotoItem,
        index: Int,
        all: List<FnPhotoItem>,
        headers: Map<String, String>,
    ): View {
        val card = FnTheme.makeCard(ctx, palette, paddingDp = 6, focusable = true).apply {
            setOnClickListener {
                if (photo.isVideo) {
                    hostRef?.openPlayer(
                        AioPlayRequest(
                            title = photo.name,
                            url = photo.fullUrl,
                            headers = headers,
                            lineName = "飞牛相册视频",
                        )
                    )
                } else {
                    openFullscreenGallery(ctx, all.filter { !it.isVideo }, all.filter { !it.isVideo }.indexOfFirst { it.id == photo.id }.coerceAtLeast(0), headers)
                }
            }
        }
        val thumbH = FnTheme.dp(ctx, if (hostRef?.isCompactUi == true) 110 else 145)
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = FnTheme.rounded(ctx, palette.cardAltBg, 10)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, thumbH)
        }
        card.addView(iv)
        card.addView(FnTheme.makeSub(ctx, palette, if (photo.isVideo) "[视频] ${photo.name}" else photo.name, 11.5f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(FnTheme.dp(ctx, 2), FnTheme.dp(ctx, 5), FnTheme.dp(ctx, 2), 0)
        })
        if (!photo.isVideo && photo.thumbUrl.isNotBlank()) {
            scope?.launch {
                val bmp = FnApiClient.loadBitmap(photo.thumbUrl, headers, maxDim = 320)
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }
        return card
    }

    private fun openFullscreenGallery(ctx: Context, photos: List<FnPhotoItem>, startIdx: Int, headers: Map<String, String>) {
        if (photos.isEmpty()) return
        val ov = overlayContainer ?: return
        galleryPhotos = photos
        galleryIndex = startIdx.coerceIn(0, photos.lastIndex)
        galleryHeaders = headers
        galleryPlaying = false
        slideshowJob?.cancel()
        setHostTopBarHidden(true)

        ov.removeAllViews()

        lateinit var showAtFn: (Int) -> Unit
        lateinit var toggleSlideFn: () -> Unit

        // 自定义 FrameLayout 覆写 dispatchKeyEvent，直接硬拦截遥控器左右切图与 OK 轮播，避免被宿主焦点容器抢走
        val holder = object : FrameLayout(ctx) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            showAtFn(galleryIndex + 1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            showAtFn(galleryIndex - 1)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            // 若焦点在底部显式按钮上交给按钮点击；否则直接切换幻灯片轮播
                            if (findFocus() == this) {
                                toggleSlideFn()
                                return true
                            }
                        }
                        KeyEvent.KEYCODE_BACK -> {
                            closeOverlay()
                            return true
                        }
                    }
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(0xF5050A14.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        holder.addView(iv)

        // 底部悬浮控制条（同时支持遥控器左右键直接切图 + 按钮点击）
        val bottomBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xAA040812.toInt())
            val p = FnTheme.dp(ctx, 10)
            setPadding(p, p, p, p)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }

        val caption = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, FnTheme.dp(ctx, 8))
        }
        bottomBar.addView(caption)

        val ctrlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val btnPrev = FnTheme.makePillButton(ctx, FnTheme.DARK, "← 上一张") { showAtFn(galleryIndex - 1) }
        val btnSlide = FnTheme.makePillButton(ctx, FnTheme.DARK, "开启幻灯片轮播", active = true) { toggleSlideFn() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = FnTheme.dp(ctx, 12); marginEnd = FnTheme.dp(ctx, 12) }
        }
        val btnNext = FnTheme.makePillButton(ctx, FnTheme.DARK, "下一张 →") { showAtFn(galleryIndex + 1) }
        val btnExit = FnTheme.makePillButton(ctx, FnTheme.DARK, "退出画廊") { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = FnTheme.dp(ctx, 12) }
        }
        ctrlRow.addView(btnPrev)
        ctrlRow.addView(btnSlide)
        ctrlRow.addView(btnNext)
        ctrlRow.addView(btnExit)
        bottomBar.addView(ctrlRow)
        holder.addView(bottomBar)

        showAtFn = { idx ->
            galleryIndex = ((idx % galleryPhotos.size) + galleryPhotos.size) % galleryPhotos.size
            val cur = galleryPhotos[galleryIndex]
            val modeTip = if (galleryPlaying) "轮播中 (4秒/张)" else "按 ←/→ 切图 · 点击轮播"
            caption.text = "${cur.name}   (${galleryIndex + 1}/${galleryPhotos.size})   |   $modeTip"
            btnSlide.text = if (galleryPlaying) "暂停轮播" else "开启幻灯片轮播"
            scope?.launch {
                val bmp = FnApiClient.loadBitmap(cur.fullUrl, galleryHeaders, maxDim = 1600)
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }

        toggleSlideFn = {
            galleryPlaying = !galleryPlaying
            slideshowJob?.cancel()
            if (galleryPlaying) {
                slideshowJob = scope?.launch {
                    while (isActive && galleryPlaying) {
                        delay(4000)
                        showAtFn(galleryIndex + 1)
                    }
                }
            }
            showAtFn(galleryIndex)
        }

        holder.setOnClickListener { showAtFn(galleryIndex + 1) }
        ov.addView(holder)
        ov.visibility = View.VISIBLE
        btnSlide.requestFocus()
        showAtFn(galleryIndex)
    }

    // ──────────────────────── 3. 飞牛本地文件页（WebDAV） ────────────────────────
    private fun buildFilesView(ctx: Context): View {
        if (!account.isConfigured) {
            return buildEmptyPrompt(ctx, "尚未连接飞牛 NAS", "登录飞牛 NAS（开启 WebDAV 服务）即可直接浏览全部存储卷与本地共享文件，原画播放视频。") {
                switchSection(Section.CONNECT)
            }
        }
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 2 else 3
        val curPath = filePathStack.lastOrNull() ?: "/"
        val navUpId = activeNavButtonId()
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = FnTheme.dp(ctx, 10) }
        }
        if (filePathStack.size > 1) {
            topBar.addView(FnTheme.makePillButton(ctx, palette, "← 返回上级") {
                filePathStack.removeLast()
                shouldRestoreFileFocus = true
                renderSection(Section.FILES)
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = FnTheme.dp(ctx, 10) }
            })
        }
        topBar.addView(FnTheme.makeWallpaperText(ctx, palette, "路径：$curPath", 14f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val backBtn = if (filePathStack.size > 1) topBar.getChildAt(0) else null
        topBar.addView(FnTheme.makePillButton(ctx, palette, "刷新") {
            renderSection(Section.FILES)
        }.apply { nextFocusUpId = navUpId })
        root.addView(topBar)

        val scroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val gridCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "正在读取飞牛 WebDAV 目录 ${account.effectiveWebDavUrl()}$curPath ...", 13f))
        scroll.addView(gridCol)
        root.addView(scroll)

        scope?.launch {
            val res = FnApiClient.listWebDavDir(account, curPath)
            gridCol.removeAllViews()
            res.onSuccess { entries ->
                currentFiles = entries
                if (entries.isEmpty()) {
                    gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "当前文件夹为空。", 13f))
                    if (shouldRestoreFileFocus) {
                        shouldRestoreFileFocus = false
                        backBtn?.post { backBtn.requestFocus() }
                    }
                } else {
                    val tileMap = LinkedHashMap<String, View>()
                    val tiles = entries.map { e ->
                        buildFileTile(ctx, e, entries).also { v -> tileMap[e.href] = v }
                    }
                    addGridRows(ctx, gridCol, tiles, cols, gapDp = 10)
                    if (shouldRestoreFileFocus) {
                        shouldRestoreFileFocus = false
                        val rememberedHref = fileFocusMemory[curPath]
                        val targetView = rememberedHref?.let { tileMap[it] } ?: tiles.firstOrNull()
                        targetView?.post {
                            targetView.requestFocus()
                            scroll.requestChildRectangleOnScreen(
                                targetView,
                                android.graphics.Rect(0, 0, targetView.width, targetView.height),
                                false,
                            )
                        }
                    }
                }
            }.onFailure { err ->
                shouldRestoreFileFocus = false
                gridCol.addView(FnTheme.makeWallpaperText(ctx, palette, "目录读取失败：${err.message}\n提示：请在飞牛 fnOS「系统设置 → 文件共享协议」中开启 WebDAV（默认端口 5005）。", 13f))
            }
        }
        return root
    }

    private fun buildFileTile(ctx: Context, entry: FnFileEntry, siblings: List<FnFileEntry>): View {
        val card = FnTheme.makeCard(ctx, palette, paddingDp = 12, focusable = true).apply {
            setOnClickListener {
                val curDir = filePathStack.lastOrNull() ?: "/"
                fileFocusMemory[curDir] = entry.href
                when {
                    entry.isDir -> {
                        filePathStack.addLast(entry.href)
                        shouldRestoreFileFocus = true
                        renderSection(Section.FILES)
                    }
                    entry.isVideo || entry.isAudio -> {
                        val mediaList = siblings.filter { it.isVideo || it.isAudio }
                        val idx = mediaList.indexOfFirst { it.fullUrl == entry.fullUrl }.coerceAtLeast(0)
                        hostRef?.openPlayer(
                            AioPlayRequest(
                                title = entry.name,
                                url = entry.fullUrl,
                                headers = FnApiClient.webDavAuthHeaders(account),
                                episodes = mediaList.map { AioEpisode(it.name, it.fullUrl) },
                                startEpisodeIndex = idx,
                                lineName = "飞牛 WebDAV 原画",
                            )
                        )
                    }
                    entry.isImage -> {
                        val imgs = siblings.filter { it.isImage }.map {
                            FnPhotoItem(it.href, it.name, it.fullUrl, it.fullUrl, false, it.lastModified)
                        }
                        val idx = imgs.indexOfFirst { it.id == entry.href }.coerceAtLeast(0)
                        openFullscreenGallery(ctx, imgs, idx, FnApiClient.webDavAuthHeaders(account))
                    }
                    else -> {
                        hostRef?.showToast("文件：${entry.name} (${FnApiClient.formatBytes(entry.sizeBytes)})")
                    }
                }
            }
        }
        val tagText = when {
            entry.isDir -> "文件夹"
            entry.isVideo -> "视频 · 点击直播"
            entry.isAudio -> "音频 · 点击播放"
            entry.isImage -> "图片 · 点击预览"
            else -> entry.ext.uppercase().ifBlank { "文件" }
        }
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(FnTheme.makeBadge(ctx, palette, tagText))
        topRow.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        if (!entry.isDir) {
            topRow.addView(FnTheme.makeSub(ctx, palette, FnApiClient.formatBytes(entry.sizeBytes), 11f))
        }
        card.addView(topRow)

        // 图片文件直接展示缩略图预览
        if (entry.isImage) {
            val thumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = FnTheme.rounded(ctx, palette.cardAltBg, 8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    FnTheme.dp(ctx, 110),
                ).apply { topMargin = FnTheme.dp(ctx, 8) }
            }
            card.addView(thumb)
            scope?.launch {
                val bmp = FnApiClient.loadBitmap(entry.fullUrl, FnApiClient.webDavAuthHeaders(account), maxDim = 260)
                if (bmp != null) thumb.setImageBitmap(bmp)
            }
        }

        card.addView(FnTheme.makeTitle(ctx, palette, entry.name, 13.5f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, FnTheme.dp(ctx, 8), 0, 0)
        })
        return card
    }

    // ──────────────────────── 4. 局域网扫描与设备连接页 ────────────────────────
    private fun buildConnectView(ctx: Context): View {
        val compact = hostRef?.isCompactUi == true
        val navUpId = activeNavButtonId()
        // 设备连接页不绑定滚动藏顶栏，彻底消除焦点落到底部「局域网飞牛设备」卡片时顶栏 72dp 安全区反复伸缩导致的画面上下抖动
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            isSmoothScrollingEnabled = true
        }
        setHostTopBarHidden(false)
        val wrapper = LinearLayout(ctx).apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // 左侧：自动扫描局域网飞牛设备 + 当前连接状态
        val leftCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = FnTheme.dp(ctx, 12) }
            } else {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
                    .apply { marginEnd = FnTheme.dp(ctx, 16) }
            }
        }

        val statusCard = FnTheme.makeCard(ctx, palette, 16).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = FnTheme.dp(ctx, 12) }
        }
        statusCard.addView(FnTheme.makeTitle(ctx, palette, "当前飞牛连接状态", 15.5f))
        val connDesc = if (account.isConfigured) {
            "已配置：${account.hostUrl}  ·  账号：${account.username}\nWebDAV：${account.effectiveWebDavUrl()}"
        } else {
            "未连接任何飞牛 NAS。可点击下方「扫描局域网」发现设备，或直接用手机扫码右侧二维码极速登录。"
        }
        statusCard.addView(FnTheme.makeSub(ctx, palette, connDesc, 12.5f).apply {
            setPadding(0, FnTheme.dp(ctx, 6), 0, FnTheme.dp(ctx, 12))
        })

        val actRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        actRow.addView(FnTheme.makePillButton(ctx, palette, if (isScanningLan) "扫描中..." else "扫描局域网飞牛", active = true) {
            triggerLanScan(ctx)
        }.apply { nextFocusUpId = navUpId })
        actRow.addView(FnTheme.makePillButton(ctx, palette, "账号密码登录") {
            showManualLoginDialog(ctx, account.hostUrl, account.effectiveWebDavUrl())
        }.apply {
            nextFocusUpId = navUpId
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = FnTheme.dp(ctx, 10) }
        })
        if (account.isConfigured) {
            actRow.addView(FnTheme.makePillButton(ctx, palette, "退出登录") {
                account = FnAccountConfig()
                hostRef?.putPreference("fn_account", "")
                hostRef?.showToast("已清除飞牛账号配置")
                renderSection(Section.CONNECT)
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = FnTheme.dp(ctx, 10) }
            })
        }
        statusCard.addView(actRow)
        leftCol.addView(statusCard)

        // 已记住的登录账号列表（一键秒登，无需重复输账号密码）
        if (savedAccounts.isNotEmpty()) {
            val savedCard = FnTheme.makeCard(ctx, palette, 14).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = FnTheme.dp(ctx, 12) }
            }
            savedCard.addView(FnTheme.makeTitle(ctx, palette, "已记住的账号（点击一键切换登录）", 15f))
            savedCard.addView(FnTheme.makeSub(ctx, palette, "已自动保存历史登录过的飞牛账号，免重复输入密码", 11.5f).apply {
                setPadding(0, FnTheme.dp(ctx, 3), 0, FnTheme.dp(ctx, 8))
            })
            savedAccounts.forEach { acc ->
                val isCur = acc.hostUrl == account.hostUrl && acc.username == account.username
                val row = FnTheme.makeCard(ctx, palette, 11, focusable = true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = FnTheme.dp(ctx, 7) }
                    setOnClickListener {
                        hostRef?.showToast("正在一键登录 ${acc.username} @ ${acc.hostUrl}...")
                        scope?.launch {
                            val res = FnApiClient.login(acc)
                            res.onSuccess { logged ->
                                account = logged
                                hostRef?.putPreference("fn_account", logged.toJson())
                                hostRef?.let { rememberAccount(it, logged) }
                                hostRef?.showToast("一键登录成功！")
                                switchSection(Section.MEDIA)
                            }.onFailure { err ->
                                // 即使影视登录失败，若已有账号也允许先切换过去看 WebDAV 文件
                                account = acc
                                hostRef?.putPreference("fn_account", acc.toJson())
                                hostRef?.showToast("影视登录提示：${err.message}")
                                renderSection(Section.CONNECT)
                            }
                        }
                    }
                    setOnLongClickListener {
                        hostRef?.let { removeSavedAccount(it, acc) }
                        hostRef?.showToast("已移除记住的账号：${acc.username}")
                        renderSection(Section.CONNECT)
                        true
                    }
                }
                val tag = if (isCur) "当前使用" else "点击秒登 · 长按删除"
                row.addView(FnTheme.makeTitle(ctx, palette, "${acc.username}  @  ${acc.hostUrl}", 14f))
                row.addView(FnTheme.makeSub(ctx, palette, "WebDAV: ${acc.effectiveWebDavUrl()}  ·  $tag", 11.5f).apply {
                    setPadding(0, FnTheme.dp(ctx, 2), 0, 0)
                })
                savedCard.addView(row)
            }
            leftCol.addView(savedCard)
        }

        // 发现的设备列表
        val listCard = FnTheme.makeCard(ctx, palette, 14)
        listCard.addView(FnTheme.makeTitle(ctx, palette, "局域网飞牛设备（${discoveredDevices.size}）", 15f))
        listCard.addView(FnTheme.makeSub(ctx, palette, scanStatusText, 12f).apply {
            setPadding(0, FnTheme.dp(ctx, 4), 0, FnTheme.dp(ctx, 10))
        })
        if (discoveredDevices.isEmpty()) {
            listCard.addView(FnTheme.makeSub(ctx, palette, "暂未发现设备，请确保电视与飞牛 NAS 在同一局域网下（默认探测 5666/5667/8005/5005 端口）。", 12f))
        } else {
            discoveredDevices.forEach { dev ->
                val devCard = FnTheme.makeCard(ctx, palette, 12, focusable = true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = FnTheme.dp(ctx, 8) }
                    setOnClickListener {
                        showManualLoginDialog(ctx, dev.baseUrl, "http://${dev.ip}:${dev.webDavPort}")
                    }
                }
                val tags = buildList {
                    if (dev.hasMedia) add("飞牛影视")
                    if (dev.hasWebDav) add("WebDAV:${dev.webDavPort}")
                    add("${dev.latencyMs}ms")
                }.joinToString(" · ")
                devCard.addView(FnTheme.makeTitle(ctx, palette, dev.name, 14.5f))
                devCard.addView(FnTheme.makeSub(ctx, palette, "${dev.baseUrl}   |   $tags   |   点击连接登录", 12f).apply {
                    setPadding(0, FnTheme.dp(ctx, 3), 0, 0)
                })
                listCard.addView(devCard)
            }
        }
        leftCol.addView(listCard)
        wrapper.addView(leftCol)

        // 右侧：手机扫码极速登录卡片
        val qrCard = FnTheme.makeCard(ctx, palette, 16, focusable = true).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            nextFocusUpId = navUpId
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            } else {
                LinearLayout.LayoutParams(FnTheme.dp(ctx, 290), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
        }
        val cfgUrl = "http://${FnLanScanner.getLocalIpv4()}:${configServer?.port ?: 19066}"
        qrCard.addView(FnTheme.makeTitle(ctx, palette, "手机扫码 · 极速登录", 15.5f))
        qrCard.addView(FnTheme.makeSub(ctx, palette, "免遥控器打字！手机扫码点选飞牛设备并输入账号密码一键同步", 12f).apply {
            gravity = Gravity.CENTER
            setPadding(0, FnTheme.dp(ctx, 6), 0, FnTheme.dp(ctx, 12))
        })
        val qrSize = FnTheme.dp(ctx, 196)
        qrCard.addView(ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
            setImageBitmap(FnQrGenerator.generate(cfgUrl, qrSize))
        })
        qrCard.addView(TextView(ctx).apply {
            text = cfgUrl
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setPadding(0, FnTheme.dp(ctx, 10), 0, 0)
        })
        wrapper.addView(qrCard)

        scroll.addView(wrapper)
        return scroll
    }

    private fun triggerLanScan(ctx: Context) {
        if (isScanningLan) return
        isScanningLan = true
        scanStatusText = "正在高并发扫描当前局域网段（${FnLanScanner.getLocalIpv4()}）..."
        if (currentSection == Section.CONNECT) renderSection(Section.CONNECT)
        scope?.launch {
            val found = FnLanScanner.scanLan()
            discoveredDevices = found
            isScanningLan = false
            scanStatusText = if (found.isEmpty()) {
                "扫描完成：未自动检测到 5666/8005 端口，请使用「手动输入」或手机扫码填写自定义端口。"
            } else {
                "扫描完成：发现 ${found.size} 台飞牛/NAS 设备，遥控器点击卡片直接登录。"
            }
            if (currentSection == Section.CONNECT) renderSection(Section.CONNECT)
        }
    }

    private fun showManualLoginDialog(ctx: Context, prefillHost: String, prefillDav: String) {
        showOverlayDialog(ctx, "连接并登录飞牛 NAS") { box ->
            fun makeField(hint: String, value: String, isPwd: Boolean = false): EditText = EditText(ctx).apply {
                this.hint = hint
                setText(value)
                setTextColor(palette.textPrimary)
                setHintTextColor(palette.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                background = FnTheme.rounded(ctx, palette.cardAltBg, 10, palette.borderIdle, 1)
                val p = FnTheme.dp(ctx, 10)
                setPadding(p, p, p, p)
                inputType = if (isPwd) (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
                else InputType.TYPE_CLASS_TEXT
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = FnTheme.dp(ctx, 10) }
            }

            val etHost = makeField("飞牛地址，如 http://192.168.1.100:5666", prefillHost.ifBlank { account.hostUrl })
            val etUser = makeField("飞牛用户名", account.username)
            val etPass = makeField("飞牛密码", account.password, isPwd = true)
            val etDav = makeField("WebDAV 地址（可选，留空自动用 5005）", prefillDav.ifBlank { account.webDavUrl })
            box.addView(etHost)
            box.addView(etUser)
            box.addView(etPass)
            box.addView(etDav)

            box.addView(FnTheme.makePillButton(ctx, palette, "立即连接并登录", active = true) {
                val cand = FnAccountConfig(
                    hostUrl = etHost.text.toString().trim(),
                    username = etUser.text.toString().trim(),
                    password = etPass.text.toString(),
                    webDavUrl = etDav.text.toString().trim(),
                )
                hostRef?.showToast("正在连接飞牛 NAS...")
                scope?.launch {
                    val res = FnApiClient.login(cand)
                    res.onSuccess { logged ->
                        account = logged
                        hostRef?.putPreference("fn_account", logged.toJson())
                        hostRef?.let { rememberAccount(it, logged) }
                        closeOverlay()
                        hostRef?.showToast("登录成功！")
                        switchSection(Section.MEDIA)
                    }.onFailure { err ->
                        hostRef?.showToast(err.message ?: "连接失败")
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = FnTheme.dp(ctx, 8) }
            })
        }
    }

    // ──────────────────────── 通用布局与沉浸控制工具 ────────────────────────
    private fun buildEmptyPrompt(ctx: Context, title: String, desc: String, onAction: () -> Unit): View {
        val box = FrameLayout(ctx)
        val card = FnTheme.makeCard(ctx, palette, 24).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            val w = FnTheme.dp(ctx, if (hostRef?.isCompactUi == true) 300 else 480)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(FnTheme.makeTitle(ctx, palette, title, 18f))
        card.addView(FnTheme.makeSub(ctx, palette, desc, 13f).apply {
            gravity = Gravity.CENTER
            setPadding(0, FnTheme.dp(ctx, 8), 0, FnTheme.dp(ctx, 16))
        })
        card.addView(FnTheme.makePillButton(ctx, palette, "去连接飞牛设备", active = true) { onAction() }.apply {
            nextFocusUpId = activeNavButtonId()
        })
        box.addView(card)
        return box
    }

    private fun addGridRows(ctx: Context, parent: LinearLayout, items: List<View>, columns: Int, gapDp: Int) {
        val gap = FnTheme.dp(ctx, gapDp)
        var i = 0
        while (i < items.size) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = gap }
            }
            for (c in 0 until columns) {
                val idx = i + c
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (c > 0) marginStart = gap
                }
                if (idx < items.size) {
                    val v = items[idx]
                    v.layoutParams = lp
                    row.addView(v)
                } else {
                    row.addView(View(ctx).apply { layoutParams = lp })
                }
            }
            parent.addView(row)
            i += columns
        }
    }

    private fun showOverlayDialog(ctx: Context, title: String, builder: (LinearLayout) -> Unit) {
        val ov = overlayContainer ?: return
        ov.removeAllViews()
        val card = FnTheme.makeCard(ctx, palette, 18).apply {
            background = FnTheme.rounded(ctx, palette.dialogBg, 16, palette.borderFocus, 1)
            val w = FnTheme.dp(ctx, if (hostRef?.isCompactUi == true) 320 else 500)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(FnTheme.makeTitle(ctx, palette, title, 16f).apply {
            setPadding(0, 0, 0, FnTheme.dp(ctx, 12))
        })
        val scroll = ScrollView(ctx)
        val inner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        builder(inner)
        inner.addView(FnTheme.makePillButton(ctx, palette, "关闭（返回键）") { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = FnTheme.dp(ctx, 4) }
        })
        scroll.addView(inner)
        card.addView(scroll)
        ov.addView(card)
        ov.visibility = View.VISIBLE
        inner.getChildAt(0)?.requestFocus()
    }

    private fun openOfficialQrLoginDialog(ctx: Context, hostUrl: String) {
        qrPollJob?.cancel()
        showOverlayDialog(ctx, "飞牛官方 App 扫码登录（$hostUrl）") { box ->
            val tipTv = FnTheme.makeSub(ctx, palette, "正在向飞牛 NAS 请求官方扫码登录凭证...", 13f).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, FnTheme.dp(ctx, 10))
            }
            val qrIv = ImageView(ctx).apply {
                val s = FnTheme.dp(ctx, 210)
                layoutParams = LinearLayout.LayoutParams(s, s).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = FnTheme.dp(ctx, 10)
                }
            }
            box.addView(tipTv)
            box.addView(qrIv)

            qrPollJob = scope?.launch {
                val reqRes = FnApiClient.requestOfficialQrLogin(hostUrl)
                reqRes.onFailure { err ->
                    tipTv.text = err.message ?: "无法获取官方扫码二维码"
                }.onSuccess { session ->
                    qrIv.setImageBitmap(FnQrGenerator.generate(session.qrContent, FnTheme.dp(ctx, 210)))
                    if (session.isOAuthWeb) {
                        tipTv.text = "请使用手机扫码完成飞牛官方授权；若仅需局域网直连，推荐使用右侧「手机扫码极速登录」。"
                    } else {
                        tipTv.text = "请打开手机「飞牛」官方 App 扫描上方二维码并在手机上确认登录..."
                        repeat(60) {
                            delay(2500)
                            val pollRes = FnApiClient.pollOfficialQrLogin(hostUrl, session).getOrNull()
                            if (pollRes != null) {
                                account = pollRes
                                hostRef?.putPreference("fn_account", pollRes.toJson())
                                closeOverlay()
                                hostRef?.showToast("飞牛官方扫码登录成功！")
                                switchSection(Section.MEDIA)
                                return@launch
                            }
                        }
                        tipTv.text = "二维码已超时，请关闭后重新发起扫码。"
                    }
                }
            }
        }
    }

    private fun closeOverlay() {
        slideshowJob?.cancel()
        qrPollJob?.cancel()
        galleryPlaying = false
        setHostTopBarHidden(false)
        overlayContainer?.apply {
            removeAllViews()
            visibility = View.GONE
        }
    }

    private fun loadSavedAccounts(host: AioHostContext): List<FnAccountConfig> {
        val raw = host.getPreference("fn_saved_accounts", "")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val s = arr.optString(i)
                if (s.isBlank()) null else FnAccountConfig.fromJson(s).takeIf { it.isConfigured }
            }
        }.getOrDefault(emptyList())
    }

    private fun rememberAccount(host: AioHostContext, cfg: FnAccountConfig) {
        if (!cfg.isConfigured) return
        val next = listOf(cfg) + savedAccounts.filterNot {
            it.hostUrl.equals(cfg.hostUrl, true) && it.username.equals(cfg.username, true)
        }
        savedAccounts = next.take(10)
        val arr = org.json.JSONArray()
        savedAccounts.forEach { arr.put(it.toJson()) }
        host.putPreference("fn_saved_accounts", arr.toString())
    }

    private fun removeSavedAccount(host: AioHostContext, cfg: FnAccountConfig) {
        savedAccounts = savedAccounts.filterNot {
            it.hostUrl.equals(cfg.hostUrl, true) && it.username.equals(cfg.username, true)
        }
        val arr = org.json.JSONArray()
        savedAccounts.forEach { arr.put(it.toJson()) }
        host.putPreference("fn_saved_accounts", arr.toString())
    }

    private fun activeNavButtonId(): Int = tabButtons[currentSection]?.id ?: View.NO_ID

    private fun attachImmersiveScroll(scroll: ScrollView, ctx: Context) {
        val hideThreshold = FnTheme.dp(ctx, 48)
        val showThreshold = FnTheme.dp(ctx, 8)
        // 内容总高度必须明显超出视口（至少 160dp > 顶栏安全区 72dp 的 2 倍），否则隐藏顶栏会导致 ScrollView 回弹到 0 形成死循环上下抖动
        val minOverflowForHide = FnTheme.dp(ctx, 160)
        scroll.viewTreeObserver.addOnScrollChangedListener {
            val now = System.currentTimeMillis()
            if (now < suppressHideUntilMs) return@addOnScrollChangedListener
            val child = scroll.getChildAt(0) ?: return@addOnScrollChangedListener
            val overflow = child.height - scroll.height
            if (overflow < minOverflowForHide) {
                if (topBarHiddenState) {
                    suppressHideUntilMs = now + 500L
                    setHostTopBarHidden(false)
                }
                return@addOnScrollChangedListener
            }
            val sy = scroll.scrollY
            if (sy >= hideThreshold && !topBarHiddenState) {
                suppressHideUntilMs = now + 500L
                setHostTopBarHidden(true)
            } else if (sy <= showThreshold && topBarHiddenState) {
                suppressHideUntilMs = now + 500L
                setHostTopBarHidden(false)
            }
        }
    }

    private fun restoreTopBarSafely(keepFocusOn: View?) {
        suppressHideUntilMs = System.currentTimeMillis() + 350L
        if (topBarHiddenState) {
            setHostTopBarHidden(false)
            keepFocusOn?.post { keepFocusOn.requestFocus() }
        }
    }

    private fun setHostTopBarHidden(hidden: Boolean) {
        if (topBarHiddenState == hidden) return
        topBarHiddenState = hidden
        runCatching {
            val cls = Class.forName("com.aiotvlauncher.ui.shell.ShellChrome")
            val inst = cls.getField("INSTANCE").get(null)
            val applyMethod = cls.getMethod("apply", Map::class.java)
            if (hidden) {
                applyMethod.invoke(inst, mapOf("fn_nas" to false))
            } else {
                applyMethod.invoke(inst, emptyMap<String, Boolean>())
            }
        }
    }
}
