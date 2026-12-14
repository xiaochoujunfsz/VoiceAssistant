package com.voiceassistant.app.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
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
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.voiceassistant.app.R
import com.voiceassistant.app.core.AudioDevices
import com.voiceassistant.app.core.CommandParser
import com.voiceassistant.app.core.ParsedCommand
import com.voiceassistant.app.core.QuestionIndex
import com.voiceassistant.app.core.FloatingMascotService
import com.voiceassistant.app.core.FloatingOverlayBridge
import com.voiceassistant.app.core.OfflineTtsEngine
import com.voiceassistant.app.core.OfflineVoiceEngine
import com.voiceassistant.app.core.QaExcelImporter
import com.voiceassistant.app.core.TtsRefRingBuffer
import com.voiceassistant.app.core.VideoItem
import com.voiceassistant.app.core.VideoScanner
import com.voiceassistant.app.model.AppConfig
import com.voiceassistant.app.model.ConfigRepository
import com.voiceassistant.app.model.IndustryConfig
import com.voiceassistant.app.model.QaPair
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var repo: ConfigRepository
    private val ttsRefBuffer = TtsRefRingBuffer()
    private lateinit var ttsEngine: OfflineTtsEngine
    private var voiceEngine: OfflineVoiceEngine? = null
    private lateinit var exoPlayer: ExoPlayer
    private val parser = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VoiceCommandParser").apply { isDaemon = true }
    }
    private val commandExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VoiceCommandThread").apply { isDaemon = true }
    }
    private val videoRefresh = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "VideoIndexRefresh").apply { isDaemon = true }
    }
    private val commandRevision = AtomicLong()
    private val playbackRequests = setOf("play_video", "next_video", "prev_video")
    @Volatile private var closed = false
    @Volatile private var questionIndex = QuestionIndex(emptyList())
    private val questionHistory = ArrayDeque<String>()
    private var videoVolume = 1f
    private var videoMuted = false
    private var speaking = false
    private var immersive = true
    private var fallbackPlayer: MediaPlayer? = null

    private lateinit var playerView: PlayerView
    private lateinit var fallbackVideoView: VideoView
    private var usingFallbackVideoView: Boolean = false
    private lateinit var standbyView: View
    private lateinit var digitalHumanView: DigitalHumanView
    private lateinit var tvStandbySub: TextView
    private lateinit var subtitleContainer: LinearLayout
    private lateinit var tvSubtitleMain: TextView
    private lateinit var tvSubtitleHint: TextView
    private lateinit var viewStatusDot: View
    private lateinit var viewConsoleDot: View
    private lateinit var tvConsoleState: TextView
    private lateinit var consoleOverlay: FrameLayout

    private lateinit var btnNavRun: Button
    private lateinit var btnNavQa: Button
    private lateinit var btnNavIndustry: Button
    private lateinit var pageRun: View
    private lateinit var pageQa: View
    private lateinit var pageIndustry: View
    private lateinit var tvConsoleRecognized: TextView
    private lateinit var tvConsoleFeedback: TextView
    private lateinit var etSimulateInput: EditText

    private lateinit var lvQaPairs: ListView
    private lateinit var tvQaCacheStatus: TextView
    private lateinit var etQaQuestion: EditText
    private lateinit var etQaSimilar: EditText
    private lateinit var etQaAnswer: EditText

    private lateinit var lvIndustries: ListView
    private lateinit var etIndName: EditText
    private lateinit var etIndAliases: EditText
    private lateinit var etIndPath: EditText

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hideSubtitleRunnable: Runnable? = null

    private var currentPlaylist: List<VideoItem> = emptyList()
    private var currentVideoItem: VideoItem? = null
    private var currentIndex: Int = -1
    private var currentIndustry: String = ""

    private var overlayPromptShown: Boolean = false
    private var initialAutoMinimized: Boolean = false
    private var lastVoiceState: String = "loading"
    private var lastSubtitleMain: String = ""

    companion object {
        const val EXTRA_OPEN_FULL_UI = "open_full_ui"
        const val EXTRA_FOR_VIDEO = "for_video"
        @Volatile
        private var crashRecorderInstalled = false
    }

    private fun installCrashRecorder() {
        if (crashRecorderInstalled) return
        crashRecorderInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val crashFile = File(applicationContext.filesDir, "last_crash.txt")
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val content = "[$ts] Thread=${thread.name}\n${sw}"
                crashFile.writeText(content.take(12_000), Charsets.UTF_8)
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun lastCrashFile(): File = File(filesDir, "last_crash.txt")

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(repo.exportJsonString().toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "配置已导出成功", Toast.LENGTH_LONG).show()
            } catch (e: Throwable) {
                Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importConfigUri(uri)
        }
    }

    private val importGetContentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            importConfigUri(uri)
        }
    }

    private val pickDirLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val resolved = resolveTreeUriToPath(uri)
            if (resolved != null) {
                etIndPath.setText(resolved)
            } else {
                Toast.makeText(this, "已选择目录，请确认路径格式", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val qaExcelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importQaExcelUri(uri)
        }
    }

    private val qaExcelGetContentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            importQaExcelUri(uri)
        }
    }

    @UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecorder()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enterImmersiveFullscreen()

        repo = ConfigRepository(this)
        bindViews()
        setupFloatingBridge()
        setupBackBehavior()
        initPlayer()
        initTts()
        refreshQaList()
        refreshIndustryList()
        requestNeededPermissions()
        videoRefresh.scheduleWithFixedDelay({
            runCatching { VideoScanner.scanAllVideos(applicationContext, repo.config) }
        }, 0, 15, TimeUnit.SECONDS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val forVideo = intent.getBooleanExtra(EXTRA_FOR_VIDEO, false)
        val openFull = intent.getBooleanExtra(EXTRA_OPEN_FULL_UI, false)
        if (forVideo) {
            consoleOverlay.visibility = View.GONE
            FloatingOverlayBridge.isConsoleVisible = false
        } else if (openFull || intent.action == Intent.ACTION_MAIN) {
            consoleOverlay.visibility = View.VISIBLE
            consoleOverlay.bringToFront()
            FloatingOverlayBridge.isConsoleVisible = true
        }
    }

    override fun onResume() {
        super.onResume()
        FloatingOverlayBridge.isActivityForeground = true
        setImmersiveFullscreen(immersive)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ensureFloatingOverlayIfPermitted(
                autoMinimizeOnFirstLaunch = !initialAutoMinimized && consoleOverlay.visibility != View.VISIBLE && !isVideoPlayingNow()
            )
        }
    }

    override fun onPause() {
        super.onPause()
        FloatingOverlayBridge.isActivityForeground = false
    }

    override fun onDestroy() {
        closed = true
        parser.shutdownNow()
        commandExecutor.shutdownNow()
        videoRefresh.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        FloatingOverlayBridge.onMascotTap = null
        FloatingOverlayBridge.onMascotLongPress = null
        FloatingMascotService.stop(this)
        voiceEngine?.stop()
        ttsEngine.stop()
        fallbackVideoView.stopPlayback()
        exoPlayer.release()
    }

    private fun isVideoPlayingNow(): Boolean {
        return playerView.visibility == View.VISIBLE || fallbackVideoView.visibility == View.VISIBLE
    }

    private fun setupBackBehavior() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    consoleOverlay.visibility == View.VISIBLE -> collapseToCorner()
                    isVideoPlayingNow() -> cancelPlayback()
                    FloatingOverlayBridge.isOverlayRunning -> moveTaskToBack(true)
                    else -> moveTaskToBack(true)
                }
            }
        })
    }

    private fun setupFloatingBridge() {
        FloatingOverlayBridge.onMascotTap = {
            runOnUiThread {
                if (FloatingOverlayBridge.isActivityForeground && consoleOverlay.visibility == View.VISIBLE) {
                    collapseToCorner()
                } else if (FloatingOverlayBridge.isActivityForeground) {
                    consoleOverlay.visibility = View.VISIBLE
                    consoleOverlay.bringToFront()
                    FloatingOverlayBridge.isConsoleVisible = true
                } else {
                    FloatingOverlayBridge.bringMainActivityToFront(this, openFullUi = true)
                }
            }
        }
        FloatingOverlayBridge.onMascotLongPress = {
            runOnUiThread {
                ttsEngine.stopSpeaking()
                voiceEngine?.triggerManualWake()
            }
        }
    }

    private fun ensureFloatingOverlayIfPermitted(autoMinimizeOnFirstLaunch: Boolean) {
        if (Settings.canDrawOverlays(this)) {
            FloatingMascotService.start(this)
            // 已启用全局桌面悬浮小数字人，隐藏应用内重复视图，确保屏幕上始终只有一个左下角小数字人
            digitalHumanView.visibility = View.GONE
            subtitleContainer.visibility = View.GONE
            mainHandler.postDelayed({
                FloatingOverlayBridge.updateState(lastVoiceState)
                if (lastVoiceState == "loading") {
                    FloatingOverlayBridge.showSubtitle(
                        "正在加载离线语音模型...",
                        "#FBBF24",
                        "加载完成后将自动隐藏"
                    )
                }
            }, 180L)

            if (autoMinimizeOnFirstLaunch) {
                initialAutoMinimized = true
                mainHandler.postDelayed({
                    if (!isFinishing && consoleOverlay.visibility != View.VISIBLE && !isVideoPlayingNow()) {
                        moveTaskToBack(true)
                    }
                }, 280L)
            }
        } else {
            digitalHumanView.visibility = View.VISIBLE
            if (!overlayPromptShown) {
                overlayPromptShown = true
                AlertDialog.Builder(this)
                    .setTitle("开启桌面左下角小数字人")
                    .setMessage(
                        "开启「显示在其他应用上层」悬浮窗权限后，即可与 Windows 版完全一致：\n\n" +
                            "• 默认只在桌面左下角显示一个透明小数字人，不遮挡桌面和其他软件\n" +
                            "• 单击小数字人展开全界面，点「收起到左下角」自动退回桌面\n" +
                            "• 随时语音唤醒，播放视频自动弹全屏，播完自动回到桌面\n\n" +
                            "提示：该权限在「特殊应用权限」中（不在「应用权限」里）。\n" +
                            "点击下方按钮跳转到应用列表后，请点选「离线语音视频助手」并打开开关。"
                    )
                    .setPositiveButton("去开启悬浮窗权限") { _, _ ->
                        try {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                            startActivity(intent)
                        } catch (_: Exception) {
                            try {
                                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                            } catch (_: Exception) {
                                Toast.makeText(
                                    this,
                                    "请到系统设置 → 应用 → 特殊应用权限 → 显示在其他应用的上层 中开启",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton("先在应用内使用", null)
                    .show()
            }
        }
    }

    private fun collapseToCorner() {
        consoleOverlay.visibility = View.GONE
        FloatingOverlayBridge.isConsoleVisible = false
        if (FloatingOverlayBridge.isOverlayRunning && !isVideoPlayingNow()) {
            moveTaskToBack(true)
        }
    }

    private fun enterImmersiveFullscreen() = setImmersiveFullscreen(true)

    private fun setImmersiveFullscreen(enabled: Boolean) {
        immersive = enabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                val bars = WindowInsets.Type.systemBars()
                if (enabled) ctrl.hide(bars) else ctrl.show(bars)
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (!enabled) 0 else (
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
        digitalHumanView = findViewById(R.id.digitalHumanView)
        tvStandbySub = findViewById(R.id.tvStandbySub)
        digitalHumanView.setOnClickListener {
            toggleFullConsole()
        }
        digitalHumanView.setOnLongClickListener {
            ttsEngine.stopSpeaking()
            voiceEngine?.triggerManualWake()
            true
        }
        subtitleContainer = findViewById(R.id.subtitleContainer)
        tvSubtitleMain = findViewById(R.id.tvSubtitleMain)
        tvSubtitleHint = findViewById(R.id.tvSubtitleHint)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        viewConsoleDot = findViewById(R.id.viewConsoleDot)
        tvConsoleState = findViewById(R.id.tvConsoleState)
        consoleOverlay = findViewById(R.id.consoleOverlay)

        btnNavRun = findViewById(R.id.btnNavRun)
        btnNavQa = findViewById(R.id.btnNavQa)
        btnNavIndustry = findViewById(R.id.btnNavIndustry)
        pageRun = findViewById(R.id.pageRun)
        pageQa = findViewById(R.id.pageQa)
        pageIndustry = findViewById(R.id.pageIndustry)
        tvConsoleRecognized = findViewById(R.id.tvConsoleRecognized)
        tvConsoleFeedback = findViewById(R.id.tvConsoleFeedback)
        etSimulateInput = findViewById(R.id.etSimulateInput)

        lvQaPairs = findViewById(R.id.lvQaPairs)
        tvQaCacheStatus = findViewById(R.id.tvQaCacheStatus)
        etQaQuestion = findViewById(R.id.etQaQuestion)
        etQaSimilar = findViewById(R.id.etQaSimilar)
        etQaAnswer = findViewById(R.id.etQaAnswer)

        lvIndustries = findViewById(R.id.lvIndustries)
        etIndName = findViewById(R.id.etIndName)
        etIndAliases = findViewById(R.id.etIndAliases)
        etIndPath = findViewById(R.id.etIndPath)

        findViewById<View>(R.id.btnFloatingDot).setOnClickListener {
            toggleFullConsole()
        }
        findViewById<Button>(R.id.btnHideConsole).setOnClickListener {
            collapseToCorner()
        }
        findViewById<Button>(R.id.btnExitApp).setOnClickListener {
            FloatingMascotService.stop(this)
            voiceEngine?.stop()
            ttsEngine.stop()
            finishAndRemoveTask()
        }
        findViewById<Button>(R.id.btnCloseVideo).setOnClickListener {
            cancelPlayback()
            consoleOverlay.visibility = View.GONE
            FloatingOverlayBridge.isConsoleVisible = false
        }
        findViewById<Button>(R.id.btnManualWake).setOnClickListener {
            ttsEngine.stopSpeaking()
            voiceEngine?.triggerManualWake()
        }

        btnNavRun.setOnClickListener { switchConsoleTab("run") }
        btnNavQa.setOnClickListener { switchConsoleTab("qa") }
        btnNavIndustry.setOnClickListener { switchConsoleTab("industry") }

        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener {
            SettingsDialog.show(
                context = this,
                repo = repo,
                onPreviewVoice = { sid, spd ->
                    ttsEngine.updateVoiceParams(sid, spd)
                    ttsEngine.speak("您好，欢迎光临展厅，正在为您演示当前语音音色效果。")
                },
                onSaved = ::applyVoiceSettings,
                onCancelled = {
                    ttsEngine.updateVoiceParams(repo.config.ttsSpeakerId, repo.config.ttsSpeed)
                }
            )
        }

        findViewById<Button>(R.id.btnExportCfg).setOnClickListener {
            launchConfigExport()
        }
        findViewById<Button>(R.id.btnImportCfg).setOnClickListener {
            launchConfigImport()
        }

        findViewById<Button>(R.id.btnVoiceDiagnostics).setOnClickListener { showVoiceDiagnostics() }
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
            ttsEngine.prewarmTexts(listOf(ans), reset = false)
            etQaQuestion.setText("")
            etQaSimilar.setText("")
            etQaAnswer.setText("")
            Toast.makeText(this, "问答对已保存（后台自动缓存语音）", Toast.LENGTH_SHORT).show()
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

        val btnQaImport = findViewById<Button>(R.id.btnQaImportExcel)
        btnQaImport.setOnClickListener {
            showLocalFilePickerDialog(
                title = "从本机 / U 盘选择问答对表格",
                extensions = setOf("xlsx", "csv"),
                onFilePicked = ::importQaExcelFile
            )
        }
        btnQaImport.setOnLongClickListener {
            launchQaExcelImport()
            true
        }

        // 行业与目录自定义映射
        lvIndustries.setOnItemClickListener { _, _, position, _ ->
            val item = repo.config.industries.getOrNull(position) ?: return@setOnItemClickListener
            etIndName.setText(item.name)
            etIndAliases.setText(item.aliases.joinToString("，"))
            etIndPath.setText(item.path)
        }

        findViewById<Button>(R.id.btnIndPickDir).setOnClickListener {
            try {
                pickDirLauncher.launch(null)
            } catch (_: Exception) {
                Toast.makeText(this, "当前大屏不支持系统目录选择器，请直接手动输入视频目录路径", Toast.LENGTH_LONG).show()
            }
        }

        findViewById<Button>(R.id.btnIndSave).setOnClickListener {
            val name = etIndName.text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, "请填写行业名称", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val aliases = etIndAliases.text.toString()
                .replace("，", ",")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            val path = etIndPath.text.toString().trim()
            repo.config.industries = (repo.config.industries.filterNot { it.name.equals(name, ignoreCase = true) } +
                IndustryConfig(name, aliases, path)).toMutableList()
            repo.save()
            refreshIndustryList()
            etIndName.setText("")
            etIndAliases.setText("")
            etIndPath.setText("")
            Toast.makeText(this, "行业映射已保存", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnIndDelete).setOnClickListener {
            val name = etIndName.text.toString().trim()
            if (name.isNotEmpty()) {
                repo.config.industries = repo.config.industries.filterNot { it.name.equals(name, ignoreCase = true) }.toMutableList()
                repo.save()
                refreshIndustryList()
                etIndName.setText("")
                etIndAliases.setText("")
                etIndPath.setText("")
            }
        }

        findViewById<Button>(R.id.btnIndTest).setOnClickListener {
            val name = etIndName.text.toString().trim()
            if (name.isNotEmpty()) handleRecognizedText("帮我播放${name}视频")
        }

        findViewById<Button>(R.id.btnIndDiagnose).setOnClickListener {
            showVideoDiagnosticsDialog()
        }
    }

    private fun toggleFullConsole() {
        if (consoleOverlay.visibility == View.VISIBLE) {
            collapseToCorner()
        } else {
            consoleOverlay.visibility = View.VISIBLE
            consoleOverlay.bringToFront()
            FloatingOverlayBridge.isConsoleVisible = true
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun launchQaExcelImport() {
        val mimeTypes = arrayOf(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "text/csv",
            "text/comma-separated-values",
            "application/vnd.ms-excel",
            "*/*"
        )
        try {
            qaExcelLauncher.launch(mimeTypes)
            return
        } catch (_: Exception) {
        }
        try {
            qaExcelGetContentLauncher.launch("*/*")
            return
        } catch (_: Exception) {
        }
        // 大屏裁剪掉系统文件选择器时，自动改用内置本机/U盘文件扫描选择器，避免 ActivityNotFoundException 闪退
        showLocalFilePickerDialog(
            title = "从本机 / U 盘选择问答对表格",
            extensions = setOf("xlsx", "csv"),
            onFilePicked = ::importQaExcelFile
        )
    }

    private fun launchConfigImport() {
        try {
            importLauncher.launch(arrayOf("application/json", "*/*"))
            return
        } catch (_: Exception) {
        }
        try {
            importGetContentLauncher.launch("*/*")
            return
        } catch (_: Exception) {
        }
        showLocalFilePickerDialog(
            title = "从本机 / U 盘选择配置备份 (.json)",
            extensions = setOf("json"),
            onFilePicked = ::importConfigFile
        )
    }

    private fun launchConfigExport() {
        val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        val fileName = "语音助手配置备份_$ts.json"
        try {
            exportLauncher.launch(fileName)
            return
        } catch (_: Exception) {
        }
        try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                .takeIf { it.exists() && it.canWrite() }
                ?: getExternalFilesDir(null)
                ?: filesDir
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            outFile.writeText(repo.exportJsonString(), Charsets.UTF_8)
            AlertDialog.Builder(this)
                .setTitle("配置已导出")
                .setMessage("当前大屏无系统文件保存器，已自动保存到：\n\n${outFile.absolutePath}")
                .setPositiveButton("确定", null)
                .show()
        } catch (e: Throwable) {
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importConfigUri(uri: Uri) {
        try {
            val jsonStr = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IllegalStateException("无法读取文件内容")
            applyImportedConfigJson(jsonStr)
        } catch (e: Throwable) {
            Toast.makeText(this, "导入失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importConfigFile(file: File) {
        try {
            applyImportedConfigJson(file.readText(Charsets.UTF_8))
        } catch (e: Throwable) {
            Toast.makeText(this, "导入失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun applyImportedConfigJson(jsonStr: String) {
        val imported = repo.importFromJsonString(jsonStr)
        refreshQaList()
        refreshIndustryList()
        applyVoiceSettings()
        Toast.makeText(
            this,
            "导入成功！唤醒词：${imported.wakeWords.joinToString("/")}，行业：${imported.industries.size}个，问答对：${imported.qaPairs.size}条",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun showLocalFilePickerDialog(
        title: String,
        extensions: Set<String>,
        onFilePicked: (File) -> Unit
    ) {
        Toast.makeText(this, "正在扫描本机与 U 盘文件...", Toast.LENGTH_SHORT).show()
        Thread {
            val found = scanLocalFilesByExt(extensions)
            val needAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()
            runOnUiThread {
                if (closed || isFinishing || isDestroyed) return@runOnUiThread
                val builder = AlertDialog.Builder(this)
                    .setTitle(title)
                    .setNegativeButton("取消", null)
                    .setNeutralButton("手动输入路径") { _, _ ->
                        promptManualFilePath(title, onFilePicked)
                    }
                if (found.isEmpty()) {
                    val extText = extensions.joinToString(" / ") { ".$it" }
                    val hint = if (needAllFiles) {
                        "未扫描到 $extText 文件。\n\n请将文件放在「Download / Documents」或 U 盘目录中，并建议开启「所有文件访问权限」后再试，也可点「手动输入路径」。"
                    } else {
                        "未扫描到 $extText 文件。\n\n请确认文件已放入本机「Download / Documents」或外接 U 盘，也可点「手动输入路径」。"
                    }
                    builder.setMessage(hint)
                    if (needAllFiles) {
                        builder.setPositiveButton("去开启所有文件权限") { _, _ -> openAllFilesAccessSettings() }
                    }
                } else {
                    val labels = found.map { "${it.name}\n${it.parent ?: ""}" }.toTypedArray()
                    builder.setItems(labels) { _, which ->
                        found.getOrNull(which)?.let(onFilePicked)
                    }
                }
                builder.show()
            }
        }.start()
    }

    private fun promptManualFilePath(title: String, onFilePicked: (File) -> Unit) {
        val input = EditText(this).apply {
            hint = "/sdcard/Download/问答对.xlsx"
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle("$title（手动路径）")
            .setView(input)
            .setPositiveButton("导入") { _, _ ->
                val path = input.text.toString().trim()
                val file = File(path)
                if (path.isEmpty() || !file.exists() || !file.isFile) {
                    Toast.makeText(this, "文件不存在或无法访问：$path", Toast.LENGTH_LONG).show()
                } else {
                    onFilePicked(file)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun scanLocalFilesByExt(extensions: Set<String>): List<File> {
        val roots = LinkedHashSet<File>()
        roots.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
        roots.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS))
        roots.add(Environment.getExternalStorageDirectory())
        getExternalFilesDir(null)?.let { roots.add(it) }
        roots.addAll(VideoScanner.getSearchRoots(this, repo.config))

        val seen = HashSet<String>()
        val results = mutableListOf<File>()
        val deadline = System.currentTimeMillis() + 2500L
        var visited = 0

        fun walk(dir: File, depth: Int) {
            if (depth > 3 || visited >= 3000 || results.size >= 120 || System.currentTimeMillis() > deadline) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (visited >= 3000 || results.size >= 120 || System.currentTimeMillis() > deadline) return
                visited++
                val nameLower = child.name.lowercase()
                if (child.isDirectory) {
                    if (!nameLower.startsWith(".") && nameLower != "android" && nameLower != "cache") {
                        walk(child, depth + 1)
                    }
                } else if (child.isFile) {
                    if (child.extension.lowercase() in extensions) {
                        val key = runCatching { child.canonicalPath.lowercase() }.getOrElse { child.absolutePath.lowercase() }
                        if (seen.add(key)) {
                            results.add(child)
                        }
                    }
                }
            }
        }

        val visitedRoots = HashSet<String>()
        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            val rk = runCatching { root.canonicalPath.lowercase() }.getOrElse { root.absolutePath.lowercase() }
            if (!visitedRoots.add(rk)) continue
            val startDepth = if (root.absolutePath == Environment.getExternalStorageDirectory().absolutePath) 1 else 0
            walk(root, startDepth)
        }
        return results.sortedByDescending { it.lastModified() }
    }

    private fun importQaExcelUri(uri: Uri) {
        val fileName = queryDisplayName(uri)
        Toast.makeText(this, "正在解析 Excel/CSV 问答对...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val parsed = contentResolver.openInputStream(uri)?.use { stream ->
                    QaExcelImporter.parse(stream, fileName)
                } ?: throw IllegalStateException("无法读取所选文件，请确认文件权限或复制到 Download 目录后重试")
                runOnUiThread { handleParsedQaResult(parsed) }
            } catch (e: Throwable) {
                runOnUiThread { handleQaImportFailure(e) }
            }
        }.start()
    }

    private fun importQaExcelFile(file: File) {
        Toast.makeText(this, "正在解析 ${file.name}...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val parsed = QaExcelImporter.parseFile(file)
                runOnUiThread { handleParsedQaResult(parsed) }
            } catch (e: Throwable) {
                runOnUiThread { handleQaImportFailure(e) }
            }
        }.start()
    }

    private fun handleParsedQaResult(parsed: QaExcelImporter.ImportResult) {
        if (closed || isFinishing || isDestroyed) return
        if (parsed.pairs.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("未识别到有效问答对")
                .setMessage(
                    "请确认表格为 .xlsx 或 .csv 格式，且列结构如下：\n\n" +
                        "• 3列格式：标准问 | 相似问（逗号分隔） | 回复内容\n" +
                        "• 2列格式：标准问 | 回复内容\n\n" +
                        "首行表头会自动识别并跳过。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val skipHint = if (parsed.skippedRows > 0) "（已跳过 ${parsed.skippedRows} 行空/无效行）" else ""
        AlertDialog.Builder(this)
            .setTitle("批量导入问答对")
            .setMessage("成功解析到 ${parsed.pairs.size} 条问答对$skipHint。\n\n请选择导入方式：")
            .setPositiveButton("合并导入（推荐）") { _, _ ->
                try {
                    var updated = 0
                    var added = 0
                    for (item in parsed.pairs) {
                        val idx = repo.config.qaPairs.indexOfFirst { it.question == item.question }
                        if (idx >= 0) {
                            repo.config.qaPairs[idx] = item
                            updated++
                        } else {
                            repo.config.qaPairs.add(item)
                            added++
                        }
                    }
                    repo.save()
                    refreshQaList()
                    ttsEngine.prewarmTexts(collectPrewarmTexts(), reset = true)
                    Toast.makeText(
                        this,
                        "Excel 合并导入完成：新增 $added 条，更新 $updated 条（后台自动缓存语音，完成后 0 延迟秒播）",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, "保存问答对失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("覆盖全部") { _, _ ->
                try {
                    repo.config.qaPairs.clear()
                    repo.config.qaPairs.addAll(parsed.pairs)
                    repo.save()
                    refreshQaList()
                    ttsEngine.prewarmTexts(collectPrewarmTexts(), reset = true)
                    Toast.makeText(
                        this,
                        "Excel 覆盖导入完成：共 ${repo.config.qaPairs.size} 条（后台自动缓存语音，完成后 0 延迟秒播）",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, "保存问答对失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun handleQaImportFailure(e: Throwable) {
        if (closed || isFinishing || isDestroyed) return
        val reason = if (e is OutOfMemoryError) {
            "表格文件体积过大或包含大量空白格式行/列，内存不足"
        } else {
            e.message ?: e.javaClass.simpleName
        }
        AlertDialog.Builder(this)
            .setTitle("Excel 导入失败")
            .setMessage("文件解析出错：$reason\n\n请确认使用标准 .xlsx（新版 Excel）或 .csv 格式。")
            .setPositiveButton("确定", null)
            .show()
    }

    private fun showVideoDiagnosticsDialog() {
        Toast.makeText(this, "正在扫描本机与外接 U 盘视频...", Toast.LENGTH_SHORT).show()
        Thread {
            VideoScanner.invalidate()
            val report = VideoScanner.buildDiagnostics(this, repo.config)
            val needAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()
            runOnUiThread {
                if (closed || isFinishing || isDestroyed) return@runOnUiThread
                val builder = AlertDialog.Builder(this)
                    .setTitle("大屏视频扫描诊断")
                    .setMessage(report)
                    .setNegativeButton("关闭", null)
                if (needAllFiles) {
                    builder.setPositiveButton("去开启所有文件权限") { _, _ ->
                        openAllFilesAccessSettings()
                    }
                }
                builder.show()
            }
        }.start()
    }

    private fun refreshVideos() {
        VideoScanner.invalidate()
        try {
            videoRefresh.execute { runCatching { VideoScanner.scanAllVideos(applicationContext, repo.config) } }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun applyVoiceSettings() {
        ttsEngine.updateVoiceParams(repo.config.ttsSpeakerId, repo.config.ttsSpeed)
        ttsEngine.prewarmTexts(collectPrewarmTexts(), reset = true)
        val engine = voiceEngine
        if (engine != null && engine.isRunning) {
            engine.reloadKeywords()
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            voiceEngine = null
            startVoiceEngine()
        }
        refreshVideos()
        updateVideoVolume()
    }

    private fun showVoiceDiagnostics() {
        val voice = voiceEngine
        val crashFile = lastCrashFile()
        val hasCrash = crashFile.exists() && crashFile.length() > 0
        val crashHint = if (hasCrash) {
            runCatching { crashFile.readLines(Charsets.UTF_8).take(2).joinToString(" | ") }.getOrDefault("有崩溃记录")
        } else {
            "无"
        }
        val summary = """
            当前麦克风  ${voice?.currentInput ?: "未打开"}
            麦克风状态  ${voice?.micDiagnostic ?: "未启动"}
            检测输入设备  ${AudioDevices.describeInputs(this)}
            播报输出  ${ttsEngine.currentOutput}
            最近一次识别  ${voice?.lastAsrMs ?: 0} ms
            估计回声衰减  ${String.format(Locale.ROOT, "%.1f", voice?.echoAttenuationDb ?: 0f)} dB
            问句索引  ${questionIndex.size}
            视频索引  ${VideoScanner.indexedCount}
            上次闪退记录  $crashHint
        """.trimIndent()
        val builder = AlertDialog.Builder(this)
            .setTitle("语音与诊断")
            .setMessage(summary)
            .setPositiveButton("问答记录") { _, _ ->
                val records = synchronized(questionHistory) { questionHistory.toTypedArray() }
                val dialog = AlertDialog.Builder(this).setTitle("本次问答记录").setNegativeButton("关闭", null)
                if (records.isEmpty()) dialog.setMessage("暂无记录") else dialog.setItems(records, null)
                dialog.setNeutralButton("清空记录") { _, _ ->
                    synchronized(questionHistory) { questionHistory.clear() }
                }
                dialog.show()
            }
            .setNegativeButton("关闭", null)
        if (hasCrash) {
            builder.setNeutralButton("查看闪退日志") { _, _ ->
                val logText = runCatching { crashFile.readText(Charsets.UTF_8) }.getOrDefault("无法读取日志")
                AlertDialog.Builder(this)
                    .setTitle("上次闪退详情")
                    .setMessage(logText)
                    .setPositiveButton("清空日志") { _, _ -> runCatching { crashFile.delete() } }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        } else {
            builder.setNeutralButton("刷新视频索引") { _, _ -> refreshVideos() }
        }
        builder.show()
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Exception) {
                Toast.makeText(this, "请在系统设置 → 应用 → 特殊应用权限中开启“所有文件访问权限”", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun switchConsoleTab(tab: String) {
        val activeBg = Color.parseColor("#0284C7")
        val inactiveBg = Color.parseColor("#1E293B")
        val inactiveFg = Color.parseColor("#CBD5E1")

        pageRun.visibility = if (tab == "run") View.VISIBLE else View.GONE
        pageQa.visibility = if (tab == "qa") View.VISIBLE else View.GONE
        pageIndustry.visibility = if (tab == "industry") View.VISIBLE else View.GONE

        btnNavRun.setBackgroundColor(if (tab == "run") activeBg else inactiveBg)
        btnNavRun.setTextColor(if (tab == "run") Color.WHITE else inactiveFg)

        btnNavQa.setBackgroundColor(if (tab == "qa") activeBg else inactiveBg)
        btnNavQa.setTextColor(if (tab == "qa") Color.WHITE else inactiveFg)

        btnNavIndustry.setBackgroundColor(if (tab == "industry") activeBg else inactiveBg)
        btnNavIndustry.setTextColor(if (tab == "industry") Color.WHITE else inactiveFg)
    }

    private fun refreshQaList() {
        val list = repo.config.qaPairs
        questionIndex = QuestionIndex(list)
        btnNavQa.text = "💬 问答对管理 (${list.size})"
        val display = list.map { qa ->
            val sim = if (qa.similarQuestions.isEmpty()) "" else " [${qa.similarQuestions.joinToString("/")}]"
            "${qa.question}$sim\n→ ${qa.answer}"
        }
        lvQaPairs.adapter = ArrayAdapter(this, R.layout.item_dark_list, display)
    }

    private fun refreshIndustryList() {
        val list = repo.config.industries
        refreshVideos()
        btnNavIndustry.text = "📁 行业与目录 (${list.size})"
        val display = list.map { ind ->
            val aliasStr = if (ind.aliases.isEmpty()) "" else " [同义词: ${ind.aliases.joinToString("/")}]"
            val pathStr = ind.path.ifBlank { "（未指定目录，按关键词全局扫描）" }
            "${ind.name}$aliasStr\n→ $pathStr"
        }
        lvIndustries.adapter = ArrayAdapter(this, R.layout.item_dark_list, display)
    }

    /**
     * 将系统文件夹选择器返回的 Tree URI 解析为实际本地/U盘目录路径
     */
    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(":", limit = 2)
            if (parts.size == 2) {
                val vol = parts[0]
                val rel = parts[1].trimStart('/')
                if (vol.equals("primary", ignoreCase = true)) {
                    val base = Environment.getExternalStorageDirectory().absolutePath
                    if (rel.isEmpty()) base else "$base/$rel"
                } else {
                    if (rel.isEmpty()) "/storage/$vol" else "/storage/$vol/$rel"
                }
            } else {
                treeUri.path
            }
        } catch (_: Exception) {
            treeUri.path
        }
    }

    @UnstableApi
    private fun initPlayer() {
        // 开启解码器自动回退：硬解失败时自动切系统软解，提升高码率/特殊编码视频兼容性
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        exoPlayer = ExoPlayer.Builder(this, renderersFactory).build()
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    if (repo.config.loopVideo) {
                        exoPlayer.seekTo(0)
                        exoPlayer.playWhenReady = true
                    } else {
                        mainHandler.postDelayed({
                            if (exoPlayer.playbackState == Player.STATE_ENDED && !usingFallbackVideoView) {
                                closeVideoAndReturnHome()
                            }
                        }, 600L)
                    }
                }
            }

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
            if (!usingFallbackVideoView) return@setOnPreparedListener
            fallbackPlayer = mp
            mp.isLooping = repo.config.loopVideo
            updateVideoVolume()
        }
        fallbackVideoView.setOnCompletionListener {
            if (repo.config.loopVideo) {
                fallbackVideoView.start()
            } else {
                closeVideoAndReturnHome()
            }
        }
        fallbackVideoView.setOnErrorListener { _, what, extra ->
            val name = currentVideoItem?.name ?: ""
            closeVideoAndReturnHome()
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

    private fun collectPrewarmTexts(): List<String> {
        val list = mutableListOf<String>()
        val wake = repo.config.wakeReply.trim()
        if (wake.isNotEmpty()) list.add(wake)
        val fb = repo.config.fallbackReply.trim()
        if (fb.isNotEmpty()) list.add(fb)
        for (qa in repo.config.qaPairs) {
            val ans = qa.answer.trim()
            if (ans.isNotEmpty()) list.add(ans)
        }
        return list
    }

    private fun initTts() {
        ttsEngine = OfflineTtsEngine(
            context = this,
            onSpeakingChange = { isSpeaking ->
                val hasWakeWord = isSpeaking && repo.config.wakeWords.any {
                    it.isNotBlank() && ttsEngine.currentText.contains(it)
                }
                voiceEngine?.setTtsSpeaking(isSpeaking, hasWakeWord)
                mainHandler.post {
                    if (closed) return@post
                    speaking = isSpeaking
                    updateVideoVolume()
                    digitalHumanView.setSpeaking(isSpeaking)
                    FloatingOverlayBridge.updateSpeaking(isSpeaking)
                }
            },
            onAudioLevel = { level ->
                digitalHumanView.setAudioLevel(level)
                FloatingOverlayBridge.updateAudioLevel(level)
            },
            onPrewarmProgress = { done, total ->
                runOnUiThread {
                    if (!closed && total > 0) {
                        if (done >= total) {
                            tvQaCacheStatus.text = "⚡ 已缓存 $total 条语音"
                            tvQaCacheStatus.setTextColor(Color.parseColor("#4ADE80"))
                        } else {
                            tvQaCacheStatus.text = "⏳ 语音预合成中 $done/$total..."
                            tvQaCacheStatus.setTextColor(Color.parseColor("#38BDF8"))
                        }
                    }
                }
            },
            refRingBuffer = ttsRefBuffer,
            outputSelection = { repo.config.outputDevice }
        )
        ttsEngine.updateVoiceParams(repo.config.ttsSpeakerId, repo.config.ttsSpeed)
        ttsEngine.start(collectPrewarmTexts())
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
            ensureFloatingOverlayIfPermitted(autoMinimizeOnFirstLaunch = !initialAutoMinimized)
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
            refreshVideos()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoiceEngine()
                ensureFloatingOverlayIfPermitted(autoMinimizeOnFirstLaunch = !initialAutoMinimized)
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
            onStatusChange = { state, msg -> mainHandler.post { if (!closed) updateStatusUi(state, msg) } },
            onWake = { _ ->
                val reply = repo.config.wakeReply.trim()
                if (repo.config.ttsEnabled && reply.isNotEmpty()) {
                    ttsEngine.speak(reply)
                }
            },
            onTextRecognized = { text, isFollowUp -> handleRecognizedText(text, isFollowUp) },
            onBargeIn = { ttsEngine.stopSpeaking() },
            refRingBuffer = ttsRefBuffer
        )
        voiceEngine = engine
        engine.start()
    }

    private fun updateStatusUi(state: String, message: String) {
        lastVoiceState = state
        val colorHex = when (state) {
            "loading" -> "#F59E0B"
            "idle" -> "#22C55E"
            "followup" -> "#06B6D4"
            "listening" -> "#38BDF8"
            "recognizing" -> "#A855F7"
            "error" -> "#EF4444"
            else -> "#94A3B8"
        }
        val color = Color.parseColor(colorHex)
        viewStatusDot.setBackgroundColor(color)
        viewConsoleDot.setBackgroundColor(color)
        tvConsoleState.text = message
        digitalHumanView.setAssistantState(state)
        FloatingOverlayBridge.updateState(state)
        val wsHint = repo.config.wakeWords.joinToString(" / ")
        tvStandbySub.text = "请喊「$wsHint」唤醒（支持一句连说） · 点击左下角小数字人显示全界面"

        when (state) {
            "loading" -> showSubtitle(message, "#FBBF24", "离线模型加载完成后将自动隐藏")
            "listening" -> showSubtitle("正在聆听，请说话...", "#38BDF8")
            "recognizing" -> showSubtitle("正在识别...", "#C084FC")
            "error" -> showSubtitle(message, "#F87171", autoHideMs = 8000)
            "idle" -> {
                if (lastSubtitleMain.startsWith("正在加载")) {
                    val ws = repo.config.wakeWords.joinToString(" / ")
                    showSubtitle("已就绪，请喊「$ws」", "#4ADE80", "点击左下角小数字人可展开全界面", 3000)
                } else if (lastSubtitleMain in listOf("正在聆听，请说话...", "正在识别...")) {
                    subtitleContainer.visibility = View.GONE
                    FloatingOverlayBridge.hideSubtitle()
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


    private data class CommandResult(val ok: Boolean, val feedback: String, val reply: String = "")

    private fun handleRecognizedText(text: String, isFollowUp: Boolean = false) {
        if (closed) return
        try {
            parser.execute { prepareCommand(text, isFollowUp) }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun prepareCommand(text: String, isFollowUp: Boolean) {
        if (closed) return
        val cfg = repo.config
        val cmd = try {
            CommandParser.parse(text, cfg, questionIndex)
        } catch (e: Exception) {
            showCommandResult(text, CommandResult(false, "解析失败：${e.message}"))
            return
        }
        if (cmd.action == "qa_reply" || cmd.action == "unknown" && !isFollowUp) {
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            synchronized(questionHistory) {
                if (questionHistory.size >= 100) questionHistory.removeLast()
                questionHistory.addFirst("$time  $text\n${cmd.qaQuestion.ifBlank { "未命中" }}")
            }
        }
        if (isFollowUp && cmd.action == "unknown") return

        val ticket = if (cmd.action == "play_video" || cmd.action == "close_video") {
            commandRevision.incrementAndGet()
        } else {
            commandRevision.get()
        }
        val cancelled = { closed || cmd.action in playbackRequests && ticket != commandRevision.get() }
        if (cmd.action != "unknown") ttsEngine.stopSpeaking()
        try {
            commandExecutor.execute {
                if (cancelled()) return@execute
                if (!isFollowUp) mainHandler.post {
                    if (!cancelled()) {
                        tvConsoleRecognized.text = text
                        showSubtitle(text, "#FFFFFF", "正在查找并执行...")
                    }
                }
                val result = try {
                    executeCommand(cmd, cfg, cancelled)
                } catch (_: InterruptedException) {
                    return@execute
                } catch (e: Exception) {
                    CommandResult(false, "执行失败：${e.cause?.message ?: e.message}")
                }
                if (cancelled()) return@execute
                val shouldSpeak = cfg.ttsEnabled && result.reply.isNotBlank()
                if (cmd.action != "unknown") voiceEngine?.requestFollowUp(waitForTts = shouldSpeak)
                if (shouldSpeak) ttsEngine.speak(result.reply)
                showCommandResult(text, result, cancelled, if (cmd.action == "qa_reply") 4500L else 2800L)
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun showCommandResult(
        text: String, result: CommandResult, cancelled: () -> Boolean = { closed }, hideMs: Long = 2800L
    ) {
        mainHandler.post {
            if (cancelled()) return@post
            tvConsoleRecognized.text = text
            tvConsoleFeedback.text = result.feedback
            showSubtitle(text, "#FFFFFF", result.feedback, hideMs, if (result.ok) "#4ADE80" else "#FBBF24")
        }
    }

    private fun executeCommand(cmd: ParsedCommand, cfg: AppConfig, cancelled: () -> Boolean): CommandResult {
        if (cmd.action == "play_video") {
            val label = cmd.industryName.ifBlank { cmd.keyword.ifBlank { "视频" } }
            var videos = if (cmd.targetDir.isNotBlank() && (cmd.industryName.isNotBlank() || cmd.keyword.isBlank())) {
                VideoScanner.scanDir(File(cmd.targetDir), cancelled = cancelled)
            } else {
                emptyList()
            }
            if (cancelled()) return CommandResult(false, "已取消")
            if (videos.isEmpty()) {
                val keywords = when {
                    cmd.industryName.isNotBlank() -> {
                        val aliases = cfg.industries.firstOrNull { it.name.equals(cmd.industryName, true) }?.aliases
                        listOf(cmd.industryName) + aliases.orEmpty()
                    }
                    cmd.keyword.isNotBlank() -> listOf(cmd.keyword)
                    else -> emptyList()
                }
                videos = if (keywords.isEmpty()) {
                    VideoScanner.scanAllVideos(applicationContext, cfg, cancelled)
                } else {
                    VideoScanner.searchByKeywords(applicationContext, cfg, keywords, cancelled)
                }
            }
            if (cancelled()) return CommandResult(false, "已取消")
            if (videos.isEmpty()) {
                val message = "未找到与「$label」相关的视频，可在「行业与目录」中查看扫描诊断"
                return CommandResult(false, message, "没有找到${label}相关的视频")
            }
            val sorted = if (cmd.sortMode == "latest") videos.sortedByDescending { it.lastModified } else videos
            val index = when {
                cmd.sortMode == "random" -> Random.nextInt(sorted.size)
                cmd.videoIndex != null -> (cmd.videoIndex - 1).coerceIn(0, sorted.lastIndex)
                else -> 0
            }
            return onPlayerThread(cancelled) {
                val chosen = sorted[index]
                playVideo(chosen)
                currentPlaylist = sorted
                currentIndustry = label
                currentIndex = index
                CommandResult(true, "正在播放 [$label] (${index + 1}/${sorted.size})：${chosen.name}", "正在播放${label}视频")
            }
        }

        if (cmd.action == "open_folder") {
            val directory = File(cmd.targetDir)
            if (!directory.isDirectory) return CommandResult(false, "目录不存在或不可读")
            val entries = VideoScanner.scanDir(directory, cancelled = cancelled)
            return onPlayerThread(cancelled) { openVideoFolder(directory, entries) }
        }
        if (cmd.action == "qa_reply") return CommandResult(true, cmd.qaAnswer, cmd.qaAnswer)
        if (cmd.action == "unknown") return CommandResult(false, cfg.fallbackReply, cfg.fallbackReply)
        return onPlayerThread(cancelled) {
            when (cmd.action) {
                "next_video", "prev_video" -> {
                    if (currentPlaylist.isEmpty()) return@onPlayerThread CommandResult(false, "当前没有视频列表")
                    val offset = if (cmd.action == "next_video") 1 else -1
                    val index = (currentIndex + offset + currentPlaylist.size) % currentPlaylist.size
                    val chosen = currentPlaylist[index]
                    playVideo(chosen)
                    currentIndex = index
                    CommandResult(true, "正在播放 [$currentIndustry]：${chosen.name}")
                }
                "close_video" -> {
                    val playing = isVideoPlayingNow()
                    closeVideoAndReturnHome()
                    currentPlaylist = emptyList()
                    currentIndex = -1
                    val message = if (playing) "已关闭视频" else "已取消播放"
                    CommandResult(true, message, if (playing) message else "")
                }
                else -> controlVideo(cmd.action)
            }
        }
    }

    // 播放器状态只在主线程提交，提交时再次检查较新的关闭或播放指令。
    private fun onPlayerThread(cancelled: () -> Boolean, operation: () -> CommandResult): CommandResult {
        val task = FutureTask {
            if (cancelled()) CommandResult(false, "已取消") else operation()
        }
        if (!mainHandler.post(task)) return CommandResult(false, "播放器已退出")
        return task.get()
    }

    private fun openVideoFolder(directory: File, entries: List<VideoItem>): CommandResult {
        if (entries.isEmpty()) return CommandResult(false, "目录中没有可播放的视频")
        if (isFinishing || isDestroyed) return CommandResult(false, "界面已关闭")
        val wasBackground = !FloatingOverlayBridge.isActivityForeground && FloatingOverlayBridge.isOverlayRunning
        if (wasBackground) {
            FloatingOverlayBridge.bringMainActivityToFront(this, openFullUi = false, forVideo = true)
        }
        AlertDialog.Builder(this).setTitle(directory.name).setItems(entries.map { it.name }.toTypedArray()) { _, index ->
            commandRevision.incrementAndGet()
            playVideo(entries[index])
            currentPlaylist = entries
            currentIndex = index
            currentIndustry = directory.name
        }.setNegativeButton("关闭") { _, _ ->
            if (wasBackground && !isVideoPlayingNow() && consoleOverlay.visibility != View.VISIBLE) {
                moveTaskToBack(true)
            }
        }.show()
        return CommandResult(true, "已打开 ${directory.name} 视频列表")
    }

    private fun controlVideo(action: String): CommandResult {
        if (!isVideoPlayingNow()) return CommandResult(false, "当前没有正在播放的视频")
        val message = when (action) {
            "pause" -> {
                if (usingFallbackVideoView) fallbackVideoView.pause() else exoPlayer.pause()
                "已暂停"
            }
            "resume" -> {
                if (usingFallbackVideoView) fallbackVideoView.start() else exoPlayer.play()
                "已继续播放"
            }
            "fullscreen", "exit_fullscreen" -> {
                val enabled = action == "fullscreen"
                setImmersiveFullscreen(enabled)
                if (enabled) "已全屏" else "已退出全屏"
            }
            "forward", "backward" -> {
                val offset = if (action == "forward") 10_000 else -10_000
                if (usingFallbackVideoView) {
                    fallbackVideoView.seekTo(maxOf(0, fallbackVideoView.currentPosition + offset))
                } else {
                    exoPlayer.seekTo(maxOf(0L, exoPlayer.currentPosition + offset))
                }
                if (offset > 0) "已快进 10 秒" else "已快退 10 秒"
            }
            "volume_up", "volume_down" -> {
                if (action == "volume_up") {
                    videoMuted = false
                    if (videoVolume >= 0.999f) {
                        getSystemService(AudioManager::class.java)?.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            AudioManager.ADJUST_RAISE,
                            0
                        )
                        updateVideoVolume()
                        "视频音量 100%（已调高系统音量）"
                    } else {
                        videoVolume = (videoVolume + 0.1f).coerceIn(0f, 1f)
                        updateVideoVolume()
                        "视频音量 ${(videoVolume * 100 + 0.5f).toInt()}%"
                    }
                } else {
                    videoVolume = (videoVolume - 0.1f).coerceIn(0f, 1f)
                    updateVideoVolume()
                    "视频音量 ${(videoVolume * 100 + 0.5f).toInt()}%"
                }
            }
            "mute", "unmute" -> {
                videoMuted = action == "mute"
                updateVideoVolume()
                if (videoMuted) "已静音" else "已取消静音"
            }
            else -> return CommandResult(false, "未找到可执行的操作")
        }
        return CommandResult(true, message)
    }

    private fun updateVideoVolume() {
        val gain = if (speaking) repo.config.duckPercent / 100f else 1f
        val volume = if (videoMuted) 0f else videoVolume * gain
        exoPlayer.volume = volume
        fallbackPlayer?.setVolume(volume, volume)
    }

    private fun cancelPlayback() {
        commandRevision.incrementAndGet()
        closeVideoAndReturnHome()
        currentPlaylist = emptyList()
        currentIndex = -1
    }

    private fun closeVideoAndReturnHome() {
        currentVideoItem = null
        fallbackPlayer = null
        setImmersiveFullscreen(true)
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        fallbackVideoView.stopPlayback()
        usingFallbackVideoView = false
        playerView.visibility = View.GONE
        fallbackVideoView.visibility = View.GONE
        standbyView.visibility = View.GONE
        if (FloatingOverlayBridge.isOverlayRunning) {
            digitalHumanView.visibility = View.GONE
            if (consoleOverlay.visibility != View.VISIBLE) {
                moveTaskToBack(true)
            }
        } else {
            digitalHumanView.visibility = View.VISIBLE
            setDigitalHumanCornerMode(true)
        }
    }

    /**
     * 先停止上一个视频，再全屏无缝播放新视频（展厅大屏核心体验，全程留在 APP 内保持语音控制）
     */
    private fun playVideo(item: VideoItem) {
        currentVideoItem = item
        if (!FloatingOverlayBridge.isActivityForeground && FloatingOverlayBridge.isOverlayRunning) {
            FloatingOverlayBridge.bringMainActivityToFront(this, openFullUi = false, forVideo = true)
        }
        consoleOverlay.visibility = View.GONE
        FloatingOverlayBridge.isConsoleVisible = false
        setImmersiveFullscreen(repo.config.autoFullscreen)
        fallbackPlayer = null
        fallbackVideoView.stopPlayback()
        fallbackVideoView.visibility = View.GONE
        usingFallbackVideoView = false

        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        exoPlayer.setMediaItem(MediaItem.fromUri(item.uri))
        updateVideoVolume()
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        standbyView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        if (FloatingOverlayBridge.isOverlayRunning) {
            digitalHumanView.visibility = View.GONE
        } else {
            digitalHumanView.visibility = View.VISIBLE
            setDigitalHumanCornerMode(true)
        }
    }

    /**
     * 切换数字人展示形态：
     * - cornerMode = true（播放视频时）：缩小停靠在屏幕左下角常驻陪伴，不遮挡视频与底部正中字幕
     * - cornerMode = false（待机时）：回到屏幕正中央大尺寸迎宾
     */
    private fun setDigitalHumanCornerMode(cornerMode: Boolean) {
        val density = resources.displayMetrics.density
        val lp = digitalHumanView.layoutParams as FrameLayout.LayoutParams
        if (cornerMode) {
            lp.width = (140 * density).toInt()
            lp.height = (152 * density).toInt()
            lp.gravity = Gravity.BOTTOM or Gravity.START
            lp.marginStart = (18 * density).toInt()
            lp.bottomMargin = (18 * density).toInt()
        } else {
            lp.width = (360 * density).toInt()
            lp.height = (380 * density).toInt()
            lp.gravity = Gravity.CENTER
            lp.marginStart = 0
            lp.bottomMargin = (50 * density).toInt()
        }
        digitalHumanView.layoutParams = lp
        digitalHumanView.bringToFront()
        subtitleContainer.bringToFront()
        findViewById<View>(R.id.btnFloatingDot).bringToFront()
        consoleOverlay.bringToFront()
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

    private fun showSubtitle(
        mainText: String,
        mainColor: String = "#FFFFFF",
        hintText: String = "",
        autoHideMs: Long = 0L,
        hintColor: String = "#94A3B8"
    ) {
        lastSubtitleMain = mainText
        hideSubtitleRunnable?.let { mainHandler.removeCallbacks(it) }
        hideSubtitleRunnable = null

        if (FloatingOverlayBridge.isOverlayRunning) {
            subtitleContainer.visibility = View.GONE
            FloatingOverlayBridge.showSubtitle(mainText, mainColor, hintText, autoHideMs, hintColor)
            return
        }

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
