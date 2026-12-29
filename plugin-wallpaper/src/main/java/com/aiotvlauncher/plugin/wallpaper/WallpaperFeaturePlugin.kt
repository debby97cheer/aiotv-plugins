package com.aiotvlauncher.plugin.wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AioTVLauncher 高清壁纸插件 v1.2.0（纯 View，零 Compose 耦合）：
 * - 微软必应 4K 无限历史翻页（上千张 UHD）、Wallhaven 精选/二次元、Pixiv 满页横竖屏、Mixkit 真实风景 1080P 动态壁纸；
 * - 新增「我的 · 收藏/下载」合并页，支持触屏/遥控器长按收藏并点亮黄色星星 ★；
 * - 点开动态壁纸直接在预览框内自动静音循环播放动态画面，并支持一键设为应用页真·动态视频壁纸。
 */
class WallpaperFeaturePlugin : AioFeaturePlugin {

    override val id: String = "official.wallpaper"
    override val tabLabel: String = "壁纸"
    override val version: String = "1.3.2"
    override val author: String = "AioTV Official"
    override val description: String = "国内直连4K(10大分类)、必应4K历史、Wallhaven、Pixiv与动态视频壁纸，内置DoH防污染、长按收藏★与一键设动态桌面"

    private var scope: CoroutineScope? = null
    private var previewOverlay: FrameLayout? = null
    private var activePreviewVideo: VideoView? = null
    private var lastFocusedCard: View? = null

