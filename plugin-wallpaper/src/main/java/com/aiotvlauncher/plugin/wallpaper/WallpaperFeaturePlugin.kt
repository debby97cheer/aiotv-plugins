package com.aiotvlauncher.plugin.wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.aiotvlauncher.plugin.sdk.AioPlayRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AioTVLauncher 高清壁纸插件 v1.1.0（严格遵循 SDK v1 纯 View 协议，零 Jetpack Compose 耦合）。
 */
class WallpaperFeaturePlugin : AioFeaturePlugin {

    override val id: String = "official.wallpaper"
    override val tabLabel: String = "壁纸"
    override val version: String = "1.1.1"
    override val author: String = "AioTV Official"
    override val description: String = "微软必应4K、Wallhaven、Pixiv二次元与真·动态航拍视频壁纸，支持缓存、翻页、保存本机与一键设为应用页壁纸"

    private var scope: CoroutineScope? = null
    private var previewOverlay: FrameLayout? = null
    private var lastFocusedCard: View? = null

    override fun createView(context: Context, host: AioHostContext): View {
        scope?.cancel()
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = uiScope

        var currentSource = WallpaperRepository.lastSource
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

        // ── 顶部控制条（clipChildren=false + 内边距，彻底消除焦点放大白框被裁切） ──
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
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        topScroll.addView(topBar)
        mainCol.addView(topScroll)

        // 状态与翻页信息条
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(6))
        }
        val spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
        }
        val statusText = TextView(context).apply {
            setTextColor(Color.parseColor("#9AA4B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(8), 0, 0, 0)
            text = "正在加载高清壁纸…"
        }
        statusRow.addView(spinner)
        statusRow.addView(statusText)
        mainCol.addView(statusRow)

        // ── 壁纸网格滚动画布（必须保持 clipChildren=true，严格建立按钮安全区，滑动绝不盖住顶部按钮） ──
        val gridScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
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

        // ── 全屏预览浮层 ──
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F2080B12"))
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isFocusable = true
                isFocusableInTouchMode = true
                background = pillDrawable(selectedProvider(), false)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(8) }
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
        lateinit var pageLabelPill: TextView

        fun refreshTopPillStyles() {
            sourcePills.forEach { (src, tv) -> tv.background = pillDrawable(src == currentSource, tv.isFocused) }
            orientPills.forEach { (ori, tv) -> tv.background = pillDrawable(ori == currentOrientation, tv.isFocused) }
            pageLabelPill.text = "第 $currentPage 页"
        }

        fun showPreview(item: WallpaperItem) {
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

            val imgHolder = FrameLayout(context).apply {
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
            imgHolder.addView(fullImg)
            imgHolder.addView(loadingBar)
            box.addView(imgHolder)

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

            // 操作按钮栏（clipChildren=false + 内边距，焦点白框完整显示）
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
                progressHint.text = if (item.isLive) "正在准备下载动态视频壁纸…" else "正在下载高清原图并设置…"
                uiScope.launch {
                    val res = WallpaperRepository.applyToDesktopWallpaper(context, item) { msg ->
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
                    val res = WallpaperRepository.saveToLocal(context, item)
                    progressHint.visibility = View.GONE
                    res.onSuccess { path -> host.showToast("已保存：$path") }
                        .onFailure { err -> host.showToast("保存失败：${err.message}") }
                }
            }
            actionRow.addView(btnApply)
            actionRow.addView(btnSave)
            if (item.isLive && !item.videoUrl.isNullOrBlank()) {
                val btnPlay = makePill("全屏预览动态视频", isTopBar = false) {
                    host.openPlayer(
                        AioPlayRequest(
                            title = item.title,
                            url = item.videoUrl,
                            backdropUrl = item.thumbUrl,
                            lineName = "动态航拍",
                        ),
                    )
                }
                actionRow.addView(btnPlay)
            }
            val btnClose = makePill("关闭预览", isTopBar = false) {
                overlay.visibility = View.GONE
                lastFocusedCard?.requestFocus()
            }
            actionRow.addView(btnClose)
            box.addView(actionScroll)
            btnApply.post { btnApply.requestFocus() }

            // 异步加载大图
            WallpaperRepository.thumbCache.get(item.thumbUrl)?.let { fullImg.setImageBitmap(it) }
            uiScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        val previewUrl = if (item.isLive) item.fullUrl else item.fullUrl
                        val bytes = WallpaperRepository.fetchBytes(previewUrl, item.referer)
                        WallpaperRepository.decodeScaledBitmap(bytes, if (host.isLowEndDevice) 1280 else 1920)
                    }.getOrNull()
                }
                loadingBar.visibility = View.GONE
                if (bmp != null) fullImg.setImageBitmap(bmp)
            }
        }

        lateinit var loadCurrent: (Boolean) -> Unit

        fun renderGrid(items: List<WallpaperItem>) {
            gridContainer.removeAllViews()
            if (items.isEmpty()) {
                gridContainer.addView(
                    TextView(context).apply {
                        text = "当前条件暂无壁纸，请点击「手动刷新」或切换平台重试"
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

                    val card = FrameLayout(context).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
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
                    }

                    val iv = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT,
                        )
                    }
                    card.addView(iv)

                    val badge = TextView(context).apply {
                        text = item.resolutionText
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(6).toFloat()
                            setColor(if (item.isLive) Color.parseColor("#CCEA580C") else Color.parseColor("#AA000000"))
                        }
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.END,
                        ).apply {
                            topMargin = dp(6)
                            rightMargin = dp(6)
                        }
                    }
                    card.addView(badge)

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
                        uiScope.launch {
                            val bmp = withContext(Dispatchers.IO) {
                                runCatching {
                                    val bytes = WallpaperRepository.fetchBytes(item.thumbUrl, item.referer)
                                    WallpaperRepository.decodeScaledBitmap(bytes, if (host.isLowEndDevice) 420 else 640)
                                }.getOrNull()
                            }
                            if (bmp != null) {
                                WallpaperRepository.thumbCache.put(item.thumbUrl, bmp)
                                iv.setImageBitmap(bmp)
                            }
                        }
                    }
                }
                gridContainer.addView(row)
            }

            // 网格底部翻页条（方便往下滑到底直接点下一页/上一页/刷新）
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

        loadCurrent = { forceRefresh ->
            WallpaperRepository.lastSource = currentSource
            WallpaperRepository.lastOrientation = currentOrientation
            WallpaperRepository.setPageFor(currentSource, currentPage)
            refreshTopPillStyles()

            val cachedList = if (!forceRefresh) {
                WallpaperRepository.getCached(currentSource, currentOrientation, currentPage)
            } else null

            if (cachedList != null) {
                spinner.visibility = View.GONE
                statusText.text = "${currentSource.label} · ${currentOrientation.label} · 第 $currentPage 页 · 共 ${cachedList.size} 张（已缓存，点「手动刷新」可重新拉取）"
                renderGrid(cachedList)
            } else {
                spinner.visibility = View.VISIBLE
                statusText.text = "正在抓取「${currentSource.label} · ${currentOrientation.label}」第 $currentPage 页…"
                uiScope.launch {
                    if (forceRefresh) {
                        WallpaperRepository.invalidate(currentSource, currentOrientation, currentPage)
                    }
                    val res = runCatching {
                        WallpaperRepository.fetch(currentSource, currentOrientation, currentPage, forceRefresh)
                    }
                    spinner.visibility = View.GONE
                    res.onSuccess { list ->
                        statusText.text = "${currentSource.label} · ${currentOrientation.label} · 第 $currentPage 页 · 共 ${list.size} 张（点击预览 / 保存 / 设为应用壁纸）"
                        renderGrid(list)
                    }.onFailure { err ->
                        statusText.text = "抓取失败：${err.message ?: "网络异常"}，可点击「手动刷新」或切换其他壁纸源"
                        renderGrid(emptyList())
                    }
                }
            }
        }

        // 填充平台胶囊
        WallpaperSource.entries.forEach { src ->
            val p = makePill(src.label, selectedProvider = { currentSource == src }) {
                if (currentSource != src) {
                    currentSource = src
                    currentPage = WallpaperRepository.currentPageFor(src)
                    gridScroll.scrollTo(0, 0)
                    loadCurrent(false)
                }
            }
            sourcePills[src] = p
            topBar.addView(p)
        }

        // 分隔线
        topBar.addView(
            View(context).apply {
                setBackgroundColor(Color.parseColor("#33FFFFFF"))
                layoutParams = LinearLayout.LayoutParams(dp(1), dp(20)).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(12)
                }
            },
        )

        // 横竖屏过滤胶囊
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

        // 分隔线
        topBar.addView(
            View(context).apply {
                setBackgroundColor(Color.parseColor("#33FFFFFF"))
                layoutParams = LinearLayout.LayoutParams(dp(1), dp(20)).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(12)
                }
            },
        )

        // 顶部翻页与手动刷新按钮
        topBar.addView(
            makePill("上一页") {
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
            text = "第 $currentPage 页"
            setTextColor(Color.parseColor("#9AA4B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(4), 0, dp(10), 0)
        }
        topBar.addView(pageLabelPill)
        topBar.addView(
            makePill("下一页") {
                currentPage += 1
                gridScroll.scrollTo(0, 0)
                loadCurrent(false)
            },
        )
        topBar.addView(
            makePill("手动刷新") {
                gridScroll.scrollTo(0, 0)
                loadCurrent(true)
            },
        )

        loadCurrent(false)
        return root
    }

    override fun onBackPressed(): Boolean {
        val ov = previewOverlay
        if (ov != null && ov.visibility == View.VISIBLE) {
            ov.visibility = View.GONE
            lastFocusedCard?.requestFocus()
            return true
        }
        return false
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        previewOverlay = null
        lastFocusedCard = null
        // 注意：保留 WallpaperRepository 里的列表与缩略图缓存，切回壁纸 Tab 秒出不重复刷新
    }
}
