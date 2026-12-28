package com.aiotvlauncher.plugin.hongguo

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class HongguoFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.hongguo"
    override val tabLabel: String = "红果"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "红果短剧榜单、多维筛选与全集连播"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.hongguo.HongguoTabScreen(modifier = Modifier.fillMaxSize(), onReturnToNav = { host.returnToTopNav() })
            }
        }
    }
}

