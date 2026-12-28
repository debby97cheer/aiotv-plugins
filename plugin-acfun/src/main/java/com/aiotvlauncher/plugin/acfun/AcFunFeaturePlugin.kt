package com.aiotvlauncher.plugin.acfun

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class AcFunFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.acfun"
    override val tabLabel: String = "A站"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "AcFun 热门稿件与弹幕播放"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.acfun.AcFunScreen(modifier = Modifier.fillMaxSize())
            }
        }
    }
}

