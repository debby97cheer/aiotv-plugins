package com.aiotv.kids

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
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import kotlin.random.Random

/**
 * 客厅少儿乐园插件（com.aiotv.kids · v1.0.0）。
 *
 * - 纯净分龄儿歌动画与动画电影直连（调起宿主 Media3 硬解连播）；
 * - 4 款遥控器原生益智小游戏（记忆翻牌 / 趣味算术 / 英语拼音识字 / 数字华容道）；
 * - 纯 PCM 合成轻快八音盒 BGM 与互动音效 + 流畅页面/焦点动画过渡；
 * - 家长观看时长锁（倒计时护眼锁屏 + 家长乘法题解锁）与低蓝光暖色护眼滤镜。
 */
class KidsPlugin : AioFeaturePlugin {

    override val id: String = "com.aiotv.kids"
    override val tabLabel: String = "少儿"
    override val version: String = "1.0.0"
    override val author: String = "Community"
    override val description: String =
        "客厅少儿乐园：分龄儿歌动画与动画电影直连、4款遥控器益智小游戏、轻快八音盒BGM与互动音效、动画过渡及家长时长锁护眼模式"

    private enum class Section(val title: String) {
        CARTOON("儿歌动画"),
        MOVIES("动画电影"),
        GAMES("益智游戏"),
        PARENTAL("家长控制"),
    }

    private var scope: CoroutineScope? = null
    private var timerJob: Job? = null
    private var audio: KidsAudioEngine? = null
    private var appContext: Context? = null
    private var hostRef: AioHostContext? = null

    private var rootFrame: FrameLayout? = null
    private var contentContainer: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private var eyeCareOverlay: View? = null
    private val tabButtons = HashMap<Section, TextView>()

    private var currentSection: Section = Section.CARTOON
    private var currentAge: AgeGroup = AgeGroup.AGE_3_6
    private var activeTopicIdx: Int = 0
    private var eyeCareOn: Boolean = false
    private var bgmBtn: TextView? = null
    private var eyeBtn: TextView? = null
    private var ageBtn: TextView? = null

    // 家长时长锁状态
    private var limitMinutes: Int = 0 // 0 表示不限制
    private var remainingSeconds: Int = 0
    private var isLockedByTimer: Boolean = false

    // 顶栏沉浸状态防抖
    private var topBarHiddenState: Boolean = false
    private var suppressHideUntilMs: Long = 0L

    companion object {
        private const val COLOR_PRIMARY = 0xFF26A69A.toInt()
        private const val COLOR_PRIMARY_FOCUS = 0xFF29B6F6.toInt()
        private const val COLOR_WARM_GOLD = 0xFFFFCA28.toInt()
        private const val COLOR_CARD = 0xA6131D2E.toInt()
        private const val COLOR_CARD_ALT = 0xBF1B2A42.toInt()
        private const val COLOR_CARD_FOCUS = 0xE6203B63.toInt()
        private const val COLOR_BORDER = 0x6664B5F6.toInt()
        private const val COLOR_TEXT = 0xFFF8FAFC.toInt()
        private const val COLOR_SUB = 0xFFB3C5DE.toInt()
    }

