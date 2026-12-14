package com.voiceassistant.app.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import androidx.core.content.ContextCompat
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.sqrt

/** 离线唤醒、回声消除和连续监听。 */
class OfflineVoiceEngine(
    private val context: Context,
    private val configProvider: () -> AppConfig,
    private val onStatusChange: (state: String, message: String) -> Unit,
    private val onWake: (wakeWord: String) -> Unit,
    private val onTextRecognized: (text: String, isFollowUp: Boolean) -> Unit,
    private val onBargeIn: () -> Unit = {},
    private val refRingBuffer: TtsRefRingBuffer? = null
) {
    private val sampleRate = 16000
    private val frameSize = 512
    private val running = AtomicBoolean(false)
    private val ttsSpeaking = AtomicBoolean(false)
    private val ttsHasWakeWord = AtomicBoolean(false)
    private val manualWakeRequested = AtomicBoolean(false)
    private val reloadKwsRequested = AtomicBoolean(false)
    private val resetKwsRequested = AtomicBoolean(false)
    private val followUpAfterTts = AtomicBoolean(false)
    @Volatile
    private var followUpWaitSinceMs: Long = 0L
    private val enterFollowUpNow = AtomicBoolean(false)
    private val extendFollowUpNow = AtomicBoolean(false)

    @Volatile
    private var currentState: String = "idle"

    private var kws: KeywordSpotter? = null
    private var kwsStream: OnlineStream? = null
    private var kwsTokens: Set<String> = emptySet()
    private var vad: Vad? = null
    private var bargeVad: Vad? = null
    private var asr: OfflineRecognizer? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private val softwareAec = SoftwareAec(blockSize = 256, numBlocks = 20, mu = 0.72f, reg = 1e-2f)
    private var workerThread: Thread? = null
    private val recognizerLock = Any()
    private val retryLock = Object()
    private var kwsTuning = 0f to 0f
    @Volatile var lastAsrMs: Long = 0
        private set
    @Volatile var currentInput: String = "未打开"
        private set
    @Volatile var micDiagnostic: String = "等待初始化"
        private set
    val isRunning: Boolean get() = running.get()
    val echoAttenuationDb: Float get() = softwareAec.erleDb
    private var asrExecutor: ExecutorService? = null

    private data class CaptureProfile(
        val sampleRate: Int,
        val channelConfig: Int,
        val channels: Int
    ) {
        val label: String get() = "${sampleRate}Hz ${if (channels == 2) "双声道" else "单声道"}"
    }

    private data class OpenedRecorder(
        val recorder: AudioRecord,
        val sourceName: String,
        val profile: CaptureProfile,
        val framesPerRead: Int
    )

    fun setTtsSpeaking(isSpeaking: Boolean, containsWakeWord: Boolean = false) {
        ttsHasWakeWord.set(isSpeaking && containsWakeWord)
        val prev = ttsSpeaking.getAndSet(isSpeaking)
        if (prev && !isSpeaking) {
            // 播报刚结束：重置 KWS/VAD 残余状态，并按需立即打开免唤醒连续指令窗口
            resetKwsRequested.set(true)
            if (followUpAfterTts.getAndSet(false)) {
                followUpWaitSinceMs = 0L
                enterFollowUpNow.set(true)
            }
        }
    }

    fun requestFollowUp(waitForTts: Boolean) {
        if (waitForTts) {
            followUpAfterTts.set(true)
            followUpWaitSinceMs = SystemClock.elapsedRealtime()
            enterFollowUpNow.set(false)
        } else {
            followUpAfterTts.set(false)
            followUpWaitSinceMs = 0L
            if (currentState == "followup") {
                extendFollowUpNow.set(true)
            } else {
                enterFollowUpNow.set(true)
            }
        }
    }

    fun triggerManualWake() {
        ttsSpeaking.set(false)
        ttsHasWakeWord.set(false)
        followUpAfterTts.set(false)
        followUpWaitSinceMs = 0L
        enterFollowUpNow.set(false)
        extendFollowUpNow.set(false)
        manualWakeRequested.set(true)
    }

    fun reloadKeywords() {
        reloadKwsRequested.set(true)
        synchronized(retryLock) { retryLock.notifyAll() }
    }

    fun start() {
        if (running.getAndSet(true)) return
        asrExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "OfflineAsrThread").apply { isDaemon = true }
        }
        workerThread = Thread({ runLoop() }, "OfflineVoiceThread").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        synchronized(retryLock) { retryLock.notifyAll() }
        // 停止阻塞中的 read。采集线程退出后释放录音设备和语音模型。
        runCatching { audioRecord?.stop() }
        asrExecutor?.shutdownNow()
    }

    @SuppressLint("MissingPermission")
    private fun runLoop() {
        val audioManager = context.getSystemService(AudioManager::class.java)
        val deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any { it.isSource }) {
                    synchronized(retryLock) { retryLock.notifyAll() }
                }
            }
        }
        runCatching { audioManager?.registerAudioDeviceCallback(deviceCallback, null) }

        try {
            onStatusChange("loading", "正在加载离线唤醒词与语音识别模型...")
            initModels()
            createKwsStream()
            if (!running.get()) return

            val refBuf = FloatArray(frameSize)
            val cmdAudio = CommandAudioBuffer(sampleRate * 8)
            fun followUpMs() = (configProvider().followUpSec.coerceIn(0f, 60f) * 1000).toLong()
            // 连续监听窗口保留最近 ~0.35 秒预缓冲，防止首字被截断
            val preRoll = ArrayDeque<FloatArray>(12)
            val bargePreRoll = ArrayDeque<FloatArray>(14)
            var bargeSpeechFrames = 0
            var lastRefActiveMs = 0L
            var listenStartMs = 0L
            var speechStarted = false
            var lastSpeechMs = 0L
            var followUpEndMs = 0L
            var pendingWakeWord: String? = null
            var wakeReplyTriggered = false
            var lastReportedError: String? = null

            fun detectWakeWord(samples: FloatArray): String? {
                if (manualWakeRequested.getAndSet(false)) return "手动唤醒"
                if (ttsSpeaking.get() && ttsHasWakeWord.get()) return null
                val spotter = kws ?: return null
                val stream = kwsStream ?: return null
                stream.acceptWaveform(samples, sampleRate)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                }
                val res = spotter.getResult(stream)
                if (res.keyword.isNotBlank()) {
                    val hit = res.keyword.trim()
                    spotter.reset(stream)
                    return hit
                }
                return null
            }

            fun enterExplicitListening(wokeWord: String) {
                if (ttsSpeaking.get()) {
                    // 播报期间被唤醒词打断：立刻掐停当前播报并收音
                    onBargeIn()
                    ttsSpeaking.set(false)
                    ttsHasWakeWord.set(false)
                }
                followUpAfterTts.set(false)
                followUpWaitSinceMs = 0L
                enterFollowUpNow.set(false)
                extendFollowUpNow.set(false)
                bargeSpeechFrames = 0
                bargePreRoll.clear()
                bargeVad?.reset()
                currentState = "listening"
                cmdAudio.clear()
                preRoll.clear()
                vad?.reset()
                speechStarted = false
                listenStartMs = SystemClock.elapsedRealtime()
                lastSpeechMs = listenStartMs
                if (wokeWord == "手动唤醒") {
                    wakeReplyTriggered = true
                    pendingWakeWord = null
                    onWake(wokeWord)
                } else {
                    // One-shot 一句连说：先静默监听 360ms，若紧接着说命令则直接执行
                    wakeReplyTriggered = false
                    pendingWakeWord = wokeWord
                }
                onStatusChange("listening", "已唤醒，请直接说出指令...")
            }

            fun enterFollowUpWindow(seedChunks: List<FloatArray>? = null) {
                if (seedChunks.isNullOrEmpty() && followUpMs() == 0L) {
                    enterFollowUpNow.set(false)
                    return
                }
                currentState = "followup"
                cmdAudio.clear()
                preRoll.clear()
                vad?.reset()
                val now = SystemClock.elapsedRealtime()
                listenStartMs = now
                lastSpeechMs = now
                followUpEndMs = now + followUpMs()
                if (!seedChunks.isNullOrEmpty()) {
                    seedChunks.forEach(cmdAudio::append)
                    speechStarted = true
                } else {
                    speechStarted = false
                }
                enterFollowUpNow.set(false)
                extendFollowUpNow.set(false)
                onStatusChange("followup", "连续监听中（可直接说下一条指令，无需再喊唤醒词）")
            }

            fun resetCaptureState() {
                currentState = "idle"
                cmdAudio.clear()
                preRoll.clear()
                bargePreRoll.clear()
                bargeSpeechFrames = 0
                speechStarted = false
                pendingWakeWord = null
                wakeReplyTriggered = false
                vad?.reset()
                bargeVad?.reset()
                kwsStream?.let { kws?.reset(it) }
            }

            fun processFrame(rawSamples: FloatArray) {
                val nowLoop = SystemClock.elapsedRealtime()
                // 播报期及其后 300ms 尾音窗口，使用软件 PBFDAF 实时消除扬声器回声
                val samples = if (refRingBuffer != null && rawSamples.size == frameSize) {
                    val hasRef = refRingBuffer.readInto(refBuf)
                    if (hasRef) lastRefActiveMs = nowLoop
                    if (hasRef || (nowLoop - lastRefActiveMs) <= 300L) {
                        softwareAec.processFrame(rawSamples, refBuf)
                    } else {
                        rawSamples
                    }
                } else {
                    rawSamples
                }

                // 兜底：若请求等待 TTS 结束，但 350ms 后 TTS 已提前结束或未触发播报，立即开启连续窗口
                if (followUpAfterTts.get() && !ttsSpeaking.get()) {
                    val waitStart = followUpWaitSinceMs
                    if (waitStart > 0L && (SystemClock.elapsedRealtime() - waitStart) >= 350L) {
                        if (followUpAfterTts.getAndSet(false)) {
                            followUpWaitSinceMs = 0L
                            enterFollowUpNow.set(true)
                        }
                    }
                }

                if (extendFollowUpNow.getAndSet(false)) {
                    if (currentState == "followup") {
                        followUpEndMs = SystemClock.elapsedRealtime() + followUpMs()
                    } else if (currentState == "idle" && !ttsSpeaking.get()) {
                        enterFollowUpWindow()
                    }
                }

                if (enterFollowUpNow.get()) {
                    if (currentState == "idle" && !ttsSpeaking.get()) {
                        enterFollowUpNow.set(false)
                        enterFollowUpWindow()
                    } else if (currentState == "followup") {
                        enterFollowUpNow.set(false)
                        followUpEndMs = SystemClock.elapsedRealtime() + followUpMs()
                    }
                }

                when (currentState) {
                    "idle" -> {
                        // 1. 经 AEC 消除回声后，KWS 在播报期间仍可 命中唤醒词打断
                        val wokeWord = detectWakeWord(samples)
                        if (wokeWord != null) {
                            enterExplicitListening(wokeWord)
                            return
                        }

                        // 2. 播报期间若 AEC 已收敛且检测到持续近端人声，直接 打断并无缝切入连续指令监听
                        val bVad = bargeVad
                        if (ttsSpeaking.get() && bVad != null && samples.size == frameSize) {
                            bargePreRoll.addLast(samples)
                            if (bargePreRoll.size > 14) bargePreRoll.removeFirst()
                            if (softwareAec.erleDb >= 7.0f) {
                                bVad.acceptWaveform(samples)
                                var sumSq = 0.0
                                for (s in samples) sumSq += s * s
                                val rms = sqrt(sumSq / samples.size)
                                if (bVad.isSpeechDetected() && rms > configProvider().bargeThreshold) {
                                    bargeSpeechFrames++
                                } else {
                                    bargeSpeechFrames = maxOf(0, bargeSpeechFrames - 1)
                                }
                                if (bargeSpeechFrames >= 8) {
                                    onBargeIn()
                                    ttsSpeaking.set(false)
                                    ttsHasWakeWord.set(false)
                                    followUpAfterTts.set(false)
                                    followUpWaitSinceMs = 0L
                                    val seed = bargePreRoll.toList()
                                    bargePreRoll.clear()
                                    bargeSpeechFrames = 0
                                    bVad.reset()
                                    enterFollowUpWindow(seedChunks = seed)
                                    return
                                }
                            }
                        } else {
                            bargeSpeechFrames = 0
                            bargePreRoll.clear()
                        }
                    }

                    "followup" -> {
                        // 1. 连续指令窗口期间同样全时监听唤醒词，随时可显式打断重来
                        val wokeWord = detectWakeWord(samples)
                        if (wokeWord != null) {
                            enterExplicitListening(wokeWord)
                            return
                        }

                        // 若此时开始播报 TTS，暂停免唤醒 VAD 防自听，等播完再自动续开窗口
                        if (ttsSpeaking.get()) {
                            cmdAudio.clear()
                            preRoll.clear()
                            vad?.reset()
                            speechStarted = false
                            followUpAfterTts.set(true)
                            followUpWaitSinceMs = SystemClock.elapsedRealtime()
                            currentState = "idle"
                            val ws = configProvider().wakeWords.joinToString(" / ")
                            onStatusChange("idle", "待机监听中，请喊「$ws」")
                            return
                        }

                        val now = SystemClock.elapsedRealtime()
                        val vadEngine = vad
                        val isSpeech = if (vadEngine != null && samples.size == frameSize) {
                            vadEngine.acceptWaveform(samples)
                            vadEngine.isSpeechDetected()
                        } else {
                            var sum = 0.0
                            for (s in samples) sum += s * s
                            sqrt(sum / samples.size) > 0.02
                        }
                        val vadHasCompleteSegment = vadEngine != null && !vadEngine.empty()

                        if (!speechStarted) {
                            preRoll.addLast(samples)
                            if (preRoll.size > 10) preRoll.removeFirst()
                            if (isSpeech) {
                                speechStarted = true
                                listenStartMs = now
                                lastSpeechMs = now
                                preRoll.forEach(cmdAudio::append)
                                preRoll.clear()
                            } else if (now >= followUpEndMs) {
                                preRoll.clear()
                                vad?.reset()
                                currentState = "idle"
                                val ws = configProvider().wakeWords.joinToString(" / ")
                                onStatusChange("idle", "待机监听中，请喊「$ws」")
                                return
                            }
                        } else {
                            cmdAudio.append(samples)
                            if (isSpeech) {
                                lastSpeechMs = now
                            }
                            val cfg = configProvider()
                            val silenceSec = (now - lastSpeechMs) / 1000f
                            val speechDur = (now - listenStartMs) / 1000f
                            val effSilenceSec = cfg.silenceDurationSec.coerceIn(0.25f, 0.42f)

                            if (vadHasCompleteSegment || silenceSec >= effSilenceSec || speechDur >= 4.5f) {
                                // VAD 只判定收音结束，要把打断前的缓冲一起送去识别。
                                val audioToAsr = cmdAudio.toArrayIfLongEnough(sampleRate / 5)

                                // 立刻清空缓存继续留在连续窗口，零等待接收下一句
                                cmdAudio.clear()
                                preRoll.clear()
                                vad?.reset()
                                speechStarted = false

                                if (audioToAsr != null) {
                                    val samplesCopy = audioToAsr
                                    asrExecutor?.execute {
                                        val recognized = recognizeOffline(samplesCopy)
                                        if (running.get() && recognized.isNotBlank()) {
                                            onTextRecognized(recognized, true)
                                        }
                                    }
                                }

                                if (now >= followUpEndMs) {
                                    currentState = "idle"
                                    val ws = configProvider().wakeWords.joinToString(" / ")
                                    onStatusChange("idle", "待机监听中，请喊「$ws」")
                                }
                            }
                        }
                    }

                    "listening" -> {
                        // 仅在单独喊唤醒词后 AI 简短回应“我在”的那 ~0.4 秒跳过 VAD，避免把“我在”当命令
                        if (ttsSpeaking.get() && !speechStarted) {
                            val nowMuted = SystemClock.elapsedRealtime()
                            listenStartMs = nowMuted
                            lastSpeechMs = nowMuted
                            return
                        }

                        val cfg = configProvider()
                        val now = SystemClock.elapsedRealtime()
                        if (speechStarted) {
                            cmdAudio.append(samples)
                        } else {
                            preRoll.addLast(samples)
                            if (preRoll.size > 12) preRoll.removeFirst()
                        }

                        val vadEngine = vad
                        val isSpeech = if (vadEngine != null && samples.size == frameSize) {
                            vadEngine.acceptWaveform(samples)
                            vadEngine.isSpeechDetected()
                        } else {
                            var sum = 0.0
                            for (s in samples) sum += s * s
                            sqrt(sum / samples.size) > 0.018
                        }

                        val vadHasCompleteSegment = vadEngine != null && !vadEngine.empty()

                        if (isSpeech) {
                            if (!speechStarted) {
                                preRoll.forEach(cmdAudio::append)
                                preRoll.clear()
                            }
                            speechStarted = true
                            lastSpeechMs = now
                            wakeReplyTriggered = true
                            pendingWakeWord = null
                        } else if (!speechStarted && !wakeReplyTriggered && (now - listenStartMs) >= 360L) {
                            wakeReplyTriggered = true
                            val w = pendingWakeWord ?: ""
                            pendingWakeWord = null
                            onWake(w)
                            listenStartMs = now
                            lastSpeechMs = now
                        }

                        val elapsedSec = (now - listenStartMs) / 1000f
                        val silenceSec = (now - lastSpeechMs) / 1000f
                        val effSilenceSec = cfg.silenceDurationSec.coerceIn(0.25f, 0.42f)
                        val effMaxCmdSec = cfg.maxCommandSec.coerceIn(4.0f, 6.5f)
                        val effTimeoutSec = cfg.listenTimeoutSec.coerceIn(3.0f, 5.5f)

                        val shouldFinish = vadHasCompleteSegment ||
                            (speechStarted && silenceSec >= effSilenceSec) ||
                            (!speechStarted && elapsedSec >= effTimeoutSec) ||
                            (elapsedSec >= effMaxCmdSec)

                        if (shouldFinish) {
                            val audioToAsr = if (speechStarted) cmdAudio.toArrayIfLongEnough(sampleRate / 5) else null

                            // 立刻回到 idle 保持 KWS 监听，ASR 在后台线程异步识别执行
                            cmdAudio.clear()
                            preRoll.clear()
                            vad?.reset()
                            kwsStream?.let { kws?.reset(it) }
                            currentState = "idle"

                            if (audioToAsr != null) {
                                onStatusChange("recognizing", "正在识别...")
                                val samplesCopy = audioToAsr
                                asrExecutor?.execute {
                                    val recognized = recognizeOffline(samplesCopy)
                                    if (running.get() && recognized.isNotBlank()) {
                                        onTextRecognized(recognized, false)
                                    }
                                    if (running.get() && currentState == "idle") {
                                        val ws = configProvider().wakeWords.joinToString(" / ")
                                        onStatusChange("idle", "待机监听中，请喊「$ws」")
                                    }
                                }
                            } else {
                                val ws = configProvider().wakeWords.joinToString(" / ")
                                onStatusChange("idle", "待机监听中，请喊「$ws」")
                            }
                        }
                    }
                }
            }

            fun reportErrorOnce(message: String) {
                if (lastReportedError != message) {
                    lastReportedError = message
                    onStatusChange("error", message)
                }
            }

            fun waitForRetry(delayMs: Long) {
                synchronized(retryLock) {
                    if (running.get() && !reloadKwsRequested.get()) {
                        runCatching { retryLock.wait(delayMs) }
                    }
                }
            }

            while (running.get()) {
                if (reloadKwsRequested.getAndSet(false)) {
                    runCatching { reloadKws() }.onFailure { e ->
                        reportErrorOnce("语音设置重载失败：${e.message}")
                    }
                }

                val hasRecordPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasRecordPerm) {
                    currentInput = "无录音权限"
                    micDiagnostic = "系统未授予 RECORD_AUDIO 权限"
                    reportErrorOnce("未授予录音权限，请在系统设置中允许麦克风权限")
                    waitForRetry(2500L)
                    continue
                }

                val activeInputKey = configProvider().inputDevice
                val failures = ArrayList<String>(8)
                val opened = openBestRecorder(activeInputKey, failures)
                if (!running.get()) break
                if (opened == null) {
                    val micList = AudioDevices.micInputs(context)
                    val isMuted = audioManager?.isMicrophoneMute == true
                    currentInput = "未打开"
                    val summary = failures.take(4).joinToString("；").ifBlank { "未知原因" }
                    micDiagnostic = buildString {
                        append(if (micList.isEmpty()) "未检测到麦克风硬件" else "已检测到 ${micList.size} 个输入设备但全部打开失败")
                        if (isMuted) append("（系统麦克风处于静音状态）")
                        append("\n探测详情：$summary")
                    }
                    val uiMsg = if (micList.isEmpty()) {
                        "未检测到麦克风硬件（请接入 USB 麦，或确认双系统大屏已切回安卓端）"
                    } else {
                        "麦克风启动失败（可能被其他应用占用或系统隐私总开关已关闭，点「语音与诊断」看详情）"
                    }
                    reportErrorOnce(uiMsg)
                    waitForRetry(3000L)
                    continue
                }

                lastReportedError = null
                audioRecord = opened.recorder
                try {
                    try {
                        if (AcousticEchoCanceler.isAvailable()) {
                            echoCanceler = AcousticEchoCanceler.create(opened.recorder.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        if (NoiseSuppressor.isAvailable()) {
                            noiseSuppressor = NoiseSuppressor.create(opened.recorder.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Exception) {
                    }

                    resetCaptureState()
                    currentInput = formatActiveInput(opened)
                    micDiagnostic = "正常采集（${opened.profile.label} · ${opened.sourceName}）"
                    val wakeStr = configProvider().wakeWords.joinToString(" / ")
                    onStatusChange("idle", "待机监听中，请喊「$wakeStr」")

                    val shortBuf = ShortArray(opened.framesPerRead * opened.profile.channels)
                    val chunker = PcmTo16kChunker(
                        captureRate = opened.profile.sampleRate,
                        channels = opened.profile.channels,
                        targetRate = sampleRate,
                        frameSize = frameSize
                    )
                    var frameCount = 0

                    while (running.get()) {
                        if (reloadKwsRequested.getAndSet(false)) {
                            try {
                                reloadKws()
                            } catch (e: Exception) {
                                onStatusChange("error", "语音设置重载失败：${e.message}")
                            }
                            if (configProvider().inputDevice != activeInputKey) {
                                // 用户在设置中切换了麦克风设备，退出内层循环以重新探测适配参数
                                break
                            }
                            if (currentState == "idle") {
                                val ws = configProvider().wakeWords.joinToString(" / ")
                                onStatusChange("idle", "待机监听中，请喊「$ws」")
                            }
                        }

                        if (resetKwsRequested.getAndSet(false)) {
                            kwsStream?.let { kws?.reset(it) }
                            if (currentState != "listening" || !speechStarted) {
                                vad?.reset()
                            }
                        }

                        val read = opened.recorder.read(shortBuf, 0, shortBuf.size)
                        if (read < 0) {
                            if (!running.get()) break
                            micDiagnostic = "麦克风读取中断（错误码 $read），正在自动重连..."
                            reportErrorOnce("麦克风已断开，正在自动重连...")
                            break
                        }
                        if (read == 0) continue

                        chunker.push(shortBuf, read) { frame ->
                            if (frameCount++ % 30 == 0) {
                                currentInput = formatActiveInput(opened)
                            }
                            processFrame(frame)
                        }
                    }
                } finally {
                    runCatching { echoCanceler?.release() }
                    runCatching { noiseSuppressor?.release() }
                    echoCanceler = null
                    noiseSuppressor = null
                    runCatching { opened.recorder.stop() }
                    runCatching { opened.recorder.release() }
                    if (audioRecord === opened.recorder) {
                        audioRecord = null
                    }
                }

                if (running.get() && !reloadKwsRequested.get()) {
                    waitForRetry(1200L)
                }
            }
        } catch (e: Exception) {
            if (running.get()) onStatusChange("error", "语音引擎异常：${e.message}")
        } finally {
            running.set(false)
            runCatching { audioManager?.unregisterAudioDeviceCallback(deviceCallback) }
            asrExecutor?.shutdownNow()
            runCatching { echoCanceler?.release() }
            runCatching { noiseSuppressor?.release() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            runCatching { kwsStream?.release() }
            runCatching { kws?.release() }
            runCatching { vad?.release() }
            runCatching { bargeVad?.release() }
            synchronized(recognizerLock) {
                runCatching { asr?.release() }
                asr = null
            }
            currentInput = "未打开"
        }
    }

    private fun formatActiveInput(opened: OpenedRecorder): String =
        "${AudioDevices.label(opened.recorder.routedDevice)} (${opened.profile.label} · ${opened.sourceName})"

    /**
     * 针对国产大屏/USB 麦克风自动回退采样率、声道和音频源，避免写死 VOICE_RECOGNITION + 16kHz 单声道导致初始化失败。
     */
    @SuppressLint("MissingPermission")
    private fun openBestRecorder(selectedKey: String, failures: MutableList<String>): OpenedRecorder? {
        val selectedDevice = AudioDevices.find(context, true, selectedKey)
        if (selectedDevice != null) {
            tryOpenWithDevice(selectedDevice, failures)?.let { return it }
        }
        return tryOpenWithDevice(null, failures)
    }

    @SuppressLint("MissingPermission")
    private fun tryOpenWithDevice(preferredDevice: AudioDeviceInfo?, failures: MutableList<String>): OpenedRecorder? {
        val baseProfiles = listOf(
            CaptureProfile(16000, AudioFormat.CHANNEL_IN_MONO, 1),
            CaptureProfile(48000, AudioFormat.CHANNEL_IN_MONO, 1),
            CaptureProfile(44100, AudioFormat.CHANNEL_IN_MONO, 1),
            CaptureProfile(48000, AudioFormat.CHANNEL_IN_STEREO, 2),
            CaptureProfile(44100, AudioFormat.CHANNEL_IN_STEREO, 2),
            CaptureProfile(32000, AudioFormat.CHANNEL_IN_MONO, 1),
            CaptureProfile(32000, AudioFormat.CHANNEL_IN_STEREO, 2),
            CaptureProfile(16000, AudioFormat.CHANNEL_IN_STEREO, 2)
        )
        val deviceRates = preferredDevice?.sampleRates?.toSet().orEmpty()
        val profiles = if (deviceRates.isNotEmpty()) {
            baseProfiles.sortedByDescending { it.sampleRate in deviceRates }
        } else {
            baseProfiles
        }

        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.DEFAULT to "DEFAULT",
            MediaRecorder.AudioSource.CAMCORDER to "CAMCORDER",
            MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED"
        )

        for (profile in profiles) {
            if (!running.get()) return null
            val minBuf = AudioRecord.getMinBufferSize(
                profile.sampleRate,
                profile.channelConfig,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                failures.add("${profile.label}:minBuf=$minBuf")
                continue
            }
            val framesPerRead = maxOf(256, (frameSize.toLong() * profile.sampleRate / sampleRate).toInt())
            val readBytes = framesPerRead * profile.channels * 2
            val bufferSize = maxOf(minBuf * 2, readBytes * 4, 4096)

            for ((source, sourceName) in sources) {
                if (!running.get()) return null
                var candidate: AudioRecord? = null
                try {
                    candidate = AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(profile.sampleRate)
                                .setChannelMask(profile.channelConfig)
                                .build()
                        )
                        .setBufferSizeInBytes(bufferSize)
                        .build()

                    if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                        failures.add("$sourceName@${profile.label}:uninitialized")
                        runCatching { candidate.release() }
                        continue
                    }

                    if (preferredDevice != null && !candidate.setPreferredDevice(preferredDevice)) {
                        candidate.setPreferredDevice(null)
                    }

                    candidate.startRecording()
                    if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        failures.add("$sourceName@${profile.label}:startFailed")
                        runCatching { candidate.stop() }
                        runCatching { candidate.release() }
                        continue
                    }

                    return OpenedRecorder(candidate, sourceName, profile, framesPerRead)
                } catch (e: Exception) {
                    failures.add("$sourceName@${profile.label}:${e.message ?: e.javaClass.simpleName}")
                    runCatching { candidate?.stop() }
                    runCatching { candidate?.release() }
                }
            }
        }
        return null
    }

    private fun reloadKws() {
        val cfg = configProvider()
        val tuning = cfg.kwsThreshold to cfg.kwsScore
        val previous = kws
        if (tuning != kwsTuning) {
            kws = newSpotter(tuning)
        }
        try {
            createKwsStream()
        } catch (e: Exception) {
            if (kws !== previous) {
                kws?.release()
                kws = previous
            }
            throw e
        }
        if (kws !== previous) previous?.release()
        kwsTuning = tuning
    }

    private fun newSpotter(tuning: Pair<Float, Float>): KeywordSpotter {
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
            keywordsScore = tuning.second,
            keywordsThreshold = tuning.first
        )
        return KeywordSpotter(assetManager = assets, config = kwsConfig)
    }

    private fun initModels() {
        val assets = context.assets
        val cfg = configProvider()
        kwsTuning = cfg.kwsThreshold to cfg.kwsScore
        kws = newSpotter(kwsTuning)
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "models/vad/silero_vad.onnx",
                threshold = 0.50f,
                minSilenceDuration = 0.35f,
                minSpeechDuration = 0.18f,
                windowSize = 512
            ),
            sampleRate = sampleRate,
            numThreads = 1,
            provider = "cpu"
        )
        vad = Vad(assetManager = assets, config = vadConfig)

        val bargeVadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "models/vad/silero_vad.onnx",
                threshold = 0.62f,
                minSilenceDuration = 0.25f,
                minSpeechDuration = 0.16f,
                windowSize = 512
            ),
            sampleRate = sampleRate,
            numThreads = 1,
            provider = "cpu"
        )
        bargeVad = Vad(assetManager = assets, config = bargeVadConfig)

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
        val kwText = PinyinKwsConverter.buildKeywordsString(configProvider().wakeWords, kwsTokens)
        val replacement = if (kwText.isBlank()) spotter.createStream("") else spotter.createStream(kwText)
        kwsStream?.release()
        kwsStream = replacement
    }

    private fun recognizeOffline(samples: FloatArray): String = synchronized(recognizerLock) {
        val recognizer = asr ?: return@synchronized ""
        if (!running.get()) return@synchronized ""
        val started = SystemClock.elapsedRealtime()
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            recognizer.getResult(stream).text
                .replace(Regex("<\\|[^|]+\\|>"), "")
                .trim()
        } catch (e: Exception) {
            if (running.get()) onStatusChange("error", "识别失败：${e.message}")
            ""
        } finally {
            stream.release()
            lastAsrMs = SystemClock.elapsedRealtime() - started
        }
    }
}

