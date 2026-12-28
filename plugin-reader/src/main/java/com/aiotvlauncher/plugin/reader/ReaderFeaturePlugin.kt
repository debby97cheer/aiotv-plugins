package com.aiotvlauncher.plugin.reader

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext

class ReaderFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.reader"
    override val tabLabel: String = "阅读"
    override val version: String = "1.0.0"
    override val author: String = "AioTV Official"
    override val description: String = "Legado 书源、本地 TXT / EPUB / CBZ 漫画阅读"

    override fun createView(context: Context, host: AioHostContext): View {
        return ComposeView(context).apply {
            setContent {
                com.aiotvlauncher.feature.reader.ReaderScreen(modifier = Modifier.fillMaxSize(), openBookId = null, openBookDirect = false, onOpenBookConsumed = {})
            }
        }
    }
}

