package com.aiotvlauncher.plugin.live

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class LiveFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.live"
    override val tabLabel: String = "直播"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "M3U/TXT 电视直播源、自定义 UA 与后台测速"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.live.LiveScreen(modifier = Modifier.fillMaxSize(), onOpenSettings = { com.aiotvlauncher.ui.shell.AppNav.goSettings("片源接入") })
            }
        }
    }
}

