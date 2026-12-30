package com.aiotv.kids

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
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
import kotlin.random.Random

/**
 * 少儿乐园（com.aiotv.kids · v1.1.0）
 *
 * - 梦幻童趣糖果风 UI（柔和星云泡泡背景 + 3D 果冻立体按钮 + Q 弹焦点缩放 + 页面平滑过渡）；
 * - 修复视频播放：复用宿主 BiliApi.resolveStream（带 WBI 签名）+ pagelist 双保险秒播；
 * - 20 大缤纷动态分类 + 自由搜索 + 无限翻页加载更多；
 * - 6 款多关卡闯关制益智小游戏（共 69 关，进度自动存档）+ 八音盒 BGM 与音效 + 家长时长锁。
 */
class KidsPlugin : AioFeaturePlugin {

    override val id: String = "com.aiotv.kids"
    override val tabLabel: String = "少儿"
    override val version: String = "1.1.0"
    override val author: String = "Community"
    override val description: String =
        "梦幻糖果风少儿乐园：20大少儿动画电影分类与自由搜索直连播放、6款共69关益智闯关游戏、八音盒BGM音效与家长时长锁"

    private enum class Section(val title: String, val color: Int) {
        CARTOON("儿歌动画", 0xFFFF6B6B.toInt()),
        MOVIES("动画电影", 0xFF54A0FF.toInt()),
        GAMES("益智游戏", 0xFF1DD1A1.toInt()),
        PARENTAL("家长控制", 0xFF9B59B6.toInt()),
    }

    private var scope: CoroutineScope? = null
    private var timerJob: Job? = null
    private var audio: KidsAudioEngine? = null
    private var hostRef: AioHostContext? = null

    private var rootFrame: FrameLayout? = null
    private var contentContainer: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private val tabButtons = HashMap<Section, TextView>()
    private var bgmBtn: TextView? = null

    private var currentSection: Section = Section.CARTOON
    private var activeTopicIdx: Int = 0
    private var customSearchKeyword: String = ""
    private var currentPage: Int = 1

    private var limitMinutes: Int = 0
    private var remainingSeconds: Int = 0
    private var isLockedByTimer: Boolean = false

    private var topBarHiddenState: Boolean = false
    private var suppressHideUntilMs: Long = 0L

    override fun createView(context: Context, host: AioHostContext): View {
        hostRef = host
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        KidsMediaProvider.initCache(host.isLowEndDevice)
        setHostTopBarHidden(false)

        limitMinutes = host.getPreference("kids_limit_min", "0").toIntOrNull() ?: 0
        val bgmPref = host.getPreference("kids_bgm", "1") == "1"
        if (audio == null) audio = KidsAudioEngine()
        if (bgmPref) audio?.startBgm() else audio?.pauseBgm()

        val frame = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootFrame = frame

        // 梦幻童趣星空泡泡柔和背景（顶部透明渐融宿主顶栏，下方呈现童话蓝紫星云与彩泡）
        frame.addView(KidsBackdropView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        })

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

