package com.aiotvlauncher.grandmatv

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 面向不识字老人的 GrandmaTV 语音播报助手：
 * 1. 换台语音播报：将 `CCTV-10 科教`、`CCTV-1 综合` 等自然口语化读成「已换到中央十台，科教频道」；
 * 2. 准点报时：07:00–22:00 整点自动轻柔播报「现在是北京时间晚上八点整」，深夜静音不打扰休息；
 * 3. 网络卡顿/异常提醒：缓冲卡顿或断流时即时提示「当前频道网络有问题，建议按上下键换个台看看」（25 秒防刷屏）；
 * 4. 双引擎发声兜底：优先系统中文 TTS；若精简电视盒子/N1 无中文 TTS 引擎，自动切换免费中文语音合成 MP3
 *    并持久化缓存至 `cacheDir/grandma_tts/`，常用播报词一次合成后永久离线秒播。
 */
class GrandmaVoiceAnnouncer(context: Context) {

    private val appCtx: Context = context.applicationContext ?: context
    private val audioManager: AudioManager =
        appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "grandma-voice").apply { isDaemon = true }
    }
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var systemTtsReady: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var mediaPlayer: MediaPlayer? = null

    private var lastHourlyChimeKey: String = ""
    private var lastNetworkAlertMs: Long = 0L

    init {
        runCatching {
            tts = TextToSpeech(appCtx) { status ->
                if (released) return@TextToSpeech
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts ?: return@TextToSpeech
                    val res = engine.setLanguage(Locale.CHINA)
                    val ok = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                    if (ok) {
                        engine.setSpeechRate(0.90f)
                        engine.setPitch(1.0f)
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit
                            override fun onDone(utteranceId: String?) { abandonDuckFocus() }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) { abandonDuckFocus() }
                        })
                        systemTtsReady = true
                        Log.i(TAG, "系统中文 TTS 就绪")
                    } else {
                        systemTtsReady = false
                        Log.i(TAG, "系统缺少中文 TTS 语音包(code=$res)，将自动启用在线缓存语音兜底")
                    }
                } else {
                    systemTtsReady = false
                    Log.i(TAG, "系统 TTS 初始化失败(status=$status)，将自动启用在线缓存语音兜底")
                }
            }
        }.onFailure {
            systemTtsReady = false
            Log.w(TAG, "初始化系统 TTS 异常，切换兜底引擎：${it.message}")
        }
    }

    /** 换台语音播报（连续换台时自动打断上一句，只播最终停留的频道）。 */
    fun announceChannelSwitch(channelName: String) {
        if (released || !GrandmaPrefs.isVoiceEnabled(appCtx)) return
        val spoken = formatChannelForSpeech(channelName)
        if (spoken.isBlank()) return
        speak("已换到$spoken", interrupt = true)
    }

    /** 网络卡顿 / 异常语音提醒（内置 25 秒冷却防刷屏）。 */
    fun announceNetworkProblem(suggestSwitch: Boolean) {
        if (released || !GrandmaPrefs.isVoiceEnabled(appCtx)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastNetworkAlertMs < NETWORK_ALERT_COOLDOWN_MS) return
        lastNetworkAlertMs = now
        val msg = if (suggestSwitch) {
            "当前频道网络有问题，建议按上下键换个台看看"
        } else {
            "当前频道网络有点卡，正在为您重新连接"
        }
        speak(msg, interrupt = false)
    }

    /** 每秒由时钟滴答调用：07:00–22:00 整点自动轻柔报时，深夜自动静音。 */
    fun checkHourlyChime() {
        if (released || !GrandmaPrefs.isVoiceEnabled(appCtx) || !GrandmaPrefs.isHourlyChimeEnabled(appCtx)) return
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)
        if (minute != 0 || second > 3) return
        // 仅在 07:00 ~ 22:00 报时，深夜不打扰老人休息
        if (hour !in 7..22) return
        val key = "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}-$hour"
        if (key == lastHourlyChimeKey) return
        lastHourlyChimeKey = key
        val text = formatHourlyChime(hour)
        speak(text, interrupt = false)
    }

    /** 立即播报一条提示语（用于开关切换反馈等）。 */
    fun speak(text: String, interrupt: Boolean = true) {
        if (released || text.isBlank()) return
        worker.execute {
            if (released) return@execute
            if (systemTtsReady && tts != null) {
                speakViaSystemTts(text, interrupt)
            } else {
                speakViaOnlineCache(text, interrupt)
            }
        }
    }

    private fun speakViaSystemTts(text: String, interrupt: Boolean) {
        val engine = tts ?: return
        requestDuckFocus()
        val mode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val uid = "gtv_${System.currentTimeMillis()}"
        val res = runCatching { engine.speak(text, mode, params, uid) }.getOrDefault(TextToSpeech.ERROR)
        if (res != TextToSpeech.SUCCESS) {
            speakViaOnlineCache(text, interrupt)
        }
    }

    private fun speakViaOnlineCache(text: String, interrupt: Boolean) {
        val file = ensureCachedAudio(text) ?: return
        if (released) return
        try {
            if (interrupt) stopMediaPlayer()
            requestDuckFocus()
            val mp = MediaPlayer().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                } else {
                    @Suppress("DEPRECATION")
                    setAudioStreamType(AudioManager.STREAM_MUSIC)
                }
                setDataSource(file.absolutePath)
                setOnCompletionListener { p ->
                    runCatching { p.release() }
                    if (mediaPlayer === p) mediaPlayer = null
                    abandonDuckFocus()
                }
                setOnErrorListener { p, _, _ ->
                    runCatching { p.release() }
                    if (mediaPlayer === p) mediaPlayer = null
                    abandonDuckFocus()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
        } catch (t: Throwable) {
            Log.w(TAG, "播报音频失败：${t.message}")
            abandonDuckFocus()
        }
    }

    private fun ensureCachedAudio(text: String): File? {
        val dir = File(appCtx.cacheDir, "grandma_tts").apply { mkdirs() }
        val hash = md5(text)
        val out = File(dir, "$hash.mp3")
        if (out.isFile && out.length() > 800L) return out

        val encoded = URLEncoder.encode(text, "UTF-8")
        val urls = listOf(
            "https://dict.youdao.com/dictvoice?le=zh&audio=$encoded",
            "https://fanyi.baidu.com/gettts?lan=zh&text=$encoded&spd=4&source=web",
        )
        for (u in urls) {
            val bytes = runCatching {
                val req = Request.Builder()
                    .url(u)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0.0.0")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val data = resp.body?.bytes() ?: return@use null
                    if (data.size < 800) return@use null
                    data
                }
            }.getOrNull()
            if (bytes != null) {
                runCatching { out.writeBytes(bytes) }
                if (out.isFile && out.length() > 800L) return out
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun requestDuckFocus() {
        runCatching {
            audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonDuckFocus() {
        runCatching { audioManager.abandonAudioFocus(null) }
    }

    private fun stopMediaPlayer() {
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
    }

    fun release() {
        released = true
        stopMediaPlayer()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        abandonDuckFocus()
        runCatching { worker.shutdownNow() }
    }

    companion object {
        private const val TAG = "GrandmaVoice"
        private const val NETWORK_ALERT_COOLDOWN_MS = 25_000L

        /** 将 `CCTV-10 科教` 等规范频道名转换为自然顺耳的老人中文口语。 */
        internal fun formatChannelForSpeech(rawName: String): String {
            val clean = rawName.trim()
                .replace("高清", "")
                .replace("超清", "")
                .replace("HD", "", ignoreCase = true)
                .replace("4K", "四K", ignoreCase = true)
                .trim()
            val cctvRegex = Regex("""(?i)^CCTV[\s\-_]*(\d+)(\+)?(?:\s*(.*))?$""")
            val m = cctvRegex.matchEntire(clean)
            if (m != null) {
                val num = m.groupValues[1].toIntOrNull() ?: 0
                val plus = m.groupValues[2].isNotEmpty()
                val suffix = m.groupValues[3].trim()
                val numCn = toChineseNum(num)
                val base = if (plus) "中央${numCn}加" else "中央${numCn}台"
                return if (suffix.isNotBlank()) "$base，$suffix" else base
            }
            return clean
        }

        internal fun formatHourlyChime(hour24: Int): String {
            val (period, h12) = when {
                hour24 in 6..11 -> "上午" to hour24
                hour24 == 12 -> "中午" to 12
                hour24 in 13..17 -> "下午" to (hour24 - 12)
                else -> "晚上" to (hour24 - 12)
            }
            val cnHour = if (h12 == 2) "两" else toChineseNum(h12)
            return "现在是北京时间$period${cnHour}点整"
        }

        private fun toChineseNum(n: Int): String = when (n) {
            1 -> "一"
            2 -> "二"
            3 -> "三"
            4 -> "四"
            5 -> "五"
            6 -> "六"
            7 -> "七"
            8 -> "八"
            9 -> "九"
            10 -> "十"
            11 -> "十一"
            12 -> "十二"
            13 -> "十三"
            14 -> "十四"
            15 -> "十五"
            16 -> "十六"
            17 -> "十七"
            else -> n.toString()
        }

        private fun md5(s: String): String =
            MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
