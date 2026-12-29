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
    override val version: String = "1.0.1"
    override val author: String = "AioTV Official"
    override val description: String = "Bangumi 番剧目录、追番时间表、内置 izuko-tv 13 路动漫源（含 7sefun）与多源聚合看番"

    private var backHandler: (() -> Boolean)? = null

    override fun createView(context: Context, host: AioHostContext): View {
        PluginAnimeSources.init(context)
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.anime.AnimeScreen(
                    modifier = Modifier.fillMaxSize(),
                    registerBackHandler = { handler -> backHandler = handler },
                )
            }
        }
    }

    override fun onBackPressed(): Boolean = backHandler?.invoke() == true

    override fun onDestroy() {
        backHandler = null
    }
}

