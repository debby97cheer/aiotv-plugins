package com.aiotvlauncher.plugin.ltx

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.feature.ltx.LtxScreen
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class LtxFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.ltx"
    override val tabLabel: String = "资源库"
    override val version: String = "1.0.2"
    override val author: String = "AioTV Official"
    override val description: String = "原生遥控器资源库目录，点击海报自动以番号并发搜索扩展片源与 WeBox 脚本一键直连播放"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                LtxScreen(
                    modifier = Modifier.fillMaxSize(),
                    onGlobalSearch = { query ->
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("code", query))
                        }
                        host.showToast("已复制番号「$query」，可直接在顶栏放大镜全局搜索")
                    },
                )
            }
        }
    }
}
