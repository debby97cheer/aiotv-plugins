package com.aiotv.xhs

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

/**
 * 小红书大屏原生瀑布流插件（路线 A：原生多列瀑布流 + 隐藏 WebView 自动签名防失效）。
 */
class XhsPlugin : AioFeaturePlugin {

    override val id: String = "com.aiotv.xhs"
    override val tabLabel: String = "小红书"
    override val version: String = "1.2.0"
    override val author: String = "Community"
    override val description: String =
        "小红书大屏原生瀑布流：隐藏 WebView 自动签名防失效、多频道发现流、关键词搜索、图文分屏画廊、视频直连 Media3 与官方扫码登录"

    private var scope: CoroutineScope? = null
    private var slideshowJob: Job? = null
    private var loginWatchJob: Job? = null
    private var engine: XhsWebEngine? = null

    private var appContext: Context? = null
    private var hostRef: AioHostContext? = null

    private var rootFrame: FrameLayout? = null
    private var hiddenWebHolder: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private var waterfallRow: LinearLayout? = null
    private var statusBanner: TextView? = null
    private var loadMoreBtn: TextView? = null
    private var loginStatusBtn: TextView? = null
    private val channelButtons = HashMap<String, TextView>()

    private var activeChannel: XhsChannel = XhsChannels.ALL.first()
    private var currentSearchKeyword: String = ""
    private var searchPage: Int = 1
    private var cursorScore: String = ""
    private var isLoading: Boolean = false

    private val displayedIds = HashSet<String>()
    private var columnViews: Array<LinearLayout> = emptyArray()
    private var columnHeights: FloatArray = FloatArray(0)
    private var columnCount: Int = 4

    // 顶栏沉浸状态防抖
    private var topBarHiddenState: Boolean = false
    private var suppressHideUntilMs: Long = 0L

    companion object {
        private const val COLOR_XHS_RED = 0xFFFF2442.toInt()
        private const val COLOR_XHS_RED_DARK = 0xFFD91B36.toInt()
        private const val COLOR_CARD_BG = 0xA6121722.toInt()
        private const val COLOR_CARD_ALT = 0xBF1B2233.toInt()
        private const val COLOR_CARD_FOCUS = 0xE6261C29.toInt()
        private const val COLOR_BORDER_IDLE = 0x55475569.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF8FAFC.toInt()
        private const val COLOR_TEXT_SUB = 0xFFA8B3C7.toInt()
    }

