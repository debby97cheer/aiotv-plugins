package com.aiotv.boxmanager

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Environment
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
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.aiotvlauncher.plugin.sdk.AioPlayRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 盒子管家 · 双栏文件管理器（类似 MT 管理器 TV 版）：
 * - 左右独立双栏（横屏左右并排，竖屏紧凑单栏切换），一键跨栏复制/移动；
 * - 支持普通内置存储与 Root (su) 根目录深度管理、chmod 权限修改；
 * - 完整操作：新建文件夹/文件、复制、剪切、粘贴、重命名、删除、打包 ZIP、解压 ZIP、属性与 MD5/SHA-256、大文件扫描、一键发快传；
 * - 内置基础查看器：图片全屏浏览（←/→ 切图）、视频/音频直调宿主 Media3 播放、APK 安装/插件导入、ZIP 预览、文档查看与编辑保存。
 */
class DualPaneFileManager(
    private val ctx: Context,
    private val host: AioHostContext,
    private val scope: CoroutineScope,
    private val navUpId: Int,
    private val attachScroll: (ScrollView) -> Unit,
    private val showOverlay: (String, (LinearLayout) -> Unit) -> Unit,
    private val showFullscreenView: (View) -> Unit,
    private val closeOverlay: () -> Unit,
    private val onSourceImportFile: (File) -> Unit,
) {
    private data class ClipboardOp(val path: String, val name: String, val isCut: Boolean)

    private var rootEnabled: Boolean = false
    private var showHidden: Boolean = false
    private var sortMode: FileSortMode = FileSortMode.NAME
    private var clipboard: ClipboardOp? = null

    private var leftPath: String = Environment.getExternalStorageDirectory().absolutePath
    private var rightPath: String = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
    private val leftForwardStack = ArrayDeque<String>()
    private val rightForwardStack = ArrayDeque<String>()
    private var compactShowRight: Boolean = false

    private var leftItems: List<ManagedFileItem> = emptyList()
    private var rightItems: List<ManagedFileItem> = emptyList()

    private var rootView: LinearLayout? = null
    private var leftListCol: LinearLayout? = null
    private var rightListCol: LinearLayout? = null
    private var leftPathTv: TextView? = null
    private var rightPathTv: TextView? = null
    private var rootBtn: TextView? = null
    private var pasteHintBtn: TextView? = null

    fun createView(): View {
        val compact = host.isCompactUi
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootView = root

        // 顶部双栏全局工具栏
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 10) }
        }

        val btnRoot = UiKit.makeButton(ctx, if (rootEnabled) "Root：已开启" else "Root：关闭", primary = rootEnabled) {
            toggleRootMode()
        }.apply { nextFocusUpId = navUpId }
        rootBtn = btnRoot
        topBar.addView(btnRoot)

        topBar.addView(UiKit.makeButton(ctx, if (showHidden) "隐藏文件：显" else "隐藏文件：隐") {
            showHidden = !showHidden
            rebuildAndRefresh()
        }.apply {
            nextFocusUpId = navUpId
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 8) }
        })

        topBar.addView(UiKit.makeButton(ctx, "排序：${sortMode.label}") {
            val all = FileSortMode.values()
            sortMode = all[(sortMode.ordinal + 1) % all.size]
            rebuildAndRefresh()
        }.apply {
            nextFocusUpId = navUpId
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 8) }
        })

        topBar.addView(UiKit.makeButton(ctx, "大文件扫描") {
            openLargeFileScanner()
        }.apply {
            nextFocusUpId = navUpId
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 8) }
        })

        if (compact) {
            topBar.addView(UiKit.makeButton(ctx, if (compactShowRight) "切到左栏" else "切到右栏", primary = true) {
                compactShowRight = !compactShowRight
                rebuildAndRefresh()
            }.apply {
                nextFocusUpId = navUpId
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = UiKit.dp(ctx, 8) }
            })
        }

        topBar.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        val clipBtn = UiKit.makeButton(
            ctx,
            clipboard?.let { (if (it.isCut) "剪切板：" else "复制板：") + it.name } ?: "剪贴板空",
            primary = clipboard != null,
        ) {
            val cb = clipboard
            if (cb == null) {
                host.showToast("当前剪贴板为空，先选中文件选择复制或剪切")
            } else {
                showPasteTargetDialog(cb)
            }
        }.apply { nextFocusUpId = navUpId }
        pasteHintBtn = clipBtn
        topBar.addView(clipBtn)
        root.addView(topBar)

        // 双栏主区域
        val panesRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        if (!compact || !compactShowRight) {
            val leftPane = buildSinglePane(isLeft = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (!compact) marginEnd = UiKit.dp(ctx, 10)
                }
            }
            panesRow.addView(leftPane)
        }
        if (!compact || compactShowRight) {
            val rightPane = buildSinglePane(isLeft = false).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            panesRow.addView(rightPane)
        }
        root.addView(panesRow)

        refreshPane(isLeft = true)
        refreshPane(isLeft = false)
        return root
    }

    private fun rebuildAndRefresh() {
        val parent = rootView?.parent as? ViewGroup ?: return
        parent.removeAllViews()
        parent.addView(createView())
    }

    private fun buildSinglePane(isLeft: Boolean): LinearLayout {
        val card = UiKit.makeCard(ctx, 10)
        val paneLabel = if (isLeft) "左栏" else "右栏"
        val curPath = if (isLeft) leftPath else rightPath

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 6) }
        }
        val pathTv = UiKit.makeTitle(ctx, "$paneLabel：$curPath", 12.5f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (isLeft) leftPathTv = pathTv else rightPathTv = pathTv
        headerRow.addView(pathTv)
        card.addView(headerRow)

        val ctrlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 8) }
        }
        fun smallBtn(t: String, onClick: () -> Unit): TextView = UiKit.makeButton(ctx, t) { onClick() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            val ph = UiKit.dp(ctx, 10)
            val pv = UiKit.dp(ctx, 6)
            setPadding(ph, pv, ph, pv)
        }

        ctrlRow.addView(smallBtn("↑上级") { goUp(isLeft) })
        ctrlRow.addView(smallBtn("↓下级") { goForward(isLeft) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 6) }
        })
        ctrlRow.addView(smallBtn("书签") { showBookmarkDialog(isLeft) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 6) }
        })
        ctrlRow.addView(smallBtn("+新建") { showCreateDialog(isLeft) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 6) }
        })
        ctrlRow.addView(smallBtn("粘贴到此") {
            val cb = clipboard
            if (cb == null) host.showToast("剪贴板为空")
            else executePaste(cb, if (isLeft) leftPath else rightPath)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 6) }
        })
        ctrlRow.addView(smallBtn("刷新") { refreshPane(isLeft) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = UiKit.dp(ctx, 6) }
        })
        card.addView(ctrlRow)

        val scroll = ScrollView(ctx).apply {
            attachScroll(this)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (isLeft) leftListCol = listCol else rightListCol = listCol
        scroll.addView(listCol)
        card.addView(scroll)
        return card
    }

    private fun refreshPane(isLeft: Boolean) {
        val path = if (isLeft) leftPath else rightPath
        val col = if (isLeft) leftListCol else rightListCol
        val tv = if (isLeft) leftPathTv else rightPathTv
        tv?.text = "${if (isLeft) "左栏" else "右栏"}：$path"
        col ?: return
        col.removeAllViews()
        col.addView(UiKit.makeSubtitle(ctx, "读取中...", 12f))

        scope.launch {
            val res = FileManagerEngine.listDir(path, rootEnabled, showHidden, sortMode)
            col.removeAllViews()
            res.onSuccess { items ->
                if (isLeft) leftItems = items else rightItems = items
                if (items.isEmpty()) {
                    col.addView(UiKit.makeSubtitle(ctx, "空目录", 12.5f))
                } else {
                    items.forEach { item ->
                        col.addView(buildFileRow(item, isLeft))
                    }
                }
            }.onFailure { err ->
                col.addView(UiKit.makeSubtitle(ctx, err.message ?: "读取失败", 12f))
            }
        }
    }

    private fun buildFileRow(item: ManagedFileItem, isLeft: Boolean): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.focusableBg(ctx, UiKit.BG_CARD_ALT, UiKit.BG_FOCUS, 8)
            val ph = UiKit.dp(ctx, 10)
            val pv = UiKit.dp(ctx, 8)
            setPadding(ph, pv, ph, pv)
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = UiKit.dp(ctx, 5) }
            setOnClickListener {
                if (item.isDir) {
                    enterDir(isLeft, item.path)
                } else {
                    showFileActionMenu(item, isLeft)
                }
            }
            setOnLongClickListener {
                showFileActionMenu(item, isLeft)
                true
            }
        }

        val badgeColor = when {
            item.isDir -> UiKit.ACCENT
            item.isVideo || item.isAudio -> UiKit.ACCENT_GREEN
            item.isApk -> UiKit.ACCENT_AMBER
            item.isArchive -> 0xFFB388FF.toInt()
            else -> UiKit.TEXT_SECONDARY
        }
        val badge = TextView(ctx).apply {
            text = "[${item.typeBadge()}]"
            setTextColor(badgeColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = UiKit.dp(ctx, 8) }
        }
        row.addView(badge)

        val nameTv = TextView(ctx).apply {
            text = item.name
            setTextColor(UiKit.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(nameTv)

        val metaText = if (item.isDir) {
            if (rootEnabled && item.permissions.isNotBlank()) item.permissions else ">"
        } else {
            DeviceMonitor.formatBytes(item.sizeBytes)
        }
        row.addView(UiKit.makeSubtitle(ctx, metaText, 11f))
        return row
    }

    private fun toggleRootMode() {
        if (rootEnabled) {
            rootEnabled = false
            host.showToast("已关闭 Root 模式")
            rebuildAndRefresh()
            return
        }
        host.showToast("正在检测 Root (su) 权限...")
        scope.launch {
            val ok = FileManagerEngine.checkRootAvailable()
            if (ok) {
                rootEnabled = true
                host.showToast("Root 权限已获取，可浏览根目录 / 与系统文件")
                rebuildAndRefresh()
            } else {
                host.showToast("未检测到 Root 权限（su 不可用或未授权）")
            }
        }
    }

    private fun enterDir(isLeft: Boolean, targetPath: String) {
        if (isLeft) {
            leftForwardStack.clear()
            leftPath = targetPath
        } else {
            rightForwardStack.clear()
            rightPath = targetPath
        }
        refreshPane(isLeft)
    }

    private fun goUp(isLeft: Boolean) {
        val cur = if (isLeft) leftPath else rightPath
        val parent = File(cur).parentFile?.absolutePath ?: "/"
        if (parent == cur) {
            host.showToast("已在最顶层目录")
            return
        }
        if (isLeft) {
            leftForwardStack.addLast(cur)
            leftPath = parent
        } else {
            rightForwardStack.addLast(cur)
            rightPath = parent
        }
        refreshPane(isLeft)
    }

    private fun goForward(isLeft: Boolean) {
        val stack = if (isLeft) leftForwardStack else rightForwardStack
        if (stack.isEmpty()) {
            host.showToast("暂无可返回的下级目录")
            return
        }
        val next = stack.removeLast()
        if (isLeft) leftPath = next else rightPath = next
        refreshPane(isLeft)
    }

    private fun showBookmarkDialog(isLeft: Boolean) {
        val marks = mutableListOf(
            "内部存储 (/sdcard)" to Environment.getExternalStorageDirectory().absolutePath,
            "下载目录 (Download)" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath,
            "快传目录 (AioTransfer)" to SourceAutoImporter.transferDir(ctx).absolutePath,
            "NextTV 目录" to File(Environment.getExternalStorageDirectory(), "NextTV").absolutePath,
            "应用私有目录 (filesDir)" to ctx.filesDir.absolutePath,
            "外置存储/U盘 (/storage)" to "/storage",
        )
        if (rootEnabled) {
            marks += listOf(
                "系统根目录 (/)" to "/",
                "数据分区 (/data)" to "/data",
                "应用数据 (/data/data)" to "/data/data",
                "系统分区 (/system)" to "/system",
            )
        }
        showOverlay("快捷目录跳转（${if (isLeft) "左栏" else "右栏"}）") { box ->
            marks.forEach { (label, path) ->
                box.addView(UiKit.makeButton(ctx, "$label  ->  $path") {
                    closeOverlay()
                    enterDir(isLeft, path)
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(ctx, 6) }
                })
            }
        }
    }

    private fun showCreateDialog(isLeft: Boolean) {
        val targetDir = if (isLeft) leftPath else rightPath
        showOverlay("新建文件夹 / 文档（$targetDir）") { box ->
            val et = EditText(ctx).apply {
                hint = "输入名称，例如 new_folder 或 note.txt"
                setTextColor(UiKit.TEXT_PRIMARY)
                setHintTextColor(UiKit.TEXT_SECONDARY)
                background = UiKit.roundedBg(UiKit.BG_CARD_ALT, 10, ctx, UiKit.BORDER_IDLE, 1)
                val p = UiKit.dp(ctx, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = UiKit.dp(ctx, 10) }
            }
            box.addView(et)
            box.addView(UiKit.makeButton(ctx, "新建文件夹", primary = true) {
                val n = et.text.toString().trim()
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.mkdir(targetDir, n, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "失败" })
                    refreshBoth()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 8) }
            })
            box.addView(UiKit.makeButton(ctx, "新建空白文件") {
                val n = et.text.toString().trim()
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.createFile(targetDir, n, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "失败" })
                    refreshBoth()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 6) }
            })
        }
    }

    // ──────────────────────── 文件操作与内置查看器菜单 ────────────────────────
    private fun showFileActionMenu(item: ManagedFileItem, isLeft: Boolean) {
        val otherPath = if (isLeft) rightPath else leftPath
        val otherLabel = if (isLeft) "右栏" else "左栏"
        val siblings = if (isLeft) leftItems else rightItems

        showOverlay("${item.name}（${item.typeBadge()}）") { box ->
            fun addAction(title: String, primary: Boolean = false, onClick: () -> Unit) {
                box.addView(UiKit.makeButton(ctx, title, primary = primary) { onClick() }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(ctx, 6) }
                })
            }

            // 1. 按类型提供基础查看/打开能力
            when {
                item.isDir -> addAction("打开进入目录", primary = true) {
                    closeOverlay()
                    enterDir(isLeft, item.path)
                }
                item.isVideo || item.isAudio -> addAction("立即播放（宿主 Media3 硬解）", primary = true) {
                    closeOverlay()
                    val mediaList = siblings.filter { it.isVideo || it.isAudio }
                    val idx = mediaList.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                    host.openPlayer(
                        AioPlayRequest(
                            title = item.name,
                            url = "file://${item.path}",
                            episodes = mediaList.map { AioEpisode(it.name, "file://${it.path}") },
                            startEpisodeIndex = idx,
                            lineName = "本地文件直连",
                        )
                    )
                }
                item.isImage -> addAction("全屏查看图片（支持 ←/→ 切图）", primary = true) {
                    val imgs = siblings.filter { it.isImage }
                    val idx = imgs.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                    openImageViewer(imgs, idx)
                }
                item.isApk -> {
                    addAction("作为普通 Android 应用安装", primary = true) {
                        closeOverlay()
                        val r = AppManagerHelper.installApkFile(ctx, File(item.path))
                        host.showToast(r.getOrElse { "安装失败：${it.message}" })
                    }
                    addAction("作为 AioTV 插件 / 扩展自动导入") {
                        closeOverlay()
                        onSourceImportFile(File(item.path))
                    }
                }
                item.isArchive -> {
                    addAction("查看压缩包内文件列表", primary = true) {
                        openZipInspector(item)
                    }
                    addAction("解压到当前目录") {
                        closeOverlay()
                        scope.launch {
                            val r = FileManagerEngine.extractZip(item.path, if (isLeft) leftPath else rightPath)
                            host.showToast(r.getOrElse { "解压失败：${it.message}" })
                            refreshBoth()
                        }
                    }
                    addAction("解压到$otherLabel（$otherPath）") {
                        closeOverlay()
                        scope.launch {
                            val r = FileManagerEngine.extractZip(item.path, otherPath)
                            host.showToast(r.getOrElse { "解压失败：${it.message}" })
                            refreshBoth()
                        }
                    }
                    addAction("作为万能源包一键自动导源") {
                        closeOverlay()
                        onSourceImportFile(File(item.path))
                    }
                }
                item.isTextDoc -> addAction("查看 / 编辑文档内容", primary = true) {
                    openTextDocViewer(item)
                }
                else -> addAction("以纯文本预览") {
                    openTextDocViewer(item)
                }
            }

            // 2. 双栏快捷跨栏操作（MT 管理器核心体验）
            addAction("一键复制到$otherLabel -> $otherPath") {
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.copyTo(item.path, otherPath, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "复制失败" })
                    refreshBoth()
                }
            }
            addAction("一键移动到$otherLabel -> $otherPath") {
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.moveTo(item.path, otherPath, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "移动失败" })
                    refreshBoth()
                }
            }

            // 3. 标准复制/剪切/重命名/打包/发快传/属性/删除
            addAction("复制（放入剪贴板）") {
                clipboard = ClipboardOp(item.path, item.name, isCut = false)
                pasteHintBtn?.text = "复制板：${item.name}"
                closeOverlay()
                host.showToast("已复制 ${item.name}，切到目标目录点击「粘贴到此」")
            }
            addAction("剪切（放入剪贴板）") {
                clipboard = ClipboardOp(item.path, item.name, isCut = true)
                pasteHintBtn?.text = "剪切板：${item.name}"
                closeOverlay()
                host.showToast("已剪切 ${item.name}，切到目标目录点击「粘贴到此」")
            }
            addAction("重命名") { showRenameDialog(item) }
            addAction("打包压缩为 ZIP（存到$otherLabel）") {
                closeOverlay()
                host.showToast("正在打包压缩...")
                scope.launch {
                    val r = FileManagerEngine.compressToZip(item.path, otherPath)
                    host.showToast(r.fold(onSuccess = { "已打包：${it.name}" }, onFailure = { "打包失败：${it.message}" }))
                    refreshBoth()
                }
            }
            addAction("发送到快传目录（手机扫码可下载）") {
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.copyTo(item.path, SourceAutoImporter.transferDir(ctx).absolutePath, rootEnabled)
                    host.showToast(r.fold(onSuccess = { "已发送到快传目录，手机扫码即可下载" }, onFailure = { it.message ?: "失败" }))
                }
            }
            addAction("查看属性 / 校验哈希${if (rootEnabled) " / 修改权限(chmod)" else ""}") {
                openPropertiesDialog(item)
            }
            addAction("删除（不可恢复）") {
                showDeleteConfirm(item)
            }
        }
    }

    private fun openImageViewer(images: List<ManagedFileItem>, startIndex: Int) {
        if (images.isEmpty()) return
        var idx = startIndex.coerceIn(0, images.lastIndex)
        val holder = FrameLayout(ctx).apply {
            setBackgroundColor(0xF5050810.toInt())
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
        val cap = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setBackgroundColor(0x99000000.toInt())
            val p = UiKit.dp(ctx, 10)
            setPadding(p, p / 2, p, p / 2)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }
        holder.addView(iv)
        holder.addView(cap)

        fun loadAt(i: Int) {
            idx = ((i % images.size) + images.size) % images.size
            val cur = images[idx]
            cap.text = "${cur.name}  (${idx + 1}/${images.size})  |  ←/→ 切图 · 返回键退出"
            scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(cur.path, opts)
                        var s = 1
                        while (opts.outWidth / s > 1600 || opts.outHeight / s > 1600) s *= 2
                        BitmapFactory.decodeFile(cur.path, BitmapFactory.Options().apply { inSampleSize = s })
                    }.getOrNull()
                }
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }

        holder.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { loadAt(idx + 1); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { loadAt(idx - 1); true }
                else -> false
            }
        }
        holder.setOnClickListener { loadAt(idx + 1) }
        showFullscreenView(holder)
        holder.requestFocus()
        loadAt(idx)
    }

    private fun openTextDocViewer(item: ManagedFileItem) {
        showOverlay("文档查看与编辑：${item.name}") { box ->
            val et = EditText(ctx).apply {
                setText("正在读取...")
                setTextColor(UiKit.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.TOP or Gravity.START
                minLines = 10
                maxLines = 16
                background = UiKit.roundedBg(0xDD090E18.toInt(), 10, ctx, UiKit.BORDER_IDLE, 1)
                val p = UiKit.dp(ctx, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = UiKit.dp(ctx, 10) }
            }
            box.addView(et)
            box.addView(UiKit.makeButton(ctx, "保存修改", primary = true) {
                val content = et.text.toString()
                scope.launch {
                    val r = FileManagerEngine.writeTextFile(item.path, content, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "保存失败" })
                    closeOverlay()
                    refreshBoth()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 6) }
            })
            scope.launch {
                val r = FileManagerEngine.readTextPreview(item.path, rootEnabled)
                et.setText(r.getOrElse { "读取失败：${it.message}" })
            }
        }
    }

    private fun openZipInspector(item: ManagedFileItem) {
        showOverlay("压缩包内容预览：${item.name}") { box ->
            val tv = TextView(ctx).apply {
                text = "正在读取 ZIP 目录..."
                setTextColor(UiKit.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setPadding(0, 0, 0, UiKit.dp(ctx, 10))
            }
            box.addView(tv)
            scope.launch {
                val r = FileManagerEngine.inspectZipEntries(item.path)
                tv.text = r.fold(
                    onSuccess = { list ->
                        if (list.isEmpty()) "压缩包为空"
                        else "共列出 ${list.size} 项：\n\n" + list.joinToString("\n")
                    },
                    onFailure = { "读取失败：${it.message}" },
                )
            }
        }
    }

    private fun openPropertiesDialog(item: ManagedFileItem) {
        showOverlay("属性详情：${item.name}") { box ->
            val tv = TextView(ctx).apply {
                text = "正在计算属性与哈希校验值..."
                setTextColor(UiKit.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setPadding(0, 0, 0, UiKit.dp(ctx, 10))
            }
            box.addView(tv)
            scope.launch {
                val p = FileManagerEngine.computeProperties(item)
                tv.text = buildString {
                    append("路径：${p.path}\n")
                    append("类型：${item.typeBadge()}\n")
                    if (item.isDir) append("子项数量：${p.childCount}\n")
                    else append("大小：${DeviceMonitor.formatBytes(p.sizeBytes)} (${p.sizeBytes} 字节)\n")
                    append("修改时间：${p.modifiedText}\n")
                    append("权限：${p.permissions}（可读=${p.canRead} 可写=${p.canWrite}）\n")
                    if (!item.isDir) {
                        append("MD5：${p.md5}\n")
                        append("SHA-256：${p.sha256}")
                    }
                }
            }
            if (rootEnabled) {
                val etMode = EditText(ctx).apply {
                    hint = "Root chmod 八进制权限（如 0644 / 0755）"
                    setText("0644")
                    setTextColor(UiKit.TEXT_PRIMARY)
                    setHintTextColor(UiKit.TEXT_SECONDARY)
                    background = UiKit.roundedBg(UiKit.BG_CARD_ALT, 8, ctx, UiKit.BORDER_IDLE, 1)
                    val p = UiKit.dp(ctx, 8)
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { bottomMargin = UiKit.dp(ctx, 8) }
                }
                box.addView(etMode)
                box.addView(UiKit.makeButton(ctx, "应用 Root 权限（chmod）", primary = true) {
                    val m = etMode.text.toString().trim()
                    scope.launch {
                        val r = FileManagerEngine.chmod(item.path, m)
                        host.showToast(r.getOrElse { it.message ?: "修改失败" })
                        closeOverlay()
                        refreshBoth()
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { bottomMargin = UiKit.dp(ctx, 6) }
                })
            }
        }
    }

    private fun showRenameDialog(item: ManagedFileItem) {
        showOverlay("重命名：${item.name}") { box ->
            val et = EditText(ctx).apply {
                setText(item.name)
                setTextColor(UiKit.TEXT_PRIMARY)
                background = UiKit.roundedBg(UiKit.BG_CARD_ALT, 10, ctx, UiKit.BORDER_IDLE, 1)
                val p = UiKit.dp(ctx, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 10) }
            }
            box.addView(et)
            box.addView(UiKit.makeButton(ctx, "确认重命名", primary = true) {
                val newName = et.text.toString().trim()
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.rename(item.path, newName, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "重命名失败" })
                    refreshBoth()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 6) }
            })
        }
    }

    private fun showDeleteConfirm(item: ManagedFileItem) {
        showOverlay("确认删除？") { box ->
            box.addView(UiKit.makeSubtitle(ctx, "即将永久删除：${item.path}", 13f).apply {
                setPadding(0, 0, 0, UiKit.dp(ctx, 12))
            })
            box.addView(UiKit.makeButton(ctx, "确认永久删除", primary = true) {
                closeOverlay()
                scope.launch {
                    val r = FileManagerEngine.delete(item.path, rootEnabled)
                    host.showToast(r.getOrElse { it.message ?: "删除失败" })
                    refreshBoth()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 6) }
            })
        }
    }

    private fun showPasteTargetDialog(cb: ClipboardOp) {
        showOverlay("剪贴板操作：${cb.name}") { box ->
            box.addView(UiKit.makeButton(ctx, "粘贴到左栏（$leftPath）", primary = true) {
                closeOverlay()
                executePaste(cb, leftPath)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 8) }
            })
            box.addView(UiKit.makeButton(ctx, "粘贴到右栏（$rightPath）") {
                closeOverlay()
                executePaste(cb, rightPath)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 8) }
            })
            box.addView(UiKit.makeButton(ctx, "清空剪贴板") {
                clipboard = null
                pasteHintBtn?.text = "剪贴板空"
                closeOverlay()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = UiKit.dp(ctx, 6) }
            })
        }
    }

    private fun executePaste(cb: ClipboardOp, destDir: String) {
        scope.launch {
            val r = if (cb.isCut) FileManagerEngine.moveTo(cb.path, destDir, rootEnabled)
            else FileManagerEngine.copyTo(cb.path, destDir, rootEnabled)
            if (r.isSuccess && cb.isCut) {
                clipboard = null
                pasteHintBtn?.text = "剪贴板空"
            }
            host.showToast(r.getOrElse { it.message ?: "粘贴失败" })
            refreshBoth()
        }
    }

    private fun openLargeFileScanner() {
        showOverlay("内部存储大文件扫描（> 20 MB）") { box ->
            val tip = UiKit.makeSubtitle(ctx, "正在扫描 /sdcard 中的大文件...", 12.5f)
            box.addView(tip)
            scope.launch {
                val list = FileManagerEngine.scanLargeFiles()
                box.removeView(tip)
                if (list.isEmpty()) {
                    box.addView(UiKit.makeSubtitle(ctx, "未发现超过 20 MB 的大文件。", 13f))
                } else {
                    list.forEach { item ->
                        box.addView(UiKit.makeButton(ctx, "${DeviceMonitor.formatBytes(item.sizeBytes)}  ·  ${item.name}") {
                            showFileActionMenu(item, isLeft = true)
                        }.apply {
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { bottomMargin = UiKit.dp(ctx, 6) }
                        })
                    }
                }
            }
        }
    }

    private fun refreshBoth() {
        refreshPane(isLeft = true)
        refreshPane(isLeft = false)
    }
}
