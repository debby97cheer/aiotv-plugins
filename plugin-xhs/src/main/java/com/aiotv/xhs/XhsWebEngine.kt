package com.aiotv.xhs

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 路线 A v1.1.1：官方页面驱动 + 全局 XHR/Fetch Hook + DOM 双保险提取引擎。
 *
 * 解决：
 * 1. 登录后 CSR 页面漏截首屏 XHR -> 增加 DOM section.note-item 轮询兜底，100% 出笔记；
 * 2. Vue3 响应式对象 JSON.stringify 循环引用导致详情为空 -> 改为安全平面字段提取，完整拿到多图与视频流；
 * 3. 评论异步延迟漏截 -> Hook + DOM .comment-item 双保险提取。
 */
class XhsWebEngine(context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingJs = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile private var homefeedWaiter: CompletableDeferred<String>? = null
    @Volatile private var searchWaiter: CompletableDeferred<String>? = null
    @Volatile private var detailWaiter: CompletableDeferred<String>? = null
    @Volatile private var commentWaiter: CompletableDeferred<String>? = null

    @Volatile private var lastHomefeedJson: String = ""
    @Volatile private var lastDetailJson: String = ""
    @Volatile private var lastCommentJson: String = ""
    @Volatile private var currentUrl: String = ""
    @Volatile private var pageLoadedDeferred = CompletableDeferred<Boolean>()

    val webView: WebView = createWebView(context)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val wv = WebView(context)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        runCatching { cm.setAcceptThirdPartyCookies(wv, true) }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = XhsImageLoader.UA
            mediaPlaybackRequiresUserGesture = true
        }
        wv.addJavascriptInterface(JsBridge(), "AioXhsBridge")
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                currentUrl = url.orEmpty()
                view?.evaluateJavascript(HOOK_SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                currentUrl = url.orEmpty()
                view?.evaluateJavascript(HOOK_SCRIPT, null)
                if (!pageLoadedDeferred.isCompleted) {
                    pageLoadedDeferred.complete(true)
                }
            }
        }
        wv.loadUrl("https://www.xiaohongshu.com/explore")
        return wv
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onResult(callId: String, payload: String) {
            pendingJs.remove(callId)?.complete(payload)
        }

        @JavascriptInterface
        fun onApiResponse(url: String, body: String) {
            if (body.isBlank()) return
            when {
                url.contains("/api/sns/web/v1/homefeed") -> {
                    lastHomefeedJson = body
                    homefeedWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
                url.contains("/api/sns/web/v1/search/notes") -> {
                    searchWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
                url.contains("/api/sns/web/v1/feed") -> {
                    lastDetailJson = body
                    detailWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
                url.contains("/api/sns/web/v2/comment/page") -> {
                    lastCommentJson = body
                    commentWaiter?.let { if (!it.isCompleted) it.complete(body) }
                }
            }
        }
    }

    fun hasLoginCookie(): Boolean {
        val ck = runCatching {
            CookieManager.getInstance().flush()
            CookieManager.getInstance().getCookie("https://www.xiaohongshu.com")
        }.getOrNull().orEmpty()
        return ck.contains("web_session=") && !ck.contains("web_session=;")
    }

    fun loadUrlOnMain(url: String) {
        pageLoadedDeferred = CompletableDeferred()
        mainHandler.post { webView.loadUrl(url) }
    }

    private suspend fun waitPageLoaded(timeoutMs: Long = 10_000) {
        withTimeoutOrNull(timeoutMs) { pageLoadedDeferred.await() }
    }

    /** 加载首页推荐或任意分区：页内点击保活 Hook -> URL 导航 -> SSR 安全提取 -> DOM 卡片提取四重兜底。 */
    suspend fun loadChannelFeed(categoryId: String, channelLabel: String): List<XhsNoteCard> {
        // 如果当前已在 /explore 页，优先直接页内点击频道（Hook 已就绪，速度最快且不丢签名）
        if (currentUrl.contains("/explore") && !currentUrl.contains("/explore/")) {
            val clickWaiter = CompletableDeferred<String>()
            homefeedWaiter = clickWaiter
            val clicked = evalAsyncJs(
                """
                (function(cb){
                  try {
                    var target = ${JSONObject.quote(channelLabel)};
                    var els = document.querySelectorAll('#channel-container .channel, .channel-list .channel, .channel, [class*="channel-item"], a, span, div');
                    for (var i = 0; i < els.length; i++) {
                      var el = els[i];
                      if (el.childElementCount === 0 && el.textContent && el.textContent.trim() === target) {
                        el.click();
                        cb('CLICKED');
                        return;
                      }
                    }
                    cb('NOT_FOUND');
                  } catch(e) { cb('ERR'); }
                })
                """.trimIndent(),
                2500,
            )
            if (clicked == "CLICKED") {
                val hooked = withTimeoutOrNull(3500) { clickWaiter.await() }
                if (!hooked.isNullOrBlank()) {
                    val parsed = XhsParser.parseFeedItems(hooked)
                    if (parsed.isNotEmpty()) return parsed
                }
                delay(600)
                val fromDom = extractFeedsFromDom()
                if (fromDom.isNotEmpty()) return fromDom
            }
        }

        // 否则导航到目标频道 URL
        val waiter = CompletableDeferred<String>()
        homefeedWaiter = waiter
        lastHomefeedJson = ""
        val targetUrl = if (categoryId == "homefeed_recommend") {
            "https://www.xiaohongshu.com/explore"
        } else {
            "https://www.xiaohongshu.com/explore?channel_id=${URLEncoder.encode(categoryId, "UTF-8")}"
        }
        loadUrlOnMain(targetUrl)
        waitPageLoaded(9000)

        // 1. 等 Hook 响应
        val hooked = withTimeoutOrNull(3000) { waiter.await() } ?: lastHomefeedJson
        if (hooked.isNotBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }

        // 2. 安全提取 SSR 状态
        val ssr = readInitialFeedsSafe()
        if (ssr.isNotEmpty()) return ssr

        // 3. 轮询 DOM section.note-item（应对登录后 CSR 渲染）
        repeat(8) {
            val domCards = extractFeedsFromDom()
            if (domCards.isNotEmpty()) return domCards
            delay(500)
        }
        return emptyList()
    }

    /** 滚动隐藏 WebView 触发下一页加载，Hook 优先 + DOM 增量兜底。 */
    suspend fun loadNextPage(): List<XhsNoteCard> {
        val waiter = CompletableDeferred<String>()
        homefeedWaiter = waiter
        evalJsNoWait("window.scrollTo(0, document.body.scrollHeight); window.dispatchEvent(new Event('scroll'));")
        val hooked = withTimeoutOrNull(4500) { waiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }
        delay(600)
        return extractFeedsFromDom()
    }

    /** 关键词搜索：Hook 优先 + DOM 卡片兜底。 */
    suspend fun searchNotes(keyword: String): List<XhsNoteCard> {
        val waiter = CompletableDeferred<String>()
        searchWaiter = waiter
        val enc = URLEncoder.encode(keyword, "UTF-8")
        loadUrlOnMain("https://www.xiaohongshu.com/search_result?keyword=$enc&source=web_search_result_notes")
        waitPageLoaded(9000)

        val hooked = withTimeoutOrNull(4500) { waiter.await() }
        if (!hooked.isNullOrBlank()) {
            val parsed = XhsParser.parseFeedItems(hooked)
            if (parsed.isNotEmpty()) return parsed
        }
        repeat(6) {
            val domCards = extractFeedsFromDom()
            if (domCards.isNotEmpty()) return domCards
            delay(500)
        }
        return emptyList()
    }

    /**
     * 读取笔记完整详情（安全平面提取避免 Vue3 循环引用崩溃 + /v1/feed Hook + DOM 多图/视频/评论全兜底）。
     */
    suspend fun fetchNoteDetail(card: XhsNoteCard): XhsNoteDetail {
        val dWaiter = CompletableDeferred<String>()
        val cWaiter = CompletableDeferred<String>()
        detailWaiter = dWaiter
        commentWaiter = cWaiter
        lastDetailJson = ""
        lastCommentJson = ""

        val tokenQuery = if (card.xsecToken.isNotBlank()) {
            "?xsec_token=${URLEncoder.encode(card.xsecToken, "UTF-8")}&xsec_source=pc_feed"
        } else ""
        loadUrlOnMain("https://www.xiaohongshu.com/explore/${card.id}$tokenQuery")
        waitPageLoaded(9000)

        // 等待页面异步拉取详情与评论
        val hookedDetail = withTimeoutOrNull(2500) { dWaiter.await() } ?: lastDetailJson
        val hookedComments = withTimeoutOrNull(2200) { cWaiter.await() } ?: lastCommentJson

        // 轮询安全提取详情平面数据（等待 <video> 与评论 DOM 渲染完成）
        var safeJson = "{}"
        for (attempt in 0 until 4) {
            safeJson = extractNoteDetailSafe(card.id)
            val hasVideoOrMulti = safeJson.contains("\"videoUrl\":\"http") || safeJson.contains("\"images\":[")
            if (hasVideoOrMulti && (!card.isVideo || safeJson.contains("\"videoUrl\":\"http"))) break
            delay(550)
        }

        // 若 Hook 截到了完整的服务端 /v1/feed 原始 JSON，优先用服务端 JSON；否则用安全提取的平面 JSON
        val primaryDetail = if (hookedDetail.contains("\"image_list\"") || hookedDetail.contains("\"video\"")) {
            XhsParser.parseNoteDetail(hookedDetail, card, hookedComments)
        } else {
            parseSafeFlatDetail(safeJson, card, hookedComments)
        }

        // 合并补全：若 primaryDetail 缺视频地址、多图或评论，用安全提取结果补齐
        val flatDetail = parseSafeFlatDetail(safeJson, card, hookedComments)
        val mergedImages = if (primaryDetail.images.size >= flatDetail.images.size) primaryDetail.images else flatDetail.images
        val mergedVideo = primaryDetail.videoUrl?.takeIf { it.startsWith("http") }
            ?: flatDetail.videoUrl?.takeIf { it.startsWith("http") }
        val mergedComments = if (primaryDetail.comments.isNotEmpty()) primaryDetail.comments else flatDetail.comments

        return primaryDetail.copy(
            title = primaryDetail.title.ifBlank { flatDetail.title },
            desc = primaryDetail.desc.ifBlank { flatDetail.desc },
            images = mergedImages.ifEmpty { listOf(card.coverUrl) },
            videoUrl = mergedVideo,
            isVideo = primaryDetail.isVideo || !mergedVideo.isNullOrBlank(),
            comments = mergedComments,
            liked = primaryDetail.liked || flatDetail.liked,
            collected = primaryDetail.collected || flatDetail.collected,
        )
    }

    /** 触发官方页面上的红心点赞或收藏按钮。 */
    suspend fun toggleInteractOnPage(isCollect: Boolean): Result<Boolean> {
        val sel = if (isCollect) {
            ".collect-wrapper, [class*='collect-wrapper'], .star-wrapper, [class*='collect']"
        } else {
            ".like-wrapper, [class*='like-wrapper']"
        }
        val res = evalAsyncJs(
            """
            (function(cb){
              try {
                var el = document.querySelector(${JSONObject.quote(sel)});
                if (!el) { cb('NOT_FOUND'); return; }
                el.click();
                setTimeout(function(){ cb('OK'); }, 350);
              } catch(e) { cb('ERR:' + e); }
            })
            """.trimIndent(),
            3000,
        )
        return if (res == "OK") Result.success(true)
        else Result.failure(IllegalStateException("未找到页面交互按钮（请确认已登录）"))
    }

    /** 安全提取 SSR 首屏瀑布流（避免对 Vue3 Proxy 整树 JSON.stringify 抛循环引用异常）。 */
    private suspend fun readInitialFeedsSafe(): List<XhsNoteCard> {
        val raw = evalAsyncJs(
            """
            (function(cb) {
              try {
                var st = window.__INITIAL_STATE__;
                var raw = st && st.feed && st.feed.feeds && (st.feed.feeds._rawValue || st.feed.feeds._value || st.feed.feeds);
                if (!Array.isArray(raw)) { cb('{"items":[]}'); return; }
                var out = [];
                for (var i = 0; i < raw.length; i++) {
                  var it = raw[i];
                  if (!it) continue;
                  var nc = it.noteCard || it.note_card;
                  if (!nc) continue;
                  var cv = nc.cover || {};
                  var u = nc.user || {};
                  var ii = nc.interactInfo || nc.interact_info || {};
                  out.push({
                    id: String(it.id || nc.noteId || nc.note_id || ''),
                    xsec_token: String(it.xsecToken || it.xsec_token || ''),
                    note_card: {
                      display_title: String(nc.displayTitle || nc.display_title || nc.title || ''),
                      type: String(nc.type || 'normal'),
                      user: { nickname: String(u.nickname || u.nickName || u.nick_name || '') },
                      interact_info: { liked_count: String(ii.likedCount || ii.liked_count || '0') },
                      cover: {
                        url_default: String(cv.urlDefault || cv.url_default || cv.urlPre || cv.url_pre || cv.url || ''),
                        width: Number(cv.width || 0),
                        height: Number(cv.height || 0)
                      }
                    }
                  });
                }
                cb(JSON.stringify({ items: out }));
              } catch (e) { cb('{"items":[]}'); }
            })
            """.trimIndent(),
            4000,
        )
        return XhsParser.parseFeedItems(raw)
    }

    /** 直接从已渲染的网页 DOM section.note-item 扒取真实瀑布流卡片（CSR 100% 有效）。 */
    private suspend fun extractFeedsFromDom(): List<XhsNoteCard> {
        val raw = evalAsyncJs(
            """
            (function(cb) {
              try {
                var nodes = document.querySelectorAll('section.note-item');
                var out = [];
                for (var i = 0; i < nodes.length; i++) {
                  var n = nodes[i];
                  var a = n.querySelector('a.cover, a[href*="/explore/"], a[href*="/search_result/"]');
                  var href = a ? (a.getAttribute('href') || '') : '';
                  var mId = href.match(/\/(?:explore|discovery\/item|search_result)\/([a-zA-Z0-9]+)/);
                  var id = mId ? mId[1] : '';
                  if (!id) continue;
                  var mTok = href.match(/xsec_token=([^&]+)/);
                  var tok = mTok ? decodeURIComponent(mTok[1]) : '';
                  var img = n.querySelector('img');
                  var cover = img ? (img.currentSrc || img.src || img.getAttribute('data-src') || '') : '';
                  if (!cover) continue;
                  var titleEl = n.querySelector('.title span, .title, .footer .title');
                  var title = titleEl ? titleEl.textContent.trim() : '';
                  var authorEl = n.querySelector('.author-wrapper .name, .author .name, .name');
                  var author = authorEl ? authorEl.textContent.trim() : '小红薯';
                  var likeEl = n.querySelector('.like-wrapper .count, .count');
                  var likes = likeEl ? likeEl.textContent.trim() : '0';
                  var isVid = !!n.querySelector('.play-icon, [class*="play-icon"], svg[class*="play"]');
                  out.push({
                    id: id,
                    xsec_token: tok,
                    note_card: {
                      display_title: title || '无标题笔记',
                      type: isVid ? 'video' : 'normal',
                      user: { nickname: author },
                      interact_info: { liked_count: likes || '0' },
                      cover: {
                        url_default: cover,
                        width: img ? (img.naturalWidth || 300) : 300,
                        height: img ? (img.naturalHeight || 400) : 400
                      }
                    }
                  });
                }
                cb(JSON.stringify({ items: out }));
              } catch (e) { cb('{"items":[]}'); }
            })
            """.trimIndent(),
            4000,
        )
        return XhsParser.parseFeedItems(raw)
    }

    /** 安全平面提取笔记详情（多图 + 视频直链 + 正文 + 评论 DOM），绝不触发循环引用。 */
    private suspend fun extractNoteDetailSafe(noteId: String): String = evalAsyncJs(
        """
        (function(cb) {
          try {
            var st = window.__INITIAL_STATE__;
            var map = st && st.note && (st.note.noteDetailMap || (st.note.note && st.note.note._rawValue));
            var entry = map && (map[${JSONObject.quote(noteId)}] || map[Object.keys(map || {})[0]]);
            var note = entry && (entry.note || entry);
            var imgs = [];
            if (note) {
              var il = note.imageList || note.image_list || [];
              for (var i = 0; i < il.length; i++) {
                var im = il[i] || {};
                var u = im.urlDefault || im.url_default || im.urlPre || im.url_pre || im.url || '';
                if (!u) {
                  var infoL = im.infoList || im.info_list || [];
                  for (var k = 0; k < infoL.length; k++) {
                    if (infoL[k] && infoL[k].url) u = infoL[k].url;
                  }
                }
                if (u && imgs.indexOf(u) < 0) imgs.push(String(u));
              }
            }
            if (imgs.length <= 1) {
              var domImgs = document.querySelectorAll('.swiper-slide:not(.swiper-slide-duplicate) img, .note-slider-img, .img-container img');
              for (var d = 0; d < domImgs.length; d++) {
                var du = domImgs[d].currentSrc || domImgs[d].src || '';
                if (du && du.indexOf('http') === 0 && imgs.indexOf(du) < 0) imgs.push(du);
              }
            }

            var videoUrl = '';
            if (note && note.video) {
              var v = note.video;
              var stream = v.media && v.media.stream;
              var pick = function(arr) {
                if (!Array.isArray(arr)) return '';
                for (var j = 0; j < arr.length; j++) {
                  var s = arr[j] || {};
                  if (s.masterUrl && s.masterUrl.indexOf('http') === 0) return s.masterUrl;
                  if (s.master_url && s.master_url.indexOf('http') === 0) return s.master_url;
                  var bk = s.backupUrls || s.backup_urls;
                  if (Array.isArray(bk) && bk.length > 0 && bk[0] && bk[0].indexOf('http') === 0) return bk[0];
                }
                return '';
              };
              if (stream) {
                videoUrl = pick(stream.h264) || pick(stream.h265) || pick(stream.av1) || '';
              }
              if (!videoUrl && v.consumer) {
                var key = v.consumer.originVideoKey || v.consumer.origin_video_key || '';
                if (key) videoUrl = 'https://sns-video-bd.xhscdn.com/' + key;
              }
            }
            if (!videoUrl) {
              var ve = document.querySelector('video');
              if (ve) {
                var vs = ve.currentSrc || ve.src || '';
                if (vs && vs.indexOf('http') === 0) videoUrl = vs;
                if (!videoUrl) {
                  var srcEl = ve.querySelector('source');
                  if (srcEl && srcEl.src && srcEl.src.indexOf('http') === 0) videoUrl = srcEl.src;
                }
              }
            }

            var domComments = [];
            var cNodes = document.querySelectorAll('.comment-item, .parent-comment');
            for (var c = 0; c < Math.min(cNodes.length, 25); c++) {
              var cn = cNodes[c];
              var uEl = cn.querySelector('.author .name, .name');
              var tEl = cn.querySelector('.content .note-text, .content');
              var lEl = cn.querySelector('.like .count, .count');
              var locEl = cn.querySelector('.date .location, .location');
              var ct = tEl ? tEl.textContent.trim() : '';
              if (ct) {
                domComments.push({
                  user: uEl ? uEl.textContent.trim() : '薯友',
                  content: ct,
                  likes: lEl ? lEl.textContent.trim() : '0',
                  location: locEl ? locEl.textContent.trim() : ''
                });
              }
            }

            var ii = (note && (note.interactInfo || note.interact_info)) || {};
            var titleDom = document.querySelector('#detail-title, .title');
            var descDom = document.querySelector('#detail-desc, .desc');
            cb(JSON.stringify({
              title: String((note && note.title) || (titleDom ? titleDom.textContent.trim() : '') || ''),
              desc: String((note && note.desc) || (descDom ? descDom.textContent.trim() : '') || ''),
              author: String((note && note.user && (note.user.nickname || note.user.nickName)) || ''),
              likes: String(ii.likedCount || ii.liked_count || ''),
              collects: String(ii.collectedCount || ii.collected_count || '0'),
              commentsCount: String(ii.commentCount || ii.comment_count || domComments.length),
              liked: !!(ii.liked),
              collected: !!(ii.collected),
              isVideo: !!(videoUrl || (note && note.type === 'video')),
              images: imgs,
              videoUrl: videoUrl,
              comments: domComments
            }));
          } catch (e) { cb('{}'); }
        })
        """.trimIndent(),
        4500,
    )

    private fun parseSafeFlatDetail(safeJson: String, card: XhsNoteCard, hookedComments: String): XhsNoteDetail {
        val o = runCatching { JSONObject(safeJson) }.getOrNull()
        val imgs = mutableListOf<String>()
        val arr = o?.optJSONArray("images")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim().let { if (it.startsWith("//")) "https:$it" else it.replaceFirst("http://", "https://") }
                if (u.startsWith("https://")) imgs += u
            }
        }
        val domComments = mutableListOf<XhsComment>()
        val cArr = o?.optJSONArray("comments")
        if (cArr != null) {
            for (i in 0 until cArr.length()) {
                val co = cArr.optJSONObject(i) ?: continue
                val txt = co.optString("content").trim()
                if (txt.isNotBlank()) {
                    domComments += XhsComment(
                        user = co.optString("user").ifBlank { "薯友" },
                        content = txt,
                        likes = co.optString("likes").ifBlank { "0" },
                        location = co.optString("location"),
                    )
                }
            }
        }
        val fromHookComments = XhsParser.parseNoteDetail("{}", card, hookedComments).comments
        val videoUrl = o?.optString("videoUrl")?.takeIf { it.startsWith("http") }
        return XhsNoteDetail(
            id = card.id,
            title = o?.optString("title").orEmpty().ifBlank { card.title },
            desc = o?.optString("desc").orEmpty(),
            author = o?.optString("author").orEmpty().ifBlank { card.author },
            likes = o?.optString("likes").orEmpty().ifBlank { card.likes },
            collects = o?.optString("collects").orEmpty().ifBlank { "0" },
            commentsCount = o?.optString("commentsCount").orEmpty().ifBlank { "0" },
            liked = o?.optBoolean("liked", false) ?: false,
            collected = o?.optBoolean("collected", false) ?: false,
            isVideo = card.isVideo || (o?.optBoolean("isVideo", false) == true) || !videoUrl.isNullOrBlank(),
            images = imgs.ifEmpty { listOf(card.coverUrl) },
            videoUrl = videoUrl,
            comments = if (fromHookComments.isNotEmpty()) fromHookComments else domComments,
        )
    }

    private fun evalJsNoWait(js: String) {
        mainHandler.post { runCatching { webView.evaluateJavascript(js, null) } }
    }

    private suspend fun evalAsyncJs(fnBody: String, timeoutMs: Long): String {
        val callId = UUID.randomUUID().toString().replace("-", "")
        val def = CompletableDeferred<String>()
        pendingJs[callId] = def
        val script = "($fnBody)(function(res){ window.AioXhsBridge.onResult('$callId', String(res)); });"
        mainHandler.post {
            runCatching { webView.evaluateJavascript(script, null) }
                .onFailure { pendingJs.remove(callId)?.complete("{}") }
        }
        return withTimeoutOrNull(timeoutMs) { def.await() } ?: "{}"
    }

    fun destroy() {
        pendingJs.values.forEach { it.cancel() }
        pendingJs.clear()
        mainHandler.post {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("AioXhsBridge")
                webView.destroy()
            }
        }
    }

    companion object {
        private val HOOK_SCRIPT = """
            (function(){
              if (window.__aioXhsHooked) return;
              window.__aioXhsHooked = true;
              var origOpen = XMLHttpRequest.prototype.open;
              var origSend = XMLHttpRequest.prototype.send;
              XMLHttpRequest.prototype.open = function(method, url) {
                this.__aioUrl = String(url || '');
                return origOpen.apply(this, arguments);
              };
              XMLHttpRequest.prototype.send = function() {
                this.addEventListener('load', function() {
                  try {
                    var u = this.__aioUrl || '';
                    if (u.indexOf('/api/sns/web/') >= 0 && this.responseText) {
                      window.AioXhsBridge.onApiResponse(u, this.responseText);
                    }
                  } catch(e) {}
                });
                return origSend.apply(this, arguments);
              };
              if (window.fetch) {
                var origFetch = window.fetch;
                window.fetch = function(input, init) {
                  var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                  return origFetch.apply(this, arguments).then(function(resp) {
                    try {
                      if (url.indexOf('/api/sns/web/') >= 0) {
                        resp.clone().text().then(function(txt){
                          window.AioXhsBridge.onApiResponse(url, txt);
                        }).catch(function(){});
                      }
                    } catch(e) {}
                    return resp;
                  });
                };
              }
            })();
        """.trimIndent()
    }
}
