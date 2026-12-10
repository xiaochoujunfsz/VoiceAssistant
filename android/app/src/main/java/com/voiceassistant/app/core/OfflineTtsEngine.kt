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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 安卓纯离线 AI 真人音色语音合成引擎（VITS + 流式分段边合边播）
 * - 长句按标点切分，首小句合成完立刻出声（~0.35s），同时后台并行合成后续片段
 * - 问答对与兜底话术（<=120字）自动 LRU 缓存，再次命中 0 延迟秒回
 * - 播报期间通知语音引擎静音麦克风，防止回声自听
 */
class OfflineTtsEngine(
    private val context: Context,
    private val onSpeakingChange: (Boolean) -> Unit,
    private val onAudioLevel: (Float) -> Unit = {}
) {
    private var tts: OfflineTts? = null
    private val queue = LinkedBlockingQueue<Pair<Long, String>>()
    private val running = AtomicBoolean(false)
    private val speakGen = AtomicLong(0L)

    // LRU 音频缓存（最多 64 条，支持问答对和兜底话术秒播）
    private val cache = object : LinkedHashMap<String, Pair<FloatArray, Int>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<FloatArray, Int>>?): Boolean {
            return size > 64
        }
    }

    @Volatile
    private var speakerId: Int = 1
    @Volatile
    private var speed: Float = 1.15f

    @Volatile
    private var currentTrack: AudioTrack? = null
    private var workerThread: Thread? = null

    fun updateVoiceParams(newSpeakerId: Int, newSpeed: Float) {
        val sid = newSpeakerId.coerceIn(0, 186)
        val spd = newSpeed.coerceIn(0.7f, 1.6f)
        if (sid != speakerId || spd != speed) {
            speakerId = sid
            speed = spd
            synchronized(cache) { cache.clear() }
        }
    }

    fun start(warmupPhrases: List<String> = listOf("我在")) {
        if (running.getAndSet(true)) return
        workerThread = Thread({
            initModel()
            for (phrase in warmupPhrases) {
                if (!running.get()) break
                if (phrase.isNotBlank()) {
                    synthesizeWhole(phrase.trim())
                }
            }
            loop()
        }, "OfflineTtsThread").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        speakGen.incrementAndGet()
        stopCurrentAudio()
        queue.clear()
        queue.offer(0L to "")
        tts?.release()
        tts = null
    }

    fun speak(text: String, interrupt: Boolean = true) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val gen = if (interrupt) {
            queue.clear()
            stopCurrentAudio()
            speakGen.incrementAndGet()
        } else {
            speakGen.get()
        }
        queue.offer(gen to clean)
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

    private fun getCached(key: String): Pair<FloatArray, Int>? = synchronized(cache) { cache[key] }

    private fun putCache(key: String, value: Pair<FloatArray, Int>) {
        if (key.length <= 120) {
            synchronized(cache) { cache[key] = value }
        }
    }

    private fun synthesizeSegment(seg: String): Pair<FloatArray, Int>? {
        val engine = tts ?: return null
        val clean = seg.trim()
        if (clean.isEmpty()) return null
        val cacheKey = "${speakerId}_${"%.2f".format(speed)}_$clean"
        getCached(cacheKey)?.let { return it }
        return try {
            val audio = engine.generate(text = clean, sid = speakerId, speed = speed)
            if (audio.samples.isEmpty()) return null
            val boosted = normalizeLoudness(audio.samples)
            val pair = boosted to audio.sampleRate
            putCache(cacheKey, pair)
            pair
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 响度增强与软限幅：解决 VITS 原生输出音量偏小、听起来有气无力的问题
     */
    private fun normalizeLoudness(samples: FloatArray): FloatArray {
        if (samples.isEmpty()) return samples
        var sumSq = 0.0
        var peak = 0f
        for (s in samples) {
            sumSq += s * s
            val a = abs(s)
            if (a > peak) peak = a
        }
        if (peak < 1e-4f) return samples
        val rms = sqrt(sumSq / samples.size).toFloat()
        val targetRms = 0.17f
        val gain = (targetRms / maxOf(rms, 0.01f)).coerceIn(1.0f, 4.0f)
        val out = FloatArray(samples.size)
        for (i in samples.indices) {
            val v = samples[i] * gain
            // 超过 0.85 时用 tanh 柔和压缩，声音饱满不破音
            out[i] = if (abs(v) > 0.85f) {
                (0.92 * tanh(v / 0.92)).toFloat()
            } else {
                v
            }
        }
        return out
    }

    private fun synthesizeWhole(text: String): Pair<FloatArray, Int>? {
        getCached(text)?.let { return it }
        return synthesizeSegment(text)
    }

    /**
     * 按中文/英文标点切分短句，合并过短片段，兼顾首字速度与语调自然
     */
    private fun splitSentences(text: String): List<String> {
        if (text.length <= 14) return listOf(text)
        val rawParts = Regex("[^，。！？；,;!?\n]+[，。！？；,;!?\n]?").findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (rawParts.size <= 1) return listOf(text)

        val merged = mutableListOf<String>()
        val buf = StringBuilder()
        for (part in rawParts) {
            if (buf.isNotEmpty() && buf.length + part.length > 18) {
                merged.add(buf.toString())
                buf.clear()
            }
            buf.append(part)
            if (buf.length >= 8) {
                merged.add(buf.toString())
                buf.clear()
            }
        }
        if (buf.isNotEmpty()) {
            if (merged.isNotEmpty() && buf.length <= 3) {
                merged[merged.lastIndex] = merged.last() + buf.toString()
            } else {
                merged.add(buf.toString())
            }
        }
        return if (merged.isEmpty()) listOf(text) else merged
    }

    private fun loop() {
        while (running.get()) {
            val (gen, text) = try {
                queue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get() || text.isEmpty() || gen != speakGen.get()) continue

            onSpeakingChange(true)
            try {
                val wholeKey = "${speakerId}_${"%.2f".format(speed)}_$text"
                // 1. 若整句已命中缓存，直接 0 延迟播报
                val cachedWhole = getCached(wholeKey)
                if (cachedWhole != null) {
                    playStreamChunks(listOf(cachedWhole), gen)
                } else {
                    val segments = splitSentences(text)
                    if (segments.size == 1) {
                        val res = synthesizeSegment(segments[0])
                        if (res != null && gen == speakGen.get()) {
                            playStreamChunks(listOf(res), gen)
                        }
                    } else {
                        // 2. 多段流式并行：后台线程逐段合成，当前线程边收边播
                        val chunkQueue = LinkedBlockingQueue<Pair<FloatArray, Int>>()
                        val sentinel = FloatArray(0) to 0
                        val allSamples = ArrayList<FloatArray>(segments.size)
                        var sampleRate = 0

                        val synthThread = Thread({
                            try {
                                for (seg in segments) {
                                    if (!running.get() || gen != speakGen.get()) break
                                    val res = synthesizeSegment(seg)
                                    if (res != null && running.get() && gen == speakGen.get()) {
                                        sampleRate = res.second
                                        allSamples.add(res.first)
                                        chunkQueue.offer(res)
                                    }
                                }
                            } finally {
                                chunkQueue.offer(sentinel)
                            }
                        }, "TtsSynthProducer")
                        synthThread.isDaemon = true
                        synthThread.start()

                        playFromChunkQueue(chunkQueue, sentinel, gen)
                        synthThread.join(1000)

                        // 播完后顺便合并缓存整句，下次 0ms 秒回
                        if (gen == speakGen.get() && sampleRate > 0 && allSamples.size == segments.size) {
                            val totalLen = allSamples.sumOf { it.size }
                            val combined = FloatArray(totalLen)
                            var offset = 0
                            for (arr in allSamples) {
                                System.arraycopy(arr, 0, combined, offset, arr.size)
                                offset += arr.size
                            }
                            putCache(wholeKey, combined to sampleRate)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                onAudioLevel(0f)
                try {
                    Thread.sleep(220)
                } catch (_: InterruptedException) {
                }
                onSpeakingChange(false)
            }
        }
    }

    private fun createStreamTrack(sampleRate: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        return AudioTrack.Builder()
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
            .setBufferSizeInBytes(maxOf(minBuf * 2, sampleRate))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun playStreamChunks(chunks: List<Pair<FloatArray, Int>>, gen: Long) {
        if (chunks.isEmpty()) return
        val sr = chunks[0].second
        val track = createStreamTrack(sr)
        currentTrack = track
        try {
            track.play()
            for ((samples, _) in chunks) {
                if (!running.get() || gen != speakGen.get()) break
                writeSamplesBlocking(track, samples, gen)
            }
            if (running.get() && gen == speakGen.get()) {
                // 等待缓冲区尾部播放完毕
                Thread.sleep(150)
            }
        } finally {
            releaseTrack(track)
        }
    }

    private fun playFromChunkQueue(
        chunkQueue: LinkedBlockingQueue<Pair<FloatArray, Int>>,
        sentinel: Pair<FloatArray, Int>,
        gen: Long
    ) {
        var track: AudioTrack? = null
        try {
            while (running.get() && gen == speakGen.get()) {
                val item = chunkQueue.take()
                if (item === sentinel || item.first.isEmpty()) break
                if (track == null) {
                    track = createStreamTrack(item.second)
                    currentTrack = track
                    track.play()
                }
                writeSamplesBlocking(track, item.first, gen)
            }
            if (track != null && running.get() && gen == speakGen.get()) {
                Thread.sleep(150)
            }
        } finally {
            if (track != null) releaseTrack(track)
        }
    }

    private fun writeSamplesBlocking(track: AudioTrack, samples: FloatArray, gen: Long) {
        // 每 1024 采样点（~46ms）写入并计算实时振幅，驱动数字人嘴型毫秒级同步开合
        val chunkSize = 1024
        var offset = 0
        while (offset < samples.size && running.get() && gen == speakGen.get()) {
            val count = minOf(chunkSize, samples.size - offset)
            var sumSq = 0.0
            for (i in offset until offset + count) {
                val s = samples[i]
                sumSq += s * s
            }
            val rms = sqrt(sumSq / maxOf(1, count)).toFloat()
            onAudioLevel((rms * 3.8f).coerceIn(0f, 1f))

            val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
        onAudioLevel(0f)
    }

    private fun releaseTrack(track: AudioTrack) {
        try {
            track.stop()
            track.release()
        } catch (_: Exception) {
        }
        if (currentTrack == track) currentTrack = null
    }
}