        // 顶部糖果果冻主导航行
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 12) }
        }

        tabButtons.clear()
        Section.values().forEachIndexed { idx, sec ->
            val active = sec == currentSection
            val btn = makeJellyPill(
                ctx = context,
                text = sec.title,
                color = if (active) sec.color else 0xBB233454.toInt(),
                focusColor = sec.color,
                onUp = {
                    restoreTopBarSafely(null)
                    host.returnToTopNav()
                },
                onFocus = { restoreTopBarSafely(tabButtons[sec]) },
            ) {
                audio?.playClick()
                customSearchKeyword = ""
                switchSection(sec)
            }.apply {
                id = View.generateViewId()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = dp(context, 10) }
            }
            tabButtons[sec] = btn
            navRow.addView(btn)
        }

        navRow.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        // 自由搜动画按钮
        val searchBtn = makeJellyPill(
            ctx = context,
            text = "搜动画",
            color = 0xFFFF9F43.toInt(),
            focusColor = 0xFFFFBE76.toInt(),
            onUp = { restoreTopBarSafely(null); host.returnToTopNav() },
            onFocus = { restoreTopBarSafely(null) },
        ) {
            audio?.playClick()
            showSearchDialog(context)
        }
        navRow.addView(searchBtn)

        // BGM 开关按钮
        val btnBgm = makeJellyPill(
            ctx = context,
            text = if (bgmPref) "BGM：开" else "BGM：关",
            color = if (bgmPref) 0xFFFF6B81.toInt() else 0xBB3B4A66.toInt(),
            focusColor = 0xFFFF6B81.toInt(),
            onUp = { restoreTopBarSafely(null); host.returnToTopNav() },
            onFocus = { restoreTopBarSafely(null) },
        ) {
            val nowOn = audio?.toggleBgm() == true
            host.putPreference("kids_bgm", if (nowOn) "1" else "0")
            bgmBtn?.text = if (nowOn) "BGM：开" else "BGM：关"
            bgmBtn?.background = KidsMiniGames.jellyBg(context, if (nowOn) 0xFFFF6B81.toInt() else 0xBB3B4A66.toInt(), 0xFFFF6B81.toInt(), 22)
            host.showToast(if (nowOn) "已开启轻快八音盒 BGM" else "已关闭 BGM")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(context, 10) }
        }
        bgmBtn = btnBgm
        navRow.addView(btnBgm)
        mainCol.addView(navRow)

        val content = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentContainer = content
        mainCol.addView(content)
        frame.addView(mainCol)

        val overlay = FrameLayout(context).apply {
            setBackgroundColor(0xD90A1020.toInt())
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        overlayContainer = overlay
        frame.addView(overlay)

        if (limitMinutes > 0) startWatchTimer(limitMinutes)
        renderSection(currentSection)
        return frame
    }

    override fun onBackPressed(): Boolean {
        if (isLockedByTimer) {
            hostRef?.showToast("眼睛休息时间到啦，请由家长答题解锁")
            return true
        }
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
        timerJob?.cancel()
        timerJob = null
        scope?.cancel()
        scope = null
        audio?.release()
        audio = null
        KidsMediaProvider.clearCache()
        rootFrame = null
        contentContainer = null
        overlayContainer = null
        tabButtons.clear()
    }

    private fun switchSection(sec: Section) {
        currentSection = sec
        activeTopicIdx = 0
        currentPage = 1
        val ctx = rootFrame?.context ?: return
        tabButtons.forEach { (s, btn) ->
            val act = s == sec
            btn.background = KidsMiniGames.jellyBg(ctx, if (act) s.color else 0xBB233454.toInt(), s.color, 22)
        }
        renderSection(sec)
    }

    private fun renderSection(sec: Section) {
        val container = contentContainer ?: return
        val ctx = container.context
        container.removeAllViews()
        val nextView = when (sec) {
            Section.CARTOON -> buildVideoSection(ctx, KidsCatalog.cartoonTopics)
            Section.MOVIES -> buildVideoSection(ctx, KidsCatalog.movieTopics)
            Section.GAMES -> buildGamesLobbyView(ctx)
            Section.PARENTAL -> buildParentalControlView(ctx)
        }
        container.addView(nextView)
        val ms = if (hostRef?.isLowEndDevice == true) 110L else 240L
        nextView.alpha = 0f
        nextView.translationY = dp(ctx, 18).toFloat()
        nextView.animate().alpha(1f).translationY(0f).setDuration(ms).setInterpolator(DecelerateInterpolator()).start()
    }

    // ──────────────────────── 1 & 2. 缤纷少儿动画 & 动画电影（20分类 + 自由搜索 + 无限翻页） ────────────────────────
    private fun buildVideoSection(ctx: Context, topics: List<KidsTopic>): View {
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 2 else 4
        val navUpId = activeNavButtonId()
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val hScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        val topicRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val topicBtns = ArrayList<TextView>()

        val gridScroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scrollInner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val gridCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val moreBtn = makeJellyPill(ctx, "加载更多精彩节目", 0xFF54A0FF.toInt(), 0xFF74B9FF.toInt()) { }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(ctx, 12)
                bottomMargin = dp(ctx, 16)
            }
        }
        scrollInner.addView(gridCol)
        scrollInner.addView(moreBtn)
        gridScroll.addView(scrollInner)

        val shownBvids = HashSet<String>()
        var activeKeyword = ""

        fun loadKeyword(kw: String, label: String, reset: Boolean) {
            if (reset) {
                currentPage = 1
                shownBvids.clear()
                gridCol.removeAllViews()
                gridCol.addView(makeSub(ctx, "正在加载「$label」精彩节目...", 13.5f))
                moreBtn.visibility = View.GONE
            }
            activeKeyword = kw
            scope?.launch {
                val res = KidsMediaProvider.searchVideos(kw, currentPage)
                if (reset) gridCol.removeAllViews()
                res.onSuccess { list ->
                    val fresh = list.filter { shownBvids.add(it.bvid) }
                    if (fresh.isEmpty() && shownBvids.isEmpty()) {
                        gridCol.addView(makeSub(ctx, "暂未找到「$label」相关视频，试试点右上角「搜动画」换个关键词吧！", 13.5f))
                    } else if (fresh.isNotEmpty()) {
                        currentPage++
                        val tiles = fresh.map { buildVideoTile(ctx, it) }
                        addGridRows(ctx, gridCol, tiles, cols, gapDp = 12)
                        moreBtn.visibility = View.VISIBLE
                    } else {
                        hostRef?.showToast("这一分类暂时没有更多新视频了")
                    }
                }.onFailure { err ->
                    if (reset) gridCol.addView(makeSub(ctx, "加载失败：${err.message}", 13f))
                }
            }
        }

        moreBtn.setOnClickListener {
            audio?.playClick()
            loadKeyword(activeKeyword, "更多内容", reset = false)
        }

        topics.forEachIndexed { idx, topic ->
            val act = customSearchKeyword.isBlank() && idx == activeTopicIdx
            val btn = makeJellyPill(
                ctx = ctx,
                text = topic.title,
                color = if (act) topic.color else 0xAA1F2F4D.toInt(),
                focusColor = topic.color,
            ) {
                audio?.playClick()
                customSearchKeyword = ""
                activeTopicIdx = idx
                topicBtns.forEachIndexed { i, b ->
                    val c = topics[i].color
                    b.background = KidsMiniGames.jellyBg(ctx, if (i == idx) c else 0xAA1F2F4D.toInt(), c, 20)
                }
                loadKeyword(topic.keyword, topic.title, reset = true)
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = dp(ctx, 8) }
            }
            topicBtns.add(btn)
            topicRow.addView(btn)
        }
        hScroll.addView(topicRow)
        root.addView(hScroll)
        root.addView(gridScroll)

        if (customSearchKeyword.isNotBlank()) {
            loadKeyword("$customSearchKeyword 儿童 动画", customSearchKeyword, reset = true)
        } else {
            val t = topics[activeTopicIdx.coerceIn(0, topics.lastIndex)]
            loadKeyword(t.keyword, t.title, reset = true)
        }
        return root
    }

    private fun buildVideoTile(ctx: Context, card: KidsVideoCard): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(ctx, 0xEE2B4478.toInt(), 18, 0xFFFFE066.toInt(), 3))
                addState(intArrayOf(android.R.attr.state_pressed), rounded(ctx, 0xEE2B4478.toInt(), 18, 0xFFFFE066.toInt(), 3))
                addState(intArrayOf(), rounded(ctx, 0xB8192745.toInt(), 18, 0x6674B9FF.toInt(), 1))
            }
            val p = dp(ctx, 8)
            setPadding(p, p, p, p)
            isFocusable = true
            isFocusableInTouchMode = true
            attachFocusScale(this)
            setOnClickListener {
                audio?.playClick()
                openVideoCard(ctx, card)
            }
        }

        val imgFrame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, if (hostRef?.isCompactUi == true) 105 else 132))
        }
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(ctx, 0xFF243658.toInt(), 13)
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        imgFrame.addView(iv)

        if (card.duration.isNotBlank()) {
            imgFrame.addView(TextView(ctx).apply {
                text = card.duration
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                val ph = dp(ctx, 7); val pv = dp(ctx, 2)
                setPadding(ph, pv, ph, pv)
                background = rounded(ctx, 0xCCFF6B6B.toInt(), 10)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END,
                ).apply { bottomMargin = dp(ctx, 6); marginEnd = dp(ctx, 6) }
            })
        }
        box.addView(imgFrame)

        box.addView(makeTitle(ctx, card.title, 13.5f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(ctx, 3), dp(ctx, 7), dp(ctx, 3), dp(ctx, 3))
        })
        box.addView(makeSub(ctx, "${card.author}  ·  ${card.playCount}", 11f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(ctx, 3), 0, dp(ctx, 3), dp(ctx, 2))
        })

        if (card.coverUrl.isNotBlank()) {
            scope?.launch {
                val bmp = KidsMediaProvider.loadCover(card.coverUrl, maxDim = 380)
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }
        return box
    }

    private fun openVideoCard(ctx: Context, card: KidsVideoCard) {
        hostRef?.showToast("正在加载视频分集...")
        scope?.launch {
            val eps = KidsMediaProvider.fetchEpisodes(card.bvid)
            if (eps.isEmpty()) {
                hostRef?.showToast("该视频暂不可解析，请换一个节目试试")
                return@launch
            }
            if (eps.size == 1) {
                playEpisode(card, eps.first())
            } else {
                showEpisodePicker(ctx, card, eps)
            }
        }
    }

    private fun showEpisodePicker(ctx: Context, card: KidsVideoCard, eps: List<KidsEpisode>) {
        showOverlayDialog(ctx, "${card.title}（共 ${eps.size} 集）") { box ->
            val btns = eps.take(60).map { ep ->
                makeJellyPill(ctx, "第${ep.page}集 ${ep.title}", 0xFF3867D6.toInt(), 0xFF54A0FF.toInt()) {
                    audio?.playClick()
                    closeOverlay()
                    playEpisode(card, ep)
                }
            }
            addGridRows(ctx, box, btns, 3, gapDp = 8)
        }
    }

    private fun playEpisode(card: KidsVideoCard, ep: KidsEpisode) {
        scope?.launch {
            val res = KidsMediaProvider.resolveMp4Url(card.bvid, ep.cid)
            res.onSuccess { mp4Url ->
                audio?.pauseBgm()
                hostRef?.openPlayer(
                    AioPlayRequest(
                        title = "${card.title} · ${ep.title}",
                        url = mp4Url,
                        backdropUrl = card.coverUrl,
                        headers = KidsMediaProvider.playHeaders,
                        lineName = "少儿高清直连",
                    )
                )
            }.onFailure { err ->
                hostRef?.showToast("播放失败：${err.message}")
            }
        }
    }

    private fun showSearchDialog(ctx: Context) {
        showOverlayDialog(ctx, "自由搜索想看的动画 / 儿歌 / 科普") { box ->
            val et = EditText(ctx).apply {
                hint = "输入任意片名，如：奥特曼 / 喜羊羊 / 小猪佩奇 / 宫崎骏"
                setText(customSearchKeyword)
                setTextColor(Color.WHITE)
                setHintTextColor(0xFFB3C5DE.toInt())
                background = rounded(ctx, 0xCC1B2B4B.toInt(), 14, 0xFF54A0FF.toInt(), 2)
                val p = dp(ctx, 12)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(ctx, 12) }
            }
            box.addView(et)

            // 热门快捷词一键点选
            val hotRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(ctx, 12) }
            }
            listOf("小猪佩奇", "汪汪队", "奥特曼", "海底小纵队", "超级飞侠").forEachIndexed { i, hw ->
                hotRow.addView(makeJellyPill(ctx, hw, 0xFF2E86DE.toInt(), 0xFF54A0FF.toInt()) {
                    audio?.playClick()
                    customSearchKeyword = hw
                    closeOverlay()
                    switchSection(Section.CARTOON)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { if (i > 0) marginStart = dp(ctx, 8) }
                })
            }
            box.addView(hotRow)

            box.addView(makeJellyPill(ctx, "立即搜索", 0xFFFF6B6B.toInt(), 0xFFFF8787.toInt()) {
                val kw = et.text.toString().trim()
                if (kw.isBlank()) {
                    hostRef?.showToast("请先输入想看的动画片名")
                    return@makeJellyPill
                }
                audio?.playClick()
                customSearchKeyword = kw
                closeOverlay()
                switchSection(Section.CARTOON)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            })
        }
    }

    // ──────────────────────── 3. 6 款多关卡益智游戏大厅（共 69 关） ────────────────────────
    private fun getSavedLevel(key: String): Int =
        hostRef?.getPreference("kids_lv_$key", "1")?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    private fun saveNextLevel(key: String, clearedLv: Int, maxLv: Int) {
        val next = (clearedLv + 1).coerceAtMost(maxLv)
        val cur = getSavedLevel(key)
        if (next > cur) hostRef?.putPreference("kids_lv_$key", next.toString())
    }

    private fun buildGamesLobbyView(ctx: Context): View {
        val holder = FrameLayout(ctx)
        val navUpId = activeNavButtonId()
        val compact = hostRef?.isCompactUi == true

        fun showLobby() {
            holder.removeAllViews()
            val scroll = ScrollView(ctx).apply { attachImmersiveScroll(this, ctx) }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(makeSub(ctx, "6 款多关卡益智闯关游戏（共 69 关 · 自动保存闯关进度 · 遥控器方向键+OK即玩）", 13f).apply {
                setPadding(0, 0, 0, dp(ctx, 12))
            })

            data class GameCard(
                val key: String,
                val title: String,
                val desc: String,
                val maxLv: Int,
                val color: Int,
                val launch: (Int) -> View,
            )

            val games = listOf(
                GameCard("mem", "记忆翻牌大冒险", "3×2 到 5×4 渐进难度 · 3D翻牌动画", 10, 0xFF54A0FF.toInt()) { lv ->
                    KidsMiniGames.buildMemoryMatchView(ctx, lv, audio!!, scope!!, { saveNextLevel("mem", it, 10) }) { showLobby() }
                },
                GameCard("math", "趣味算术闯关王", "5以内加减 → 20以内 → 九九乘法混合", 15, 0xFFFF6B6B.toInt()) { lv ->
                    KidsMiniGames.buildMathQuizView(ctx, lv, audio!!, { saveNextLevel("math", it, 15) }) { showLobby() }
                },
                GameCard("word", "双语单词 & 拼音", "12 大童趣主题 · 60 个高频中英词库", 12, 0xFF1DD1A1.toInt()) { lv ->
                    KidsMiniGames.buildWordMatchView(ctx, lv, audio!!, { saveNextLevel("word", it, 12) }) { showLobby() }
                },
                GameCard("puzzle", "数字华容道闯关", "从 3 步新手关到 50 步大师关渐进", 10, 0xFFFF9F43.toInt()) { lv ->
                    KidsMiniGames.buildSlidingPuzzleView(ctx, lv, audio!!, scope!!, { saveNextLevel("puzzle", it, 10) }) { showLobby() }
                },
                GameCard("logic", "逻辑找不同/规律", "颜色/数字/分类规律，锻炼观察推理", 12, 0xFF9B59B6.toInt()) { lv ->
                    KidsMiniGames.buildLogicPatternView(ctx, lv, audio!!, { saveNextLevel("logic", it, 12) }) { showLobby() }
                },
                GameCard("mole", "彩虹打地鼠挑战", "摘金星星躲炸弹，10 关速度递增！", 10, 0xFFFF6B81.toInt()) { lv ->
                    KidsMiniGames.buildWhackMoleView(ctx, lv, audio!!, scope!!, { saveNextLevel("mole", it, 10) }) { showLobby() }
                },
            )

            val cards = games.map { g ->
                val curLv = getSavedLevel(g.key).coerceAtMost(g.maxLv)
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = KidsMiniGames.jellyBg(ctx, g.color, g.color, 20)
                    val p = dp(ctx, 18)
                    setPadding(p, p, p, p + dp(ctx, 4))
                    isFocusable = true
                    isFocusableInTouchMode = true
                    nextFocusUpId = navUpId
                    attachFocusScale(this)

                    val badge = TextView(ctx).apply {
                        text = "当前第 $curLv / ${g.maxLv} 关"
                        setTextColor(0xFF1E293B.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        val ph = dp(ctx, 10); val pv = dp(ctx, 3)
                        setPadding(ph, pv, ph, pv)
                        background = rounded(ctx, 0xEEFFF3B0.toInt(), 12)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(ctx, 10) }
                    }
                    addView(badge)
                    addView(makeTitle(ctx, g.title, 18f))
                    addView(TextView(ctx).apply {
                        text = g.desc
                        setTextColor(0xEEFFFFFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setPadding(0, dp(ctx, 6), 0, dp(ctx, 10))
                    })
                    addView(TextView(ctx).apply {
                        text = "按 OK 键开始闯关 →"
                        setTextColor(0xFFFFF3B0.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.DEFAULT_BOLD
                    })

                    setOnClickListener {
                        audio?.playClick()
                        holder.removeAllViews()
                        val gv = g.launch(curLv)
                        holder.addView(gv)
                        gv.alpha = 0f
                        gv.scaleX = 0.96f
                        gv.scaleY = 0.96f
                        gv.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()
                    }
                }
            }
            addGridRows(ctx, col, cards, if (compact) 2 else 3, gapDp = 14)
            scroll.addView(col)
            holder.addView(scroll)
        }

        showLobby()
        return holder
    }

    // ──────────────────────── 4. 家长时长锁控制 ────────────────────────
    private fun buildParentalControlView(ctx: Context): View {
        val navUpId = activeNavButtonId()
        val scroll = ScrollView(ctx)
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, 0xC41A2948.toInt(), 20, 0x8874B9FF.toInt(), 2)
            val p = dp(ctx, 20)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(ctx, 14) }
        }
        card.addView(makeTitle(ctx, "单次观看时长锁（到点自动锁屏休息）", 17f))
        val timerText = if (limitMinutes > 0) {
            "已开启：单次限时 $limitMinutes 分钟（剩余约 ${(remainingSeconds + 59) / 60} 分钟），到点将自动弹出休息锁屏。"
        } else {
            "当前未限制时长。选择下方倒计时后，到点需由家长答对随机乘法题方可解锁继续观看。"
        }
        card.addView(makeSub(ctx, timerText, 13.5f).apply { setPadding(0, dp(ctx, 6), 0, dp(ctx, 14)) })

        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0 to "不限时", 15 to "15 分钟", 30 to "30 分钟", 45 to "45 分钟", 60 to "60 分钟").forEachIndexed { idx, (min, label) ->
            val act = limitMinutes == min
            row.addView(makeJellyPill(ctx, label, if (act) 0xFF1DD1A1.toInt() else 0xFF334970.toInt(), 0xFF1DD1A1.toInt()) {
                audio?.playClick()
                limitMinutes = min
                hostRef?.putPreference("kids_limit_min", min.toString())
                if (min > 0) {
                    startWatchTimer(min)
                    hostRef?.showToast("已设置单次限时：$min 分钟")
                } else {
                    timerJob?.cancel()
                    remainingSeconds = 0
                    hostRef?.showToast("已关闭观看时长限制")
                }
                renderSection(Section.PARENTAL)
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { if (idx > 0) marginStart = dp(ctx, 10) }
            })
        }
        card.addView(row)
        col.addView(card)

        val testCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, 0xC41A2948.toInt(), 20, 0x88FF9F43.toInt(), 2)
            val p = dp(ctx, 20)
            setPadding(p, p, p, p)
        }
        testCard.addView(makeTitle(ctx, "立即进入休息锁屏", 16.5f))
        testCard.addView(makeSub(ctx, "一键锁定少儿页面让宝宝休息眼睛，需由家长完成两位数乘法校验解锁。", 13f).apply {
            setPadding(0, dp(ctx, 6), 0, dp(ctx, 12))
        })
        testCard.addView(makeJellyPill(ctx, "立即锁屏（测试家长解锁）", 0xFFFF9F43.toInt(), 0xFFFFBE76.toInt()) {
            audio?.playClick()
            showParentalLockScreen(ctx)
        })
        col.addView(testCard)

        scroll.addView(col)
        return scroll
    }

    private fun startWatchTimer(minutes: Int) {
        timerJob?.cancel()
        remainingSeconds = minutes * 60
        timerJob = scope?.launch {
            while (isActive && remainingSeconds > 0) {
                delay(1000)
                remainingSeconds--
            }
            if (isActive && limitMinutes > 0) {
                rootFrame?.context?.let { showParentalLockScreen(it) }
            }
        }
    }

    private fun showParentalLockScreen(ctx: Context) {
        val ov = overlayContainer ?: return
        isLockedByTimer = true
        audio?.pauseBgm()
        ov.removeAllViews()

        val a = Random.nextInt(11, 19)
        val b = Random.nextInt(3, 9)
        val ans = a * b
        val choices = linkedSetOf(ans)
        while (choices.size < 4) choices.add((ans + Random.nextInt(-12, 13)).coerceAtLeast(10))
        val shuffled = choices.toList().shuffled()

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(ctx, 0xF51A2744.toInt(), 24, 0xFFFFE066.toInt(), 3)
            val p = dp(ctx, 26)
            setPadding(p, p, p, p)
            val w = dp(ctx, if (hostRef?.isCompactUi == true) 320 else 520)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(makeTitle(ctx, "眼睛休息时间到啦！", 22f))
        card.addView(makeSub(ctx, "看了这么久电视，起来喝口水、看看远处放松眼睛吧。\n家长请完成下方校验解锁：", 13.5f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(ctx, 10), 0, dp(ctx, 16))
        })
        card.addView(TextView(ctx).apply {
            text = "$a  ×  $b  =  ?"
            setTextColor(0xFFFFE066.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(ctx, 16))
        })
        val optRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        shuffled.forEachIndexed { idx, v ->
            optRow.addView(makeJellyPill(ctx, v.toString(), 0xFF54A0FF.toInt(), 0xFF74B9FF.toInt()) {
                if (v == ans) {
                    isLockedByTimer = false
                    audio?.playCorrect()
                    closeOverlay()
                    if (limitMinutes > 0) startWatchTimer(limitMinutes)
                    hostRef?.showToast("家长校验通过，已解锁！")
                } else {
                    audio?.playWrong()
                    hostRef?.showToast("答案不对哦，请由家长计算解锁")
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 96), dp(ctx, 50)).apply {
                    if (idx > 0) marginStart = dp(ctx, 10)
                }
            })
        }
        card.addView(optRow)
        ov.addView(card)
        ov.visibility = View.VISIBLE
        optRow.getChildAt(0)?.requestFocus()
    }

    // ──────────────────────── 童趣星空泡泡背景自定义 View ────────────────────────
    private class KidsBackdropView(context: Context) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            // 顶部透明融入宿主顶栏，向下过渡到童话星云蓝紫渐层
            bgPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x00152242, 0x99192B57.toInt(), 0xCC1E2654.toInt()),
                floatArrayOf(0f, 0.18f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // 柔和童趣彩色漂浮泡泡光斑
            val bubbles = arrayOf(
                floatArrayOf(0.12f, 0.25f, 0.11f, 0x22FF6B81.toFloat()),
                floatArrayOf(0.88f, 0.20f, 0.13f, 0x2254A0FF.toFloat()),
                floatArrayOf(0.76f, 0.78f, 0.15f, 0x201DD1A1.toFloat()),
                floatArrayOf(0.22f, 0.82f, 0.12f, 0x20FECA57.toFloat()),
                floatArrayOf(0.50f, 0.50f, 0.18f, 0x189B59B6.toFloat()),
            )
            val baseR = minOf(w, h)
            val colors = intArrayOf(0x24FF6B81, 0x2454A0FF, 0x201DD1A1, 0x22FECA57, 0x1C9B59B6)
            bubbles.forEachIndexed { i, b ->
                bubblePaint.color = colors[i]
                canvas.drawCircle(w * b[0], h * b[1], baseR * b[2], bubblePaint)
            }
        }
    }

    // ──────────────────────── UI / 动画 / 沉浸工具 ────────────────────────
    private fun attachFocusScale(v: View) {
        if (hostRef?.isLowEndDevice == true) return
        v.setOnFocusChangeListener { view, hasFocus ->
            val target = if (hasFocus) 1.05f else 1.0f
            view.animate().scaleX(target).scaleY(target).setDuration(140).start()
        }
    }

    private fun addGridRows(ctx: Context, parent: LinearLayout, items: List<View>, columns: Int, gapDp: Int) {
        val gap = dp(ctx, gapDp)
        var i = 0
        while (i < items.size) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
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
                    items[idx].layoutParams = lp
                    row.addView(items[idx])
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
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, 0xF51A2744.toInt(), 22, 0xFFFFE066.toInt(), 2)
            val p = dp(ctx, 20)
            setPadding(p, p, p, p)
            val w = dp(ctx, if (hostRef?.isCompactUi == true) 320 else 580)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(makeTitle(ctx, title, 16.5f).apply { setPadding(0, 0, 0, dp(ctx, 12)) })
        val scroll = ScrollView(ctx)
        val inner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        builder(inner)
        inner.addView(makeJellyPill(ctx, "关闭（返回键）", 0xFF576574.toInt(), 0xFF8395A7.toInt()) { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(ctx, 8) }
        })
        scroll.addView(inner)
        card.addView(scroll)
        ov.addView(card)
        ov.visibility = View.VISIBLE
        inner.getChildAt(0)?.requestFocus()
    }

    private fun closeOverlay() {
        overlayContainer?.apply {
            removeAllViews()
            visibility = View.GONE
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    private fun rounded(ctx: Context, fill: Int, r: Int, stroke: Int = 0, sw: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(ctx, r).toFloat()
            if (sw > 0 && stroke != 0) setStroke(dp(ctx, sw), stroke)
        }

    private fun makeJellyPill(
        ctx: Context,
        text: String,
        color: Int,
        focusColor: Int,
        onUp: (() -> Unit)? = null,
        onFocus: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val ph = dp(ctx, 15)
        val pv = dp(ctx, 8)
        setPadding(ph, pv, ph, pv + dp(ctx, 3))
        background = KidsMiniGames.jellyBg(ctx, color, focusColor, 22)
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

    private fun makeTitle(ctx: Context, text: String, sizeSp: Float): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun makeSub(ctx: Context, text: String, sizeSp: Float): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(0xFFD6E4FF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    private fun activeNavButtonId(): Int = tabButtons[currentSection]?.id ?: View.NO_ID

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
            if (hidden) applyMethod.invoke(inst, mapOf("kids_park" to false))
            else applyMethod.invoke(inst, emptyMap<String, Boolean>())
        }
    }
}
