package com.voiceassistant.app.core

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.voiceassistant.app.R
import com.voiceassistant.app.ui.DigitalHumanView
import com.voiceassistant.app.ui.MainActivity
import kotlin.math.abs

/**
 * MainActivity 与桌面悬浮小数字人服务之间的轻量同步桥
 */
object FloatingOverlayBridge {
    @Volatile
    var isOverlayRunning: Boolean = false

    @Volatile
    var isActivityForeground: Boolean = false

    @Volatile
    var isConsoleVisible: Boolean = false

    @Volatile
    var onMascotTap: (() -> Unit)? = null

    @Volatile
    var onMascotLongPress: (() -> Unit)? = null

    @Volatile
    internal var serviceInstance: FloatingMascotService? = null

    fun updateState(state: String) {
        serviceInstance?.updateMascotState(state)
    }

    fun updateSpeaking(speaking: Boolean) {
        serviceInstance?.updateMascotSpeaking(speaking)
    }

    fun updateAudioLevel(level: Float) {
        serviceInstance?.updateMascotAudioLevel(level)
    }

    fun showSubtitle(
        mainText: String,
        mainColor: String = "#FFFFFF",
        hintText: String = "",
        autoHideMs: Long = 0L,
        hintColor: String = "#94A3B8"
    ) {
        serviceInstance?.showFloatingSubtitle(mainText, mainColor, hintText, autoHideMs, hintColor)
    }

    fun hideSubtitle() {
        serviceInstance?.hideFloatingSubtitle()
    }

    fun bringMainActivityToFront(context: Context, openFullUi: Boolean, forVideo: Boolean = false) {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            putExtra(MainActivity.EXTRA_OPEN_FULL_UI, openFullUi)
            putExtra(MainActivity.EXTRA_FOR_VIDEO, forVideo)
        }
        context.startActivity(intent)
    }
}

/**
 * 安卓桌面全局悬浮小数字人服务（与 Windows 版体验一致）：
 * - 透明背景，默认仅在屏幕左下角显示一个小数字人，不遮挡桌面和其他应用
 * - 支持自由拖动位置；单击展开/收起全界面；长按直接手动唤醒
 * - 说话或识别时在屏幕底部正中自动弹出无边框字幕，说完自动隐藏
 * - 前台保活服务保证退到桌面时语音唤醒与 AI 播报持续运行
 */
