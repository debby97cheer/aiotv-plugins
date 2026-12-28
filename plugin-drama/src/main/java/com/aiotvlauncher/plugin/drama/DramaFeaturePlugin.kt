package com.aiotvlauncher.plugin.drama

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class DramaFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.drama"
    override val tabLabel: String = "短剧"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "自定义苹果CMS / JSON 短剧站源聚合"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.drama.DramaScreen(modifier = Modifier.fillMaxSize(), openSeriesId = null, onOpenSeriesConsumed = {})
            }
        }
    }
}

