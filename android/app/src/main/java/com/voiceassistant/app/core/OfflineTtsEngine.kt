package com.voiceassistant.app.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import java.util.Locale
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

/** 离线语音合成、缓存和播放。 */
class OfflineTtsEngine(
    private val context: Context,
    private val onSpeakingChange: (Boolean) -> Unit,
    private val onAudioLevel: (Float) -> Unit = {},
    private val onPrewarmProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    private val refRingBuffer: TtsRefRingBuffer? = null,
    private val outputSelection: () -> String = { "" }
) {
    private var tts: OfflineTts? = null
    private val queue = LinkedBlockingQueue<Pair<Long, String>>()
    private val running = AtomicBoolean(false)
    private val speakGen = AtomicLong(0L)

    private val cache = LinkedHashMap<String, Pair<FloatArray, Int>>(128, 0.75f, true)
    private var cachedBytes = 0L
    private val modelLock = Any()
    @Volatile var currentOutput: String = "未播放"
        private set

    private val cacheDir: File by lazy {
        File(context.filesDir, "tts_cache").apply { mkdirs() }
    }

    // 后台低优先级预热队列
    private val prewarmLock = Any()
    private val prewarmQueue = ArrayDeque<String>()
    private var prewarmGen: Long = 0L
    private var prewarmTotal: Int = 0
    private var prewarmDone: Int = 0

    @Volatile
    private var speakerId: Int = 1
    @Volatile
    private var speed: Float = 1.15f

    @Volatile
    private var currentTrack: AudioTrack? = null
    @Volatile
    var currentText: String = ""
        private set
    private var workerThread: Thread? = null

    fun updateVoiceParams(newSpeakerId: Int, newSpeed: Float) {
        val sid = newSpeakerId.coerceIn(0, 186)
        val spd = newSpeed.coerceIn(0.7f, 1.6f)
        if (sid != speakerId || abs(spd - speed) > 1e-3f) {
            speakerId = sid
            speed = spd
            synchronized(cache) {
                cache.clear()
                cachedBytes = 0L
            }
        }
    }

    fun start(warmupPhrases: List<String> = listOf("我在")) {
        if (running.getAndSet(true)) return
        workerThread = Thread({
            try {
                initModel()
                prewarmTexts(warmupPhrases, reset = false)
                loop()
            } finally {
                synchronized(modelLock) {
                    tts?.release()
                    tts = null
                }
            }
        }, "OfflineTtsThread").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        speakGen.incrementAndGet()
        synchronized(prewarmLock) {
            prewarmGen++
            prewarmQueue.clear()
        }
        stopCurrentAudio()
        refRingBuffer?.clear()
        queue.clear()
        queue.offer(0L to "")
        workerThread?.interrupt()
    }

    fun prewarmTexts(texts: List<String>, reset: Boolean = false) {
        val cleaned = LinkedHashSet<String>()
        for (t in texts) {
            val s = t.trim()
            if (s.isNotEmpty()) cleaned.add(s)
        }
        if (cleaned.isEmpty()) return
        synchronized(prewarmLock) {
            if (reset) {
                prewarmGen++
                prewarmQueue.clear()
                prewarmTotal = cleaned.size
                prewarmDone = 0
                for (s in cleaned) prewarmQueue.addLast(s)
            } else {
                val existing = prewarmQueue.toHashSet()
                val added = cleaned.filter { it !in existing }
                if (added.isEmpty()) return
                if (prewarmQueue.isEmpty()) {
                    prewarmTotal = added.size
                    prewarmDone = 0
                } else {
                    prewarmTotal += added.size
                }
                for (s in added) prewarmQueue.addLast(s)
            }
        }
    }

    fun speak(text: String, interrupt: Boolean = true) {
        val clean = text.trim()
        if (clean.isEmpty() || !running.get()) return
        val gen = if (interrupt) {
            queue.clear()
            stopCurrentAudio()
            refRingBuffer?.clear()
            speakGen.incrementAndGet()
        } else {
            speakGen.get()
        }
        queue.offer(gen to clean)
    }

    fun stopSpeaking() {
        queue.clear()
        speakGen.incrementAndGet()
        stopCurrentAudio()
        refRingBuffer?.clear()
        onAudioLevel(0f)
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

    private fun cacheKey(text: String, sid: Int = speakerId, rate: Float = speed): String =
        "${sid}_${String.format(Locale.ROOT, "%.2f", rate)}_$text"

    private fun diskFile(key: String): File {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(key.toByteArray(Charsets.UTF_8))
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return File(cacheDir, "$hex.wav")
    }

    private fun getRamCached(key: String): Pair<FloatArray, Int>? = synchronized(cache) { cache[key] }

    private fun putRamCache(key: String, value: Pair<FloatArray, Int>) {
        synchronized(cache) {
            val limit = 48L * 1024 * 1024
            val bytes = value.first.size * 4L
            if (bytes > limit) return
            cachedBytes -= (cache.put(key, value)?.first?.size ?: 0) * 4L
            cachedBytes += bytes
            while (cache.size > 128 || cachedBytes > limit) {
                val oldest = cache.entries.iterator()
                cachedBytes -= oldest.next().value.first.size * 4L
                oldest.remove()
            }
        }
    }

    private fun loadDiskCache(key: String): Pair<FloatArray, Int>? {
        val f = diskFile(key)
        if (f.length() !in 46L..(48L * 1024 * 1024 + 44L)) return null
        return try {
            val raw = FileInputStream(f).use { it.readBytes() }
            if (raw.size <= 44) return null
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val sr = bb.getInt(24)
            val dataLen = raw.size - 44
            val sampleCount = dataLen / 2
            if (sampleCount <= 0 || sr <= 0) return null
            val samples = FloatArray(sampleCount)
            var idx = 44
            for (i in 0 until sampleCount) {
                val lo = raw[idx].toInt() and 0xFF
                val hi = raw[idx + 1].toInt()
                val s = (hi shl 8) or lo
                samples[i] = s.toShort() / 32768.0f
                idx += 2
            }
            val pair = samples to sr
            putRamCache(key, pair)
            pair
        } catch (_: Exception) {
            try {
                f.delete()
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun saveDiskCache(key: String, samples: FloatArray, sampleRate: Int) {
        if (samples.isEmpty() || samples.size * 2L > 48L * 1024 * 1024) return
        try {
            val f = diskFile(key)
            val tmp = File(cacheDir, "${f.name}.tmp")
            val dataBytes = samples.size * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataBytes)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(1) // mono
                putInt(sampleRate)
                putInt(sampleRate * 2)
                putShort(2)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes)
            }.array()

            val pcm = ByteArray(dataBytes)
            var idx = 0
            for (s in samples) {
                val v = (s * 32767f).toInt().coerceIn(-32768, 32767)
                pcm[idx++] = (v and 0xFF).toByte()
                pcm[idx++] = ((v shr 8) and 0xFF).toByte()
            }
            FileOutputStream(tmp).use { out ->
                out.write(header)
                out.write(pcm)
            }
            if (f.exists()) f.delete()
            tmp.renameTo(f)
            pruneDiskCacheIfNeeded()
        } catch (_: Exception) {
        }
    }

    private fun pruneDiskCacheIfNeeded() {
        try {
            val wavs = cacheDir.listFiles { file -> file.extension == "wav" } ?: return
            var remaining = wavs.size
            var bytes = wavs.sumOf { it.length() }
            if (remaining <= 250 && bytes <= 128L * 1024 * 1024) return
            for (file in wavs.sortedBy { it.lastModified() }) {
                if (remaining <= 250 && bytes <= 128L * 1024 * 1024) break
                val size = file.length()
                if (file.delete()) {
                    remaining--
                    bytes -= size
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun getCached(key: String): Pair<FloatArray, Int>? {
        return getRamCached(key) ?: loadDiskCache(key)
    }

    private fun synthesizeSegment(seg: String, saveDisk: Boolean = false): Pair<FloatArray, Int>? {
        if (!running.get()) return null
        val clean = seg.trim()
        if (clean.isEmpty()) return null
        val sid = speakerId
        val rate = speed
        val key = cacheKey(clean, sid, rate)
        getCached(key)?.let { return it }
        return try {
            val audio = synchronized(modelLock) {
                if (!running.get()) return null
                val engine = tts ?: return null
                engine.generate(text = clean, sid = sid, speed = rate)
            }
            if (audio.samples.isEmpty()) return null
            val boosted = normalizeLoudness(audio.samples)
            val pair = boosted to audio.sampleRate
            putRamCache(key, pair)
            if (saveDisk) {
                saveDiskCache(key, boosted, audio.sampleRate)
            }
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
            out[i] = if (abs(v) > 0.85f) {
                (0.92 * tanh(v / 0.92)).toFloat()
            } else {
                v
            }
        }
        return out
    }

    /**
     * 智能切分短句：首段控制在 8~12 字实现极速首字出声，后续段 14~18 字自然流畅
     */
    private fun splitSentences(text: String): List<String> {
        val clean = text.trim()
        if (clean.length <= 10) return listOf(clean)
        val rawParts = Regex("[^，、。！？；,;!?\n]+[，、。！？；,;!?\n]?").findAll(clean)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .ifEmpty { listOf(clean) }

        val pieces = mutableListOf<String>()
        for (part in rawParts) {
            if (part.length <= 16) {
                pieces.add(part)
            } else {
                val step = if (pieces.isEmpty()) 11 else 15
                var pos = 0
                while (pos < part.length) {
                    val rem = part.length - pos
                    if (rem <= step + 3) {
                        pieces.add(part.substring(pos))
                        break
                    }
                    pieces.add(part.substring(pos, pos + step))
                    pos += step
                }
            }
        }

        val merged = mutableListOf<String>()
        val buf = StringBuilder()
        for (part in pieces) {
            val isFirst = merged.isEmpty()
            val maxLen = if (isFirst) 12 else 18
            val minFlush = if (isFirst) 6 else 10
            if (buf.isNotEmpty() && buf.length + part.length > maxLen) {
                merged.add(buf.toString())
                buf.clear()
            }
            buf.append(part)
            if (buf.length >= minFlush) {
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
        return if (merged.isEmpty()) listOf(clean) else merged
    }

    private fun prewarmOneItem(): Boolean {
        if (tts == null || !running.get() || queue.isNotEmpty()) return false
        val text: String
        val pGen: Long
        synchronized(prewarmLock) {
            if (prewarmQueue.isEmpty()) return false
            text = prewarmQueue.removeFirst()
            pGen = prewarmGen
        }

        val wholeKey = cacheKey(text)
        if (getRamCached(wholeKey) != null || diskFile(wholeKey).exists()) {
            val progress = synchronized(prewarmLock) {
                if (pGen == prewarmGen) {
                    prewarmDone++
                    prewarmDone to prewarmTotal
                } else null
            }
            progress?.let { onPrewarmProgress(it.first, it.second) }
            return true
        }

        val segments = splitSentences(text)
        val chunks = ArrayList<FloatArray>(segments.size)
        var sr = 0
        var interrupted = false
        var failed = false
        for (seg in segments) {
            val genChanged = synchronized(prewarmLock) { pGen != prewarmGen }
            if (!running.get() || queue.isNotEmpty() || genChanged) {
                interrupted = true
                break
            }
            val res = synthesizeSegment(seg, saveDisk = false)
            if (res == null) {
                val stoppedOrChanged = !running.get() || queue.isNotEmpty() ||
                    synchronized(prewarmLock) { pGen != prewarmGen }
                if (stoppedOrChanged) interrupted = true else failed = true
                break
            }
            chunks.add(res.first)
            sr = res.second
        }

        if (interrupted) {
            synchronized(prewarmLock) {
                if (pGen == prewarmGen && running.get()) {
                    prewarmQueue.addFirst(text)
                }
            }
            return false
        }

        if (!failed && chunks.isNotEmpty() && sr > 0) {
            val combined = if (chunks.size == 1) {
                chunks[0]
            } else {
                val totalLen = chunks.sumOf { it.size }
                val out = FloatArray(totalLen)
                var pos = 0
                for (arr in chunks) {
                    System.arraycopy(arr, 0, out, pos, arr.size)
                    pos += arr.size
                }
                out
            }
            putRamCache(wholeKey, combined to sr)
            saveDiskCache(wholeKey, combined, sr)
        }

        val progress = synchronized(prewarmLock) {
            if (pGen == prewarmGen) {
                prewarmDone++
                prewarmDone to prewarmTotal
            } else null
        }
        progress?.let { onPrewarmProgress(it.first, it.second) }
        return true
    }

    private fun loop() {
        while (running.get()) {
            val item = try {
                queue.poll(50L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            if (item == null) {
                prewarmOneItem()
                continue
            }
            val (gen, text) = item
            if (!running.get() || text.isEmpty() || gen != speakGen.get()) continue

            currentText = text
            var notifiedSpeaking = false
            fun ensureSpeakingNotified() {
                if (!notifiedSpeaking) {
                    notifiedSpeaking = true
                    onSpeakingChange(true)
                }
            }

            try {
                val wholeKey = cacheKey(text)
                // 1. 命中内存/磁盘整句缓存 -> 直接播报
                val cachedWhole = getCached(wholeKey)
                if (cachedWhole != null) {
                    ensureSpeakingNotified()
                    playStreamChunks(listOf(cachedWhole), gen)
                } else {
                    val segments = splitSentences(text)
                    if (segments.size == 1) {
                        val res = synthesizeSegment(segments[0], saveDisk = true)
                        if (res != null && running.get() && gen == speakGen.get()) {
                            ensureSpeakingNotified()
                            playStreamChunks(listOf(res), gen)
                        }
                    } else {
                        val chunkQueue = LinkedBlockingQueue<Pair<FloatArray, Int>>()
                        val sentinel = FloatArray(0) to 0
                        val allSamples = ArrayList<FloatArray>(segments.size)
                        var sampleRate = 0

                        val synthThread = Thread({
                            try {
                                for (seg in segments) {
                                    if (!running.get() || gen != speakGen.get()) break
                                    val res = synthesizeSegment(seg, saveDisk = false)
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

                        playFromChunkQueue(chunkQueue, sentinel, gen, onFirstChunk = { ensureSpeakingNotified() })
                        if (gen == speakGen.get()) {
                            synthThread.join(500)
                            if (sampleRate > 0 && allSamples.size == segments.size) {
                                val totalLen = allSamples.sumOf { it.size }
                                val combined = FloatArray(totalLen)
                                var offset = 0
                                for (arr in allSamples) {
                                    System.arraycopy(arr, 0, combined, offset, arr.size)
                                    offset += arr.size
                                }
                                putRamCache(wholeKey, combined to sampleRate)
                                saveDiskCache(wholeKey, combined, sampleRate)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                onAudioLevel(0f)
                if (notifiedSpeaking && running.get() && gen == speakGen.get()) {
                    try {
                        Thread.sleep(50)
                    } catch (_: InterruptedException) {
                    }
                }
                currentText = ""
                if (notifiedSpeaking) {
                    onSpeakingChange(false)
                }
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
            .setBufferSizeInBytes(maxOf(minBuf, sampleRate * 4 / 10))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { track ->
                val selected = AudioDevices.find(context, false, outputSelection())
                if (!track.setPreferredDevice(selected)) track.setPreferredDevice(null)
            }
    }

    private fun playStreamChunks(chunks: List<Pair<FloatArray, Int>>, gen: Long) {
        if (chunks.isEmpty()) return
        val sr = chunks[0].second
        val track = createStreamTrack(sr)
        currentTrack = track
        try {
            track.play()
            var framesWritten = 0L
            val reference = PlaybackReference(sr)
            for ((samples, _) in chunks) {
                if (!running.get() || gen != speakGen.get()) break
                framesWritten += writeSamplesBlocking(track, samples, gen, reference)
            }
            drainTrack(track, framesWritten, gen)
        } finally {
            releaseTrack(track)
        }
    }

    private fun playFromChunkQueue(
        chunkQueue: LinkedBlockingQueue<Pair<FloatArray, Int>>,
        sentinel: Pair<FloatArray, Int>,
        gen: Long,
        onFirstChunk: () -> Unit
    ) {
        var track: AudioTrack? = null
        var reference: PlaybackReference? = null
        var framesWritten = 0L
        try {
            while (running.get() && gen == speakGen.get()) {
                val item = chunkQueue.poll(30L, TimeUnit.MILLISECONDS) ?: continue
                if (item === sentinel || item.first.isEmpty()) break
                if (track == null) {
                    onFirstChunk()
                    track = createStreamTrack(item.second)
                    reference = PlaybackReference(item.second)
                    currentTrack = track
                    track.play()
                }
                framesWritten += writeSamplesBlocking(track, item.first, gen, checkNotNull(reference))
            }
            track?.let { drainTrack(it, framesWritten, gen) }
        } finally {
            track?.let { releaseTrack(it) }
        }
    }

    private fun drainTrack(track: AudioTrack, framesWritten: Long, gen: Long) {
        val deadline = SystemClock.elapsedRealtime() + 1500
        while (running.get() && gen == speakGen.get() &&
            Integer.toUnsignedLong(track.playbackHeadPosition) < framesWritten &&
            SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(10)
        }
    }

    // 用写入成功的采样帧生成 16kHz 参考，跨块保留采样位置。
    private inner class PlaybackReference(sampleRate: Int) {
        private val step = sampleRate / 16000.0
        private val scratch = FloatArray(516)
        private var sourcePosition = 0.0

        fun write(samples: FloatArray, offset: Int, count: Int) {
            val buffer = refRingBuffer ?: return
            var produced = 0
            while (sourcePosition < count) {
                scratch[produced++] = samples[offset + sourcePosition.toInt()]
                if (produced == scratch.size) {
                    buffer.write(scratch, 0, produced)
                    produced = 0
                }
                sourcePosition += step
            }
            sourcePosition -= count
            if (produced > 0) buffer.write(scratch, 0, produced)
        }
    }

    private fun writeSamplesBlocking(
        track: AudioTrack, samples: FloatArray, gen: Long, reference: PlaybackReference
    ): Int {
        // 512 点（32ms @ 16kHz）一小块写入：兼顾低延迟打断、精确嘴型同步与 AEC 参考信号同步
        val chunkSize = 512
        var offset = 0
        var chunkIndex = 0
        while (offset < samples.size && running.get() && gen == speakGen.get()) {
            val count = minOf(chunkSize, samples.size - offset)
            var sumSq = 0.0
            for (i in offset until offset + count) {
                val v = samples[i]
                sumSq += v * v
            }
            val rms = sqrt(sumSq / count).toFloat()
            onAudioLevel((rms * 3.8f).coerceIn(0f, 1f))
            val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            if (gen != speakGen.get()) break
            if (chunkIndex++ % 30 == 0) {
                currentOutput = AudioDevices.label(track.routedDevice)
            }
            reference.write(samples, offset, written)
            offset += written
        }
        return offset
    }

    private fun releaseTrack(track: AudioTrack) {
        if (currentTrack === track) {
            currentTrack = null
        }
        try {
            track.stop()
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }
}
