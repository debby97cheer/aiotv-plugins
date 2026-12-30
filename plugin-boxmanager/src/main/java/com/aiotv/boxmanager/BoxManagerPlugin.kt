package com.aiotv.boxmanager

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Environment
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * AioTVLauncher 万能导源 & 盒子管家插件（v1.1.0）。
 *
 * - 全透明沉浸背景，与宿主全局壁纸浑然一体；
 * - 接入宿主 ShellChrome：焦点下移浏览内容时自动隐藏顶栏，回到子导航行或按 ↑ 时丝滑恢复顶栏；
 * - 盒子状态 3 列可聚焦仪表盘 + 一键清理运行内存 / 清理缓存垃圾 / 清理残留 APK；
 * - 应用管理 3 列紧凑卡片网格（支持按大小/名称排序、打开/详情/导出APK/卸载）；
 * - 万能导源（11 类源 + 多层嵌套 ZIP）与局域网跨屏快传。
 */
class BoxManagerPlugin : AioFeaturePlugin {

    override val id: String = "com.aiotv.boxmanager"
    override val tabLabel: String = "管家"
    override val version: String = "1.2.3"
    override val author: String = "Community"
    override val description: String =
        "透明沉浸大屏管家：局域网快传、11类全能导源、3列硬件仪表盘与清理、多列应用管理及双栏 Root 文件管理器"

    private enum class Section(val title: String) {
        IMPORT("万能导源"),
        STATUS("盒子状态"),
        APPS("应用管理"),
        FILES("文件管理"),
        TRANSFER("局域网快传"),
    }

    private var scope: CoroutineScope? = null
    private var monitorJob: Job? = null
    private var server: LanTransferServer? = null

    private var appContext: Context? = null
    private var hostRef: AioHostContext? = null

    private var rootFrame: FrameLayout? = null
    private var mainColRef: LinearLayout? = null
    private var contentContainer: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private var lastFocusedBeforeOverlay: View? = null
    private val tabButtons = HashMap<Section, TextView>()
    private var currentSection: Section = Section.IMPORT

    private var lastImportLog: String = "等待导源：手机扫码上传 ZIP 压缩包 / 源文件，或点击右侧按钮一键扫描。"
    private var lastCleanHint: String = "提示：点击上方优化按钮可一键释放后台内存、清理缓存垃圾或删除残留 APK。"
    private var showSystemApps: Boolean = false
    private var sortAppsBySize: Boolean = false

    private var statusWidgets: StatusWidgets? = null
    private var importLogView: TextView? = null
    private var cleanHintView: TextView? = null
    private var fileManager: DualPaneFileManager? = null
    private var topBarHiddenState: Boolean = false
    private var suppressHideUntilMs: Long = 0L

    private data class StatusWidgets(
        val tvDeviceMain: TextView,
        val tvDeviceSub: TextView,
        val tvCpuMain: TextView,
        val tvCpuSub: TextView,
        val tvMemMain: TextView,
        val tvMemSub: TextView,
        val memBarHolder: FrameLayout,
        val tvStorMain: TextView,
        val tvStorSub: TextView,
        val storBarHolder: FrameLayout,
        val tvSpeedMain: TextView,
        val tvSpeedSub: TextView,
        val tvNetMain: TextView,
        val tvNetSub: TextView,
    )

