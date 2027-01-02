package com.aiotvlauncher.plugin.tv

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.aiotvlauncher.grandmatv.GrandmaPrefs
import com.aiotvlauncher.grandmatv.GrandmaVoiceAnnouncer
import com.aiotvlauncher.grandmatv.TlsCompat
import com.aiotvlauncher.grandmatv.ysp.MiguLiveClient
import com.aiotvlauncher.grandmatv.ysp.YangshipinLiveProxy
import com.aiotvlauncher.grandmatv.ysp.YangshipinNativeClient
import com.aiotvlauncher.grandmatv.ysp.YangshipinNativeClient.YspChannel
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * GrandmaTV 官方电视直播插件（SDK v1 纯 View 零资源冲突）：
 * - 导航栏显示名称「电视」，进入时自动隐藏宿主导航栏实现 100% 全屏秒播，退出/返回时自动恢复导航栏；
 * - 复用央视频原生 + 咪咕多路兜底秒切 + 127.0.0.1 本地防断流代理 + Media3 抗抖动大水池；
 * - 支持遥控器 ↑/↓ 换台、0-9 数字直选台、OK/→/菜单呼出超大字号频道抽屉、← 切清晰度、长按/→ 设默认起播台；
 * - 支持触屏中间上下滑换台、轻点呼出抽屉、左边缘调亮度、右边缘调音量。
 */
class GrandmaTvFeaturePlugin : AioFeaturePlugin {

    override val id: String = "official.tv"
    override val tabLabel: String = "电视"
    override val version: String = "1.0.4"
    override val author: String = "AioTV Official"
    override val description: String =
        "极简大字央视/卫视直播（GrandmaTV 插件版）：新增换台语音播报、7-22点准点报时与网络卡顿语音提醒（双引擎TTS适配无语音包盒子）"

    private var activeRoot: TvComposeViewHost? = null

    override fun createView(context: Context, host: AioHostContext): View {
        releaseActive()
        val view = TvComposeViewHost(context, host)
        activeRoot = view
        return view
    }

    override fun onBackPressed(): Boolean {
        val root = activeRoot ?: return false
        return root.handleBackPressed()
    }

    override fun onDestroy() {
        releaseActive()
    }

    private fun releaseActive() {
        setHostTopBarHiddenHold(false)
        activeRoot?.release()
        activeRoot = null
    }

    companion object {
        /**
         * 使用宿主 ShellChrome.apply(hold) 锁定隐藏顶栏，避免切 Tab 后的异步 show() 把顶栏重新顶出；
         * 退出时释放 hold 恢复顶栏。
         */
        internal fun setHostTopBarHiddenHold(hidden: Boolean) {
            runCatching {
                val cls = Class.forName("com.aiotvlauncher.ui.shell.ShellChrome")
                val inst = cls.getField("INSTANCE").get(null)
                val applyMethod = cls.getMethod("apply", Map::class.java)
                if (hidden) {
                    applyMethod.invoke(inst, mapOf("tv_live" to false))
                } else {
                    applyMethod.invoke(inst, emptyMap<String, Boolean>())
                }
            }
        }

        internal fun isHostTopBarVisible(): Boolean = runCatching {
            val cls = Class.forName("com.aiotvlauncher.ui.shell.ShellChrome")
            val inst = cls.getField("INSTANCE").get(null)
            cls.getMethod("getTopBarVisible").invoke(inst) as? Boolean ?: false
        }.getOrDefault(false)
    }
}

/**
 * 类名包含 `ComposeView` 以确保宿主 `PluginFocusHostLayout` 将 D-Pad ↑/↓/←/→ 事件完整转发给电视直播自行处理
 * （全屏播放时 ↑/↓ 换台、← 切画质、→/OK 呼出频道抽屉，不被宿主误判为焦距回顶栏）。
 */
