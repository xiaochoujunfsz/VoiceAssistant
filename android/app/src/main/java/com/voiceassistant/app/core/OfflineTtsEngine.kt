package com.voiceassistant.app.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 安卓纯离线 AI 真人音色语音合成引擎（VITS + AudioTrack）
 * - 支持短语缓存（“我在”零延迟秒回）
 * - 播报期间通过回调通知语音引擎静音麦克风，防止回声自听
 */
class OfflineTtsEngine(
    private val context: Context,
    private val onSpeakingChange: (Boolean) -> Unit
) {
    private var tts: OfflineTts? = null
    private val queue = LinkedBlockingQueue<String>()
    private val running = AtomicBoolean(false)
    private val cache = LinkedHashMap<String, Pair<FloatArray, Int>>()
    @Volatile
    private var currentTrack: AudioTrack? = null
    private var workerThread: Thread? = null

    fun start(warmupPhrase: String = "我在") {
        if (running.getAndSet(true)) return
        workerThread = Thread({
            initModel()
            if (warmupPhrase.isNotBlank()) {
                synthesize(warmupPhrase)
            }
            loop()
        }, "OfflineTtsThread").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        stopCurrentAudio()
        queue.clear()
        queue.offer("")
        tts?.release()
        tts = null
    }

    fun speak(text: String, interrupt: Boolean = true) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (interrupt) {
            queue.clear()
            stopCurrentAudio()
        }
        queue.offer(clean)
    }

    private fun stopCurrentAudio() {
        try {
            currentTrack?.pause()
            currentTrack?.flush()
            currentTrack?.stop()
        } catch (_: Exception) {
        }
    }

    private fun initModel() {
        try {
            val modelDir = "models/tts"
            val assetFiles = context.assets.list(modelDir)?.toSet() ?: emptySet()
            val onnxName = assetFiles.firstOrNull { it.endsWith(".onnx") } ?: return
            val fsts = listOf("phone.fst", "date.fst", "number.fst", "new_heteronym.fst")
                .filter { it in assetFiles }
                .joinToString(",") { "$modelDir/$it" }

            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = "$modelDir/$onnxName",
                        lexicon = "$modelDir/lexicon.txt",
                        tokens = "$modelDir/tokens.txt"
                    ),
                    numThreads = 4,
                    debug = false,
                    provider = "cpu"
                ),
                ruleFsts = fsts,
                maxNumSentences = 1
            )
            tts = OfflineTts(assetManager = context.assets, config = config)
        } catch (_: Exception) {
            tts = null
        }
    }

    private fun synthesize(text: String): Pair<FloatArray, Int>? {
        val engine = tts ?: return null
        val clean = text.trim()
        if (clean.isEmpty()) return null
        synchronized(cache) {
            cache[clean]?.let { return it }
        }
        return try {
            val audio = engine.generate(text = clean, sid = 0, speed = 1.15f)
            if (audio.samples.isEmpty()) return null
            val pair = audio.samples to audio.sampleRate
            if (clean.length <= 12) {
                synchronized(cache) {
                    if (cache.size < 24) cache[clean] = pair
                }
            }
            pair
        } catch (_: Exception) {
            null
        }
    }

    private fun loop() {
        while (running.get()) {
            val text = try {
                queue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get() || text.isEmpty()) continue

            onSpeakingChange(true)
            try {
                val res = synthesize(text)
                if (res != null) {
                    playFloatPcm(res.first, res.second)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                }
                onSpeakingChange(false)
            }
        }
    }

    private fun playFloatPcm(samples: FloatArray, sampleRate: Int) {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        val bufBytes = maxOf(minBuf, samples.size * 4)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        currentTrack = track
        try {
            track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
            track.play()
            val durationMs = (samples.size * 1000L) / maxOf(1, sampleRate)
            var waited = 0L
            while (waited < durationMs + 120L && running.get() && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                Thread.sleep(40)
                waited += 40
            }
        } finally {
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {
            }
            if (currentTrack == track) currentTrack = null
        }
    }
}
