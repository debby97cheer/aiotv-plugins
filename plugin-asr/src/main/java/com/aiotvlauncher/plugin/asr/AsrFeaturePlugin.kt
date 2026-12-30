package com.aiotvlauncher.plugin.asr

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.aiotvlauncher.plugin.sdk.AioFeaturePlugin
import com.aiotvlauncher.plugin.sdk.AioHostContext
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import java.io.File

/**
 * 离线语音字幕引擎插件（official.asr）：
 * 将体积庞大的 sherpa-onnx 原生运行库从主壳彻底剥离，按需安装；
 * 即使在「设置 → 界面与桌面」中隐藏本插件顶栏 Tab，只要已安装即可持续为播放器提供本地离线语音字幕。
 */
class AsrFeaturePlugin : AioFeaturePlugin {
    override val id: String = "official.asr"
    override val tabLabel: String = "语音"

    override fun createView(context: Context, host: AioHostContext): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0A0A0D"))
            setPadding(dp(context, 48), dp(context, 32), dp(context, 48), dp(context, 32))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161820"))
                cornerRadius = dp(context, 18).toFloat()
                setStroke(dp(context, 1), Color.parseColor("#2E3A4C"))
            }
            setPadding(dp(context, 32), dp(context, 28), dp(context, 32), dp(context, 28))
        }

        val title = TextView(context).apply {
            text = "离线语音字幕引擎 · 已就绪"
            setTextColor(Color.parseColor("#6EE7B7"))
            textSize = 22f
        }
        val sub = TextView(context).apply {
            val abis = Build.SUPPORTED_ABIS.joinToString(" / ")
            text = "内核：sherpa-onnx v1.12.29（ONNX Runtime）\n本机架构：$abis\n\n" +
                "使用方式：\n" +
                "1. 前往「设置 → 播放与翻译 → 实时翻译」开启语音字幕并下载对应语种模型；\n" +
                "2. 若不希望在顶部导航栏占用位置，可在「设置 → 界面与桌面」取消勾选「语音」隐藏 Tab，后台离线字幕服务仍持续生效。"
            setTextColor(Color.parseColor("#D1D5DB"))
            textSize = 14f
            setLineSpacing(dp(context, 4).toFloat(), 1.1f)
            setPadding(0, dp(context, 14), 0, dp(context, 20))
        }

        val backBtn = TextView(context).apply {
            text = "返回顶部导航"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(context, 24), dp(context, 10), dp(context, 24), dp(context, 10))
            val normalBg = GradientDrawable().apply {
                setColor(Color.parseColor("#26FFFFFF"))
                cornerRadius = dp(context, 99).toFloat()
            }
            val focusedBg = GradientDrawable().apply {
                setColor(Color.parseColor("#10B981"))
                cornerRadius = dp(context, 99).toFloat()
            }
            background = normalBg
            setOnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) focusedBg else normalBg
            }
            setOnClickListener { host.returnToTopNav() }
        }

        card.addView(title)
        card.addView(sub)
        card.addView(
            backBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            card,
            LinearLayout.LayoutParams(dp(context, 680), LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return root
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()
}

/**
 * 供宿主 `LiveSpeechRecognizer` 通过反射调用的无耦合桥接入口。
 * 所有入参与返回值仅使用 JDK 基础类型（String / FloatArray / Int / Boolean / Array<Any>），
 * 避免宿主与插件之间产生任何第三方类加载器隔离冲突。
 */
object SherpaOfflineBridge {

    @JvmStatic
    fun createStreaming(dirPath: String): StreamingSession {
        val dir = File(dirPath)
        val file = { name: String -> File(dir, name).absolutePath }
        val exists = { name: String -> File(dir, name).exists() }
        if (exists("encoder_model.ort")) {
            error("日语语言包为离线模型，请使用离线分段路径")
        }
        val zipformer = if (exists("model.int8.onnx")) {
            OnlineZipformer2CtcModelConfig(file("model.int8.onnx"))
        } else {
            OnlineZipformer2CtcModelConfig("")
        }
        val transducer = if (exists("encoder.onnx")) {
            OnlineTransducerModelConfig(
                encoder = file("encoder.onnx"),
                decoder = file("decoder.onnx"),
                joiner = file("joiner.onnx"),
            )
        } else {
            OnlineTransducerModelConfig()
        }
        val model = OnlineModelConfig(
            transducer = transducer,
            paraformer = OnlineParaformerModelConfig(),
            zipformer2Ctc = zipformer,
            neMoCtc = OnlineNeMoCtcModelConfig(),
            toneCtc = OnlineToneCtcModelConfig(),
            tokens = file("tokens.txt"),
            numThreads = 2,
            debug = false,
        )
        val rec = OnlineRecognizer(
            assetManager = null,
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = model,
                enableEndpoint = true,
                decodingMethod = "greedy_search",
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 1.5f, 0f),
                    rule2 = EndpointRule(true, 0.6f, 1.5f),
                    rule3 = EndpointRule(false, 0.4f, 12f),
                ),
            ),
        )
        return StreamingSession(rec, rec.createStream())
    }

    @JvmStatic
    fun createOffline(dirPath: String, sampleRate: Int): OfflineSession {
        val dir = File(dirPath)
        val file = { name: String -> File(dir, name).absolutePath }
        val model = OfflineModelConfig(
            moonshine = OfflineMoonshineModelConfig(
                preprocessor = "",
                encoder = file("encoder_model.ort"),
                uncachedDecoder = "",
                cachedDecoder = "",
                mergedDecoder = file("decoder_model_merged.ort"),
            ),
            tokens = file("tokens.txt"),
            numThreads = 2,
            debug = false,
        )
        val rec = OfflineRecognizer(
            assetManager = null,
            config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
                modelConfig = model,
            ),
        )
        return OfflineSession(rec)
    }

    class StreamingSession(
        private val recognizer: OnlineRecognizer,
        private val stream: OnlineStream,
    ) {
        fun acceptAndDecode(samples: FloatArray, sampleRate: Int): Array<Any> {
            stream.acceptWaveform(samples, sampleRate)
            if (recognizer.isReady(stream)) recognizer.decode(stream)
            val text = recognizer.getResult(stream).text
            val endpoint = recognizer.isEndpoint(stream)
            return arrayOf(text, endpoint)
        }

        fun reset() {
            recognizer.reset(stream)
        }

        fun release() {
            runCatching { stream.release() }
            runCatching { recognizer.release() }
        }
    }

    class OfflineSession(
        private val recognizer: OfflineRecognizer,
    ) {
        fun recognize(samples: FloatArray, sampleRate: Int): String? {
            val s = recognizer.createStream()
            return try {
                s.acceptWaveform(samples, sampleRate)
                recognizer.decode(s)
                recognizer.getResult(s).text
            } finally {
                runCatching { s.release() }
            }
        }

        fun release() {
            runCatching { recognizer.release() }
        }
    }
}