internal class CommandAudioBuffer(capacity: Int) {
    private val pcm = FloatArray(capacity.coerceAtLeast(1))
    private var size = 0

    fun clear() {
        size = 0
    }

    fun append(frame: FloatArray) {
        if (frame.isEmpty()) return
        if (frame.size >= pcm.size) {
            frame.copyInto(pcm, 0, frame.size - pcm.size, frame.size)
            size = pcm.size
            return
        }

        val overflow = (size + frame.size - pcm.size).coerceAtLeast(0)
        if (overflow > 0) {
            pcm.copyInto(pcm, 0, overflow, size)
            size -= overflow
        }
        frame.copyInto(pcm, size)
        size += frame.size
    }

    fun toArrayIfLongEnough(minimum: Int): FloatArray? =
        if (size >= minimum) pcm.copyOf(size) else null
}

/**
 * 将任意采样率（16k/32k/44.1k/48k）及单/双声道 PCM16 实时转为固定长度 16kHz 单声道帧，
 * 保证 AEC、Silero VAD 与 Sherpa-ONNX 始终收到精确的 512 点 16kHz 音频帧。
 */
internal class PcmTo16kChunker(
    private val captureRate: Int,
    private val channels: Int,
    private val targetRate: Int = 16000,
    private val frameSize: Int = 512
) {
    private val outBuf = FloatArray(frameSize)
    private var outPos = 0

    private val integerFactor = if (captureRate > targetRate && captureRate % targetRate == 0) {
        captureRate / targetRate
    } else {
        0
    }
    private var decimSum = 0f
    private var decimCount = 0

    private val step = captureRate.toDouble() / targetRate.toDouble()
    private var monoBuf = FloatArray(0)
    private var prevSample = 0f
    private var phase = 0.0

    fun push(shorts: ShortArray, count: Int, onFrame: (FloatArray) -> Unit) {
        if (count <= 0) return
        val inFrames = count / channels
        if (inFrames <= 0) return

        if (captureRate == targetRate) {
            if (channels == 1) {
                for (i in 0 until inFrames) {
                    emitSample(shorts[i] / 32768.0f, onFrame)
                }
            } else {
                for (i in 0 until inFrames) {
                    val base = i * channels
                    val mono = (shorts[base] + shorts[base + 1]) * (0.5f / 32768.0f)
                    emitSample(mono, onFrame)
                }
            }
            return
        }

        if (integerFactor > 0) {
            for (i in 0 until inFrames) {
                val mono = if (channels == 1) {
                    shorts[i] / 32768.0f
                } else {
                    val base = i * channels
                    (shorts[base] + shorts[base + 1]) * (0.5f / 32768.0f)
                }
                decimSum += mono
                decimCount++
                if (decimCount == integerFactor) {
                    emitSample(decimSum / integerFactor, onFrame)
                    decimSum = 0f
                    decimCount = 0
                }
            }
            return
        }

        if (monoBuf.size < inFrames) {
            monoBuf = FloatArray(inFrames)
        }
        if (channels == 1) {
            for (i in 0 until inFrames) {
                monoBuf[i] = shorts[i] / 32768.0f
            }
        } else {
            for (i in 0 until inFrames) {
                val base = i * channels
                monoBuf[i] = (shorts[base] + shorts[base + 1]) * (0.5f / 32768.0f)
            }
        }

        val lastIdx = inFrames - 1
        while (phase < lastIdx) {
            val idx = floor(phase).toInt()
            val frac = (phase - idx).toFloat()
            val s0 = if (idx < 0) prevSample else monoBuf[idx]
            val s1 = monoBuf[idx + 1]
            emitSample(s0 + (s1 - s0) * frac, onFrame)
            phase += step
        }
        prevSample = monoBuf[lastIdx]
        phase -= inFrames
    }

    private inline fun emitSample(sample: Float, onFrame: (FloatArray) -> Unit) {
        outBuf[outPos++] = sample
        if (outPos == frameSize) {
            onFrame(outBuf.copyOf())
            outPos = 0
        }
    }
}
