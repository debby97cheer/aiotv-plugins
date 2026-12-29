package com.aiotv.boxmanager

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Environment
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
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

/**
 * AioTVLauncher 万能导源 & 盒子管家插件入口。
 *
 * 四大核心板块：
 * 1. 万能导源：支持 11 类源与嵌套 ZIP 压缩包自动识别分发、手机扫码上传、剪贴板一键导入、Download 目录扫描；
 * 2. 盒子状态：实时显示 CPU 型号/主频、内存占用、存储空间、实时上下行网速、Wi-Fi 名称与局域网 IP；
 * 3. 应用管理：用户/系统应用列表、启动、详情、卸载、导出 APK 到快传目录；
 * 4. 局域网快传：手机扫码传任意文件/APK 到电视、电视端一键安装 APK / 一键导源 / 删除文件。
 */
class BoxManagerPlugin : AioFeaturePlugin {

    override val id: String = "com.aiotv.boxmanager"
    override val tabLabel: String = "管家"
    override val version: String = "1.0.0"
    override val author: String = "Community"
    override val description: String =
        "局域网跨屏快传、11类全能自动导源（支持ZIP压缩包递归识别）、盒子硬件监控与本机应用管理"

    private enum class Section(val title: String) {
        IMPORT("万能导源"),
        STATUS("盒子状态"),
        APPS("应用管理"),
        TRANSFER("局域网快传"),
    }

    private var scope: CoroutineScope? = null
    private var monitorJob: Job? = null
    private var server: LanTransferServer? = null

    private var appContext: Context? = null
    private var hostRef: AioHostContext? = null

    private var rootFrame: FrameLayout? = null
    private var contentContainer: FrameLayout? = null
    private var overlayContainer: FrameLayout? = null
    private val tabButtons = HashMap<Section, TextView>()
    private var currentSection: Section = Section.IMPORT

    private var lastImportLog: String = "等待导源：手机扫码上传 ZIP 压缩包 / 源文件，或点击右侧按钮一键扫描。"
    private var showSystemApps: Boolean = false
    private var cachedApps: List<InstalledAppItem> = emptyList()

    // 状态页动态刷新视图引用
    private var statusWidgets: StatusWidgets? = null
    private var importLogView: TextView? = null

    private data class StatusWidgets(
        val tvDevice: TextView,
        val tvCpu: TextView,
        val tvMem: TextView,
        val memBarHolder: FrameLayout,
        val tvStorage: TextView,
        val storageBarHolder: FrameLayout,
        val tvSpeed: TextView,
        val tvNet: TextView,
    )

    override fun createView(context: Context, host: AioHostContext): View {
        appContext = context.applicationContext
        hostRef = host
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        // 启动局域网跨屏快传与本地环回服务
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

        val frame = FrameLayout(context).apply {
            setBackgroundColor(UiKit.BG_ROOT)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootFrame = frame

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = UiKit.dp(context, if (host.isCompactUi) 12 else 24)
            val padV = UiKit.dp(context, if (host.isCompactUi) 10 else 16)
            setPadding(padH, padV, padH, padV)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 顶部子导航栏
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(context, 14) }
        }