    override fun createView(context: Context, host: AioHostContext): View {
        appContext = context.applicationContext
        hostRef = host
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        KidsMediaProvider.initCache(host.isLowEndDevice)
        setHostTopBarHidden(false)

        currentAge = when (host.getPreference("kids_age", "3-6")) {
            "0-3" -> AgeGroup.AGE_0_3
            "6-12" -> AgeGroup.AGE_6_12
            else -> AgeGroup.AGE_3_6
        }
        eyeCareOn = host.getPreference("kids_eyecare", "0") == "1"
        limitMinutes = host.getPreference("kids_limit_min", "0").toIntOrNull() ?: 0
        val bgmPref = host.getPreference("kids_bgm", "1") == "1"

        if (audio == null) {
            audio = KidsAudioEngine()
        }
        if (bgmPref) audio?.startBgm() else audio?.pauseBgm()

        val frame = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootFrame = frame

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

        // 顶部子导航 + 分龄/BGM/护眼胶囊
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(context, 12) }
        }

        val brand = TextView(context).apply {
            text = "少儿乐园"
            setTextColor(0xFF0F172A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            val ph = dp(context, 11)
            val pv = dp(context, 6)
            setPadding(ph, pv, ph, pv)
            background = rounded(context, COLOR_WARM_GOLD, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(context, 10) }
        }
        navRow.addView(brand)

        tabButtons.clear()
        Section.values().forEachIndexed { idx, sec ->
            val btn = makePill(
                ctx = context,
                text = sec.title,
                active = sec == currentSection,
                onUp = {
                    restoreTopBarSafely(null)
                    host.returnToTopNav()
                },
                onFocus = { restoreTopBarSafely(tabButtons[sec]) },
            ) {
                audio?.playClick()
                switchSection(sec)
            }.apply {
                id = View.generateViewId()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = dp(context, 8) }
            }
            tabButtons[sec] = btn
            navRow.addView(btn)
        }

        navRow.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        // 分龄切换
        val btnAge = makePill(
            context,
            currentAge.label,
            active = false,
            onUp = { restoreTopBarSafely(null); host.returnToTopNav() },
            onFocus = { restoreTopBarSafely(null) },
        ) {
            audio?.playClick()
            val all = AgeGroup.values()
            currentAge = all[(currentAge.ordinal + 1) % all.size]
            activeTopicIdx = 0
            host.putPreference("kids_age", currentAge.tag)
            ageBtn?.text = currentAge.label
            host.showToast("已切换分龄：${currentAge.label}")
            renderSection(currentSection)
        }
        ageBtn = btnAge
        navRow.addView(btnAge)

        // BGM 开关
        val btnBgm = makePill(
            context,
            if (bgmPref) "BGM：开" else "BGM：关",
            active = bgmPref,
            onUp = { restoreTopBarSafely(null); host.returnToTopNav() },
            onFocus = { restoreTopBarSafely(null) },
        ) {
            val nowOn = audio?.toggleBgm() == true
            host.putPreference("kids_bgm", if (nowOn) "1" else "0")
            bgmBtn?.text = if (nowOn) "BGM：开" else "BGM：关"
            bgmBtn?.background = focusablePillBg(context, nowOn)
            host.showToast(if (nowOn) "已开启轻快八音盒 BGM" else "已静音 BGM")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(context, 8) }
        }
        bgmBtn = btnBgm
        navRow.addView(btnBgm)

        // 护眼滤镜开关
        val btnEye = makePill(
            context,
            if (eyeCareOn) "护眼：开" else "护眼：关",
            active = eyeCareOn,
            onUp = { restoreTopBarSafely(null); host.returnToTopNav() },
            onFocus = { restoreTopBarSafely(null) },
        ) {
            audio?.playClick()
            eyeCareOn = !eyeCareOn
            host.putPreference("kids_eyecare", if (eyeCareOn) "1" else "0")
            applyEyeCareFilter(animated = true)
            eyeBtn?.text = if (eyeCareOn) "护眼：开" else "护眼：关"
            eyeBtn?.background = focusablePillBg(context, eyeCareOn)
            host.showToast(if (eyeCareOn) "已开启低蓝光护眼滤镜" else "已关闭护眼滤镜")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(context, 8) }
        }
        eyeBtn = btnEye
        navRow.addView(btnEye)

        mainCol.addView(navRow)

        val content = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentContainer = content
        mainCol.addView(content)
        frame.addView(mainCol)

        // 弹窗 / 选集 / 家长锁屏浮层
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(0xD9070B14.toInt())
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        overlayContainer = overlay
        frame.addView(overlay)

        // 最顶层低蓝光暖黄护眼遮罩（完全透传点击与焦点）
        val eyeView = View(context).apply {
            setBackgroundColor(0x2EFFAE42.toInt())
            alpha = if (eyeCareOn) 1f else 0f
            visibility = if (eyeCareOn) View.VISIBLE else View.GONE
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        eyeCareOverlay = eyeView
        frame.addView(eyeView)

        if (limitMinutes > 0) startWatchTimer(limitMinutes)
        renderSection(currentSection)
        return frame
    }

    override fun onBackPressed(): Boolean {
        if (isLockedByTimer) {
            hostRef?.showToast("眼睛休息时间到了，请由家长答题解锁哦")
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
        eyeCareOverlay = null
        tabButtons.clear()
    }

    private fun switchSection(sec: Section) {
        currentSection = sec
        activeTopicIdx = 0
        val ctx = rootFrame?.context ?: return
        tabButtons.forEach { (s, btn) ->
            btn.background = focusablePillBg(ctx, s == sec)
        }
        renderSection(sec)
    }

    private fun renderSection(sec: Section) {
        val container = contentContainer ?: return
        val ctx = container.context
        container.removeAllViews()
        val nextView = when (sec) {
            Section.CARTOON -> buildVideoSection(ctx, KidsCatalog.topicsByAge[currentAge].orEmpty())
            Section.MOVIES -> buildVideoSection(ctx, KidsCatalog.movieTopics)
            Section.GAMES -> buildGamesLobbyView(ctx)
            Section.PARENTAL -> buildParentalControlView(ctx)
        }
        container.addView(nextView)
        // 平滑淡入上滑过渡动画（低配设备自动缩短）
        val animMs = if (hostRef?.isLowEndDevice == true) 110L else 240L
        nextView.alpha = 0f
        nextView.translationY = dp(ctx, 18).toFloat()
        nextView.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(animMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    // ──────────────────────── 1 & 2. 儿歌动画 / 动画电影板块 ────────────────────────
    private fun buildVideoSection(ctx: Context, topics: List<KidsTopic>): View {
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 2 else 4
        val navUpId = activeNavButtonId()
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // 专题筛选胶囊行
        val hScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 10) }
        }
        val topicRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val topicBtns = ArrayList<TextView>()

        val gridScroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val gridCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        gridScroll.addView(gridCol)

        fun loadTopic(idx: Int) {
            val t = topics.getOrNull(idx) ?: return
            activeTopicIdx = idx
            topicBtns.forEachIndexed { i, b -> b.background = focusablePillBg(ctx, i == idx) }
            gridCol.removeAllViews()
            gridCol.addView(makeSub(ctx, "正在加载「${t.title}」精选节目...", 13f))
            scope?.launch {
                val res = KidsMediaProvider.searchVideos(t.keyword)
                gridCol.removeAllViews()
                res.onSuccess { list ->
                    if (list.isEmpty()) {
                        gridCol.addView(makeSub(ctx, "暂未找到相关少儿内容，请切换其他专题。", 13f))
                    } else {
                        val tiles = list.map { buildVideoTile(ctx, it) }
                        addGridRows(ctx, gridCol, tiles, cols, gapDp = 12)
                    }
                }.onFailure { err ->
                    gridCol.addView(makeSub(ctx, "加载失败：${err.message}", 13f))
                }
            }
        }

        topics.forEachIndexed { idx, topic ->
            val btn = makePill(ctx, topic.title, active = idx == activeTopicIdx) {
                audio?.playClick()
                loadTopic(idx)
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

        loadTopic(activeTopicIdx.coerceIn(0, (topics.size - 1).coerceAtLeast(0)))
        return root
    }

    private fun buildVideoTile(ctx: Context, card: KidsVideoCard): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = focusableCardBg(ctx)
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
        val imgH = dp(ctx, if (hostRef?.isCompactUi == true) 105 else 132)
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(ctx, COLOR_CARD_ALT, 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, imgH)
        }
        box.addView(iv)
        box.addView(makeTitle(ctx, card.title, 13.5f).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(ctx, 2), dp(ctx, 7), dp(ctx, 2), dp(ctx, 3))
        })
        box.addView(makeSub(ctx, "${card.author}  ·  ${card.duration}  ·  ${card.playCount}", 11f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(ctx, 2), 0, dp(ctx, 2), 0)
        })

        if (card.coverUrl.isNotBlank()) {
            scope?.launch {
                val bmp = KidsMediaProvider.loadCover(card.coverUrl, maxDim = 360)
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }
        return box
    }

    private fun openVideoCard(ctx: Context, card: KidsVideoCard) {
        hostRef?.showToast("正在准备高清播放...")
        scope?.launch {
            val eps = KidsMediaProvider.fetchEpisodes(card.bvid)
            if (eps.isEmpty()) {
                hostRef?.showToast("未获取到该视频的分集信息")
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
                makePill(ctx, "P${ep.page} ${ep.title}") {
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
                // 播动画片时自动暂停背景 BGM，避免声音打架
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
                hostRef?.showToast("取流失败：${err.message}")
            }
        }
    }

    // ──────────────────────── 3. 益智小游戏大厅 ────────────────────────
    private fun buildGamesLobbyView(ctx: Context): View {
        val holder = FrameLayout(ctx)
        val navUpId = activeNavButtonId()

        fun showLobby() {
            holder.removeAllViews()
            val scroll = ScrollView(ctx).apply { attachImmersiveScroll(this, ctx) }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(makeSub(ctx, "专为电视遥控器设计的离线益智小游戏（方向键 + OK 键即玩，带翻牌/弹跳动画与八音盒音效）", 13f).apply {
                setPadding(0, 0, 0, dp(ctx, 14))
            })

            data class GameEntry(val title: String, val desc: String, val accent: Int, val launcher: () -> View)

            val games = listOf(
                GameEntry(
                    "记忆翻牌大挑战",
                    "4×3 大卡片 3D 翻牌配对，锻炼宝宝专注力与短期记忆力",
                    0xCC1E88E5.toInt(),
                ) {
                    KidsMiniGames.buildMemoryMatchView(ctx, audio ?: KidsAudioEngine(), scope!!) { showLobby() }
                },
                GameEntry(
                    "趣味算术大闯关",
                    "自动适配「${currentAge.label}」难度，4 选 1 闯关赢星星",
                    0xCC43A047.toInt(),
                ) {
                    KidsMiniGames.buildMathQuizView(ctx, currentAge, audio ?: KidsAudioEngine()) { showLobby() }
                },
                GameEntry(
                    "英语 & 拼音识字",
                    "双语大字配对消消乐，边玩边认识动物、颜色与日常词汇",
                    0xCCFB8C00.toInt(),
                ) {
                    KidsMiniGames.buildWordMatchView(ctx, audio ?: KidsAudioEngine()) { showLobby() }
                },
                GameEntry(
                    "数字华容道 3×3",
                    "经典九宫格滑动拼图，锻炼空间思维与逻辑推理能力",
                    0xCC8E24AA.toInt(),
                ) {
                    KidsMiniGames.buildSlidingPuzzleView(ctx, audio ?: KidsAudioEngine()) { showLobby() }
                },
            )

            val cards = games.map { g ->
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_focused), rounded(ctx, g.accent, 18, COLOR_WARM_GOLD, 3))
                        addState(intArrayOf(android.R.attr.state_pressed), rounded(ctx, g.accent, 18, COLOR_WARM_GOLD, 3))
                        addState(intArrayOf(), rounded(ctx, COLOR_CARD, 18, g.accent, 2))
                    }
                    val p = dp(ctx, 20)
                    setPadding(p, p, p, p)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    nextFocusUpId = navUpId
                    attachFocusScale(this)
                    addView(makeTitle(ctx, g.title, 19f))
                    addView(makeSub(ctx, g.desc, 13f).apply {
                        setPadding(0, dp(ctx, 8), 0, dp(ctx, 14))
                    })
                    addView(TextView(ctx).apply {
                        text = "按 OK 键开始游戏 →"
                        setTextColor(COLOR_WARM_GOLD)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.DEFAULT_BOLD
                    })
                    setOnClickListener {
                        audio?.playClick()
                        holder.removeAllViews()
                        val gv = g.launcher()
                        holder.addView(gv)
                        gv.alpha = 0f
                        gv.scaleX = 0.96f
                        gv.scaleY = 0.96f
                        gv.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()
                    }
                }
            }
            addGridRows(ctx, col, cards, 2, gapDp = 14)
            scroll.addView(col)
            holder.addView(scroll)
        }

        showLobby()
        return holder
    }

    // ──────────────────────── 4. 家长控制与护眼时长锁 ────────────────────────
    private fun buildParentalControlView(ctx: Context): View {
        val navUpId = activeNavButtonId()
        val scroll = ScrollView(ctx)
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, COLOR_CARD, 16, COLOR_BORDER, 1)
            val p = dp(ctx, 18)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 14) }
        }
        card.addView(makeTitle(ctx, "单次观看时长锁（防沉迷护眼）", 16.5f))
        val timerText = if (limitMinutes > 0) {
            "当前已开启：单次限时 $limitMinutes 分钟（剩余约 ${(remainingSeconds + 59) / 60} 分钟），到点将自动锁屏提醒休息。"
        } else {
            "当前未限制观看时长。点击下方按钮设置倒计时，到点后需家长答对两位数乘法题才可解锁。"
        }
        card.addView(makeSub(ctx, timerText, 13f).apply { setPadding(0, dp(ctx, 6), 0, dp(ctx, 12)) })

        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0 to "不限时", 15 to "15 分钟", 30 to "30 分钟", 45 to "45 分钟", 60 to "60 分钟").forEachIndexed { idx, (min, label) ->
            row.addView(makePill(ctx, label, active = limitMinutes == min) {
                audio?.playClick()
                limitMinutes = min
                hostRef?.putPreference("kids_limit_min", min.toString())
                if (min > 0) {
                    startWatchTimer(min)
                    hostRef?.showToast("已设置单次观看时长：$min 分钟")
                } else {
                    timerJob?.cancel()
                    remainingSeconds = 0
                    hostRef?.showToast("已关闭观看时长限制")
                }
                renderSection(Section.PARENTAL)
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = dp(ctx, 10) }
            })
        }
        card.addView(row)
        col.addView(card)

        // 立刻测试家长休息锁屏按钮
        val testCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(ctx, COLOR_CARD, 16, COLOR_BORDER, 1)
            val p = dp(ctx, 18)
            setPadding(p, p, p, p)
        }
        testCard.addView(makeTitle(ctx, "立即进入护眼休息锁屏", 16f))
        testCard.addView(makeSub(ctx, "可立刻锁定少儿页面让宝宝休息眼睛，需由家长完成两位数乘法校验解锁。", 13f).apply {
            setPadding(0, dp(ctx, 6), 0, dp(ctx, 12))
        })
        testCard.addView(makePill(ctx, "立即锁屏（测试家长解锁）", active = true) {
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
            background = rounded(ctx, 0xF5111B2E.toInt(), 20, COLOR_WARM_GOLD, 2)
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
            setTextColor(COLOR_WARM_GOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(ctx, 16))
        })
        val optRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        shuffled.forEachIndexed { idx, v ->
            optRow.addView(makePill(ctx, v.toString(), active = false) {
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
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 90), dp(ctx, 48)).apply {
                    if (idx > 0) marginStart = dp(ctx, 10)
                }
            })
        }
        card.addView(optRow)
        ov.addView(card)
        ov.visibility = View.VISIBLE
        optRow.getChildAt(0)?.requestFocus()
    }

    // ──────────────────────── UI / 动画 / 沉浸工具 ────────────────────────
    private fun applyEyeCareFilter(animated: Boolean) {
        val v = eyeCareOverlay ?: return
        if (eyeCareOn) {
            v.visibility = View.VISIBLE
            if (animated) v.animate().alpha(1f).setDuration(250).start() else v.alpha = 1f
        } else {
            if (animated) {
                v.animate().alpha(0f).setDuration(220).withEndAction { v.visibility = View.GONE }.start()
            } else {
                v.alpha = 0f
                v.visibility = View.GONE
            }
        }
    }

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
            background = rounded(ctx, 0xF2121D30.toInt(), 18, COLOR_WARM_GOLD, 1)
            val p = dp(ctx, 18)
            setPadding(p, p, p, p)
            val w = dp(ctx, if (hostRef?.isCompactUi == true) 320 else 540)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(makeTitle(ctx, title, 16f).apply { setPadding(0, 0, 0, dp(ctx, 12)) })
        val scroll = ScrollView(ctx)
        val inner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        builder(inner)
        inner.addView(makePill(ctx, "关闭（返回键）") { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(ctx, 8) }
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

    private fun focusablePillBg(ctx: Context, active: Boolean): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            rounded(ctx, if (active) COLOR_PRIMARY_FOCUS else COLOR_CARD_FOCUS, 20, COLOR_WARM_GOLD, 2),
        )
        addState(
            intArrayOf(android.R.attr.state_pressed),
            rounded(ctx, COLOR_PRIMARY_FOCUS, 20, COLOR_WARM_GOLD, 2),
        )
        addState(
            intArrayOf(),
            rounded(ctx, if (active) COLOR_PRIMARY else COLOR_CARD_ALT, 20, COLOR_BORDER, 1),
        )
    }

    private fun focusableCardBg(ctx: Context): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(ctx, COLOR_CARD_FOCUS, 14, COLOR_WARM_GOLD, 3))
        addState(intArrayOf(android.R.attr.state_pressed), rounded(ctx, COLOR_CARD_FOCUS, 14, COLOR_WARM_GOLD, 3))
        addState(intArrayOf(), rounded(ctx, COLOR_CARD, 14, COLOR_BORDER, 1))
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
        setTextColor(COLOR_TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val ph = dp(ctx, 13)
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

    private fun makeTitle(ctx: Context, text: String, sizeSp: Float): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(COLOR_TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun makeSub(ctx: Context, text: String, sizeSp: Float): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(COLOR_SUB)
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
