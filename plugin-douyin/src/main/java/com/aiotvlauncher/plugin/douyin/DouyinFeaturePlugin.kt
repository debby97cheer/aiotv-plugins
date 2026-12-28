package com.aiotvlauncher.plugin.douyin

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class DouyinFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.douyin"
    override val tabLabel: String = "抖音"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "竖屏/大屏短视频刷流与预加载"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.douyin.DouyinScreen(modifier = Modifier.fillMaxSize())
            }
        }
    }
}