    override fun createView(context: Context, host: AioHostContext): View {
        scope?.cancel()
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = uiScope
        WallpaperRepository.ensurePrefsLoaded(host)

        var currentSource = WallpaperRepository.lastSource
        var currentSubCat = WallpaperRepository.currentSubCatFor(currentSource)
        var currentOrientation = WallpaperRepository.lastOrientation
        var currentPage = WallpaperRepository.currentPageFor(currentSource)

        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
        ).toInt()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#0A0D14"))
            clipChildren = false
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(20), dp(6), dp(20), dp(12))
        }
        root.addView(mainCol)

        // ── 顶部控制条（实底 + Z 轴置顶，绝不被下方滚动壁纸遮挡） ──
        val headerBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0D14"))
            translationZ = dp(8).toFloat()
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val topScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(5), dp(4), dp(5))
        }
        topScroll.addView(topBar)
        headerBlock.addView(topScroll)

        // 第二行：当前平台专属细分分类胶囊栏
        val subScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val subBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        subScroll.addView(subBar)
        headerBlock.addView(subScroll)

        // 状态提示条
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        val spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
        }
        val statusText = TextView(context).apply {
            setTextColor(Color.parseColor("#9AA4B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(6), 0, 0, 0)
            text = "正在加载高清壁纸…"
        }
        statusRow.addView(spinner)
        statusRow.addView(statusText)
        headerBlock.addView(statusRow)
        mainCol.addView(headerBlock)

        // ── 壁纸网格滚动画布（硬件级矩形视口硬裁切，向上滑动绝不越界盖住顶部按钮或顶栏） ──
        val gridScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val gridContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(8), dp(6), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        gridScroll.addView(gridContainer)
        mainCol.addView(gridScroll)

        // ── 预览浮层 ──
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F5080B12"))
            translationZ = dp(16).toFloat()
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        previewOverlay = overlay
        root.addView(overlay)

        fun stopPreviewVideo() {
            runCatching { activePreviewVideo?.stopPlayback() }
            activePreviewVideo = null
        }

        fun pillDrawable(selected: Boolean, focused: Boolean): GradientDrawable = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(
                when {
                    focused -> Color.parseColor("#3B82F6")
                    selected -> Color.parseColor("#383B82F6")
                    else -> Color.parseColor("#1A2230")
                },
            )
            setStroke(
                dp(if (focused) 2 else 1),
                when {
                    focused -> Color.WHITE
                    selected -> Color.parseColor("#60A5FA")
                    else -> Color.parseColor("#24FFFFFF")
                },
            )
        }

        fun makePill(
            text: String,
            isTopBar: Boolean = true,
            selectedProvider: () -> Boolean = { false },
            onClick: () -> Unit,
        ): TextView {
            return TextView(context).apply {
                this.text = text
                setTextColor(Color.parseColor("#F4F7FB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTopBar) 12f else 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(if (isTopBar) 11 else 14), dp(if (isTopBar) 6 else 8), dp(if (isTopBar) 11 else 14), dp(if (isTopBar) 6 else 8))
                isFocusable = true
                isFocusableInTouchMode = true
                background = pillDrawable(selectedProvider(), false)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(if (isTopBar) 6 else 8) }
                setOnFocusChangeListener { v, hasFocus ->
                    v.background = pillDrawable(selectedProvider(), hasFocus)
                    v.animate().scaleX(if (hasFocus) 1.04f else 1f).scaleY(if (hasFocus) 1.04f else 1f).setDuration(100).start()
                }
                if (isTopBar) {
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                            host.returnToTopNav()
                            true
                        } else false
                    }
                }
                setOnClickListener { onClick() }
            }
        }

        val sourcePills = LinkedHashMap<WallpaperSource, TextView>()
        val orientPills = LinkedHashMap<OrientationFilter, TextView>()
        val subCatPills = LinkedHashMap<String, TextView>()
        lateinit var pageLabelPill: TextView
        lateinit var loadCurrent: (Boolean) -> Unit

        fun rebuildSubCategoryBar() {
            subBar.removeAllViews()
            subCatPills.clear()
            val cats = WallpaperRepository.subCategoriesFor(currentSource)
            if (cats.none { it.key == currentSubCat }) {
                currentSubCat = cats.first().key
                WallpaperRepository.setSubCatFor(currentSource, currentSubCat)
            }
            cats.forEach { sc ->
                val pill = makePill(sc.label, isTopBar = false, selectedProvider = { currentSubCat == sc.key }) {
                    if (currentSubCat != sc.key) {
                        currentSubCat = sc.key
                        WallpaperRepository.setSubCatFor(currentSource, sc.key)
                        currentPage = 1
                        WallpaperRepository.setPageFor(currentSource, 1)
                        gridScroll.scrollTo(0, 0)
                        loadCurrent(false)
                    }
                }
                pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                pill.setPadding(dp(10), dp(4), dp(10), dp(4))
                subCatPills[sc.key] = pill
                subBar.addView(pill)
            }
        }

        fun refreshTopPillStyles() {
            sourcePills.forEach { (src, tv) -> tv.background = pillDrawable(src == currentSource, tv.isFocused) }
            orientPills.forEach { (ori, tv) -> tv.background = pillDrawable(ori == currentOrientation, tv.isFocused) }
            subCatPills.forEach { (key, tv) -> tv.background = pillDrawable(key == currentSubCat, tv.isFocused) }
            pageLabelPill.text = if (currentSource == WallpaperSource.MINE) "我的" else "$currentPage"
        }

        fun showPreview(item: WallpaperItem) {
            stopPreviewVideo()
            overlay.removeAllViews()
            overlay.visibility = View.VISIBLE

            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(24), dp(12), dp(24), dp(18))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            overlay.addView(box)

            val mediaHolder = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#111722"))
                }
            }
            val fullImg = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            val loadingBar = ProgressBar(context).apply {
                layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
            }
            mediaHolder.addView(fullImg)

            // 动态壁纸：先完整展示高清封面（绝不黑屏），后台用 OkHttp 秒下轻量缓存文件到本地后再显示 VideoView 丝滑循环播放
            if (item.isLive && !item.videoUrl.isNullOrBlank()) {
                val vv = VideoView(context).apply {
                    visibility = View.GONE
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER,
                    )
                    setOnPreparedListener { mp ->
                        mp.isLooping = true
                        mp.setVolume(0f, 0f)
                        loadingBar.visibility = View.GONE
                        fullImg.visibility = View.GONE
                        start()
                    }
                    setOnErrorListener { _, _, _ ->
                        loadingBar.visibility = View.GONE
                        visibility = View.GONE
                        fullImg.visibility = View.VISIBLE
                        true
                    }
                }
                activePreviewVideo = vv
                mediaHolder.addView(vv)
                uiScope.launch {
                    val file = WallpaperRepository.fetchPreviewVideoFile(context, item)
                    if (activePreviewVideo !== vv) return@launch
                    if (file != null && file.isFile) {
                        vv.visibility = View.VISIBLE
                        vv.setVideoPath(file.absolutePath)
                    } else {
                        loadingBar.visibility = View.GONE
                        host.showToast("动态预览加载超时，可直接点击「设为应用页动态壁纸」")
                    }
                }
            }

            mediaHolder.addView(loadingBar)
            box.addView(mediaHolder)

            val infoText = TextView(context).apply {
                setTextColor(Color.parseColor("#E5E7EB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(10), dp(6), dp(6))
                text = buildString {
                    append(item.title)
                    append("  ·  ").append(item.source)
                    append("  ·  ").append(item.resolutionText)
                    if (item.author.isNotBlank()) append("  ·  ").append(item.author)
                }
            }
            box.addView(infoText)

            val progressHint = TextView(context).apply {
                setTextColor(Color.parseColor("#60A5FA"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6), 0, dp(6), dp(6))
                visibility = View.GONE
            }
            box.addView(progressHint)

            val actionScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                clipChildren = false
                clipToPadding = false
            }
            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            actionScroll.addView(actionRow)

            val applyLabel = if (item.isLive) "设为应用页动态壁纸" else "设为应用页壁纸"
            val btnApply = makePill(applyLabel, isTopBar = false, selectedProvider = { true }) {
                progressHint.visibility = View.VISIBLE
                progressHint.text = if (item.isLive) "正在下载动态视频壁纸…" else "正在下载高清原图并设置…"
                uiScope.launch {
                    val res = WallpaperRepository.applyToDesktopWallpaper(context, host, item) { msg ->
                        uiScope.launch {
                            progressHint.visibility = View.VISIBLE
                            progressHint.text = msg
                        }
                    }
                    progressHint.visibility = View.GONE
                    res.onSuccess { msg -> host.showToast(msg) }
                        .onFailure { err -> host.showToast("设置失败：${err.message}") }
                }
            }
            val btnSave = makePill(if (item.isLive) "保存动态视频到本机" else "保存原图到本机", isTopBar = false) {
                progressHint.visibility = View.VISIBLE
                progressHint.text = "正在保存至本机相册…"
                uiScope.launch {
                    val res = WallpaperRepository.saveToLocal(context, host, item)
                    progressHint.visibility = View.GONE
                    res.onSuccess { path -> host.showToast("已保存：$path") }
                        .onFailure { err -> host.showToast("保存失败：${err.message}") }
                }
            }
            var favNow = WallpaperRepository.isFavorite(item.id)
            lateinit var btnFav: TextView
            btnFav = makePill(if (favNow) "★ 已收藏" else "☆ 收藏壁纸", isTopBar = false, selectedProvider = { favNow }) {
                favNow = WallpaperRepository.toggleFavorite(host, item)
                btnFav.text = if (favNow) "★ 已收藏" else "☆ 收藏壁纸"
                btnFav.background = pillDrawable(favNow, btnFav.isFocused)
                host.showToast(if (favNow) "已收藏到「我的 · 收藏/下载」" else "已取消收藏")
                loadCurrent(false)
            }
            val btnClose = makePill("关闭预览", isTopBar = false) {
                stopPreviewVideo()
                overlay.visibility = View.GONE
                lastFocusedCard?.requestFocus()
            }
            actionRow.addView(btnApply)
            actionRow.addView(btnSave)
            actionRow.addView(btnFav)
            actionRow.addView(btnClose)
            box.addView(actionScroll)
            btnApply.post { btnApply.requestFocus() }

            // 静态图异步加载大图；动态图先垫缩略图等待 VideoView 首帧渲染
            WallpaperRepository.thumbCache.get(item.thumbUrl)?.let { fullImg.setImageBitmap(it) }
            if (!item.isLive) {
                uiScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        runCatching {
                            val bytes = WallpaperRepository.fetchBytes(item.fullUrl, item.referer)
                            WallpaperRepository.decodeScaledBitmap(bytes, if (host.isLowEndDevice) 1280 else 1920)
                        }.getOrNull()
                    }
                    loadingBar.visibility = View.GONE
                    if (bmp != null) fullImg.setImageBitmap(bmp)
                }
            }
        }

        val thumbJobs = mutableListOf<Job>()

        fun renderGrid(items: List<WallpaperItem>) {
            // 翻页/切换分类时立即取消上一页未完成的缩略图下载，防止占满并发队列拖慢当前页
            thumbJobs.forEach { it.cancel() }
            thumbJobs.clear()
            gridContainer.removeAllViews()
            if (items.isEmpty()) {
                gridContainer.addView(
                    TextView(context).apply {
                        text = if (currentSource == WallpaperSource.MINE) {
                            "暂无收藏或已下载壁纸。长按任意壁纸卡片即可收藏 ★，下载或设为壁纸也会自动收录在这里。"
                        } else {
                            "当前条件暂无壁纸，请点击「手动刷新」或切换平台重试"
                        }
                        setTextColor(Color.parseColor("#9AA4B2"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setPadding(dp(12), dp(32), dp(12), dp(32))
                    },
                )
                return
            }

            val cols = if (host.isCompactUi) 2 else if (currentOrientation == OrientationFilter.PORTRAIT) 5 else 4
            val cardHeight = if (currentOrientation == OrientationFilter.PORTRAIT) dp(230) else dp(155)
            val gap = dp(10)

            items.chunked(cols).forEach { rowItems ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = gap }
                }
                for (colIdx in 0 until cols) {
                    val item = rowItems.getOrNull(colIdx)
                    if (item == null) {
                        row.addView(
                            View(context).apply {
                                layoutParams = LinearLayout.LayoutParams(0, cardHeight, 1f).apply {
                                    if (colIdx < cols - 1) rightMargin = gap
                                }
                            },
                        )
                        continue
                    }

                    val cardBgIdle = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor("#151B26"))
                        setStroke(dp(1), Color.parseColor("#1FFFFFFF"))
                    }
                    val cardBgFocus = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor("#1D2636"))
                        setStroke(dp(2), Color.parseColor("#60A5FA"))
                    }

                    val starBadge = TextView(context).apply {
                        text = "★"
                        setTextColor(Color.parseColor("#FACC15"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(8).toFloat()
                            setColor(Color.parseColor("#B3000000"))
                        }
                        visibility = if (WallpaperRepository.isFavorite(item.id)) View.VISIBLE else View.GONE
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.START,
                        ).apply {
                            topMargin = dp(6)
                            leftMargin = dp(6)
                        }
                    }

                    val card = FrameLayout(context).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        isLongClickable = true
                        clipToOutline = true
                        background = cardBgIdle
                        layoutParams = LinearLayout.LayoutParams(0, cardHeight, 1f).apply {
                            if (colIdx < cols - 1) rightMargin = gap
                        }
                        setPadding(dp(2), dp(2), dp(2), dp(2))
                        setOnFocusChangeListener { v, hasFocus ->
                            v.background = if (hasFocus) cardBgFocus else cardBgIdle
                            v.animate().scaleX(if (hasFocus) 1.03f else 1f).scaleY(if (hasFocus) 1.03f else 1f).setDuration(110).start()
                        }
                        setOnClickListener {
                            lastFocusedCard = this
                            showPreview(item)
                        }
                        setOnLongClickListener {
                            val nowFav = WallpaperRepository.toggleFavorite(host, item)
                            starBadge.visibility = if (nowFav) View.VISIBLE else View.GONE
                            host.showToast(if (nowFav) "★ 已收藏「${item.title}」" else "已取消收藏「${item.title}」")
                            if (currentSource == WallpaperSource.MINE) {
                                loadCurrent(false)
                            }
                            true
                        }
                    }

                    val iv = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT,
                        )
                    }
                    card.addView(iv)
                    card.addView(starBadge)

                    // 右上角分辨率 / 已下载角标
                    val badgeRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.END,
                        ).apply {
                            topMargin = dp(6)
                            rightMargin = dp(6)
                        }
                    }
                    if (item.downloaded || WallpaperRepository.isDownloaded(item.id)) {
                        badgeRow.addView(
                            TextView(context).apply {
                                text = "已下载"
                                setTextColor(Color.WHITE)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                                typeface = Typeface.DEFAULT_BOLD
                                setPadding(dp(5), dp(2), dp(5), dp(2))
                                background = GradientDrawable().apply {
                                    cornerRadius = dp(6).toFloat()
                                    setColor(Color.parseColor("#CC16A34A"))
                                }
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                ).apply { rightMargin = dp(4) }
                            },
                        )
                    }
                    badgeRow.addView(
                        TextView(context).apply {
                            text = item.resolutionText
                            setTextColor(Color.WHITE)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(dp(6), dp(2), dp(6), dp(2))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(6).toFloat()
                                setColor(if (item.isLive) Color.parseColor("#CCEA580C") else Color.parseColor("#AA000000"))
                            }
                        },
                    )
                    card.addView(badgeRow)

                    val caption = TextView(context).apply {
                        text = item.title
                        setTextColor(Color.parseColor("#F3F4F6"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(8), dp(5), dp(8), dp(5))
                        setBackgroundColor(Color.parseColor("#A6080B12"))
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM,
                        )
                    }
                    card.addView(caption)
                    row.addView(card)

                    val cached = WallpaperRepository.thumbCache.get(item.thumbUrl)
                    if (cached != null && !cached.isRecycled) {
                        iv.setImageBitmap(cached)
                    } else {
                        val targetSide = if (host.isLowEndDevice) 360 else 480
                        thumbJobs += uiScope.launch {
                            val bmp = withContext(Dispatchers.IO) {
                                runCatching {
                                    WallpaperRepository.loadThumbnailBitmap(context, item.thumbUrl, item.referer, targetSide)
                                }.getOrNull()
                            }
                            if (bmp != null && !bmp.isRecycled) {
                                iv.setImageBitmap(bmp)
                            }
                        }
                    }
                }
                gridContainer.addView(row)
            }

            if (currentSource != WallpaperSource.MINE) {
                val pagerRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    clipChildren = false
                    clipToPadding = false
                    setPadding(dp(6), dp(10), dp(6), dp(14))
                }
                if (currentPage > 1) {
                    pagerRow.addView(
                        makePill("← 上一页", isTopBar = false) {
                            currentPage = (currentPage - 1).coerceAtLeast(1)
                            WallpaperRepository.setPageFor(currentSource, currentPage)
                            gridScroll.scrollTo(0, 0)
                            loadCurrent(false)
                        },
                    )
                }
                pagerRow.addView(
                    makePill("下一页 →", isTopBar = false, selectedProvider = { true }) {
                        currentPage += 1
                        WallpaperRepository.setPageFor(currentSource, currentPage)
                        gridScroll.scrollTo(0, 0)
                        loadCurrent(false)
                    },
                )
                pagerRow.addView(
                    makePill("手动刷新", isTopBar = false) {
                        gridScroll.scrollTo(0, 0)
                        loadCurrent(true)
                    },
                )
                gridContainer.addView(pagerRow)
            }
        }

        loadCurrent = { forceRefresh ->
            WallpaperRepository.lastSource = currentSource
            WallpaperRepository.setSubCatFor(currentSource, currentSubCat)
            WallpaperRepository.lastOrientation = currentOrientation
            WallpaperRepository.setPageFor(currentSource, currentPage)
            refreshTopPillStyles()

            val subLabel = WallpaperRepository.subCategoriesFor(currentSource)
                .firstOrNull { it.key == currentSubCat }?.label.orEmpty()

            val cachedList = if (!forceRefresh) {
                WallpaperRepository.getCached(currentSource, currentSubCat, currentOrientation, currentPage)
            } else null

            if (cachedList != null) {
                spinner.visibility = View.GONE
                statusText.text = "${currentSource.label} · $subLabel · 第 $currentPage 页 · 共 ${cachedList.size} 张（长按收藏 ★，已缓存）"
                renderGrid(cachedList)
            } else {
                spinner.visibility = View.VISIBLE
                statusText.text = "正在加载「${currentSource.label} · $subLabel」…"
                uiScope.launch {
                    if (forceRefresh) {
                        WallpaperRepository.invalidate(currentSource, currentSubCat, currentOrientation, currentPage)
                    }
                    val res = runCatching {
                        WallpaperRepository.fetch(host, currentSource, currentSubCat, currentOrientation, currentPage, forceRefresh)
                    }
                    spinner.visibility = View.GONE
                    res.onSuccess { list ->
                        statusText.text = if (currentSource == WallpaperSource.MINE) {
                            "我的壁纸（$subLabel）· 共 ${list.size} 张 · 长按卡片可取消收藏"
                        } else {
                            "${currentSource.label} · $subLabel · 第 $currentPage 页 · 共 ${list.size} 张（长按卡片收藏 ★）"
                        }
                        renderGrid(list)
                    }.onFailure { err ->
                        val hint = if (currentSource == WallpaperSource.WALLHAVEN || currentSource == WallpaperSource.PIXIV) {
                            "（海外壁纸源需网络可达，可优先切换「国内4K」或「必应4K」直连秒开）"
                        } else ""
                        statusText.text = "抓取失败：${err.message ?: "网络异常"}$hint"
                        renderGrid(emptyList())
                    }
                }
            }
        }

        WallpaperSource.entries.forEach { src ->
            val p = makePill(src.label, selectedProvider = { currentSource == src }) {
                if (currentSource != src) {
                    currentSource = src
                    currentSubCat = WallpaperRepository.currentSubCatFor(src)
                    currentPage = WallpaperRepository.currentPageFor(src)
                    rebuildSubCategoryBar()
                    gridScroll.scrollTo(0, 0)
                    loadCurrent(false)
                }
            }
            sourcePills[src] = p
            topBar.addView(p)
        }

        topBar.addView(
            View(context).apply {
                setBackgroundColor(Color.parseColor("#33FFFFFF"))
                layoutParams = LinearLayout.LayoutParams(dp(1), dp(20)).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(12)
                }
            },
        )

        OrientationFilter.entries.forEach { ori ->
            val p = makePill(ori.label, selectedProvider = { currentOrientation == ori }) {
                if (currentOrientation != ori) {
                    currentOrientation = ori
                    currentPage = 1
                    WallpaperRepository.setPageFor(currentSource, 1)
                    gridScroll.scrollTo(0, 0)
                    loadCurrent(false)
                }
            }
            orientPills[ori] = p
            topBar.addView(p)
        }

        topBar.addView(
            View(context).apply {
                setBackgroundColor(Color.parseColor("#33FFFFFF"))
                layoutParams = LinearLayout.LayoutParams(dp(1), dp(20)).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(12)
                }
            },
        )

        topBar.addView(
            makePill("◀") {
                if (currentSource == WallpaperSource.MINE) return@makePill
                if (currentPage > 1) {
                    currentPage -= 1
                    gridScroll.scrollTo(0, 0)
                    loadCurrent(false)
                } else {
                    host.showToast("已经是第 1 页了")
                }
            },
        )
        pageLabelPill = TextView(context).apply {
            text = "$currentPage"
            setTextColor(Color.parseColor("#9AA4B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(2), 0, dp(8), 0)
        }
        topBar.addView(pageLabelPill)
        topBar.addView(
            makePill("▶") {
                if (currentSource == WallpaperSource.MINE) return@makePill
                currentPage += 1
                gridScroll.scrollTo(0, 0)
                loadCurrent(false)
            },
        )
        topBar.addView(
            makePill("↻") {
                gridScroll.scrollTo(0, 0)
                loadCurrent(true)
            },
        )

        rebuildSubCategoryBar()
        loadCurrent(false)
        return root
    }

    override fun onBackPressed(): Boolean {
        val ov = previewOverlay
        if (ov != null && ov.visibility == View.VISIBLE) {
            runCatching { activePreviewVideo?.stopPlayback() }
            activePreviewVideo = null
            ov.visibility = View.GONE
            lastFocusedCard?.requestFocus()
            return true
        }
        return false
    }

    override fun onDestroy() {
        runCatching { activePreviewVideo?.stopPlayback() }
        activePreviewVideo = null
        scope?.cancel()
        scope = null
        previewOverlay = null
        lastFocusedCard = null
    }
}
