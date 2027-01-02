package com.aiotvlauncher.feature.bili

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.ui.components.FocusableTile
import kotlinx.coroutines.launch

/**
 * UP 主个人主页大屏弹窗：
 * - 展示 UP 主头像、昵称、粉丝数、投稿总数、个性签名；
 * - 支持「最新发布 / 最多播放」排序切换与分页翻页；
 * - 点击任意投稿视频直接打开播放/详情，按返回键回到原视频详情页。
 */
@Composable
internal fun BiliUpSpaceDialog(
    bvid: String,
    fallbackUpName: String,
    onDismiss: () -> Unit,
    onOpenVideo: (BiliVideo) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val closeFocus = remember { FocusRequester() }

    var upInfo by remember(bvid) { mutableStateOf<BiliUpInfo?>(null) }
    var order by remember(bvid) { mutableStateOf("pubdate") } // pubdate / click
    var page by remember(bvid) { mutableIntStateOf(1) }
    var videos by remember(bvid) { mutableStateOf<List<BiliVideo>>(emptyList()) }
    var loading by remember(bvid) { mutableStateOf(true) }
    var errorMsg by remember(bvid) { mutableStateOf<String?>(null) }

    LaunchedEffect(bvid) {
        loading = true
        errorMsg = null
        val info = BiliUpSpaceApi.resolveUpByBvid(bvid)
        upInfo = info
        if (info == null) {
            errorMsg = "未能获取该 UP 主信息，请稍后重试"
            loading = false
            return@LaunchedEffect
        }
        val list = BiliUpSpaceApi.fetchUpVideos(info.mid, page = 1, order = order)
        videos = list
        if (list.isEmpty()) errorMsg = "该 UP 主暂无公开投稿或接口受限"
        loading = false
    }

    fun loadPage(targetPage: Int, newOrder: String = order) {
        val mid = upInfo?.mid ?: return
        loading = true
        errorMsg = null
        scope.launch {
            val list = BiliUpSpaceApi.fetchUpVideos(mid, page = targetPage, order = newOrder)
            if (list.isNotEmpty() || targetPage == 1) {
                videos = list
                page = targetPage
                order = newOrder
                runCatching { gridState.scrollToItem(0) }
            }
            if (list.isEmpty() && targetPage == 1) errorMsg = "暂无投稿视频"
            loading = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler { onDismiss() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF50B0D12))
                .padding(horizontal = 32.dp, vertical = 22.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                // 顶部 UP 主名片与操作栏
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(BiliColors.Surface)
                        .border(1.dp, BiliColors.Border, RoundedCornerShape(14.dp))
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!upInfo?.face.isNullOrBlank()) {
                        AsyncImage(
                            model = upInfo?.face,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(54.dp)
                                .clip(CircleShape)
                                .background(BiliColors.CoverShade),
                        )
                        Spacer(Modifier.width(14.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = upInfo?.name ?: fallbackUpName,
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val fans = upInfo?.fans ?: 0L
                            val arc = upInfo?.archiveCount ?: 0
                            if (fans > 0L) {
                                Spacer(Modifier.width(12.dp))
                                val fansText = if (fans >= 10_000L) String.format(java.util.Locale.CHINA, "%.1f万", fans / 10_000.0) else fans.toString()
                                Text("粉丝 $fansText", color = BiliColors.Pink, fontSize = 12.sp)
                            }
                            if (arc > 0) {
                                Spacer(Modifier.width(10.dp))
                                Text("投稿 $arc", color = Color(0xFFA2A7AE), fontSize = 12.sp)
                            }
                        }
                        val sign = upInfo?.sign.orEmpty()
                        if (sign.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = sign,
                                color = Color(0xFFA2A7AE),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    BiliChip("最新发布", selected = order == "pubdate") {
                        if (order != "pubdate") loadPage(1, "pubdate")
                    }
                    Spacer(Modifier.width(8.dp))
                    BiliChip("最多播放", selected = order == "click") {
                        if (order != "click") loadPage(1, "click")
                    }
                    Spacer(Modifier.width(8.dp))
                    FocusableTile(
                        corner = 10.dp,
                        focusedScale = 1.04f,
                        focusRequester = closeFocus,
                        baseColor = BiliColors.Panel,
                        focusedColor = BiliColors.Pink,
                        borderColor = BiliColors.Border,
                        focusedBorderColor = Color.White,
                        onClick = onDismiss,
                    ) {
                        Text(
                            "✕ 返回",
                            color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // 投稿视频网格
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        loading && videos.isEmpty() -> {
                            Text(
                                "正在加载 UP 主投稿视频…",
                                color = Color(0xFFA2A7AE),
                                fontSize = 14.sp,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }
                        errorMsg != null && videos.isEmpty() -> {
                            Text(
                                errorMsg.orEmpty(),
                                color = Color(0xFFFFB454),
                                fontSize = 14.sp,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }
                        else -> {
                            LazyVerticalGrid(
                                state = gridState,
                                columns = GridCells.Fixed(4),
                                contentPadding = PaddingValues(bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(videos, key = { it.bvid }) { v ->
                                    BiliVideoCard(
                                        video = v,
                                        onClick = { onOpenVideo(v) },
                                    )
                                }
                            }
                        }
                    }
                }

                // 底部翻页栏
                if (videos.isNotEmpty() || page > 1) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (page > 1) {
                            BiliChip("◀ 上一页", selected = false) { loadPage(page - 1) }
                            Spacer(Modifier.width(12.dp))
                        }
                        Text(
                            "第 $page 页${if (loading) " · 加载中…" else ""}",
                            color = Color(0xFFA2A7AE),
                            fontSize = 12.sp,
                        )
                        if (videos.size >= 10) {
                            Spacer(Modifier.width(12.dp))
                            BiliChip("下一页 ▶", selected = false) { loadPage(page + 1) }
                        }
                    }
                }
            }
        }
    }
}