    override fun createView(context: Context, host: AioHostContext): View {
        appContext = context.applicationContext
        hostRef = host
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        setHostTopBarHidden(false)

        if (server == null) {
            server = LanTransferServer(
                context = context.applicationContext,
                onImportCompleted = { report ->
                    scope?.launch {
                        lastImportLog = formatReportLog(report)
                        importLogView?.text = lastImportLog
                        host.showToast("导源完成：成功 ${report.successCount}/${report.items.size}")
                    }
                },
                onFileUploaded = { file ->
                    scope?.launch {
                        host.showToast("收到快传文件：${file.name}")
                        if (currentSection == Section.TRANSFER) renderSection(Section.TRANSFER)
                    }
                },
            ).apply { start() }
        }

        // 全透明根容器，与宿主壁纸/渐变背景保持完全统一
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
            val padH = UiKit.dp(context, if (host.isCompactUi) 12 else 40)
            val padV = UiKit.dp(context, if (host.isCompactUi) 8 else 14)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        mainColRef = mainCol

        // 顶部子导航栏（聚焦到此行时自动恢复显示宿主顶栏）
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(context, 12) }
        }

        Section.values().forEachIndexed { idx, sec ->
            val btn = UiKit.makeButton(
                context = context,
                text = sec.title,
                primary = sec == currentSection,
                onUpToTopNav = {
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
                ).apply { if (idx > 0) marginStart = UiKit.dp(context, 10) }
            }
            tabButtons[sec] = btn
            navRow.addView(btn)
        }

        if (!host.isCompactUi) {
            val serverBadge = TextView(context).apply {
                text = currentServerUrl()
                setTextColor(UiKit.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(UiKit.dp(context, 12), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            navRow.addView(serverBadge)
        }
        mainCol.addView(navRow)

        val content = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        contentContainer = content
        mainCol.addView(content)
        frame.addView(mainCol)

        val overlay = FrameLayout(context).apply {
            setBackgroundColor(UiKit.BG_OVERLAY)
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
        monitorJob?.cancel()
        monitorJob = null
        scope?.cancel()
        scope = null
        server?.stop()
        server = null
        statusWidgets = null
        importLogView = null
        cleanHintView = null
        fileManager = null
        rootFrame = null
        mainColRef = null
        contentContainer = null
        overlayContainer = null
        lastFocusedBeforeOverlay = null
        tabButtons.clear()
    }

    private fun currentServerUrl(): String {
        val ip = DeviceMonitor.getLanIpv4()
        val p = server?.port ?: 18998
        return "http://$ip:$p"
    }

    private fun switchSection(sec: Section) {
        currentSection = sec
        val ctx = appContext ?: return
        tabButtons.forEach { (s, btn) ->
            btn.background = UiKit.focusableBg(
                ctx,
                normalColor = if (s == sec) UiKit.ACCENT_PRIMARY else UiKit.BG_CARD_ALT,
                focusedColor = if (s == sec) UiKit.ACCENT else UiKit.BG_FOCUS,
                radiusDp = 10,
            )
        }
        renderSection(sec)
    }

    private fun renderSection(sec: Section) {
        val container = contentContainer ?: return
        val ctx = container.context
        monitorJob?.cancel()
        statusWidgets = null
        importLogView = null
        cleanHintView = null
        container.removeAllViews()

        val view = when (sec) {
            Section.IMPORT -> buildImportView(ctx)
            Section.STATUS -> buildStatusView(ctx)
            Section.APPS -> buildAppsView(ctx)
            Section.FILES -> buildFilesView(ctx)
            Section.TRANSFER -> buildTransferView(ctx)
        }
        container.addView(view)
    }

    private fun buildFilesView(ctx: Context): View {
        val host = hostRef ?: return View(ctx)
        val sc = scope ?: return View(ctx)
        val fm = fileManager ?: DualPaneFileManager(
            ctx = ctx,
            host = host,
            scope = sc,
            navUpId = activeNavButtonId(),
            attachScroll = { attachImmersiveScroll(it, ctx) },
            showOverlay = { title, builder -> showOverlayDialog(ctx, title, builder) },
            showFullscreenView = { v ->
                val ov = overlayContainer ?: return@DualPaneFileManager
                if (ov.visibility != View.VISIBLE) lastFocusedBeforeOverlay = rootFrame?.findFocus()
                mainColRef?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                ov.removeAllViews()
                ov.addView(v)
                ov.visibility = View.VISIBLE
            },
            closeOverlay = { closeOverlay() },
            onSourceImportFile = { f ->
                sc.launch {
                    val report = SourceAutoImporter.importFile(ctx.applicationContext, f, f.name)
                    lastImportLog = formatReportLog(report)
                    host.showToast("导源完成：成功 ${report.successCount}/${report.items.size}")
                    switchSection(Section.IMPORT)
                }
            },
        ).also { fileManager = it }
        return fm.createView()
    }

    // ──────────────────────── 1. 万能导源面板 ────────────────────────
    private fun buildImportView(ctx: Context): View {
        val compact = hostRef?.isCompactUi == true
        val scroll = ScrollView(ctx)
        val wrapper = LinearLayout(ctx).apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val qrCard = UiKit.makeCard(ctx, 16, focusable = true).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            nextFocusUpId = activeNavButtonId()
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 12) }
            } else {
                LinearLayout.LayoutParams(UiKit.dp(ctx, 280), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = UiKit.dp(ctx, 14) }
            }
        }
        val url = currentServerUrl()
        qrCard.addView(UiKit.makeTitle(ctx, "手机扫码 · 万能导源", 15.5f))
        qrCard.addView(UiKit.makeSubtitle(ctx, "支持多层文件夹 ZIP 压缩包与全部 11 类源自动识别", 12f).apply {
            setPadding(0, UiKit.dp(ctx, 6), 0, UiKit.dp(ctx, 12))
            gravity = Gravity.CENTER
        })
        val sizePx = UiKit.dp(ctx, if (compact) 170 else 200)
        qrCard.addView(ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setImageBitmap(QrBitmapGenerator.generate(url, sizePx))
        })
        qrCard.addView(TextView(ctx).apply {
            text = url
            setTextColor(UiKit.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(ctx, 10), 0, 0)
        })
        wrapper.addView(qrCard)

        val rightCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            } else {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        }

        val actionCard = UiKit.makeCard(ctx, 14).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 12) }
        }
        actionCard.addView(UiKit.makeTitle(ctx, "电视端一键导源", 15f))
        actionCard.addView(
            UiKit.makeSubtitle(
                ctx,
                "覆盖：TVBox 影视、苹果CMS、M3U/TXT 直播、WeBox、扩展仓库、Zangetsu、短剧/Quange、洛雪音乐/音频、动漫规则、Legado/本地书漫、AioTV 插件",
                12f,
            ).apply { setPadding(0, UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 10)) }
        )

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(UiKit.makeButton(ctx, "剪贴板一键导源", primary = true) {
            importFromClipboard(ctx)
        }.apply { nextFocusUpId = activeNavButtonId() })
        btnRow.addView(UiKit.makeButton(ctx, "扫描 Download 目录") {
            showLocalScanPicker(ctx)
        }.apply {
            nextFocusUpId = activeNavButtonId()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = UiKit.dp(ctx, 10) }
        })
        actionCard.addView(btnRow)
        rightCol.addView(actionCard)

        val logCard = UiKit.makeCard(ctx, 14, focusable = true)
        logCard.addView(UiKit.makeTitle(ctx, "导源识别与分发报告", 15f))
        val tvLog = TextView(ctx).apply {
            text = lastImportLog
            setTextColor(UiKit.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(0, UiKit.dp(ctx, 8), 0, 0)
            setLineSpacing(UiKit.dp(ctx, 3).toFloat(), 1f)
        }
        importLogView = tvLog
        logCard.addView(tvLog)
        rightCol.addView(logCard)

        wrapper.addView(rightCol)
        scroll.addView(wrapper)
        return scroll
    }

    private fun importFromClipboard(ctx: Context) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty().trim()
        if (clip.isBlank()) {
            hostRef?.showToast("剪贴板为空")
            return
        }
        importLogView?.text = "正在自动识别并导入剪贴板内容..."
        scope?.launch {
            val report = SourceAutoImporter.importRawText(ctx.applicationContext, clip)
            lastImportLog = formatReportLog(report)
            importLogView?.text = lastImportLog
            hostRef?.showToast("导源完成：成功 ${report.successCount}/${report.items.size}")
        }
    }

    private fun showLocalScanPicker(ctx: Context) {
        val dirs = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SourceAutoImporter.transferDir(ctx),
            File(Environment.getExternalStorageDirectory(), "NextTV"),
        ).distinctBy { it.absolutePath }

        val supportedExts = setOf("zip", "json", "m3u", "m3u8", "txt", "js", "enc", "apk", "aiotv-plug", "cbz", "epub", "mp3", "flac")
        val files = dirs.flatMap { d ->
            d.listFiles()?.filter { it.isFile && it.extension.lowercase() in supportedExts }.orEmpty()
        }.distinctBy { it.absolutePath }.sortedByDescending { it.lastModified() }.take(30)

        if (files.isEmpty()) {
            hostRef?.showToast("Download / 快传目录暂未发现可导入源文件")
            return
        }
        showOverlayDialog(ctx, "选择本地文件一键自动导源（共 ${files.size} 个）") { box ->
            files.forEach { f ->
                val row = UiKit.makeButton(ctx, "${f.name}  (${DeviceMonitor.formatBytes(f.length())})") {
                    closeOverlay()
                    importLogView?.text = "正在解析并分发：${f.name}..."
                    scope?.launch {
                        val report = SourceAutoImporter.importFile(ctx.applicationContext, f, f.name)
                        lastImportLog = formatReportLog(report)
                        importLogView?.text = lastImportLog
                        hostRef?.showToast("完成：成功 ${report.successCount}/${report.items.size}")
                    }
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(ctx, 8) }
                }
                box.addView(row)
            }
        }
    }

    private fun formatReportLog(report: ImportReport): String {
        val sb = StringBuilder()
        sb.append(report.summaryText()).append("\n\n")
        report.items.take(40).forEach { item ->
            val tag = if (item.success) "[OK]" else "[ERR]"
            sb.append("$tag [${item.category.label}] ${item.sourceName} -> ${item.message}\n")
        }
        if (report.items.size > 40) {
            sb.append("... 其余 ${report.items.size - 40} 项已省略\n")
        }
        return sb.toString().trimEnd()
    }

    // ──────────────────────── 2. 盒子实时状态与一键优化（3列网格） ────────────────────────
    private fun buildStatusView(ctx: Context): View {
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 2 else 3
        val scroll = ScrollView(ctx).apply { attachImmersiveScroll(this, ctx) }
        val rootCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // 顶部一键优化操作栏
        val toolCard = UiKit.makeCard(ctx, 12).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 12) }
        }
        val toolRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val navUpId = activeNavButtonId()
        fun toolBtn(label: String, primary: Boolean = false, action: suspend () -> CleanResult): TextView =
            UiKit.makeButton(ctx, label, primary = primary) {
                cleanHintView?.text = "正在执行「$label」..."
                scope?.launch {
                    val res = withContext(Dispatchers.IO) { action() }
                    lastCleanHint = "${res.title}：${res.detail}"
                    cleanHintView?.text = lastCleanHint
                    hostRef?.showToast("${res.title}（释放 ${DeviceMonitor.formatBytes(res.freedBytes)}）")
                }
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

        val b1 = toolBtn("一键加速（清内存）", primary = true) { SystemCleaner.cleanMemory(ctx.applicationContext) }
        val b2 = toolBtn("清理缓存垃圾") { SystemCleaner.cleanJunkAndTempFiles(ctx.applicationContext) }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = UiKit.dp(ctx, 8)
        }
        val b3 = toolBtn("清理残留 APK") { SystemCleaner.cleanResidualApks(ctx.applicationContext) }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = UiKit.dp(ctx, 8)
        }
        val b4 = toolBtn("全套深度优化") {
            val r1 = SystemCleaner.cleanMemory(ctx.applicationContext)
            val r2 = SystemCleaner.cleanJunkAndTempFiles(ctx.applicationContext)
            CleanResult(
                title = "深度优化完成",
                freedBytes = r1.freedBytes + r2.freedBytes,
                count = r1.count + r2.count,
                detail = "释放后台 ${r1.count} 个 + 清理垃圾 ${r2.count} 项，共腾出 ${DeviceMonitor.formatBytes(r1.freedBytes + r2.freedBytes)}",
            )
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = UiKit.dp(ctx, 8)
        }
        toolRow.addView(b1)
        toolRow.addView(b2)
        if (!compact) {
            toolRow.addView(b3)
            toolRow.addView(b4)
        }
        toolCard.addView(toolRow)
        if (compact) {
            val row2 = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = UiKit.dp(ctx, 8) }
            }
            (b3.layoutParams as LinearLayout.LayoutParams).marginStart = 0
            row2.addView(b3)
            row2.addView(b4)
            toolCard.addView(row2)
        }

        val hintTv = UiKit.makeSubtitle(ctx, lastCleanHint, 12f).apply {
            setPadding(0, UiKit.dp(ctx, 8), 0, 0)
        }
        cleanHintView = hintTv
        toolCard.addView(hintTv)
        rootCol.addView(toolCard)

        // 6 张可聚焦硬件状态卡片
        fun gridCard(title: String, onClick: (() -> Unit)? = null): Triple<LinearLayout, TextView, TextView> {
            val card = UiKit.makeCard(ctx, 13, focusable = true).apply {
                if (onClick != null) setOnClickListener { onClick() }
            }
            card.addView(UiKit.makeSubtitle(ctx, title, 11.5f))
            val mainTv = UiKit.makeTitle(ctx, "采集中...", 15f).apply {
                setPadding(0, UiKit.dp(ctx, 6), 0, UiKit.dp(ctx, 4))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = UiKit.makeSubtitle(ctx, "", 11.5f).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(mainTv)
            card.addView(subTv)
            return Triple(card, mainTv, subTv)
        }

        val (cDev, tvDevMain, tvDevSub) = gridCard("设备与系统")
        val (cCpu, tvCpuMain, tvCpuSub) = gridCard("CPU 芯片与温度")
        val (cMem, tvMemMain, tvMemSub) = gridCard("运行内存（RAM · 点击加速）") { b1.performClick() }
        val memHolder = FrameLayout(ctx)
        cMem.addView(memHolder)

        val (cStor, tvStorMain, tvStorSub) = gridCard("内部存储（ROM · 点击清缓存）") { b2.performClick() }
        val storHolder = FrameLayout(ctx)
        cStor.addView(storHolder)

        val (cSpeed, tvSpeedMain, tvSpeedSub) = gridCard("实时网速与累计流量")
        val (cNet, tvNetMain, tvNetSub) = gridCard("网络与 Wi-Fi 信息")

        val allCards = listOf(cDev, cCpu, cMem, cStor, cSpeed, cNet)
        addGridRows(ctx, rootCol, allCards, cols, gapDp = 10)

        scroll.addView(rootCol)
        statusWidgets = StatusWidgets(
            tvDevMain, tvDevSub,
            tvCpuMain, tvCpuSub,
            tvMemMain, tvMemSub, memHolder,
            tvStorMain, tvStorSub, storHolder,
            tvSpeedMain, tvSpeedSub,
            tvNetMain, tvNetSub,
        )
        startMonitorLoop(ctx)
        return scroll
    }

    private fun startMonitorLoop(ctx: Context) {
        monitorJob?.cancel()
        monitorJob = scope?.launch {
            while (isActive) {
                val m = withContext(Dispatchers.IO) { DeviceMonitor.sample(ctx.applicationContext) }
                val w = statusWidgets ?: break
                w.tvDeviceMain.text = m.deviceModel
                w.tvDeviceSub.text = "${m.androidVersion}\n${m.screenInfo}  ·  运行 ${m.uptimeText}"

                val freqStr = if (m.cpuFreqMhz > 0) "${m.cpuFreqMhz}/${m.cpuMaxMhz}MHz" else "动态调频"
                val tempStr = m.cpuTempC?.let { String.format(Locale.ROOT, "%.1f°C", it) } ?: "传感器未公开"
                w.tvCpuMain.text = m.cpuModel
                w.tvCpuSub.text = "${m.cpuCores} 核  ·  $freqStr\n当前温度：$tempStr"

                w.tvMemMain.text = "${DeviceMonitor.formatBytes(m.memUsedBytes)} / ${DeviceMonitor.formatBytes(m.memTotalBytes)} (${m.memPercent}%)"
                w.tvMemSub.text = "可用内存：${DeviceMonitor.formatBytes(m.memAvailBytes)}"
                w.memBarHolder.removeAllViews()
                w.memBarHolder.addView(
                    UiKit.makeProgressBar(ctx, m.memPercent, if (m.memPercent > 85) UiKit.ACCENT_RED else UiKit.ACCENT)
                )

                w.tvStorMain.text = "${DeviceMonitor.formatBytes(m.storageUsedBytes)} / ${DeviceMonitor.formatBytes(m.storageTotalBytes)} (${m.storagePercent}%)"
                w.tvStorSub.text = "剩余空间：${DeviceMonitor.formatBytes(m.storageAvailBytes)}"
                w.storBarHolder.removeAllViews()
                w.storBarHolder.addView(
                    UiKit.makeProgressBar(ctx, m.storagePercent, if (m.storagePercent > 88) UiKit.ACCENT_AMBER else UiKit.ACCENT_GREEN)
                )

                w.tvSpeedMain.text = "↓ ${DeviceMonitor.formatSpeed(m.rxBytesPerSec)}  ↑ ${DeviceMonitor.formatSpeed(m.txBytesPerSec)}"
                w.tvSpeedSub.text = "本次开机累计：下行 ${DeviceMonitor.formatBytes(m.totalRxBytes)} / 上行 ${DeviceMonitor.formatBytes(m.totalTxBytes)}"

                val sigStr = m.wifiRssi?.let { rssi ->
                    val level = when {
                        rssi >= -55 -> "极强"
                        rssi >= -67 -> "良好"
                        rssi >= -78 -> "一般"
                        else -> "较弱"
                    }
                    "$level (${rssi}dBm)"
                } ?: "直连"
                w.tvNetMain.text = "${m.networkType}  ·  ${m.wifiSsid}"
                w.tvNetSub.text = "局域网 IP：${m.lanIp}  ·  信号：$sigStr"

                delay(1500)
            }
        }
    }

    // ──────────────────────── 3. 本机应用管理（3列网格） ────────────────────────
    private fun buildAppsView(ctx: Context): View {
        val compact = hostRef?.isCompactUi == true
        val cols = if (compact) 2 else 3
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 10) }
        }

        val countTv = UiKit.makeSubtitle(ctx, "正在扫描已安装应用...", 12.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val navUpId = activeNavButtonId()
        val toggleBtn = UiKit.makeButton(
            ctx,
            if (showSystemApps) "全部应用" else "仅用户应用",
        ) {
            showSystemApps = !showSystemApps
            renderSection(Section.APPS)
        }.apply { nextFocusUpId = navUpId }
        val sortBtn = UiKit.makeButton(
            ctx,
            if (sortAppsBySize) "按大小降序" else "按名称排序",
        ) {
            sortAppsBySize = !sortAppsBySize
            renderSection(Section.APPS)
        }.apply {
            nextFocusUpId = navUpId
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = UiKit.dp(ctx, 8) }
        }
        val refreshBtn = UiKit.makeButton(ctx, "刷新") {
            renderSection(Section.APPS)
        }.apply {
            nextFocusUpId = navUpId
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = UiKit.dp(ctx, 8) }
        }
        topBar.addView(countTv)
        topBar.addView(toggleBtn)
        topBar.addView(sortBtn)
        topBar.addView(refreshBtn)
        root.addView(topBar)

        val scroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val gridCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(gridCol)
        root.addView(scroll)

        scope?.launch {
            val rawApps = withContext(Dispatchers.IO) {
                AppManagerHelper.listInstalledApps(ctx.applicationContext, showSystemApps)
            }
            val apps = if (sortAppsBySize) rawApps.sortedByDescending { it.apkSizeBytes } else rawApps
            countTv.text = "共 ${apps.size} 个应用（点击卡片：打开 / 详情 / 导出 APK / 卸载）"
            gridCol.removeAllViews()
            val tiles = apps.map { buildAppTile(ctx, it) }
            addGridRows(ctx, gridCol, tiles, cols, gapDp = 10)
        }
        return root
    }

    private fun buildAppTile(ctx: Context, app: InstalledAppItem): View {
        val tile = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.focusableBg(ctx, UiKit.BG_CARD, UiKit.BG_FOCUS, 12)
            val p = UiKit.dp(ctx, 11)
            setPadding(p, p, p, p)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { showAppActionDialog(ctx, app) }
        }
        val iv = ImageView(ctx).apply {
            val s = UiKit.dp(ctx, 38)
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = UiKit.dp(ctx, 10) }
            if (app.icon != null) setImageDrawable(app.icon)
        }
        tile.addView(iv)

        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        info.addView(UiKit.makeTitle(ctx, app.label, 14f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        info.addView(UiKit.makeSubtitle(ctx, "v${app.versionName}  ·  ${DeviceMonitor.formatBytes(app.apkSizeBytes)}", 11.5f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        info.addView(UiKit.makeSubtitle(ctx, app.packageName, 10.5f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            alpha = 0.78f
        })
        tile.addView(info)
        return tile
    }

    private fun showAppActionDialog(ctx: Context, app: InstalledAppItem) {
        showOverlayDialog(ctx, "${app.label}（${app.packageName}）") { box ->
            val actions = listOf(
                "打开应用" to {
                    closeOverlay()
                    if (!AppManagerHelper.launchApp(ctx, app.packageName)) {
                        hostRef?.showToast("该应用无启动入口")
                    }
                },
                "系统应用详情 / 强行停止 / 清缓存" to {
                    closeOverlay()
                    AppManagerHelper.openAppDetails(ctx, app.packageName)
                },
                "导出 APK 到快传目录（手机扫码可下载）" to {
                    closeOverlay()
                    scope?.launch {
                        val res = withContext(Dispatchers.IO) {
                            AppManagerHelper.exportApkToTransferDir(ctx.applicationContext, app)
                        }
                        hostRef?.showToast(res.fold(
                            onSuccess = { "已导出：${it.name}" },
                            onFailure = { "导出失败：${it.message}" },
                        ))
                    }
                },
                "卸载应用" to {
                    closeOverlay()
                    AppManagerHelper.uninstallApp(ctx, app.packageName)
                },
            )
            actions.forEach { (title, act) ->
                box.addView(UiKit.makeButton(ctx, title) { act() }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(ctx, 8) }
                })
            }
        }
    }

    // ──────────────────────── 4. 局域网快传面板 ────────────────────────
    private fun buildTransferView(ctx: Context): View {
        val compact = hostRef?.isCompactUi == true
        val root = LinearLayout(ctx).apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }

        val qrCard = UiKit.makeCard(ctx, 16, focusable = true).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            nextFocusUpId = activeNavButtonId()
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 12) }
            } else {
                LinearLayout.LayoutParams(UiKit.dp(ctx, 280), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = UiKit.dp(ctx, 14) }
            }
        }
        val url = currentServerUrl()
        qrCard.addView(UiKit.makeTitle(ctx, "局域网文件快传", 15.5f))
        qrCard.addView(UiKit.makeSubtitle(ctx, "手机与电视同一 Wi-Fi，扫码即可互传文件/APK/源包", 12f).apply {
            setPadding(0, UiKit.dp(ctx, 6), 0, UiKit.dp(ctx, 12))
            gravity = Gravity.CENTER
        })
        val sizePx = UiKit.dp(ctx, if (compact) 170 else 196)
        qrCard.addView(ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setImageBitmap(QrBitmapGenerator.generate(url, sizePx))
        })
        qrCard.addView(TextView(ctx).apply {
            text = url
            setTextColor(UiKit.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, UiKit.dp(ctx, 10), 0, 0)
        })
        root.addView(qrCard)

        val rightCard = UiKit.makeCard(ctx, 14).apply {
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            } else {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
        }
        val dir = SourceAutoImporter.transferDir(ctx)
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 10) }
        }
        headerRow.addView(UiKit.makeTitle(ctx, "快传文件目录（${dir.name}）", 15f).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerRow.addView(UiKit.makeButton(ctx, "刷新") {
            renderSection(Section.TRANSFER)
        }.apply { nextFocusUpId = activeNavButtonId() })
        rightCard.addView(headerRow)

        val scroll = ScrollView(ctx).apply {
            attachImmersiveScroll(this, ctx)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val fileCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) {
            fileCol.addView(UiKit.makeSubtitle(ctx, "暂无快传文件，手机扫码上传后将自动出现在这里。", 13f))
        } else {
            val fileButtons = files.map { f ->
                UiKit.makeButton(
                    ctx,
                    "${f.name}  ·  ${DeviceMonitor.formatBytes(f.length())}",
                ) {
                    showTransferFileActions(ctx, f)
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
            }
            addGridRows(ctx, fileCol, fileButtons, if (compact) 1 else 2, gapDp = 8)
        }
        scroll.addView(fileCol)
        rightCard.addView(scroll)
        root.addView(rightCard)
        return root
    }

    private fun showTransferFileActions(ctx: Context, file: File) {
        showOverlayDialog(ctx, file.name) { box ->
            if (file.name.endsWith(".apk", ignoreCase = true)) {
                box.addView(UiKit.makeButton(ctx, "作为普通 Android 应用安装", primary = true) {
                    closeOverlay()
                    val res = AppManagerHelper.installApkFile(ctx, file)
                    hostRef?.showToast(res.getOrElse { "安装失败：${it.message}" })
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(ctx, 8) }
                })
            }
            box.addView(UiKit.makeButton(ctx, "作为源/插件自动识别导入") {
                closeOverlay()
                scope?.launch {
                    val report = SourceAutoImporter.importFile(ctx.applicationContext, file, file.name)
                    lastImportLog = formatReportLog(report)
                    hostRef?.showToast("导源完成：成功 ${report.successCount}/${report.items.size}")
                    switchSection(Section.IMPORT)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = UiKit.dp(ctx, 8) }
            })
            box.addView(UiKit.makeButton(ctx, "删除文件") {
                closeOverlay()
                runCatching { file.delete() }
                hostRef?.showToast("已删除：${file.name}")
                renderSection(Section.TRANSFER)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
        }
    }

    private fun addGridRows(
        ctx: Context,
        parent: LinearLayout,
        items: List<View>,
        columns: Int,
        gapDp: Int,
    ) {
        val gap = UiKit.dp(ctx, gapDp)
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

    private fun showOverlayDialog(ctx: Context, title: String, contentBuilder: (LinearLayout) -> Unit) {
        val ov = overlayContainer ?: return
        if (ov.visibility != View.VISIBLE) {
            lastFocusedBeforeOverlay = rootFrame?.findFocus()
        }
        // 彻底阻断底层主页面接收焦点，防止弹窗内按方向键穿透到底层卡片
        mainColRef?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        ov.removeAllViews()
        val card = UiKit.makeCard(ctx, 18).apply {
            background = UiKit.roundedBg(0xEE111927.toInt(), 16, ctx, UiKit.ACCENT, 1)
            val w = UiKit.dp(ctx, if (hostRef?.isCompactUi == true) 320 else 480)
            layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(UiKit.makeTitle(ctx, title, 16f).apply {
            setPadding(0, 0, 0, UiKit.dp(ctx, 12))
        })
        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val inner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        contentBuilder(inner)
        inner.addView(UiKit.makeButton(ctx, "关闭（返回键）") { closeOverlay() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = UiKit.dp(ctx, 6) }
        })

        // 为弹窗内所有可聚焦控件显式串联上下焦点链并锁定左右，绝不跳过或逃逸
        val focusables = mutableListOf<View>()
        for (i in 0 until inner.childCount) {
            val child = inner.getChildAt(i)
            if (child.isFocusable) {
                if (child.id == View.NO_ID) child.id = View.generateViewId()
                focusables += child
            }
        }
        focusables.forEachIndexed { idx, v ->
            v.nextFocusLeftId = v.id
            v.nextFocusRightId = v.id
            v.nextFocusUpId = if (idx > 0) focusables[idx - 1].id else v.id
            v.nextFocusDownId = if (idx < focusables.lastIndex) focusables[idx + 1].id else v.id
        }

        scroll.addView(inner)
        card.addView(scroll)
        ov.addView(card)
        ov.visibility = View.VISIBLE
        focusables.firstOrNull()?.post { focusables.firstOrNull()?.requestFocus() }
    }

    private fun closeOverlay() {
        overlayContainer?.apply {
            removeAllViews()
            visibility = View.GONE
        }
        mainColRef?.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        val prev = lastFocusedBeforeOverlay
        lastFocusedBeforeOverlay = null
        prev?.post { prev.requestFocus() }
    }

    private fun activeNavButtonId(): Int = tabButtons[currentSection]?.id ?: View.NO_ID

    private fun attachImmersiveScroll(scroll: ScrollView, ctx: Context) {
        val hideThreshold = UiKit.dp(ctx, 28)
        val showThreshold = UiKit.dp(ctx, 8)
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
            if (hidden) {
                applyMethod.invoke(inst, mapOf("box_manager" to false))
            } else {
                applyMethod.invoke(inst, emptyMap<String, Boolean>())
            }
        }
    }
}
