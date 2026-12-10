package com.voiceassistant.app.core

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.voiceassistant.app.model.AppConfig
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * 安卓端纯离线语音引擎：
 * AudioRecord -> KWS 唤醒词监听 -> Silero VAD 语音断句 -> SenseVoice 离线语音识别
 */
class OfflineVoiceEngine(
    private val context: Context,
    private val configProvider: () -> AppConfig,
    private val onStatusChange: (state: String, message: String) -> Unit,
    private val onWake: (wakeWord: String) -> Unit,
    private val onTextRecognized: (text: String) -> Unit
) {
    private val sampleRate = 16000
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val manualWakeRequested = AtomicBoolean(false)
    private val reloadKwsRequested = AtomicBoolean(false)

    private var kws: KeywordSpotter? = null
    private var kwsStream: OnlineStream? = null
    private var kwsTokens: Set<String> = emptySet()
    private var vad: Vad? = null
    private var asr: OfflineRecognizer? = null
    private var audioRecord: AudioRecord? = null
    private var workerThread: Thread? = null

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
    }

    fun triggerManualWake() {
        manualWakeRequested.set(true)
    }

    fun reloadKeywords() {
        reloadKwsRequested.set(true)
    }

    fun start() {
        if (running.getAndSet(true)) return
        workerThread = Thread({ runLoop() }, "OfflineVoiceThread").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        kwsStream?.release()
        kws?.release()
        vad?.release()
        asr?.release()
        kwsStream = null
        kws = null
        vad = null
        asr = null
    }

    @SuppressLint("MissingPermission")
    private fun runLoop() {
        try {
            onStatusChange("loading", "正在加载离线唤醒词与语音识别模型...")
            initModels()
            createKwsStream()

            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf * 2, 4096)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                onStatusChange("error", "麦克风初始化失败，请检查录音权限")
                return
            }
            audioRecord = recorder
            recorder.startRecording()

            val wakeStr = configProvider().wakeWords.joinToString(" / ")
            onStatusChange("idle", "待机监听中，请喊「$wakeStr」")

            val shortBuf = ShortArray(512)
            var state = "idle"
            val cmdAudio = ArrayList<Float>(sampleRate * 6)
            var listenStartMs = 0L
            var speechStarted = false
            var lastSpeechMs = 0L
            var pendingWakeWord: String? = null
            var wakeReplyTriggered = false

            while (running.get()) {
                if (reloadKwsRequested.getAndSet(false)) {
                    createKwsStream()
                    if (state == "idle") {
                        val ws = configProvider().wakeWords.joinToString(" / ")
                        onStatusChange("idle", "待机监听中，请喊「$ws」")
                    }
                }

                val read = recorder.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) continue

                if (muted.get()) {
                    // AI 播报期间丢弃回声音频；若正在等待用户说指令则同步刷新计时
                    if (state == "listening" && !speechStarted) {
                        val nowMuted = System.currentTimeMillis()
                        listenStartMs = nowMuted
                        lastSpeechMs = nowMuted
                    }
                    continue
                }

                val samples = FloatArray(read) { i -> shortBuf[i] / 32768.0f }

                if (state == "idle") {
                    var wokeWord: String? = null
                    if (manualWakeRequested.getAndSet(false)) {
                        wokeWord = "手动唤醒"
                    } else {
                        val spotter = kws
                        val stream = kwsStream
                        if (spotter != null && stream != null) {
                            stream.acceptWaveform(samples, sampleRate)
                            while (spotter.isReady(stream)) {
                                spotter.decode(stream)
                            }
                            val res = spotter.getResult(stream)
                            if (res.keyword.isNotBlank()) {
                                wokeWord = res.keyword.trim()
                                spotter.reset(stream)
                            }
                        }
                    }

                    if (wokeWord != null) {
                        state = "listening"
                        cmdAudio.clear()
                        vad?.reset()
                        speechStarted = false
                        listenStartMs = System.currentTimeMillis()
                        lastSpeechMs = listenStartMs
                        if (wokeWord == "手动唤醒") {
                            wakeReplyTriggered = true
                            pendingWakeWord = null
                            onWake(wokeWord)
                        } else {
                            // One-shot 一句连说：先静默监听 550ms，若用户紧接着说命令则直接执行，不抢着喊“我在”
                            wakeReplyTriggered = false
                            pendingWakeWord = wokeWord
                        }
                        onStatusChange("listening", "已唤醒，请直接说出指令...")
                    }
                } else if (state == "listening") {
                    val cfg = configProvider()
                    val now = System.currentTimeMillis()
                    for (s in samples) cmdAudio.add(s)

                    // 结合 Silero VAD 与能量判断说话起止
                    val vadEngine = vad
                    val isSpeech = if (vadEngine != null && samples.size == 512) {
                        vadEngine.acceptWaveform(samples)
                        vadEngine.isSpeechDetected()
                    } else {
                        var sum = 0.0
                        for (s in samples) sum += s * s
                        sqrt(sum / samples.size) > 0.015
                    }

                    if (isSpeech) {
                        speechStarted = true
                        lastSpeechMs = now
                        // 用户已紧接着开口说命令，跳过“我在”直接接收命令
                        wakeReplyTriggered = true
                        pendingWakeWord = null
                    } else if (!speechStarted && !wakeReplyTriggered && (now - listenStartMs) >= 550L) {
                        // 单独喊完唤醒词停顿了 0.55 秒，再回应“我在”并继续等待指令
                        wakeReplyTriggered = true
                        val w = pendingWakeWord ?: ""
                        pendingWakeWord = null
                        onWake(w)
                        listenStartMs = now
                        lastSpeechMs = now
                    }

                    val elapsedSec = (now - listenStartMs) / 1000f
                    val silenceSec = (now - lastSpeechMs) / 1000f

                    val shouldFinish = (speechStarted && silenceSec >= cfg.silenceDurationSec) ||
                        (!speechStarted && elapsedSec >= cfg.listenTimeoutSec) ||
                        (elapsedSec >= cfg.maxCommandSec)

                    if (shouldFinish) {
                        if (speechStarted && cmdAudio.size > sampleRate / 4) {
                            onStatusChange("recognizing", "正在识别...")
                            val audioArr = FloatArray(cmdAudio.size) { idx -> cmdAudio[idx] }
                            val recognized = recognizeOffline(audioArr)
                            if (recognized.isNotBlank()) {
                                onTextRecognized(recognized)
                            }
                        }
                        cmdAudio.clear()
                        vad?.reset()
                        kwsStream?.let { kws?.reset(it) }
                        state = "idle"
                        val ws = configProvider().wakeWords.joinToString(" / ")
                        onStatusChange("idle", "待机监听中，请喊「$ws」")
                    }
                }
            }
        } catch (e: Exception) {
            onStatusChange("error", "语音引擎异常：${e.message}")
        }
    }

    private fun initModels() {
        val assets = context.assets
        val kwsDir = "models/kws"
        val kwsFiles = assets.list(kwsDir)?.toList() ?: emptyList()
        val enc = kwsFiles.firstOrNull { it.startsWith("encoder") && it.endsWith(".onnx") }
            ?: throw IllegalStateException("缺少 KWS encoder 模型")
        val dec = kwsFiles.firstOrNull { it.startsWith("decoder") && it.endsWith(".onnx") }
            ?: throw IllegalStateException("缺少 KWS decoder 模型")
        val joi = kwsFiles.firstOrNull { it.startsWith("joiner") && it.endsWith(".onnx") }
            ?: throw IllegalStateException("缺少 KWS joiner 模型")

        kwsTokens = PinyinKwsConverter.loadTokens(assets, "$kwsDir/tokens.txt")

        val cfg = configProvider()
        val kwsConfig = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$kwsDir/$enc",
                    decoder = "$kwsDir/$dec",
                    joiner = "$kwsDir/$joi"
                ),
                tokens = "$kwsDir/tokens.txt",
                numThreads = 2,
                provider = "cpu",
                modelType = "zipformer2"
            ),
            keywordsFile = "$kwsDir/keywords.txt",
            keywordsScore = cfg.kwsScore,
            keywordsThreshold = cfg.kwsThreshold
        )
        kws = KeywordSpotter(assetManager = assets, config = kwsConfig)

        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "models/vad/silero_vad.onnx",
                threshold = 0.45f,
                minSilenceDuration = 0.4f,
                minSpeechDuration = 0.2f,
                windowSize = 512
            ),
            sampleRate = sampleRate,
            numThreads = 1,
            provider = "cpu"
        )
        vad = Vad(assetManager = assets, config = vadConfig)

        val asrConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = "models/asr/model.int8.onnx",
                    language = "zh",
                    useInverseTextNormalization = true
                ),
                tokens = "models/asr/tokens.txt",
                numThreads = 4,
                provider = "cpu"
            )
        )
        asr = OfflineRecognizer(assetManager = assets, config = asrConfig)
    }

    private fun createKwsStream() {
        val spotter = kws ?: return
        kwsStream?.release()
        kwsStream = null

        val kwText = PinyinKwsConverter.buildKeywordsString(configProvider().wakeWords, kwsTokens)
        if (kwText.isNotBlank()) {
            try {
                kwsStream = spotter.createStream(kwText)
                return
            } catch (_: Exception) {
                // 若自定义唤醒词编码失败，安全回退到内置默认 keywords.txt，避免引擎报错
            }
        }
        kwsStream = spotter.createStream("")
    }

    private fun recognizeOffline(samples: FloatArray): String {
        val recognizer = asr ?: return ""
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }
}
