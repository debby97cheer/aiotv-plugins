package com.aiotvlauncher.plugin.store

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class StoreFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.store"
    override val tabLabel: String = "商店"
    override val version: String = "1.0.1"
    override val author: String = "AioTV Official"
    override val description: String = "Open Shelf 开源应用商店，按需发现并安装电视端开源应用"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.store.StoreScreen(Modifier.fillMaxSize())
            }
        }
    }
}