        Section.values().forEachIndexed { idx, sec ->
            val btn = UiKit.makeButton(
                context = context,
                text = sec.title,
                primary = sec == currentSection,
                onUpToTopNav = { host.returnToTopNav() },
                onClick = { switchSection(sec) },
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = UiKit.dp(context, 10) }
            }
            tabButtons[sec] = btn
            navRow.addView(btn)
        }

        val serverBadge = TextView(context).apply {
            val url = currentServerUrl()
            text = "跨屏地址：$url"
            setTextColor(UiKit.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (!host.isCompactUi) navRow.addView(serverBadge)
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

        // 二级弹窗遮罩层
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(0xCC060910.toInt())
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
            ov.removeAllViews()
            ov.visibility = View.GONE
            return true
        }
        return false
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        monitorJob = null
        scope?.cancel()
        scope = null
        server?.stop()
        server = null
        statusWidgets = null
        importLogView = null
        rootFrame = null
        contentContainer = null
        overlayContainer = null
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
                normalColor = if (s == sec) 0xFF1B5BB8.toInt() else UiKit.BG_CARD_ALT,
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
        container.removeAllViews()

        val view = when (sec) {
            Section.IMPORT -> buildImportView(ctx)
            Section.STATUS -> buildStatusView(ctx)
            Section.APPS -> buildAppsView(ctx)
            Section.TRANSFER -> buildTransferView(ctx)
        }
        container.addView(view)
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

        // 左侧二维码卡片
        val qrCard = UiKit.makeCard(ctx, 16).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 12) }
            } else {
                LinearLayout.LayoutParams(UiKit.dp(ctx, 290), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = UiKit.dp(ctx, 16) }
            }
        }
        val url = currentServerUrl()
        qrCard.addView(UiKit.makeTitle(ctx, "手机扫码 · 万能导源", 16f))
        qrCard.addView(UiKit.makeSubtitle(ctx, "支持含多层文件夹的 ZIP 压缩包与全部 11 类源自动识别", 12f).apply {
            setPadding(0, UiKit.dp(ctx, 6), 0, UiKit.dp(ctx, 12))
            gravity = Gravity.CENTER
        })
        val qrView = ImageView(ctx).apply {
            val sizePx = UiKit.dp(ctx, if (compact) 180 else 210)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setImageBitmap(QrBitmapGenerator.generate(url, sizePx))
        }
        qrCard.addView(qrView)
        qrCard.addView(TextView(ctx).apply {
            text = url
            setTextColor(UiKit.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(ctx, 10), 0, 0)
        })
        wrapper.addView(qrCard)

        // 右侧快捷操作 + 导源报告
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
                "覆盖：TVBox 影视、苹果CMS、M3U/TXT 直播、WeBox、扩展仓库、Zangetsu、短剧、洛雪音乐/音频、Legado/本地书漫、AioTV 插件、全量 ZIP 包",
                12f,
            ).apply { setPadding(0, UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 10)) }
        )

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(UiKit.makeButton(ctx, "剪贴板一键导源", primary = true) {
            importFromClipboard(ctx)
        })
        btnRow.addView(UiKit.makeButton(ctx, "扫描 Download 目录") {
            showLocalScanPicker(ctx)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = UiKit.dp(ctx, 10) }
        })
        actionCard.addView(btnRow)
        rightCol.addView(actionCard)

        val logCard = UiKit.makeCard(ctx, 14)
        logCard.addView(UiKit.makeTitle(ctx, "导源识别与分发报告", 15f))
        val tvLog = TextView(ctx).apply {
            text = lastImportLog
            setTextColor(UiKit.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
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

    // ──────────────────────── 2. 盒子实时状态面板 ────────────────────────
    private fun buildStatusView(ctx: Context): View {
        val scroll = ScrollView(ctx)
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        fun metricCard(title: String): Pair<LinearLayout, TextView> {
            val card = UiKit.makeCard(ctx, 14).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = UiKit.dp(ctx, 12) }
            }
            card.addView(UiKit.makeSubtitle(ctx, title, 12f))
            val valueTv = UiKit.makeTitle(ctx, "采集中...", 16f).apply {
                setPadding(0, UiKit.dp(ctx, 4), 0, 0)
            }
            card.addView(valueTv)
            return card to valueTv
        }

        val (cDev, tvDev) = metricCard("设备与系统")
        val (cCpu, tvCpu) = metricCard("CPU 型号 / 核心 / 实时主频")
        val (cMem, tvMem) = metricCard("运行内存（RAM）")
        val memHolder = FrameLayout(ctx)
        cMem.addView(memHolder)

        val (cStor, tvStor) = metricCard("内部存储空间（ROM）")
        val storHolder = FrameLayout(ctx)
        cStor.addView(storHolder)

        val (cSpeed, tvSpeed) = metricCard("实时网络速率")
        val (cNet, tvNet) = metricCard("Wi-Fi 名称 / 网络连接 / 局域网 IP")

        listOf(cDev, cCpu, cMem, cStor, cSpeed, cNet).forEach { col.addView(it) }
        scroll.addView(col)

        statusWidgets = StatusWidgets(tvDev, tvCpu, tvMem, memHolder, tvStor, storHolder, tvSpeed, tvNet)
        startMonitorLoop(ctx)
        return scroll
    }

    private fun startMonitorLoop(ctx: Context) {
        monitorJob?.cancel()
        monitorJob = scope?.launch {
            while (isActive) {
                val m = withContext(Dispatchers.IO) { DeviceMonitor.sample(ctx.applicationContext) }
                val w = statusWidgets ?: break
                w.tvDevice.text = "${m.deviceModel}  ·  ${m.androidVersion}"
                val freqStr = if (m.cpuFreqMhz > 0) "${m.cpuFreqMhz} MHz" else "动态调频"
                val maxStr = if (m.cpuMaxMhz > 0) " / 最高 ${m.cpuMaxMhz} MHz" else ""
                w.tvCpu.text = "${m.cpuModel}  ·  ${m.cpuCores} 核 ($freqStr$maxStr)"
                w.tvMem.text = "已用 ${DeviceMonitor.formatBytes(m.memUsedBytes)} / 总计 ${DeviceMonitor.formatBytes(m.memTotalBytes)}（${m.memPercent}%）"
                w.memBarHolder.removeAllViews()
                w.memBarHolder.addView(
                    UiKit.makeProgressBar(
                        ctx,
                        m.memPercent,
                        if (m.memPercent > 85) UiKit.ACCENT_RED else UiKit.ACCENT,
                    )
                )
                val freeStor = (m.storageTotalBytes - m.storageUsedBytes).coerceAtLeast(0L)
                w.tvStorage.text = "已用 ${DeviceMonitor.formatBytes(m.storageUsedBytes)} / 总计 ${DeviceMonitor.formatBytes(m.storageTotalBytes)}（剩余 ${DeviceMonitor.formatBytes(freeStor)}，${m.storagePercent}%）"
                w.storageBarHolder.removeAllViews()
                w.storageBarHolder.addView(
                    UiKit.makeProgressBar(
                        ctx,
                        m.storagePercent,
                        if (m.storagePercent > 88) UiKit.ACCENT_AMBER else UiKit.ACCENT_GREEN,
                    )
                )
                w.tvSpeed.text = "下行 ${DeviceMonitor.formatSpeed(m.rxBytesPerSec)}    |    上行 ${DeviceMonitor.formatSpeed(m.txBytesPerSec)}"
                w.tvNet.text = "${m.networkType}  ·  Wi-Fi: ${m.wifiSsid}  ·  IP: ${m.lanIp}"
                delay(1500)
            }
        }
    }

    // ──────────────────────── 3. 本机应用管理面板 ────────────────────────
    private fun buildAppsView(ctx: Context): View {
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 10) }
        }

        val countTv = UiKit.makeSubtitle(ctx, "正在扫描已安装应用...", 13f).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val toggleBtn = UiKit.makeButton(ctx, if (showSystemApps) "当前：全部应用（含系统）" else "当前：仅用户应用") {
            showSystemApps = !showSystemApps
            renderSection(Section.APPS)
        }
        val refreshBtn = UiKit.makeButton(ctx, "刷新列表") {
            cachedApps = emptyList()
            renderSection(Section.APPS)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = UiKit.dp(ctx, 10) }
        }
        topBar.addView(countTv)
        topBar.addView(toggleBtn)
        topBar.addView(refreshBtn)
        root.addView(topBar)

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listCol)
        root.addView(scroll)

        scope?.launch {
            val apps = withContext(Dispatchers.IO) {
                AppManagerHelper.listInstalledApps(ctx.applicationContext, showSystemApps)
            }
            cachedApps = apps
            countTv.text = "共 ${apps.size} 个应用（遥控器点击条目管理：打开 / 详情 / 卸载 / 导出 APK）"
            listCol.removeAllViews()
            apps.forEach { app ->
                listCol.addView(buildAppRow(ctx, app))
            }
        }
        return root
    }

    private fun buildAppRow(ctx: Context, app: InstalledAppItem): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.focusableBg(ctx, UiKit.BG_CARD, UiKit.BG_FOCUS, 10)
            val p = UiKit.dp(ctx, 12)
            setPadding(p, p, p, p)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 8) }
            setOnClickListener { showAppActionDialog(ctx, app) }
        }
        val iv = ImageView(ctx).apply {
            val s = UiKit.dp(ctx, 36)
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = UiKit.dp(ctx, 12) }
            if (app.icon != null) setImageDrawable(app.icon)
        }
        row.addView(iv)

        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        info.addView(UiKit.makeTitle(ctx, app.label, 14.5f))
        info.addView(UiKit.makeSubtitle(ctx, "${app.packageName}  ·  v${app.versionName}", 11.5f))
        row.addView(info)

        row.addView(UiKit.makeSubtitle(ctx, DeviceMonitor.formatBytes(app.apkSizeBytes), 12f))
        return row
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

        val qrCard = UiKit.makeCard(ctx, 16).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = if (compact) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 12) }
            } else {
                LinearLayout.LayoutParams(UiKit.dp(ctx, 290), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = UiKit.dp(ctx, 16) }
            }
        }
        val url = currentServerUrl()
        qrCard.addView(UiKit.makeTitle(ctx, "局域网文件快传", 16f))
        qrCard.addView(UiKit.makeSubtitle(ctx, "手机与电视同一 Wi-Fi，扫码即可互传文件/APK/源包", 12f).apply {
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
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
        headerRow.addView(UiKit.makeButton(ctx, "刷新") { renderSection(Section.TRANSFER) })
        rightCard.addView(headerRow)

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val fileCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) {
            fileCol.addView(UiKit.makeSubtitle(ctx, "暂无快传文件，手机扫码上传后将自动出现在这里。", 13f))
        } else {
            files.forEach { f ->
                val btn = UiKit.makeButton(ctx, "${f.name}  ·  ${DeviceMonitor.formatBytes(f.length())}") {
                    showTransferFileActions(ctx, f)
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(ctx, 8) }
                }
                fileCol.addView(btn)
            }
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

    private fun showOverlayDialog(ctx: Context, title: String, contentBuilder: (LinearLayout) -> Unit) {
        val ov = overlayContainer ?: return
        ov.removeAllViews()
        val card = UiKit.makeCard(ctx, 18).apply {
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
}