    override fun createView(context: Context, host: AioHostContext): View {
        appContext = context.applicationContext
        hostRef = host
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        XhsImageLoader.init(host.isLowEndDevice)
        setHostTopBarHidden(false)

        columnCount = if (host.isCompactUi) 2 else 4
        if (engine == null) {
            engine = XhsWebEngine(context)
        }

        val frame = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootFrame = frame

        // 1280x720 标准桌面离屏 WebView 容器（平移到屏幕外而非 1x1，确保触底翻页与 SPA 弹窗 100% 正常工作）
        val webHolder = FrameLayout(context).apply {
            alpha = 0f
            translationX = -4000f
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = FrameLayout.LayoutParams(1280, 720)
        }
        attachWebViewTo(webHolder)
        hiddenWebHolder = webHolder
        frame.addView(webHolder)

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(context, if (host.isCompactUi) 12 else 40)
            val padV = dp(context, if (host.isCompactUi) 8 else 14)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 顶部频道栏 + 搜索/扫码登录按钮
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 10) }
        }

        val brand = TextView(context).apply {
            text = "小红书"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            val ph = dp(context, 10)
            val pv = dp(context, 6)
            setPadding(ph, pv, ph, pv)
            background = rounded(context, COLOR_XHS_RED, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(context, 10) }
        }
        topBar.addView(brand)

        val hScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val chRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        channelButtons.clear()
        XhsChannels.ALL.forEachIndexed { idx, ch ->
            val btn = makePill(
                ctx = context,
                text = ch.label,
                active = ch.id == activeChannel.id && currentSearchKeyword.isBlank(),
                onUp = {
                    restoreTopBarSafely(null)
                    host.returnToTopNav()
                },
                onFocus = { restoreTopBarSafely(channelButtons[ch.id]) },
            ) {
                currentSearchKeyword = ""
                activeChannel = ch
                updateChannelHighlight()
                loadFeed(reset = true)
            }.apply {
                id = View.generateViewId()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = dp(context, 8) }
            }
            channelButtons[ch.id] = btn
            chRow.addView(btn)
        }
        hScroll.addView(chRow)
        topBar.addView(hScroll)

        // 右侧：搜索 & 扫码登录/验证
        val btnSearch = makePill(
            ctx = context,
            text = "搜索",
            active = false,
            onUp = {
                restoreTopBarSafely(null)
                host.returnToTopNav()
            },
            onFocus = { restoreTopBarSafely(null) },
        ) { showSearchDialog(context) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 10) }
        }
        topBar.addView(btnSearch)

        val loggedIn = engine?.hasLoginCookie() == true
        val btnLogin = makePill(
            ctx = context,
            text = if (loggedIn) "已登录 · 切换" else "扫码登录",
            active = !loggedIn,
            onUp = {
                restoreTopBarSafely(null)
                host.returnToTopNav()
            },
            onFocus = { restoreTopBarSafely(null) },
        ) { openWebLoginOrCaptchaOverlay(context) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 8) }
        }
        loginStatusBtn = btnLogin
        topBar.addView(btnLogin)
        mainCol.addView(topBar)

        // 状态提示条
        val banner = TextView(context).apply {
            text = "正在初始化小红书引擎并加载瀑布流..."
            setTextColor(COLOR_TEXT_SUB)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(context, 2), 0, 0, dp(context, 8))
        }
        statusBanner = banner
        mainCol.addView(banner)

        // 瀑布流滚动容器
        val scroll = ScrollView(context).apply {
            attachImmersiveScroll(this, context)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scrollInner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val wfRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        waterfallRow = wfRow
        initWaterfallColumns(context)
        scrollInner.addView(wfRow)

        val moreBtn = makePill(context, "加载更多笔记", active = false) {
            loadFeed(reset = false)
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 14)
                bottomMargin = dp(context, 16)
            }
        }
        loadMoreBtn = moreBtn
        scrollInner.addView(moreBtn)

        scroll.addView(scrollInner)
        mainCol.addView(scroll)
        frame.addView(mainCol)

        // 详情 / 登录 / 搜索浮层
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(0xD9070910.toInt())
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        overlayContainer = overlay
        frame.addView(overlay)

        // 首次自动拉取首屏瀑布流
        loadFeed(reset = true)
        return frame
    }

    override fun onBackPressed(): Boolean {
        val ov = overlayContainer
        if (ov != null && ov.visibility == View.VISIBLE) {
            closeOverlay()
            return true
        }
        setHostTopBarHidden(false)
        return false
    }

    override fun onDestroy() {
        setHostTopBarHidden(false)
        slideshowJob?.cancel()
        slideshowJob = null
        loginWatchJob?.cancel()
        loginWatchJob = null
        scope?.cancel()
        scope = null
        engine?.destroy()
        engine = null
        XhsImageLoader.clear()
        rootFrame = null
        hiddenWebHolder = null
        overlayContainer = null
        waterfallRow = null
        statusBanner = null
        loadMoreBtn = null
        loginStatusBtn = null
        channelButtons.clear()
    }

    private fun attachWebViewTo(target: ViewGroup) {
        val wv = engine?.webView ?: return
        (wv.parent as? ViewGroup)?.removeView(wv)
        target.addView(
            wv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun initWaterfallColumns(ctx: Context) {
        val row = waterfallRow ?: return
        row.removeAllViews()
        displayedIds.clear()
        val gap = dp(ctx, 12)
        columnHeights = FloatArray(columnCount) { 0f }
        columnViews = Array(columnCount) { idx ->
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = gap
                }
            }.also { row.addView(it) }
        }
    }

    private fun loadFeed(reset: Boolean) {
        if (isLoading) return
        val eng = engine ?: return
        val ctx = rootFrame?.context ?: return
        isLoading = true
        if (reset) {
            cursorScore = ""
            searchPage = 1
            initWaterfallColumns(ctx)
            loadMoreBtn?.visibility = View.GONE
        }
        val modeLabel = if (currentSearchKeyword.isNotBlank()) "搜索「$currentSearchKeyword」" else "频道「${activeChannel.label}」"
        statusBanner?.text = "正在加载 $modeLabel ..."

        scope?.launch {
            try {
                val cards: List<XhsNoteCard> = if (currentSearchKeyword.isNotBlank()) {
                    if (reset) eng.searchNotes(currentSearchKeyword) else eng.loadNextPage()
                } else {
                    if (reset) eng.loadChannelFeed(activeChannel.id, activeChannel.label)
                    else eng.loadNextPage()
                }

                updateLoginBadge()
                val fresh = cards.filter { displayedIds.add(it.id) }
                if (fresh.isEmpty() && displayedIds.isEmpty()) {
                    statusBanner?.text = "暂未获取到笔记（可能触发登录或滑块验证），可点击右上角「扫码登录 / 切换」检查。"
                } else if (fresh.isEmpty()) {
                    hostRef?.showToast("暂时没有更多新笔记了")
                } else {
                    appendCardsToWaterfall(ctx, fresh)
                    statusBanner?.text = "$modeLabel · 已加载 ${displayedIds.size} 条笔记（点击卡片查看多图/视频/评论/点赞收藏）"
                    loadMoreBtn?.visibility = View.VISIBLE
                }
            } catch (e: Throwable) {
                statusBanner?.text = "加载异常：${e.message}"
            } finally {
                isLoading = false
            }
        }
    }

    private fun appendCardsToWaterfall(ctx: Context, cards: List<XhsNoteCard>) {
        val navUpId = channelButtons[activeChannel.id]?.id ?: View.NO_ID
        val screenW = ctx.resources.displayMetrics.widthPixels
        val padTotal = dp(ctx, if (hostRef?.isCompactUi == true) 24 else 80) + dp(ctx, 12) * (columnCount - 1)
        val colWidthPx = ((screenW - padTotal) / columnCount).coerceAtLeast(dp(ctx, 140))

        for (card in cards) {
            // 放入当前最短的一列，形成标准错落瀑布流
            var targetCol = 0
            for (c in 1 until columnCount) {
                if (columnHeights[c] < columnHeights[targetCol]) targetCol = c
            }
            val isTopOfCol = columnViews[targetCol].childCount == 0
            val imgH = (colWidthPx / card.aspectRatio).toInt().coerceIn(dp(ctx, 120), dp(ctx, 320))
            val tile = buildNoteCardView(ctx, card, imgH).apply {
                if (isTopOfCol && navUpId != View.NO_ID) nextFocusUpId = navUpId
            }
            columnViews[targetCol].addView(tile)
            columnHeights[targetCol] += imgH + dp(ctx, 74)
        }
    }

    private fun buildNoteCardView(ctx: Context, card: XhsNoteCard, imgHeightPx: Int): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = focusableCardBg(ctx)
            val p = dp(ctx, 7)
            setPadding(p, p, p, p)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 12) }
            setOnClickListener { openNoteDetail(ctx, card) }
        }

        val imgFrame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, imgHeightPx)
        }
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(ctx, COLOR_CARD_ALT, 10)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        imgFrame.addView(iv)

        if (card.isVideo) {
            val badge = TextView(ctx).apply {
                text = "▶ 视频"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                val ph = dp(ctx, 7)
                val pv = dp(ctx, 3)
                setPadding(ph, pv, ph, pv)
                background = rounded(ctx, 0xB8000000.toInt(), 8)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = dp(ctx, 6)
                    marginEnd = dp(ctx, 6)
                }
            }
            imgFrame.addView(badge)
        }
        box.addView(imgFrame)

        box.addView(TextView(ctx).apply {
            text = card.title
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(ctx, 3), dp(ctx, 7), dp(ctx, 3), dp(ctx, 4))
        })

        val metaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 3), 0, dp(ctx, 3), dp(ctx, 2))
        }
        metaRow.addView(TextView(ctx).apply {
            text = card.author
            setTextColor(COLOR_TEXT_SUB)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        metaRow.addView(TextView(ctx).apply {
            text = "♥ ${card.likes}"
            setTextColor(0xFFFF6B81.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        box.addView(metaRow)

        scope?.launch {
            val bmp = XhsImageLoader.load(card.coverUrl, maxDim = 420)
            if (bmp != null) iv.setImageBitmap(bmp)
        }
        return box
    }

    // ──────────────────────── 笔记分屏详情（图文画廊 + 视频直连 Media3） ────────────────────────
    private fun openNoteDetail(ctx: Context, card: XhsNoteCard) {
        hostRef?.showToast("正在加载笔记详情...")
        scope?.launch {
            val detail = engine?.fetchNoteDetail(card) ?: return@launch
            showNoteDetailOverlay(ctx, detail)
        }
    }

    private fun showNoteDetailOverlay(ctx: Context, detail: XhsNoteDetail) {
        val ov = overlayContainer ?: return
        ov.removeAllViews()
        slideshowJob?.cancel()

        val images = detail.images
        var curImgIdx = 0
        var isSlideshow = false
        val compact = hostRef?.isCompactUi == true

        val ivMain = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(ctx, 0xFF0A0D14.toInt(), 12)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val imgCounterTv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setBackgroundColor(0x99000000.toInt())
            val p = dp(ctx, 8)
            setPadding(p, p / 2, p, p / 2)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(ctx, 10)
                marginEnd = dp(ctx, 10)
            }
        }

        fun showImageAt(idx: Int) {
            if (images.isEmpty()) return
            curImgIdx = ((idx % images.size) + images.size) % images.size
            imgCounterTv.text = "${curImgIdx + 1} / ${images.size}" + if (isSlideshow) " · 轮播中" else ""
            scope?.launch {
                val bmp = XhsImageLoader.load(images[curImgIdx], maxDim = 1280)
                if (bmp != null) ivMain.setImageBitmap(bmp)
            }
        }

        // 自定义容器覆写 dispatchKeyEvent，确保遥控器 ←/→ 在详情页随时可靠切图
        val rootCard = object : LinearLayout(ctx) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN && images.size > 1) {
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && findFocus() == ivMain) {
                        showImageAt(curImgIdx - 1)
                        return true
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && findFocus() == ivMain) {
                        showImageAt(curImgIdx + 1)
                        return true
                    }
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            background = rounded(ctx, 0xF2101520.toInt(), 16, COLOR_XHS_RED, 1)
            val p = dp(ctx, 16)
            setPadding(p, p, p, p)
            val m = dp(ctx, if (compact) 12 else 36)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply { setMargins(m, m, m, m) }
        }

        // 左侧媒体区
        val leftCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 260))
            } else {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.45f)
                    .apply { marginEnd = dp(ctx, 16) }
            }
        }
        val imgHolder = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        ivMain.isFocusable = true
        ivMain.isFocusableInTouchMode = true
        ivMain.setOnClickListener { showImageAt(curImgIdx + 1) }
        imgHolder.addView(ivMain)
        imgHolder.addView(imgCounterTv)
        leftCol.addView(imgHolder)

        val ctrlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(ctx, 10) }
        }

        if (detail.isVideo) {
            val vUrl = detail.videoUrl
            ctrlRow.addView(makePill(ctx, if (!vUrl.isNullOrBlank()) "▶ 播放视频" else "▶ 网页播视频", active = true) {
                if (!vUrl.isNullOrBlank()) {
                    hostRef?.openPlayer(
                        AioPlayRequest(
                            title = detail.title,
                            url = vUrl,
                            overview = detail.desc.ifBlank { null },
                            backdropUrl = images.firstOrNull(),
                            headers = XhsImageLoader.mediaHeaders,
                            lineName = "小红书直连",
                        )
                    )
                } else {
                    openWebLoginOrCaptchaOverlay(ctx, customTitle = "视频播放（按返回键或右侧按钮返回原生瀑布流）")
                }
            })
        }
        if (images.size > 1) {
            ctrlRow.addView(makePill(ctx, "← 上一张") { showImageAt(curImgIdx - 1) }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(ctx, 6) }
            })
            val slideBtn = makePill(ctx, "轮播") {
                isSlideshow = !isSlideshow
                slideshowJob?.cancel()
                if (isSlideshow) {
                    slideshowJob = scope?.launch {
                        while (isActive && isSlideshow) {
                            delay(3500)
                            showImageAt(curImgIdx + 1)
                        }
                    }
                }
                showImageAt(curImgIdx)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(ctx, 6) }
            }
            ctrlRow.addView(slideBtn)
            ctrlRow.addView(makePill(ctx, "下一张 →") { showImageAt(curImgIdx + 1) }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(ctx, 6) }
            })
        }

        // 红心点赞与星星收藏按钮
        var likedState = detail.liked
        var collectedState = detail.collected
        lateinit var likeBtn: TextView
        likeBtn = makePill(ctx, if (likedState) "♥ 已赞" else "♡ 点赞", active = likedState) {
            scope?.launch {
                val res = engine?.toggleInteractOnPage(isCollect = false)
                if (res?.isSuccess == true) {
                    likedState = !likedState
                    likeBtn.text = if (likedState) "♥ 已赞" else "♡ 点赞"
                    likeBtn.background = focusablePillBg(ctx, likedState)
                    hostRef?.showToast(if (likedState) "已红心点赞" else "已取消点赞")
                } else {
                    hostRef?.showToast(res?.exceptionOrNull()?.message ?: "操作失败，请先登录")
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(ctx, 6) }
        }
        ctrlRow.addView(likeBtn)

        lateinit var collectBtn: TextView
        collectBtn = makePill(ctx, if (collectedState) "★ 已藏" else "☆ 收藏", active = collectedState) {
            scope?.launch {
                val res = engine?.toggleInteractOnPage(isCollect = true)
                if (res?.isSuccess == true) {
                    collectedState = !collectedState
                    collectBtn.text = if (collectedState) "★ 已藏" else "☆ 收藏"
                    collectBtn.background = focusablePillBg(ctx, collectedState)
                    hostRef?.showToast(if (collectedState) "已收藏笔记" else "已取消收藏")
                } else {
                    hostRef?.showToast(res?.exceptionOrNull()?.message ?: "操作失败，请先登录")
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(ctx, 6) }
        }
        ctrlRow.addView(collectBtn)

        ctrlRow.addView(makePill(ctx, "关闭") { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(ctx, 6) }
        })
        leftCol.addView(ctrlRow)
        rootCard.addView(leftCol)

        // 右侧文案与评论区
        val rightScroll = ScrollView(ctx).apply {
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                    .apply { topMargin = dp(ctx, 10) }
            } else {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
        }
        val rightCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        rightCol.addView(TextView(ctx).apply {
            text = detail.title
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })
        rightCol.addView(TextView(ctx).apply {
            text = "作者：${detail.author}   |   ♥ ${detail.likes}   ★ ${detail.collects}   评论 ${detail.commentsCount}"
            setTextColor(0xFFFF6B81.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(ctx, 6), 0, dp(ctx, 10))
        })
        if (detail.desc.isNotBlank()) {
            rightCol.addView(TextView(ctx).apply {
                text = detail.desc
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(dp(ctx, 4).toFloat(), 1f)
                setPadding(0, 0, 0, dp(ctx, 14))
            })
        }
        rightCol.addView(TextView(ctx).apply {
            text = "热门评论（${detail.comments.size}）"
            setTextColor(COLOR_TEXT_SUB)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(ctx, 4), 0, dp(ctx, 8))
        })
        if (detail.comments.isEmpty()) {
            rightCol.addView(TextView(ctx).apply {
                text = "暂无评论或需要登录后查看完整评论区。"
                setTextColor(COLOR_TEXT_SUB)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
        } else {
            detail.comments.forEach { c ->
                val cCard = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(ctx, COLOR_CARD_ALT, 10)
                    val p = dp(ctx, 10)
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(ctx, 8) }
                }
                val locSuffix = if (c.location.isNotBlank()) " · ${c.location}" else ""
                cCard.addView(TextView(ctx).apply {
                    text = "${c.user}$locSuffix   ♥ ${c.likes}"
                    setTextColor(COLOR_TEXT_SUB)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })
                cCard.addView(TextView(ctx).apply {
                    text = c.content
                    setTextColor(COLOR_TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, dp(ctx, 4), 0, 0)
                })
                rightCol.addView(cCard)
            }
        }
        rightScroll.addView(rightCol)
        rootCard.addView(rightScroll)

        ov.addView(rootCard)
        ov.visibility = View.VISIBLE
        showImageAt(0)
        ctrlRow.getChildAt(0)?.requestFocus()
    }

    // ──────────────────────── 官方网页扫码登录 / 滑块验证浮层（自动感知登录 + 禁抢焦点） ────────────────────────
    private fun openWebLoginOrCaptchaOverlay(ctx: Context, customTitle: String? = null) {
        val ov = overlayContainer ?: return
        ov.removeAllViews()
        loginWatchJob?.cancel()
        val wasLoggedIn = engine?.hasLoginCookie() == true

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, 0xF5101520.toInt(), 16, COLOR_XHS_RED, 1)
            val p = dp(ctx, 14)
            setPadding(p, p, p, p)
            val m = dp(ctx, if (hostRef?.isCompactUi == true) 10 else 32)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply { setMargins(m, m, m, m) }
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 10) }
        }
        val tipTv = TextView(ctx).apply {
            text = customTitle ?: "请用手机小红书 App 扫码登录（扫码确认后 1 秒内自动返回瀑布流，也可按 OK/返回键手动退出）"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(tipTv)
        val doneBtn = makePill(ctx, "完成并返回瀑布流", active = true) {
            closeOverlay()
            updateLoginBadge()
            loadFeed(reset = true)
        }
        bar.addView(doneBtn)
        card.addView(bar)

        val webContainer = FrameLayout(ctx).apply {
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        attachWebViewTo(webContainer)
        engine?.webView?.apply {
            alpha = 1f
            isFocusable = false
            isFocusableInTouchMode = false
        }
        if (!wasLoggedIn) {
            engine?.reloadExplore()
        }
        card.addView(webContainer)

        ov.addView(card)
        ov.visibility = View.VISIBLE
        doneBtn.post { doneBtn.requestFocus() }

        // 自动每秒检测登录态：一旦手机端确认登录写入 web_session，立刻自动关闭浮层并刷新瀑布流
        if (!wasLoggedIn) {
            loginWatchJob = scope?.launch {
                while (isActive) {
                    delay(1000)
                    if (engine?.hasLoginCookie() == true) {
                        hostRef?.showToast("扫码登录成功，正在加载全部频道瀑布流...")
                        closeOverlay()
                        updateLoginBadge()
                        loadFeed(reset = true)
                        break
                    }
                }
            }
        }
    }

    private fun showSearchDialog(ctx: Context) {
        val ov = overlayContainer ?: return
        ov.removeAllViews()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, 0xF5121724.toInt(), 16, COLOR_XHS_RED, 1)
            val p = dp(ctx, 18)
            setPadding(p, p, p, p)
            val w = dp(ctx, if (hostRef?.isCompactUi == true) 310 else 480)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(TextView(ctx).apply {
            text = "搜索小红书笔记"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(ctx, 10))
        })
        val et = EditText(ctx).apply {
            hint = "输入关键词，如：家庭影院 / 美食教程 / 旅游攻略"
            setText(currentSearchKeyword)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_SUB)
            background = rounded(ctx, COLOR_CARD_ALT, 10, COLOR_BORDER_IDLE, 1)
            val p = dp(ctx, 10)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        card.addView(et)

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(makePill(ctx, "立即搜索", active = true) {
            val kw = et.text.toString().trim()
            if (kw.isBlank()) {
                hostRef?.showToast("请输入搜索词")
                return@makePill
            }
            currentSearchKeyword = kw
            closeOverlay()
            updateChannelHighlight()
            loadFeed(reset = true)
        })
        btnRow.addView(makePill(ctx, "取消") { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(ctx, 10) }
        })
        card.addView(btnRow)
        ov.addView(card)
        ov.visibility = View.VISIBLE
        et.requestFocus()
    }

    private fun closeOverlay() {
        slideshowJob?.cancel()
        loginWatchJob?.cancel()
        engine?.closeInPageNoteModal()
        hiddenWebHolder?.let { holder ->
            if (engine?.webView?.parent !== holder) {
                attachWebViewTo(holder)
                engine?.webView?.alpha = 0f
            }
        }
        overlayContainer?.apply {
            removeAllViews()
            visibility = View.GONE
        }
    }

    private fun updateChannelHighlight() {
        val ctx = rootFrame?.context ?: return
        channelButtons.forEach { (id, btn) ->
            val act = currentSearchKeyword.isBlank() && id == activeChannel.id
            btn.background = focusablePillBg(ctx, act)
        }
    }

    private fun updateLoginBadge() {
        val ctx = rootFrame?.context ?: return
        val logged = engine?.hasLoginCookie() == true
        loginStatusBtn?.apply {
            text = if (logged) "已登录 · 切换" else "扫码登录"
            background = focusablePillBg(ctx, !logged)
        }
    }

    // ──────────────────────── UI 与沉浸控制工具 ────────────────────────
    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    private fun rounded(ctx: Context, fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeDp > 0 && stroke != 0) setStroke(dp(ctx, strokeDp), stroke)
        }

    private fun focusablePillBg(ctx: Context, active: Boolean): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            rounded(ctx, if (active) COLOR_XHS_RED else COLOR_CARD_FOCUS, 20, COLOR_XHS_RED, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_pressed),
            rounded(ctx, COLOR_XHS_RED_DARK, 20, COLOR_XHS_RED, 2),
        )
        addState(
            intArrayOf(),
            rounded(ctx, if (active) COLOR_XHS_RED else COLOR_CARD_ALT, 20, COLOR_BORDER_IDLE, 1),
        )
    }

    private fun focusableCardBg(ctx: Context): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            rounded(ctx, COLOR_CARD_FOCUS, 12, COLOR_XHS_RED, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_pressed),
            rounded(ctx, COLOR_CARD_FOCUS, 12, COLOR_XHS_RED, 2),
        )
        addState(
            intArrayOf(),
            rounded(ctx, COLOR_CARD_BG, 12, COLOR_BORDER_IDLE, 1),
        )
    }

    private fun makePill(
        ctx: Context,
        text: String,
        active: Boolean = false,
        onUp: (() -> Unit)? = null,
        onFocus: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        val ph = dp(ctx, 14)
        val pv = dp(ctx, 8)
        setPadding(ph, pv, ph, pv)
        background = focusablePillBg(ctx, active)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        if (onFocus != null) setOnFocusChangeListener { _, hasFocus -> if (hasFocus) onFocus() }
        if (onUp != null) {
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                    onUp()
                    true
                } else false
            }
        }
    }

    private fun attachImmersiveScroll(scroll: ScrollView, ctx: Context) {
        val hideThreshold = dp(ctx, 28)
        val showThreshold = dp(ctx, 8)
        scroll.viewTreeObserver.addOnScrollChangedListener {
            val sy = scroll.scrollY
            if (sy >= hideThreshold && System.currentTimeMillis() >= suppressHideUntilMs) {
                setHostTopBarHidden(true)
            } else if (sy <= showThreshold) {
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
            if (hidden) applyMethod.invoke(inst, mapOf("xhs_feed" to false))
            else applyMethod.invoke(inst, emptyMap<String, Boolean>())
        }
    }
}
