package com.aiotvlauncher.plugin.bili

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class BiliFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.bili"
    override val tabLabel: String = "B站"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "哔哩哔哩热门分区、弹幕与高清直连播放"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.bili.BiliScreen(modifier = Modifier.fillMaxSize())
            }
        }
    }
}

