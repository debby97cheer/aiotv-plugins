package com.aiotv.kids

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 纯 Kotlin PCM 实时合成音频引擎（零 MP3 体积，100% 离线）：
 * - 轻快柔和八音盒/马林巴童趣循环 BGM（可一键开关，进入视频播放时自动暂停）；
 * - 4 种小游戏互动音效（点击泡泡音、答对叮咚和弦、答错温和低音、通关欢快琶音）。
 */
class KidsAudioEngine {

    private val bgmRunning = AtomicBoolean(false)
    private var bgmThread: Thread? = null
    private var bgmTrack: AudioTrack? = null
    private val sfxPool = Executors.newSingleThreadExecutor()

    @Volatile
    var bgmEnabled: Boolean = true
        private set

    @Volatile
    var sfxEnabled: Boolean = true

    companion object {
        private const val SAMPLE_RATE = 22050

        // C 大调八音盒音符频率 (Hz)
        private const val REST = 0.0
        private const val C5 = 523.25
        private const val D5 = 587.33
        private const val E5 = 659.25
        private const val F5 = 698.46
        private const val G5 = 783.99
        private const val A5 = 880.00
        private const val C6 = 1046.50

        // 轻快柔和童趣循环旋律（《小星星》+ 欢快五声音阶变奏，每拍 380ms）
        private val MELODY = listOf(
            C5 to 380, C5 to 380, G5 to 380, G5 to 380,
            A5 to 380, A5 to 380, G5 to 720,
            F5 to 380, F5 to 380, E5 to 380, E5 to 380,
            D5 to 380, D5 to 380, C5 to 720,
            G5 to 380, E5 to 380, G5 to 380, C6 to 520,
            A5 to 380, G5 to 380, E5 to 720,
            D5 to 380, E5 to 380, G5 to 380, E5 to 380,
            D5 to 380, C5 to 760, REST to 380,
        )
    }

    fun startBgm() {
        bgmEnabled = true
        if (bgmRunning.getAndSet(true)) return
        bgmThread = Thread {
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(4096)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                bgmTrack = track
                track.play()

                var idx = 0
                while (bgmRunning.get()) {
                    val (freq, ms) = MELODY[idx % MELODY.size]
                    val pcm = synthMusicBoxNote(freq, ms, volume = 0.16)
                    if (!bgmRunning.get()) break
                    track.write(pcm, 0, pcm.size)
                    idx++
                }
                runCatching { track.stop() }
                runCatching { track.release() }
            } catch (_: Throwable) {
            } finally {
                bgmTrack = null
                bgmRunning.set(false)
            }
        }.apply {
            name = "KidsBgmSynth"
            priority = Thread.MIN_PRIORITY + 1
            isDaemon = true
            start()
        }
    }

    fun pauseBgm() {
        bgmRunning.set(false)
        runCatching { bgmTrack?.pause() }
        runCatching { bgmTrack?.flush() }
    }

    fun toggleBgm(): Boolean {
        return if (bgmRunning.get()) {
            bgmEnabled = false
            pauseBgm()
            false
        } else {
            startBgm()
            true
        }
    }

    fun playClick() {
        if (!sfxEnabled) return
        playNotesAsync(listOf(880.0 to 55), volume = 0.24)
    }

    fun playCorrect() {
        if (!sfxEnabled) return
        playNotesAsync(listOf(523.25 to 90, 659.25 to 90, 783.99 to 160), volume = 0.30)
    }

    fun playWrong() {
        if (!sfxEnabled) return
        playNotesAsync(listOf(310.0 to 130, 260.0 to 180), volume = 0.26)
    }

    fun playWin() {
        if (!sfxEnabled) return
        playNotesAsync(listOf(523.25 to 100, 659.25 to 100, 783.99 to 100, 1046.50 to 260), volume = 0.32)
    }

    private fun playNotesAsync(notes: List<Pair<Double, Int>>, volume: Double) {
        if (sfxPool.isShutdown) return
        sfxPool.execute {
            runCatching {
                val chunks = notes.map { (f, ms) -> synthMusicBoxNote(f, ms, volume) }
                val totalLen = chunks.sumOf { it.size }
                val merged = ShortArray(totalLen)
                var pos = 0
                for (c in chunks) {
                    System.arraycopy(c, 0, merged, pos, c.size)
                    pos += c.size
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes((totalLen * 2).coerceAtLeast(2048))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(merged, 0, merged.size)
                track.play()
                val totalMs = notes.sumOf { it.second }.toLong() + 80L
                Thread.sleep(totalMs)
                track.stop()
                track.release()
            }
        }
    }

    /** 合成清脆柔和的八音盒音色（基波 + 轻微二次泛音 + 指数衰减包络）。 */
    private fun synthMusicBoxNote(freq: Double, durationMs: Int, volume: Double): ShortArray {
        val count = (SAMPLE_RATE * durationMs / 1000).coerceAtLeast(1)
        val out = ShortArray(count)
        if (freq <= 0.0) return out
        val attackSamples = (SAMPLE_RATE * 0.012).toInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val t = i.toDouble() / SAMPLE_RATE
            val attack = if (i < attackSamples) i.toDouble() / attackSamples else 1.0
            val decay = exp(-t * 5.2)
            val wave = 0.78 * sin(2.0 * PI * freq * t) + 0.22 * sin(2.0 * PI * (freq * 2.0) * t)
            val sample = (wave * attack * decay * volume * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = sample.toShort()
        }
        return out
    }

    fun release() {
        pauseBgm()
        sfxPool.shutdownNow()
    }
}
