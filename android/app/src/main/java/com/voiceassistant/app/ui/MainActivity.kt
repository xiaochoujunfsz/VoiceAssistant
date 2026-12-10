package com.voiceassistant.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.voiceassistant.app.R
import com.voiceassistant.app.core.CommandParser
import com.voiceassistant.app.core.OfflineTtsEngine
import com.voiceassistant.app.core.OfflineVoiceEngine
import com.voiceassistant.app.core.VideoItem
import com.voiceassistant.app.core.VideoScanner
import com.voiceassistant.app.model.ConfigRepository
import com.voiceassistant.app.model.QaPair
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var repo: ConfigRepository
    private lateinit var ttsEngine: OfflineTtsEngine
    private var voiceEngine: OfflineVoiceEngine? = null
    private lateinit var exoPlayer: ExoPlayer

    private lateinit var playerView: PlayerView
    private lateinit var fallbackVideoView: VideoView
    private var usingFallbackVideoView: Boolean = false
    private lateinit var standbyView: View
    private lateinit var subtitleContainer: LinearLayout
    private lateinit var tvSubtitleMain: TextView
    private lateinit var tvSubtitleHint: TextView
    private lateinit var viewStatusDot: View
    private lateinit var viewConsoleDot: View
    private lateinit var tvConsoleState: TextView
    private lateinit var consoleOverlay: FrameLayout

    private lateinit var btnNavRun: Button
    private lateinit var btnNavQa: Button
    private lateinit var pageRun: View
    private lateinit var pageQa: View
    private lateinit var tvConsoleRecognized: TextView
    private lateinit var tvConsoleFeedback: TextView
    private lateinit var etSimulateInput: EditText

    private lateinit var lvQaPairs: ListView
    private lateinit var etQaQuestion: EditText
    private lateinit var etQaSimilar: EditText
    private lateinit var etQaAnswer: EditText

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hideSubtitleRunnable: Runnable? = null

    private var currentPlaylist: List<VideoItem> = emptyList()
    private var currentVideoItem: VideoItem? = null
    private var currentIndex: Int = -1
    private var currentIndustry: String = ""

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(repo.exportJsonString().toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "配置已导出成功", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val jsonStr = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.readText()
                    ?: throw IllegalStateException("无法读取文件内容")
                val imported = repo.importFromJsonString(jsonStr)
                refreshQaList()
                voiceEngine?.reloadKeywords()
                Toast.makeText(
                    this,
                    "导入成功！唤醒词：${imported.wakeWords.joinToString("/")}，问答对：${imported.qaPairs.size}条",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(this, "导入失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enterImmersiveFullscreen()

        repo = ConfigRepository(this)
        bindViews()
        initPlayer()
        initTts()
        refreshQaList()
        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveFullscreen()
    }

    override fun onDestroy() {
        super.onDestroy()
        voiceEngine?.stop()
        ttsEngine.stop()
        fallbackVideoView.stopPlayback()
        exoPlayer.release()
    }

    private fun enterImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        fallbackVideoView = findViewById(R.id.fallbackVideoView)
        standbyView = findViewById(R.id.standbyView)
        subtitleContainer = findViewById(R.id.subtitleContainer)
        tvSubtitleMain = findViewById(R.id.tvSubtitleMain)
        tvSubtitleHint = findViewById(R.id.tvSubtitleHint)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        viewConsoleDot = findViewById(R.id.viewConsoleDot)
        tvConsoleState = findViewById(R.id.tvConsoleState)
        consoleOverlay = findViewById(R.id.consoleOverlay)

        btnNavRun = findViewById(R.id.btnNavRun)
        btnNavQa = findViewById(R.id.btnNavQa)
        pageRun = findViewById(R.id.pageRun)
        pageQa = findViewById(R.id.pageQa)
        tvConsoleRecognized = findViewById(R.id.tvConsoleRecognized)
        tvConsoleFeedback = findViewById(R.id.tvConsoleFeedback)
        etSimulateInput = findViewById(R.id.etSimulateInput)

        lvQaPairs = findViewById(R.id.lvQaPairs)
        etQaQuestion = findViewById(R.id.etQaQuestion)
        etQaSimilar = findViewById(R.id.etQaSimilar)
        etQaAnswer = findViewById(R.id.etQaAnswer)

        findViewById<View>(R.id.btnFloatingDot).setOnClickListener {
            consoleOverlay.visibility = if (consoleOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<Button>(R.id.btnHideConsole).setOnClickListener {
            consoleOverlay.visibility = View.GONE
        }
        findViewById<Button>(R.id.btnManualWake).setOnClickListener {
            voiceEngine?.triggerManualWake()
        }

        btnNavRun.setOnClickListener { switchConsoleTab("run") }
        btnNavQa.setOnClickListener { switchConsoleTab("qa") }

        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener {
            SettingsDialog.show(this, repo) {
                voiceEngine?.reloadKeywords()
            }
        }

        findViewById<Button>(R.id.btnExportCfg).setOnClickListener {
            val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
            exportLauncher.launch("语音助手配置备份_$ts.json")
        }
        findViewById<Button>(R.id.btnImportCfg).setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "*/*"))
        }

        findViewById<Button>(R.id.btnSendSimulate).setOnClickListener { submitSimulateText() }
        etSimulateInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitSimulateText()
                true
            } else false
        }

        lvQaPairs.setOnItemClickListener { _, _, position, _ ->
            val item = repo.config.qaPairs.getOrNull(position) ?: return@setOnItemClickListener
            etQaQuestion.setText(item.question)
            etQaSimilar.setText(item.similarQuestions.joinToString("，"))
            etQaAnswer.setText(item.answer)
        }

        findViewById<Button>(R.id.btnQaSave).setOnClickListener {
            val q = etQaQuestion.text.toString().trim()
            val ans = etQaAnswer.text.toString().trim()
            if (q.isEmpty() || ans.isEmpty()) {
                Toast.makeText(this, "请填写标准问和回复内容", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val sims = etQaSimilar.text.toString()
                .replace("，", ",")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            repo.config.qaPairs.removeAll { it.question == q }
            repo.config.qaPairs.add(QaPair(q, sims, ans))
            repo.save()
            refreshQaList()
            etQaQuestion.setText("")
            etQaSimilar.setText("")
            etQaAnswer.setText("")
            Toast.makeText(this, "问答对已保存", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnQaDelete).setOnClickListener {
            val q = etQaQuestion.text.toString().trim()
            if (q.isNotEmpty()) {
                repo.config.qaPairs.removeAll { it.question == q }
                repo.save()
                refreshQaList()
                etQaQuestion.setText("")
                etQaSimilar.setText("")
                etQaAnswer.setText("")
            }
        }

        findViewById<Button>(R.id.btnQaTest).setOnClickListener {
            val q = etQaQuestion.text.toString().trim()
            if (q.isNotEmpty()) handleRecognizedText(q)
        }
    }

    private fun switchConsoleTab(tab: String) {
        if (tab == "run") {
            pageRun.visibility = View.VISIBLE
            pageQa.visibility = View.GONE
            btnNavRun.setBackgroundColor(Color.parseColor("#0284C7"))
            btnNavRun.setTextColor(Color.WHITE)
            btnNavQa.setBackgroundColor(Color.parseColor("#1E293B"))
            btnNavQa.setTextColor(Color.parseColor("#CBD5E1"))
        } else {
            pageRun.visibility = View.GONE
            pageQa.visibility = View.VISIBLE
            btnNavQa.setBackgroundColor(Color.parseColor("#0284C7"))
            btnNavQa.setTextColor(Color.WHITE)
            btnNavRun.setBackgroundColor(Color.parseColor("#1E293B"))
            btnNavRun.setTextColor(Color.parseColor("#CBD5E1"))
        }
    }

    private fun refreshQaList() {
        val list = repo.config.qaPairs
        btnNavQa.text = "💬 问答对管理 (${list.size})"
        val display = list.map { qa ->
            val sim = if (qa.similarQuestions.isEmpty()) "" else " [${qa.similarQuestions.joinToString("/")}]"
            "${qa.question}$sim\n→ ${qa.answer}"
        }
        lvQaPairs.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, display)
    }

    private fun initPlayer() {
        // 开启解码器自动回退：硬解失败时自动切系统软解，提升高码率/特殊编码视频兼容性
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        exoPlayer = ExoPlayer.Builder(this, renderersFactory).build()
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val item = currentVideoItem ?: return
                val reason = error.errorCodeName
                runOnUiThread {
                    tvConsoleFeedback.text = "ExoPlayer不支持($reason)，已切到内置兼容播放器：${item.name}"
                    playWithFallbackVideoView(item)
                }
            }
        })
        playerView.player = exoPlayer

        fallbackVideoView.setOnPreparedListener { mp ->
            mp.isLooping = false
            fallbackVideoView.start()
        }
        fallbackVideoView.setOnErrorListener { _, what, extra ->
            val name = currentVideoItem?.name ?: ""
            tvConsoleFeedback.text = "视频编码暂不支持($what/$extra)：$name（建议转为标准 MP4/H.264）"
            showSubtitle(
                mainText = "该视频编码不支持：$name",
                mainColor = "#F87171",
                hintText = "错误码 $what/$extra · 建议用标准 H.264 MP4，或可接入全格式软解内核",
                autoHideMs = 6000L
            )
            true
        }
    }

    private fun initTts() {
        ttsEngine = OfflineTtsEngine(this) { isSpeaking ->
            voiceEngine?.setMuted(isSpeaking)
        }
        val warmups = mutableListOf(repo.config.wakeReply.ifBlank { "我在" })
        if (repo.config.fallbackReply.isNotBlank()) {
            warmups.add(repo.config.fallbackReply)
        }
        ttsEngine.start(warmups)
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startVoiceEngine()
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoiceEngine()
            } else {
                showSubtitle("未授予麦克风权限，无法语音唤醒", "#F87171", "请在系统设置中允许录音权限", 8000)
            }
        }
    }

    private fun startVoiceEngine() {
        if (voiceEngine != null) return
        val engine = OfflineVoiceEngine(
            context = this,
            configProvider = { repo.config },
            onStatusChange = { state, msg -> runOnUiThread { updateStatusUi(state, msg) } },
            onWake = { _ ->
                val reply = repo.config.wakeReply.trim()
                if (repo.config.ttsEnabled && reply.isNotEmpty()) {
                    ttsEngine.speak(reply)
                }
            },
            onTextRecognized = { text -> handleRecognizedText(text) }
        )
        voiceEngine = engine
        engine.start()
    }

    private fun updateStatusUi(state: String, message: String) {
        val colorHex = when (state) {
            "loading" -> "#F59E0B"
            "idle" -> "#22C55E"
            "listening" -> "#38BDF8"
            "recognizing" -> "#A855F7"
            "error" -> "#EF4444"
            else -> "#94A3B8"
        }
        val color = Color.parseColor(colorHex)
        viewStatusDot.setBackgroundColor(color)
        viewConsoleDot.setBackgroundColor(color)
        tvConsoleState.text = message

        when (state) {
            "loading" -> showSubtitle(message, "#FBBF24", "离线模型加载完成后将自动隐藏")
            "listening" -> showSubtitle("正在聆听，请说话...", "#38BDF8")
            "recognizing" -> showSubtitle("正在识别...", "#C084FC")
            "error" -> showSubtitle(message, "#F87171", autoHideMs = 8000)
            "idle" -> {
                if (tvSubtitleMain.text.toString().startsWith("正在加载")) {
                    val ws = repo.config.wakeWords.joinToString(" / ")
                    showSubtitle("已就绪，请喊「$ws」", "#4ADE80", "点击右下角小圆点可打开控制台", 3500)
                } else if (tvSubtitleMain.text.toString() in listOf("正在聆听，请说话...", "正在识别...")) {
                    subtitleContainer.visibility = View.GONE
                }
            }
        }
    }

    private fun submitSimulateText() {
        val text = etSimulateInput.text.toString().trim()
        if (text.isEmpty()) return
        etSimulateInput.setText("")
        handleRecognizedText(text)
    }

    private fun handleRecognizedText(text: String) {
        runOnUiThread {
            tvConsoleRecognized.text = text
            showSubtitle(text, "#FFFFFF", "正在查找并执行...")
        }
        Thread {
            val cfg = repo.config
            val cmd = CommandParser.parse(text, cfg)
            val (ok, feedback) = executeCommand(cmd)
            runOnUiThread {
                tvConsoleRecognized.text = text
                tvConsoleFeedback.text = feedback
                showSubtitle(
                    mainText = text,
                    mainColor = "#FFFFFF",
                    hintText = feedback,
                    autoHideMs = 6000L,
                    hintColor = if (ok) "#4ADE80" else "#FBBF24"
                )
            }
        }.start()
    }

    private fun executeCommand(cmd: com.voiceassistant.app.core.ParsedCommand): Pair<Boolean, String> {
        val cfg = repo.config
        when (cmd.action) {
            "play_video" -> {
                var videos = emptyList<VideoItem>()
                val label = cmd.industryName.ifBlank { cmd.keyword.ifBlank { "视频" } }
                if (cmd.industryName.isNotBlank()) {
                    val dir = File(cmd.targetDir)
                    if (dir.exists() && dir.isDirectory) {
                        videos = VideoScanner.scanDir(dir)
                    }
                    if (videos.isEmpty()) {
                        val kws = mutableListOf(cmd.industryName)
                        cfg.industries.firstOrNull { it.name.equals(cmd.industryName, ignoreCase = true) }
                            ?.aliases?.let { kws.addAll(it) }
                        videos = VideoScanner.searchByKeywords(this, cfg, kws)
                    }
                } else if (cmd.keyword.isNotBlank()) {
                    videos = VideoScanner.searchByKeywords(this, cfg, listOf(cmd.keyword))
                } else {
                    videos = VideoScanner.scanDir(File(cmd.targetDir))
                    if (videos.isEmpty()) {
                        videos = VideoScanner.scanAllVideos(this, cfg)
                    }
                }

                if (videos.isEmpty()) {
                    val msg = "未找到与「$label」相关的视频文件（请将视频放入 Movies 或 Download 目录）"
                    speakIfEnabled("没有找到${label}相关的视频")
                    return false to msg
                }

                val sorted = if (cmd.sortMode == "latest") {
                    videos.sortedByDescending { it.lastModified }
                } else videos

                currentPlaylist = sorted
                currentIndustry = label
                currentIndex = when {
                    cmd.sortMode == "random" -> Random.nextInt(sorted.size)
                    cmd.videoIndex != null -> (cmd.videoIndex - 1).coerceIn(0, sorted.lastIndex)
                    else -> 0
                }
                val chosen = currentPlaylist[currentIndex]
                playVideoFullscreen(chosen)
                speakIfEnabled("正在播放${label}视频")
                return true to "正在全屏播放 [$label] (${currentIndex + 1}/${sorted.size})：${chosen.name}"
            }

            "next_video" -> {
                if (currentPlaylist.isEmpty()) return false to "当前没有正在播放的视频列表"
                currentIndex = (currentIndex + 1) % currentPlaylist.size
                val chosen = currentPlaylist[currentIndex]
                playVideoFullscreen(chosen)
                speakIfEnabled("已切换下一个视频")
                return true to "切换下一个 [$currentIndustry]：${chosen.name}"
            }

            "prev_video" -> {
                if (currentPlaylist.isEmpty()) return false to "当前没有正在播放的视频列表"
                currentIndex = (currentIndex - 1 + currentPlaylist.size) % currentPlaylist.size
                val chosen = currentPlaylist[currentIndex]
                playVideoFullscreen(chosen)
                speakIfEnabled("已切换上一个视频")
                return true to "切换上一个 [$currentIndustry]：${chosen.name}"
            }

            "play_pause" -> {
                runOnUiThread {
                    if (usingFallbackVideoView) {
                        if (fallbackVideoView.isPlaying) fallbackVideoView.pause() else fallbackVideoView.start()
                    } else {
                        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                    }
                }
                return true to "已执行：暂停 / 继续播放"
            }

            "fullscreen" -> {
                runOnUiThread { enterImmersiveFullscreen() }
                return true to "已执行：全屏播放"
            }

            "exit_fullscreen" -> {
                return true to "当前为展厅全屏模式"
            }

            "forward" -> {
                runOnUiThread {
                    if (usingFallbackVideoView) {
                        fallbackVideoView.seekTo(fallbackVideoView.currentPosition + 10_000)
                    } else {
                        exoPlayer.seekTo(exoPlayer.currentPosition + 10_000L)
                    }
                }
                return true to "已执行：快进 10 秒"
            }

            "backward" -> {
                runOnUiThread {
                    if (usingFallbackVideoView) {
                        fallbackVideoView.seekTo(maxOf(0, fallbackVideoView.currentPosition - 10_000))
                    } else {
                        exoPlayer.seekTo(maxOf(0L, exoPlayer.currentPosition - 10_000L))
                    }
                }
                return true to "已执行：快退 10 秒"
            }

            "volume_up" -> {
                adjustVolume(AudioManager.ADJUST_RAISE)
                return true to "已执行：调高音量"
            }

            "volume_down" -> {
                adjustVolume(AudioManager.ADJUST_LOWER)
                return true to "已执行：调低音量"
            }

            "mute" -> {
                adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE)
                return true to "已执行：静音 / 取消静音"
            }

            "close_video" -> {
                runOnUiThread {
                    exoPlayer.stop()
                    fallbackVideoView.stopPlayback()
                    usingFallbackVideoView = false
                    playerView.visibility = View.GONE
                    fallbackVideoView.visibility = View.GONE
                    standbyView.visibility = View.VISIBLE
                }
                speakIfEnabled("已关闭视频")
                return true to "已关闭当前视频"
            }

            "qa_reply" -> {
                speakIfEnabled(cmd.qaAnswer)
                return true to cmd.qaAnswer
            }

            else -> {
                val fb = cfg.fallbackReply.ifBlank { "抱歉，我暂时没有对应的操作。" }
                speakIfEnabled(fb)
                return false to fb
            }
        }
    }

    /**
     * 先停止上一个视频，再全屏无缝播放新视频（展厅大屏核心体验，全程留在 APP 内保持语音控制）
     */
    private fun playVideoFullscreen(item: VideoItem) {
        currentVideoItem = item
        runOnUiThread {
            consoleOverlay.visibility = View.GONE
            enterImmersiveFullscreen()
            fallbackVideoView.stopPlayback()
            fallbackVideoView.visibility = View.GONE
            usingFallbackVideoView = false

            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            exoPlayer.setMediaItem(MediaItem.fromUri(item.uri))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            standbyView.visibility = View.GONE
            playerView.visibility = View.VISIBLE
        }
    }

    /**
     * APP 内部兜底播放器（系统原生 MediaPlayer）：绝不跳转外部应用，全程继续支持语音唤醒、暂停、快进与切视频
     */
    private fun playWithFallbackVideoView(item: VideoItem) {
        usingFallbackVideoView = true
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        playerView.visibility = View.GONE
        standbyView.visibility = View.GONE
        fallbackVideoView.visibility = View.VISIBLE
        fallbackVideoView.setVideoURI(item.uri)
        fallbackVideoView.start()
    }

    private fun adjustVolume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun speakIfEnabled(text: String) {
        if (repo.config.ttsEnabled && text.isNotBlank()) {
            ttsEngine.speak(text)
        }
    }

    private fun showSubtitle(
        mainText: String,
        mainColor: String = "#FFFFFF",
        hintText: String = "",
        autoHideMs: Long = 0L,
        hintColor: String = "#94A3B8"
    ) {
        hideSubtitleRunnable?.let { mainHandler.removeCallbacks(it) }
        hideSubtitleRunnable = null

        tvSubtitleMain.text = mainText
        tvSubtitleMain.setTextColor(Color.parseColor(mainColor))
        if (hintText.isNotBlank()) {
            tvSubtitleHint.text = hintText
            tvSubtitleHint.setTextColor(Color.parseColor(hintColor))
            tvSubtitleHint.visibility = View.VISIBLE
        } else {
            tvSubtitleHint.visibility = View.GONE
        }
        subtitleContainer.visibility = View.VISIBLE

        if (autoHideMs > 0L) {
            val r = Runnable { subtitleContainer.visibility = View.GONE }
            hideSubtitleRunnable = r
            mainHandler.postDelayed(r, autoHideMs)
        }
    }
}