class FloatingMascotService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var mascotView: DigitalHumanView? = null
    private var mascotParams: WindowManager.LayoutParams? = null

    private var subtitleContainer: LinearLayout? = null
    private var subtitleParams: WindowManager.LayoutParams? = null
    private var tvSubMain: TextView? = null
    private var tvSubHint: TextView? = null
    private var hideSubRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe()
        if (Settings.canDrawOverlays(this)) {
            if (mascotView == null) {
                attachFloatingMascot()
            }
            if (subtitleContainer == null) {
                attachFloatingSubtitle()
            }
            FloatingOverlayBridge.serviceInstance = this
            FloatingOverlayBridge.isOverlayRunning = true
        }
        return START_STICKY
    }

    override fun onDestroy() {
        FloatingOverlayBridge.isOverlayRunning = false
        if (FloatingOverlayBridge.serviceInstance === this) {
            FloatingOverlayBridge.serviceInstance = null
        }
        hideSubRunnable?.let { mainHandler.removeCallbacks(it) }
        try {
            mascotView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        }
        try {
            subtitleContainer?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        }
        mascotView = null
        subtitleContainer = null
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        val channelId = "voice_assistant_floating"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                channelId,
                "离线语音小数字人常驻服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持桌面左下角小数字人与离线语音唤醒持续运行"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_FULL_UI, true)
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("离线语音助手运行中")
            .setContentText("点击左下角小数字人展开全界面，随时喊唤醒词交互")
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPerm) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachFloatingMascot() {
        val density = resources.displayMetrics.density
        val wPx = (132 * density).toInt()
        val hPx = (146 * density).toInt()
        val marginPx = (16 * density).toInt()

        val view = DigitalHumanView(this)
        val params = WindowManager.LayoutParams(
            wPx,
            hPx,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = marginPx
            y = marginPx
        }

        // 支持拖动位置、单击展开/收起全界面、长按手动唤醒
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressTriggered = false
        val touchSlop = (10 * density)
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressTriggered = true
                FloatingOverlayBridge.onMascotLongPress?.invoke()
            }
        }

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        // Gravity.BOTTOM | START：向右拖 x 增大，向上拖 y 增大
                        params.x = (startX + dx.toInt()).coerceAtLeast(0)
                        params.y = (startY - dy.toInt()).coerceAtLeast(0)
                        try {
                            windowManager?.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered) {
                        val cb = FloatingOverlayBridge.onMascotTap
                        if (cb != null) {
                            cb.invoke()
                        } else {
                            FloatingOverlayBridge.bringMainActivityToFront(this, openFullUi = true)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(view, params)
            mascotView = view
            mascotParams = params
        } catch (_: Exception) {
        }
    }

    private fun attachFloatingSubtitle() {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (12 * density).toInt()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC0B1120"))
                cornerRadius = 14 * density
            }
            visibility = View.GONE
        }

        val mainTv = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            paint.isFakeBoldText = true
            maxWidth = (860 * density).toInt()
        }
        val hintTv = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxWidth = (840 * density).toInt()
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * density).toInt()
            }
            layoutParams = lp
            visibility = View.GONE
        }
        box.addView(mainTv)
        box.addView(hintTv)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (42 * density).toInt()
        }

        try {
            windowManager?.addView(box, params)
            subtitleContainer = box
            subtitleParams = params
            tvSubMain = mainTv
            tvSubHint = hintTv
        } catch (_: Exception) {
        }
    }

    fun updateMascotState(state: String) {
        mascotView?.setAssistantState(state)
    }

    fun updateMascotSpeaking(speaking: Boolean) {
        mascotView?.setSpeaking(speaking)
    }

    fun updateMascotAudioLevel(level: Float) {
        mascotView?.setAudioLevel(level)
    }

    fun showFloatingSubtitle(
        mainText: String,
        mainColor: String = "#FFFFFF",
        hintText: String = "",
        autoHideMs: Long = 0L,
        hintColor: String = "#94A3B8"
    ) {
        mainHandler.post {
            val box = subtitleContainer ?: return@post
            val mainTv = tvSubMain ?: return@post
            val hintTv = tvSubHint ?: return@post

            hideSubRunnable?.let { mainHandler.removeCallbacks(it) }
            hideSubRunnable = null

            mainTv.text = mainText
            mainTv.setTextColor(Color.parseColor(mainColor))
            if (hintText.isNotBlank()) {
                hintTv.text = hintText
                hintTv.setTextColor(Color.parseColor(hintColor))
                hintTv.visibility = View.VISIBLE
            } else {
                hintTv.visibility = View.GONE
            }
            box.visibility = View.VISIBLE
            box.requestLayout()
            subtitleParams?.let { p ->
                try {
                    windowManager?.updateViewLayout(box, p)
                } catch (_: Exception) {
                }
            }

            if (autoHideMs > 0L) {
                val r = Runnable { box.visibility = View.GONE }
                hideSubRunnable = r
                mainHandler.postDelayed(r, autoHideMs)
            }
        }
    }

    fun hideFloatingSubtitle() {
        mainHandler.post {
            hideSubRunnable?.let { mainHandler.removeCallbacks(it) }
            hideSubRunnable = null
            subtitleContainer?.visibility = View.GONE
        }
    }

    companion object {
        private const val NOTIF_ID = 10086

        fun start(context: Context) {
            val intent = Intent(context, FloatingMascotService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingMascotService::class.java))
        }
    }
}
