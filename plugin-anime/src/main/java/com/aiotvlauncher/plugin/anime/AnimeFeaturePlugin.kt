package com.aiotvlauncher.plugin.anime

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class AnimeFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.anime"
    override val tabLabel: String = "动漫"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "Bangumi 番剧目录、追番时间表与多源看番"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.anime.AnimeScreen(Modifier.fillMaxSize())
            }
        }
    }
}

