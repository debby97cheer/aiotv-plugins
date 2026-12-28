package com.aiotvlauncher.plugin.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.LruCache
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
 * AioTVLauncher 高清壁纸插件（严格遵循 SDK v1 纯 View 协议，零 Jetpack Compose 耦合）。
 */
class WallpaperFeaturePlugin : AioFeaturePlugin {

    override val id: String = "official.wallpaper"
    override val tabLabel: String = "壁纸"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "微软必应4K、Wallhaven、Pixiv二次元与4K动态航拍壁纸，支持保存本机与一键设为应用页壁纸"

    private var scope: CoroutineScope? = null
    private var previewOverlay: FrameLayout? = null
    private var lastFocusedCard: View? = null

    private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    override fun createView(context: Context, host: AioHostContext): View {
        scope?.cancel()
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = uiScope

        var currentSource = WallpaperSource.BING
        var currentOrientation = OrientationFilter.ALL
        var currentPage = 1

        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
        ).toInt()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#0A0D14"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(20), dp(10), dp(20), dp(12))
        }
        root.addView(mainCol)

        // ── 顶部控制条（平台 + 横竖屏 + 翻页） ──
        val topScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topScroll.addView(topBar)
        mainCol.addView(topScroll)

        // 状态/加载提示条
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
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

        // ── 壁纸网格滚动画布 ──
        val gridScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val gridContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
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
                    v.animate().scaleX(if (hasFocus) 1.05f else 1f).scaleY(if (hasFocus) 1.05f else 1f).setDuration(100).start()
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

        fun refreshTopPillStyles() {
            sourcePills.forEach { (src, tv) -> tv.background = pillDrawable(src == currentSource, tv.isFocused) }
            orientPills.forEach { (ori, tv) -> tv.background = pillDrawable(ori == currentOrientation, tv.isFocused) }
        }

        fun showPreview(item: WallpaperItem) {
            overlay.removeAllViews()
            overlay.visibility = View.VISIBLE

            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), dp(20))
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

            // 信息栏
            val infoText = TextView(context).apply {
                setTextColor(Color.parseColor("#E5E7EB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(12), dp(4), dp(10))
                text = buildString {
                    append(item.title)
                    append("  ·  ").append(item.source)
                    append("  ·  ").append(item.resolutionText)
                    if (item.author.isNotBlank()) append("  ·  ").append(item.author)
                }
            }
            box.addView(infoText)

            // 操作按钮栏
            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val btnApply = makePill("设为应用页壁纸", isTopBar = false, selectedProvider = { true }) {
                host.showToast("正在下载高清原图并设为应用桌面壁纸…")
                uiScope.launch {
                    val res = WallpaperRepository.applyToDesktopWallpaper(context, item)
                    res.onSuccess { msg -> host.showToast(msg) }
                        .onFailure { err -> host.showToast("设置失败：${err.message}") }
                }
            }
            val btnSave = makePill(if (item.isLive) "保存 4K 视频到本机" else "保存原图到本机", isTopBar = false) {
                host.showToast("正在保存至本机相册…")
                uiScope.launch {
                    val res = WallpaperRepository.saveToLocal(context, item)
                    res.onSuccess { path -> host.showToast("已保存：$path") }
                        .onFailure { err -> host.showToast("保存失败：${err.message}") }
                }
            }
            actionRow.addView(btnApply)
            actionRow.addView(btnSave)
            if (item.isLive && !item.videoUrl.isNullOrBlank()) {
                val btnPlay = makePill("全屏预览动态 4K", isTopBar = false) {
                    host.openPlayer(
                        AioPlayRequest(
                            title = item.title,
                            url = item.videoUrl,
                            backdropUrl = item.thumbUrl,
                            lineName = "4K 动态航拍",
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
            box.addView(actionRow)
            btnApply.post { btnApply.requestFocus() }

            // 异步加载大图
            thumbCache.get(item.thumbUrl)?.let { fullImg.setImageBitmap(it) }
            uiScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        val previewUrl = if (item.isLive && item.fullUrl.endsWith(".mov", true)) item.thumbUrl else item.fullUrl
                        val bytes = WallpaperRepository.fetchBytes(previewUrl, item.referer)
                        WallpaperRepository.decodeScaledBitmap(bytes, if (host.isLowEndDevice) 1280 else 1920)
                    }.getOrNull()
                }
                loadingBar.visibility = View.GONE
                if (bmp != null) fullImg.setImageBitmap(bmp)
            }
        }

        fun renderGrid(items: List<WallpaperItem>) {
            gridContainer.removeAllViews()
            if (items.isEmpty()) {
                gridContainer.addView(
                    TextView(context).apply {
                        text = "当前条件暂无壁纸，请切换平台或方向重试"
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

                    // 右上角分辨率/动态角标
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

                    // 底部标题条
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

                    // 异步加载缩略图（命中 LRU 直接复用）
                    val cached = thumbCache.get(item.thumbUrl)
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
                                thumbCache.put(item.thumbUrl, bmp)
                                iv.setImageBitmap(bmp)
                            }
                        }
                    }
                }
                gridContainer.addView(row)
            }
        }

        fun loadCurrent() {
            spinner.visibility = View.VISIBLE
            statusText.text = "正在抓取「${currentSource.label} · ${currentOrientation.label}」第 $currentPage 页…"
            refreshTopPillStyles()
            uiScope.launch {
                val res = runCatching { WallpaperRepository.fetch(currentSource, currentOrientation, currentPage) }
                spinner.visibility = View.GONE
                res.onSuccess { list ->
                    statusText.text = "${currentSource.label} · ${currentOrientation.label} · 第 $currentPage 页 · 共 ${list.size} 张（点击预览 / 保存 / 设为应用壁纸）"
                    renderGrid(list)
                }.onFailure { err ->
                    statusText.text = "抓取失败：${err.message ?: "网络异常"}，可切换其他壁纸源重试"
                    renderGrid(emptyList())
                }
            }
        }

        // 填充平台胶囊
        WallpaperSource.entries.forEach { src ->
            val p = makePill(src.label, selectedProvider = { currentSource == src }) {
                if (currentSource != src) {
                    currentSource = src
                    currentPage = 1
                    loadCurrent()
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
                    loadCurrent()
                }
            }
            orientPills[ori] = p
            topBar.addView(p)
        }

        // 换一批 / 下一页
        topBar.addView(
            makePill("换一批") {
                currentPage = if (currentPage >= 5) 1 else currentPage + 1
                loadCurrent()
            },
        )

        loadCurrent()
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
        thumbCache.evictAll()
    }
}
