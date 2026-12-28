package com.aiotvlauncher.plugin.music

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class MusicFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.music"
    override val tabLabel: String = "音乐"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "沉浸歌词、动态封面、多音源与锁屏播放"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.music.MusicScreen(modifier = Modifier.fillMaxSize())
            }
        }
    }
}