@OptIn(UnstableApi::class)
private class TvComposeViewHost(
    context: Context,
    private val host: AioHostContext,
) : FrameLayout(context) {

    private val appCtx: Context = context.applicationContext ?: context
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val uiHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private val videoContainer: FrameLayout
    private val surfaceView: SurfaceView
    private val channelBanner: LinearLayout
    private val tvBannerNum: TextView
    private val tvBannerName: TextView
    private val tvBannerStartupTag: TextView
    private val tvBannerMeta: TextView

    private val centerHintBox: LinearLayout
    private val tvCenterTitle: TextView
    private val tvCenterSub: TextView
    private val tvClockPill: TextView
    private val tvDigitOverlay: TextView

    private val drawerPanel: LinearLayout
    private val tvDrawerTitle: TextView
    private val btnShowNav: TextView
    private val btnCloseDrawer: TextView
    private val btnSetCurrentStartup: TextView
    private val btnQuality: TextView
    private val btnFilter: TextView
    private val btnVoice: TextView
    private val lvChannels: ListView
    private val voiceAnnouncer = GrandmaVoiceAnnouncer(appCtx)

    private var player: ExoPlayer? = null
    private val channelAdapter = ChannelListAdapter()

    private var allChannels: List<YspChannel> = emptyList()
    private var visibleChannels: List<YspChannel> = emptyList()
    private var currentIndex: Int = -1
    private var currentChannel: YspChannel? = null
    private var currentRateLabel: String = ""
    private var videoWidth: Int = 16
    private var videoHeight: Int = 9

    private var playJob: Job? = null
    private var retryJob: Job? = null
    private var consecutiveErrors: Int = 0
    private var stoppedByBackground: Boolean = false
    private var channelRenderedReady: Boolean = false
    private var miguCatalogPrewarmed: Boolean = false
    private var released: Boolean = false
    private var screenReceiverRegistered: Boolean = false

    private val digitBuffer = StringBuilder()

    // 触屏手势状态
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val swipeThresholdPx: Float = density * 52f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var gestureMode: Int = 0
    private var startBrightness: Float = 0.5f
    private var startVolume: Int = 0
    private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val maxVolume: Int = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private val hideBannerRunnable = Runnable { channelBanner.visibility = View.GONE }
    private val hideCenterHintRunnable = Runnable { centerHintBox.visibility = View.GONE }
    private val showBufferingHintRunnable = Runnable {
        val ch = currentChannel ?: return@Runnable
        if (player?.playbackState == Player.STATE_BUFFERING && player?.playWhenReady == true) {
            showCenterHint(title = ch.name, sub = "网络稍慢，正在恢复画面…", autoHideMs = 0L)
            voiceAnnouncer.announceNetworkProblem(suggestSwitch = false)
        }
    }
    private val bufferingWatchdogRunnable = Runnable {
        if (player?.playbackState == Player.STATE_BUFFERING && player?.playWhenReady == true && currentChannel != null) {
            voiceAnnouncer.announceNetworkProblem(suggestSwitch = true)
            scheduleAutoReconnect("网络波动较久，正在重新连接…")
        }
    }
    private val prewarmAdjacentRunnable = Runnable { prewarmAdjacentChannels() }
    private val commitDigitRunnable = Runnable { commitDigitSelection() }
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val clockTickRunnable: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            tvClockPill.text = clockFmt.format(Date())
            voiceAnnouncer.checkHourlyChime()
            uiHandler.postDelayed(this, 1_000L)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> suspendPlayback()
                Intent.ACTION_SCREEN_ON -> resumePlaybackIfNeeded()
            }
        }
    }

    private val localLoopbackClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        keepScreenOn = true
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS

        // 1. 全屏视频层（SurfaceView 硬件 Overlay 直出，与独立版 GrandmaTV 同等满帧秒播）
        videoContainer = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        surfaceView = SurfaceView(context)
        videoContainer.addView(
            surfaceView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        addView(videoContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 2. 右上角大字时钟胶囊
        tvClockPill = TextView(context).apply {
            setTextColor(0xE6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = roundRect(0x88000000.toInt(), dp(10).toFloat())
        }
        addView(
            tvClockPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(20)
                marginEnd = dp(24)
            }
        )

        // 3. 右上数字直选台提示
        tvDigitOverlay = TextView(context).apply {
            setTextColor(0xFFFFC857.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(8), dp(20), dp(8))
            background = roundRect(0xCC0A1020.toInt(), dp(14).toFloat(), 0xFFFFC857.toInt(), dp(2))
            visibility = View.GONE
        }
        addView(
            tvDigitOverlay,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(74)
                marginEnd = dp(24)
            }
        )

        // 4. 中央半透明状态/切台提示盒
        centerHintBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(18), dp(28), dp(18))
            background = roundRect(0xCC0B1222.toInt(), dp(16).toFloat(), 0x44FFFFFF, dp(1))
            visibility = View.GONE
        }
        tvCenterTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        tvCenterSub = TextView(context).apply {
            setTextColor(0xCCDFE6F5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        centerHintBox.addView(tvCenterTitle)
        centerHintBox.addView(tvCenterSub)
        addView(
            centerHintBox,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // 5. 底部超大字号频道信息横幅
        channelBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(16), dp(28), dp(18))
            background = roundRect(0xD80A1020.toInt(), dp(16).toFloat(), 0x33FFFFFF, dp(1))
            visibility = View.GONE
        }
        val bannerTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvBannerNum = TextView(context).apply {
            setTextColor(0xFFFFC857.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(14), 0)
        }
        tvBannerName = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvBannerStartupTag = TextView(context).apply {
            text = "默认起播"
            setTextColor(0xFF0A1020.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = roundRect(0xFFFFC857.toInt(), dp(8).toFloat())
            visibility = View.GONE
        }
        bannerTopRow.addView(tvBannerNum)
        bannerTopRow.addView(tvBannerName, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        bannerTopRow.addView(
            tvBannerStartupTag,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12)
            }
        )
        tvBannerMeta = TextView(context).apply {
            setTextColor(0xCCCFD8EC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(6), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        channelBanner.addView(bannerTopRow)
        channelBanner.addView(tvBannerMeta)
        addView(
            channelBanner,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = dp(32)
                marginEnd = dp(32)
                bottomMargin = dp(24)
            }
        )

        // 6. 左侧超大字号频道抽屉
        drawerPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEB0B111F.toInt())
            setPadding(dp(18), dp(20), dp(18), dp(18))
            visibility = View.GONE
            isClickable = true
        }
        val drawerHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvDrawerTitle = TextView(context).apply {
            text = "电视频道"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val idBtnShowNav = View.generateViewId()
        val idBtnClose = View.generateViewId()
        val idBtnStartup = View.generateViewId()
        val idBtnQuality = View.generateViewId()
        val idBtnFilter = View.generateViewId()
        val idBtnVoice = View.generateViewId()
        val idList = View.generateViewId()

        btnShowNav = makeActionButton("导航栏") {
            hideDrawer()
            GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(false)
            host.returnToTopNav()
        }.apply {
            id = idBtnShowNav
            nextFocusRightId = idBtnClose
            nextFocusDownId = idBtnStartup
            nextFocusUpId = idBtnShowNav
            nextFocusLeftId = idBtnShowNav
        }
        btnCloseDrawer = makeActionButton("关闭") { hideDrawer() }.apply {
            id = idBtnClose
            nextFocusLeftId = idBtnShowNav
            nextFocusDownId = idBtnFilter
            nextFocusUpId = idBtnClose
            nextFocusRightId = idBtnClose
        }
        drawerHeader.addView(tvDrawerTitle, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        drawerHeader.addView(btnShowNav)
        drawerHeader.addView(
            btnCloseDrawer,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        drawerPanel.addView(drawerHeader)

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        btnSetCurrentStartup = makeActionButton("设为起播台") {
            currentChannel?.let { markAsStartupChannel(it) }
        }.apply {
            id = idBtnStartup
            nextFocusUpId = idBtnShowNav
            nextFocusDownId = idList
            nextFocusRightId = idBtnQuality
            nextFocusLeftId = idBtnStartup
        }
        btnQuality = makeActionButton("1080P") { cycleQuality() }.apply {
            id = idBtnQuality
            nextFocusUpId = idBtnShowNav
            nextFocusDownId = idList
            nextFocusLeftId = idBtnStartup
            nextFocusRightId = idBtnFilter
        }
        btnFilter = makeActionButton("全部") { cycleGroupFilter() }.apply {
            id = idBtnFilter
            nextFocusUpId = idBtnClose
            nextFocusDownId = idList
            nextFocusLeftId = idBtnQuality
            nextFocusRightId = idBtnVoice
        }
        btnVoice = makeActionButton(GrandmaPrefs.voiceModeLabel(GrandmaPrefs.getVoiceMode(appCtx))) {
            val next = GrandmaPrefs.cycleVoiceMode(appCtx)
            btnVoice.text = GrandmaPrefs.voiceModeLabel(next)
            val tip = when (next) {
                0 -> "已开启换台播报、准点报时与网络提醒"
                1 -> "已开启换台播报与网络提醒，关闭准点报时"
                else -> "已关闭全部语音播报"
            }
            showCenterHint(GrandmaPrefs.voiceModeLabel(next), tip, autoHideMs = 2_000L)
            if (next != 2) voiceAnnouncer.speak(tip, interrupt = true)
        }.apply {
            id = idBtnVoice
            nextFocusUpId = idBtnClose
            nextFocusDownId = idList
            nextFocusLeftId = idBtnFilter
            nextFocusRightId = idBtnVoice
        }
        actionRow.addView(btnSetCurrentStartup, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.15f))
        actionRow.addView(
            btnQuality,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 0.85f).apply { marginStart = dp(6) }
        )
        actionRow.addView(
            btnFilter,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 0.85f).apply { marginStart = dp(6) }
        )
        actionRow.addView(
            btnVoice,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.05f).apply { marginStart = dp(6) }
        )
        drawerPanel.addView(actionRow)

        val hintBar = TextView(context).apply {
            text = "上下键选台 · 确认播放 · 右键或长按设为起播台 · 返回显示导航"
            setTextColor(0x99CFD8EC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        drawerPanel.addView(hintBar)

        lvChannels = TvChannelComposeViewList(context).apply {
            id = idList
            nextFocusUpId = idBtnStartup
            divider = null
            dividerHeight = dp(6)
            isVerticalScrollBarEnabled = true
            itemsCanFocus = false
            adapter = channelAdapter
            setSelector(android.R.color.transparent)
            setOnItemClickListener { _, _, position, _ ->
                if (position in visibleChannels.indices) {
                    hideDrawer()
                    playAtIndex(position, userInitiated = true)
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val target = visibleChannels.getOrNull(position) ?: return@setOnItemLongClickListener true
                markAsStartupChannel(target)
                true
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            // 第 0 项按上键：精准上移到抽屉顶部的「设为起播台」按钮，绝不逃逸到宿主导航栏
                            if (selectedItemPosition <= 0) {
                                btnSetCurrentStartup.requestFocus()
                                return@setOnKeyListener true
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            val pos = selectedItemPosition
                            val target = visibleChannels.getOrNull(pos)
                            if (target != null) {
                                markAsStartupChannel(target)
                                return@setOnKeyListener true
                            }
                        }
                    }
                }
                false
            }
        }
        drawerPanel.addView(lvChannels, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val drawerWidth = if (host.isCompactUi) dp(320) else dp(440)
        addView(drawerPanel, LayoutParams(drawerWidth, LayoutParams.MATCH_PARENT, Gravity.START))

        // 触屏监听
        setOnTouchListener { _, event -> handleScreenTouch(event) }

        // 初始化央视频设备身份与兼容 TLS 客户端
        YangshipinNativeClient.setHttpClient(TlsCompat.buildClient())
        val (savedGuid, savedEstid) = GrandmaPrefs.loadIdentity(appCtx)
        val identity = YangshipinNativeClient.ensureIdentity(savedGuid, savedEstid)
        if (savedGuid.isNullOrBlank() || savedEstid.isNullOrBlank()) {
            GrandmaPrefs.saveIdentity(appCtx, identity.guid, identity.estid)
        }

        refreshSettingButtons()
        uiHandler.post(clockTickRunnable)
        initPlayer()
        registerScreenReceiver()
        bootstrapAndAutoPlay()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 进入「电视」Tab 持锁隐藏宿主顶部导航栏并接管遥控器焦点
        val lockHideAndFocus = Runnable {
            if (released) return@Runnable
            GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(true)
            if (drawerPanel.visibility != View.VISIBLE) {
                requestFocusFromTouch()
                requestFocus()
            }
        }
        GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(true)
        post(lockHideAndFocus)
        uiHandler.postDelayed(lockHideAndFocus, 180L)
        uiHandler.postDelayed(lockHideAndFocus, 500L)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateVideoAspectLayout()
    }

    private fun updateVideoAspectLayout() {
        val parentW = width
        val parentH = height
        if (parentW <= 0 || parentH <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val viewRatio = parentW.toFloat() / parentH.toFloat()
        val lp = surfaceView.layoutParams as LayoutParams
        if (videoRatio > viewRatio) {
            lp.width = parentW
            lp.height = (parentW / videoRatio).toInt().coerceAtLeast(1)
        } else {
            lp.height = parentH
            lp.width = (parentH * videoRatio).toInt().coerceAtLeast(1)
        }
        lp.gravity = Gravity.CENTER
        surfaceView.layoutParams = lp
    }

    private fun initPlayer() {
        val okFactory = OkHttpDataSource.Factory(localLoopbackClient)
        val sourceFactory = DefaultMediaSourceFactory(okFactory)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(12_000, 30_000, 500, 2_200)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val renderers = DefaultRenderersFactory(appCtx)
            .setEnableDecoderFallback(true)

        val exo = ExoPlayer.Builder(appCtx)
            .setRenderersFactory(renderers)
            .setMediaSourceFactory(sourceFactory)
            .setLoadControl(loadControl)
            .build()

        exo.playWhenReady = true
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        consecutiveErrors = 0
                        channelRenderedReady = true
                        cancelBufferingTimers()
                        hideCenterHint()
                        uiHandler.removeCallbacks(prewarmAdjacentRunnable)
                        uiHandler.postDelayed(prewarmAdjacentRunnable, 1_500L)
                    }
                    Player.STATE_BUFFERING -> {
                        if (exo.playWhenReady && currentChannel != null) {
                            cancelBufferingTimers()
                            if (channelRenderedReady) {
                                uiHandler.postDelayed(showBufferingHintRunnable, 3_500L)
                                uiHandler.postDelayed(bufferingWatchdogRunnable, 14_000L)
                            } else {
                                uiHandler.postDelayed(bufferingWatchdogRunnable, 16_000L)
                            }
                        }
                    }
                    Player.STATE_ENDED -> {
                        cancelBufferingTimers()
                        scheduleAutoReconnect("直播信号波动，正在重新连接…")
                    }
                    else -> Unit
                }
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) {
                    videoWidth = size.width
                    videoHeight = size.height
                    updateVideoAspectLayout()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                android.util.Log.w("GrandmaTvPlugin", "播放异常: ${error.errorCodeName}(${error.errorCode})", error)
                val isDecoderErr = error.errorCode in 4001..4005
                val hint = if (isDecoderErr) {
                    "解码器重置中，自动切流畅画质…"
                } else {
                    "重连中(${friendlyPlaybackError(error)})…"
                }
                scheduleAutoReconnect(hint, forceRecreatePlayer = isDecoderErr)
            }
        })
        exo.setVideoSurfaceView(surfaceView)
        player = exo
    }

    private fun recreatePlayer() {
        runCatching {
            player?.clearVideoSurfaceView(surfaceView)
            player?.release()
        }
        player = null
        if (!released) initPlayer()
    }

    private fun friendlyPlaybackError(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "网络连接失败"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "网络超时"
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "直播节点波动"
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "刷新直播清单"
        in 4001..4005 -> "切兼容解码"
        else -> error.errorCodeName.removePrefix("ERROR_CODE_").take(18)
    }

    private fun bootstrapAndAutoPlay() {
        val cached = GrandmaPrefs.loadCachedChannels(appCtx)
        if (cached.isNotEmpty()) {
            allChannels = cached
            applyFilterAndKeepOrPickStartup(startPlaying = true)
        } else {
            showCenterHint("正在打开电视直播…", "请稍候", autoHideMs = 0L)
        }

        mainScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                runCatching { YangshipinNativeClient.fetchChannels(forceRefresh = true) }.getOrNull()
            }
            if (released) return@launch
            if (!fresh.isNullOrEmpty()) {
                GrandmaPrefs.saveCachedChannels(appCtx, fresh)
                val hadNone = allChannels.isEmpty()
                allChannels = fresh
                applyFilterAndKeepOrPickStartup(startPlaying = hadNone)
            } else if (allChannels.isEmpty()) {
                showCenterHint("暂未连上网络", "3 秒后自动重试…", autoHideMs = 0L)
                delay(3_000L)
                if (!released) bootstrapAndAutoPlay()
            }
        }
    }

    private fun applyFilterAndKeepOrPickStartup(startPlaying: Boolean) {
        val filter = GrandmaPrefs.getGroupFilter(appCtx)
        visibleChannels = GrandmaPrefs.filterChannels(allChannels, filter)
        tvDrawerTitle.text = "电视频道（${visibleChannels.size}）"
        channelAdapter.notifyDataSetChanged()

        if (visibleChannels.isEmpty()) return
        val curPid = currentChannel?.pid
        if (!startPlaying && curPid != null) {
            val existingIdx = visibleChannels.indexOfFirst { it.pid == curPid }
            if (existingIdx >= 0) {
                currentIndex = existingIdx
                currentChannel = visibleChannels[existingIdx]
                return
            }
        }
        val startupIdx = GrandmaPrefs.pickStartupIndex(visibleChannels, GrandmaPrefs.getStartupPid(appCtx))
        if (startupIdx >= 0) {
            playAtIndex(startupIdx, userInitiated = false)
        }
    }

    private fun playAtIndex(
        index: Int,
        userInitiated: Boolean,
        overrideDef: String? = null,
        debounceMs: Long = 0L,
        bypassCache: Boolean = false,
    ) {
        val ch = visibleChannels.getOrNull(index) ?: return
        val switchedChannel = currentChannel?.pid != ch.pid
        currentIndex = index
        currentChannel = ch
        channelRenderedReady = false
        cancelBufferingTimers()
        uiHandler.removeCallbacks(prewarmAdjacentRunnable)
        if (userInitiated || switchedChannel) consecutiveErrors = 0
        retryJob?.cancel()
        playJob?.cancel()

        val targetDef = overrideDef ?: GrandmaPrefs.getDefinition(appCtx)
        currentRateLabel = GrandmaPrefs.definitionShortLabel(targetDef)
        showChannelBanner(index, ch, currentRateLabel)
        channelAdapter.notifyDataSetChanged()

        if (userInitiated) {
            showCenterHint("${formatNum(index + 1)}  ${ch.name}", "正在切换频道…", autoHideMs = 0L)
        } else {
            showCenterHint(ch.name, "正在打开直播…", autoHideMs = 0L)
        }

        playJob = mainScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            if (userInitiated && !released && currentChannel?.pid == ch.pid) {
                voiceAnnouncer.announceChannelSwitch(ch.name)
            }
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    YangshipinLiveProxy.openChannel(ch.pid, ch.streamId, targetDef, bypassCache = bypassCache)
                }
            }
            if (released || currentChannel?.pid != ch.pid) return@launch
            res.onSuccess { (proxyUrl, state) ->
                currentRateLabel = state.rateLabel.ifBlank { GrandmaPrefs.definitionShortLabel(state.actualDef) }
                showChannelBanner(index, ch, currentRateLabel)
                val exo = player ?: return@onSuccess
                val itemBuilder = MediaItem.Builder().setUri(proxyUrl)
                if (proxyUrl.contains(".m3u8", ignoreCase = true) ||
                    proxyUrl.startsWith("http://127.0.0.1:", ignoreCase = true)
                ) {
                    itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                    itemBuilder.setLiveConfiguration(
                        MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(10_000L)
                            .setMinOffsetMs(6_000L)
                            .setMaxOffsetMs(25_000L)
                            .setMinPlaybackSpeed(0.97f)
                            .setMaxPlaybackSpeed(1.03f)
                            .build()
                    )
                }
                runCatching {
                    exo.setMediaItem(itemBuilder.build())
                    exo.prepare()
                    exo.playWhenReady = true
                }.onFailure {
                    scheduleAutoReconnect("播放器重载中…")
                }
            }.onFailure { err ->
                android.util.Log.w("GrandmaTvPlugin", "起播失败[${ch.name}]: ${err.message}", err)
                scheduleAutoReconnect("重连中(${shortErrorHint(err)})…")
            }
        }
    }

    private fun shortErrorHint(err: Throwable?): String {
        val raw = listOfNotNull(err?.message, err?.cause?.message)
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        return when {
            raw.contains("code=25", true) || raw.contains("code=57", true) -> "清晰度受限，自动切标清"
            raw.contains("HTTP=403", true) || raw.contains("HTTP 403", true) -> "节点403(检查是否开海外代理)"
            raw.contains("timeout", true) || raw.contains("timed out", true) -> "连接超时"
            raw.contains("Unable to resolve", true) || raw.contains("UnknownHost", true) -> "DNS解析失败"
            raw.contains("SSL", true) || raw.contains("Handshake", true) || raw.contains("Cert", true) -> "SSL握手失败"
            raw.isNotBlank() && !raw.matches(Regex("^[A-Za-z0-9_$.]{1,10}$")) -> raw.take(28)
            else -> "网络信号波动"
        }
    }

    private fun switchChannelBy(delta: Int) {
        if (visibleChannels.isEmpty()) return
        val next = GrandmaPrefs.wrapIndex(currentIndex, delta, visibleChannels.size)
        if (next >= 0) playAtIndex(next, userInitiated = true, debounceMs = 140L)
    }

    private fun prewarmAdjacentChannels() {
        val total = visibleChannels.size
        if (total <= 1 || currentIndex !in visibleChannels.indices) return
        val def = GrandmaPrefs.getDefinition(appCtx)
        val prevIdx = GrandmaPrefs.wrapIndex(currentIndex, -1, total)
        val nextIdx = GrandmaPrefs.wrapIndex(currentIndex, +1, total)
        if (prevIdx >= 0 && prevIdx != currentIndex) {
            val prev = visibleChannels[prevIdx]
            YangshipinLiveProxy.prewarmChannel(prev.pid, prev.streamId, def, prefetchSegment = true)
        }
        if (nextIdx >= 0 && nextIdx != currentIndex && nextIdx != prevIdx) {
            val next = visibleChannels[nextIdx]
            YangshipinLiveProxy.prewarmChannel(next.pid, next.streamId, def, prefetchSegment = true)
        }
        if (!miguCatalogPrewarmed) {
            miguCatalogPrewarmed = true
            for (sup in MiguLiveClient.cctvSupplements) {
                if (sup.pid != currentChannel?.pid) {
                    YangshipinLiveProxy.prewarmChannel(sup.pid, sup.streamId, def, prefetchSegment = false)
                }
            }
        }
    }

    private fun scheduleAutoReconnect(reason: String, forceRecreatePlayer: Boolean = false) {
        val ch = currentChannel ?: return
        val idx = currentIndex
        if (idx < 0 || released) return
        retryJob?.cancel()
        consecutiveErrors++
        showCenterHint(ch.name, reason, autoHideMs = 0L)
        voiceAnnouncer.announceNetworkProblem(suggestSwitch = consecutiveErrors >= 2)
        retryJob = mainScope.launch {
            val waitMs = if (consecutiveErrors <= 2) 2_200L else 4_500L
            delay(waitMs)
            if (released || currentChannel?.pid != ch.pid) return@launch
            if (forceRecreatePlayer || consecutiveErrors == 3) recreatePlayer()
            if (consecutiveErrors == 4) {
                val fresh = withContext(Dispatchers.IO) {
                    runCatching { YangshipinNativeClient.fetchChannels(forceRefresh = true) }.getOrNull()
                }
                if (!fresh.isNullOrEmpty()) {
                    GrandmaPrefs.saveCachedChannels(appCtx, fresh)
                    allChannels = fresh
                    visibleChannels = GrandmaPrefs.filterChannels(allChannels, GrandmaPrefs.getGroupFilter(appCtx))
                    channelAdapter.notifyDataSetChanged()
                    val refreshedIdx = visibleChannels.indexOfFirst { it.pid == ch.pid }
                    if (refreshedIdx >= 0) {
                        playAtIndex(refreshedIdx, userInitiated = false, overrideDef = "hd")
                        return@launch
                    }
                }
            }
            val preferred = GrandmaPrefs.getDefinition(appCtx)
            val fallbackDef = when {
                forceRecreatePlayer && preferred == "fhd" -> "shd"
                forceRecreatePlayer -> "hd"
                consecutiveErrors >= 3 -> "hd"
                consecutiveErrors == 2 && preferred == "fhd" -> "shd"
                else -> preferred
            }
            playAtIndex(idx, userInitiated = false, overrideDef = fallbackDef, bypassCache = true)
        }
    }

    private fun markAsStartupChannel(ch: YspChannel) {
        GrandmaPrefs.setStartupChannel(appCtx, ch.pid, ch.name)
        channelAdapter.notifyDataSetChanged()
        if (currentChannel?.pid == ch.pid && currentIndex >= 0) {
            showChannelBanner(currentIndex, ch, currentRateLabel)
        }
        showCenterHint("已设「${ch.name}」为起播台", "下次打开电视自动播放此频道", autoHideMs = 2_400L)
    }

    private fun cycleQuality() {
        val next = GrandmaPrefs.nextDefinition(GrandmaPrefs.getDefinition(appCtx))
        GrandmaPrefs.setDefinition(appCtx, next)
        refreshSettingButtons()
        showCenterHint("清晰度：${GrandmaPrefs.definitionShortLabel(next)}", null, autoHideMs = 1_800L)
        if (currentIndex >= 0) {
            playAtIndex(currentIndex, userInitiated = false, overrideDef = next)
        }
    }

    private fun cycleGroupFilter() {
        val next = GrandmaPrefs.getGroupFilter(appCtx).next()
        GrandmaPrefs.setGroupFilter(appCtx, next)
        refreshSettingButtons()
        applyFilterAndKeepOrPickStartup(startPlaying = false)
        showCenterHint("已切换：${next.label}", "共 ${visibleChannels.size} 个频道", autoHideMs = 1_800L)
    }

    private fun refreshSettingButtons() {
        val def = GrandmaPrefs.getDefinition(appCtx)
        btnQuality.text = when (def) {
            "fhd" -> "1080P"
            "shd" -> "720P"
            else -> "540P"
        }
        btnFilter.text = GrandmaPrefs.getGroupFilter(appCtx).label
    }

    private fun showDrawer() {
        // 打开抽屉时强制持锁隐藏顶栏，避免导航栏与抽屉顶行重叠；若顶栏仍可见则自动下移 76dp 避让
        GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(true)
        val topPad = if (GrandmaTvFeaturePlugin.isHostTopBarVisible()) dp(76) else dp(22)
        drawerPanel.setPadding(dp(18), topPad, dp(18), dp(18))
        refreshSettingButtons()
        drawerPanel.visibility = View.VISIBLE
        channelAdapter.notifyDataSetChanged()
        if (currentIndex in visibleChannels.indices) {
            lvChannels.setSelection(currentIndex)
        }
        lvChannels.requestFocusFromTouch()
        lvChannels.requestFocus()
    }

    private fun hideDrawer() {
        drawerPanel.visibility = View.GONE
        requestFocus()
    }

    private fun showChannelBanner(index: Int, ch: YspChannel, rate: String) {
        uiHandler.removeCallbacks(hideBannerRunnable)
        tvBannerNum.text = formatNum(index + 1)
        tvBannerName.text = ch.name
        tvBannerStartupTag.visibility = if (GrandmaPrefs.getStartupPid(appCtx) == ch.pid) View.VISIBLE else View.GONE
        val prog = ch.currentProgram.takeIf { it.isNotBlank() }?.let { " · 正在播：$it" }.orEmpty()
        tvBannerMeta.text = "$rate$prog · 上下键换台 · 确认键选台 · 返回显示导航"
        channelBanner.visibility = View.VISIBLE
        uiHandler.postDelayed(hideBannerRunnable, 3_600L)
    }

    private fun showCenterHint(title: String, sub: String?, autoHideMs: Long) {
        uiHandler.removeCallbacks(hideCenterHintRunnable)
        tvCenterTitle.text = title
        if (sub.isNullOrBlank()) {
            tvCenterSub.visibility = View.GONE
        } else {
            tvCenterSub.text = sub
            tvCenterSub.visibility = View.VISIBLE
        }
        centerHintBox.visibility = View.VISIBLE
        if (autoHideMs > 0L) {
            uiHandler.postDelayed(hideCenterHintRunnable, autoHideMs)
        }
    }

    private fun hideCenterHint() {
        uiHandler.removeCallbacks(hideCenterHintRunnable)
        centerHintBox.visibility = View.GONE
    }

    private fun cancelBufferingTimers() {
        uiHandler.removeCallbacks(showBufferingHintRunnable)
        uiHandler.removeCallbacks(bufferingWatchdogRunnable)
    }

    fun handleBackPressed(): Boolean {
        if (drawerPanel.visibility == View.VISIBLE) {
            hideDrawer()
            return true
        }
        // 退出全屏电视时释放隐藏锁自动恢复宿主导航栏，并返回 false 让宿主把焦点交回顶栏
        GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(false)
        return false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode
            // 0-9 数字键直选台
            if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
                val digit = code - KeyEvent.KEYCODE_0
                if (digitBuffer.length < 3) digitBuffer.append(digit)
                tvDigitOverlay.text = digitBuffer.toString()
                tvDigitOverlay.visibility = View.VISIBLE
                uiHandler.removeCallbacks(commitDigitRunnable)
                uiHandler.postDelayed(commitDigitRunnable, 1_200L)
                return true
            }
            if (drawerPanel.visibility != View.VISIBLE) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_CHANNEL_DOWN,
                    KeyEvent.KEYCODE_PAGE_UP -> {
                        switchChannelBy(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_CHANNEL_UP,
                    KeyEvent.KEYCODE_PAGE_DOWN -> {
                        switchChannelBy(+1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        showDrawer()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        cycleQuality()
                        return true
                    }
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_ESCAPE -> {
                        GrandmaTvFeaturePlugin.setHostTopBarHiddenHold(false)
                        host.returnToTopNav()
                        return true
                    }
                }
            } else {
                when (code) {
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_MENU -> {
                        hideDrawer()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        val cur = findFocus()
                        when (cur) {
                            lvChannels -> {
                                if (lvChannels.selectedItemPosition <= 0) {
                                    btnSetCurrentStartup.requestFocusFromTouch()
                                    btnSetCurrentStartup.requestFocus()
                                    return true
                                }
                            }
                            btnSetCurrentStartup, btnQuality -> {
                                btnShowNav.requestFocusFromTouch()
                                btnShowNav.requestFocus()
                                return true
                            }
                            btnFilter -> {
                                btnCloseDrawer.requestFocusFromTouch()
                                btnCloseDrawer.requestFocus()
                                return true
                            }
                            btnShowNav, btnCloseDrawer -> {
                                // 顶行按钮按上键停在抽屉内，绝不冒泡触发宿主跳回顶栏
                                return true
                            }
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val cur = findFocus()
                        when (cur) {
                            btnShowNav -> {
                                btnSetCurrentStartup.requestFocusFromTouch()
                                btnSetCurrentStartup.requestFocus()
                                return true
                            }
                            btnCloseDrawer -> {
                                btnFilter.requestFocusFromTouch()
                                btnFilter.requestFocus()
                                return true
                            }
                            btnSetCurrentStartup, btnQuality, btnFilter -> {
                                lvChannels.requestFocusFromTouch()
                                lvChannels.requestFocus()
                                if (visibleChannels.isNotEmpty() && lvChannels.selectedItemPosition < 0) {
                                    lvChannels.setSelection(currentIndex.coerceIn(0, visibleChannels.lastIndex))
                                }
                                return true
                            }
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun commitDigitSelection() {
        val raw = digitBuffer.toString()
        digitBuffer.clear()
        tvDigitOverlay.visibility = View.GONE
        val num = raw.toIntOrNull() ?: return
        val idx = num - 1
        if (idx in visibleChannels.indices) {
            hideDrawer()
            playAtIndex(idx, userInitiated = true)
        } else {
            showCenterHint("没有 $num 号频道", "共 ${visibleChannels.size} 个频道", autoHideMs = 1_800L)
        }
    }

    private fun handleScreenTouch(ev: MotionEvent): Boolean {
        if (drawerPanel.visibility == View.VISIBLE) {
            if (ev.action == MotionEvent.ACTION_UP && ev.x > drawerPanel.width) {
                hideDrawer()
                return true
            }
            return false
        }
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                gestureMode = 0
                startBrightness = currentBrightness()
                startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (gestureMode == 0) {
                    if (abs(dx) < touchSlop && abs(dy) < touchSlop) return true
                    if (abs(dy) >= abs(dx)) {
                        gestureMode = when {
                            downX in (w * 0.18f)..(w * 0.82f) -> 1
                            downX < w * 0.18f -> 2
                            else -> 3
                        }
                    } else {
                        return true
                    }
                }
                when (gestureMode) {
                    1 -> {
                        val delta = if (dy <= -swipeThresholdPx) +1 else if (dy >= swipeThresholdPx) -1 else 0
                        if (delta != 0 && visibleChannels.isNotEmpty()) {
                            val nextIdx = GrandmaPrefs.wrapIndex(currentIndex, delta, visibleChannels.size)
                            val target = visibleChannels[nextIdx]
                            showCenterHint(
                                "${formatNum(nextIdx + 1)}  ${target.name}",
                                if (delta > 0) "松手切换下一台" else "松手切换上一台",
                                autoHideMs = 0L,
                            )
                        }
                    }
                    2 -> {
                        findHostActivity()?.window?.let { win ->
                            val nextB = (startBrightness + (-dy / (h * 0.65f))).coerceIn(0.05f, 1f)
                            val lp = win.attributes
                            lp.screenBrightness = nextB
                            win.attributes = lp
                            showCenterHint("亮度 ${(nextB * 100).toInt()}%", null, autoHideMs = 1_200L)
                        }
                    }
                    3 -> {
                        val deltaV = (-dy / (h * 0.65f) * maxVolume).toInt()
                        val nextV = (startVolume + deltaV).coerceIn(0, maxVolume)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextV, 0)
                        val pct = (nextV * 100 / maxVolume).coerceIn(0, 100)
                        showCenterHint(if (nextV == 0) "已静音" else "音量 $pct%", null, autoHideMs = 1_200L)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dy = ev.y - downY
                when (gestureMode) {
                    0 -> showDrawer()
                    1 -> {
                        val delta = if (dy <= -swipeThresholdPx) +1 else if (dy >= swipeThresholdPx) -1 else 0
                        hideCenterHint()
                        if (delta != 0) switchChannelBy(delta)
                    }
                }
                gestureMode = 0
                return true
            }
        }
        return false
    }

    private fun findHostActivity(): Activity? {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private fun currentBrightness(): Float {
        val b = findHostActivity()?.window?.attributes?.screenBrightness ?: -1f
        if (b in 0f..1f) return b
        return runCatching {
            val sys = Settings.System.getInt(appCtx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            (sys / 255f).coerceIn(0.05f, 1f)
        }.getOrDefault(0.5f)
    }

    private fun suspendPlayback() {
        if (stoppedByBackground) return
        stoppedByBackground = true
        playJob?.cancel()
        retryJob?.cancel()
        runCatching {
            player?.playWhenReady = false
            player?.stop()
        }
    }

    private fun resumePlaybackIfNeeded() {
        if (!stoppedByBackground || released) return
        stoppedByBackground = false
        if (currentIndex in visibleChannels.indices) {
            playAtIndex(currentIndex, userInitiated = false)
        }
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(screenReceiver, filter)
            }
            screenReceiverRegistered = true
        }
    }

    fun release() {
        if (released) return
        released = true
        uiHandler.removeCallbacksAndMessages(null)
        mainScope.cancel()
        runCatching { voiceAnnouncer.release() }
        if (screenReceiverRegistered) {
            runCatching { appCtx.unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        runCatching {
            player?.clearVideoSurfaceView(surfaceView)
            player?.release()
        }
        player = null
    }

    private fun formatNum(n: Int): String = if (n < 10) "0$n" else n.toString()

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private fun roundRect(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
    }

    private fun focusableBtnBg(): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            roundRect(0xFF2563EB.toInt(), dp(10).toFloat(), 0xFFFFFFFF.toInt(), dp(2))
        )
        addState(
            intArrayOf(android.R.attr.state_pressed),
            roundRect(0xFF1D4ED8.toInt(), dp(10).toFloat())
        )
        addState(
            intArrayOf(),
            roundRect(0xFF1B2438.toInt(), dp(10).toFloat(), 0x33FFFFFF, dp(1))
        )
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): TextView = TvActionComposeViewButton(context).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(9), dp(12), dp(9))
        background = focusableBtnBg()
        isFocusable = true
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** 类名含 ComposeView，确保宿主 PluginFocusHostLayout 放行上下左右键给 ListView 自身滚动选台。 */
    private class TvChannelComposeViewList(context: Context) : ListView(context)

    /** 类名含 ComposeView，确保抽屉顶部操作按钮支持遥控器左右与向下进入频道列表。 */
    private class TvActionComposeViewButton(context: Context) : TextView(context)

    private inner class ChannelListAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleChannels.size
        override fun getItem(position: Int): YspChannel = visibleChannels[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val ch = visibleChannels[position]
            val isPlaying = currentChannel?.pid == ch.pid
            val isStartup = GrandmaPrefs.getStartupPid(appCtx) == ch.pid

            val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_selected),
                        roundRect(0xFF1E3A5F.toInt(), dp(12).toFloat(), 0xFF3FD8C2.toInt(), dp(2))
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        roundRect(0xFF1E3A5F.toInt(), dp(12).toFloat(), 0xFF3FD8C2.toInt(), dp(2))
                    )
                    addState(
                        intArrayOf(),
                        roundRect(0xFF131B2E.toInt(), dp(12).toFloat(), 0x22FFFFFF, dp(1))
                    )
                }
                val tvNum = TextView(context).apply {
                    tag = "num"
                    setTextColor(0xFFFFC857.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    typeface = Typeface.DEFAULT_BOLD
                    minWidth = dp(42)
                }
                val midCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val tvName = TextView(context).apply {
                    tag = "name"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvGroup = TextView(context).apply {
                    tag = "group"
                    setTextColor(0xAAB8C5DF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                midCol.addView(tvName)
                midCol.addView(tvGroup)
                val btnStart = TextView(context).apply {
                    tag = "startup"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    background = roundRect(0xFF22304C.toInt(), dp(8).toFloat())
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                }
                addView(tvNum)
                addView(midCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    btnStart,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(8)
                    }
                )
            }

            row.findViewWithTag<TextView>("num").text = formatNum(position + 1)
            row.findViewWithTag<TextView>("name").apply {
                text = if (isPlaying) "▶ ${ch.name}" else ch.name
                setTextColor(if (isPlaying) 0xFFFFC857.toInt() else Color.WHITE)
            }
            row.findViewWithTag<TextView>("group").text = buildString {
                append(ch.group)
                if (ch.currentProgram.isNotBlank()) append(" · ").append(ch.currentProgram)
            }
            row.findViewWithTag<TextView>("startup").apply {
                text = if (isStartup) "默认起播" else "设起播"
                alpha = if (isStartup) 1.0f else 0.65f
            }
            return row
        }
    }
}
