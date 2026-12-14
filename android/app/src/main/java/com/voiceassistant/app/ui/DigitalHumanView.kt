package com.voiceassistant.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.os.SystemClock
import android.view.View
import com.voiceassistant.app.R
import kotlin.math.sin

/**
 * 纯离线互动数字人视图：
 * - 待机：柔和呼吸上下悬浮 + 底部阴影缩放
 * - 聆听：身体微微前倾放大 + 天蓝色脉冲声波光环
 * - 识别：紫色思考光环律动
 * - 说话：由 TTS 实时音频振幅驱动 3 帧口型（闭嘴/半张/大张）同步开合 + 活泼轻弹
 */
class DigitalHumanView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bmpIdle: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.mascot_idle)
    private val bmpMid: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.mascot_talk_mid)
    private val bmpOpen: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.mascot_talk_open)

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#0F172A")
    }
    private val dstRect = RectF()
    private val glowShaderMatrix = Matrix()
    private var glowShaderColor: Int = Int.MIN_VALUE
    private var glowShader: RadialGradient? = null

    @Volatile
    private var state: String = "idle"
    @Volatile
    private var isSpeaking: Boolean = false
    @Volatile
    private var targetAudioLevel: Float = 0f

    private var smoothLevel: Float = 0f
    private val startTimeMs = SystemClock.uptimeMillis()
    private var animating = false

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!animating) return
            invalidate()
            postOnAnimationDelayed(this, 16L)
        }
    }

    fun setAssistantState(newState: String) {
        state = newState
        postInvalidateOnAnimation()
    }

    fun setSpeaking(speaking: Boolean) {
        isSpeaking = speaking
        if (!speaking) targetAudioLevel = 0f
        postInvalidateOnAnimation()
    }

    fun setAudioLevel(level: Float) {
        targetAudioLevel = level.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimationState()
    }

    override fun onDetachedFromWindow() {
        animating = false
        removeCallbacks(frameRunnable)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimationState()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimationState()
    }

    private fun updateAnimationState() {
        val shouldAnimate = isAttachedToWindow && isShown && windowVisibility == VISIBLE
        if (animating == shouldAnimate) return
        animating = shouldAnimate
        if (shouldAnimate) {
            postOnAnimation(frameRunnable)
        } else {
            removeCallbacks(frameRunnable)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val t = (SystemClock.uptimeMillis() - startTimeMs) / 1000f
        // 平滑口型音量，避免闪烁抖动
        val lerp = if (targetAudioLevel > smoothLevel) 0.45f else 0.25f
        smoothLevel += (targetAudioLevel - smoothLevel) * lerp

        val cx = w * 0.5f
        val cy = h * 0.47f
        val minDim = minOf(w, h)

        // 1. 背景柔和科技感径向光晕
        val glowColor = when {
            isSpeaking -> Color.argb(95, 56, 189, 248)
            state == "listening" -> Color.argb(110, 14, 165, 233)
            state == "followup" -> Color.argb(95, 6, 182, 212)
            state == "recognizing" -> Color.argb(100, 168, 85, 247)
            else -> Color.argb(55, 56, 189, 248)
        }
        val glowRadius = minDim * (0.42f + smoothLevel * 0.08f + sin(t * 2.0f) * 0.015f)
        var shader = glowShader
        if (shader == null || glowShaderColor != glowColor) {
            shader = RadialGradient(
                0f, 0f, 1f,
                intArrayOf(glowColor, Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            glowShader = shader
            glowShaderColor = glowColor
        }
        val shaderRadius = maxOf(10f, glowRadius)
        glowShaderMatrix.setScale(shaderRadius, shaderRadius)
        glowShaderMatrix.postTranslate(cx, cy)
        shader.setLocalMatrix(glowShaderMatrix)
        glowPaint.shader = shader
        canvas.drawCircle(cx, cy, glowRadius, glowPaint)

        // 2. 动态声波脉冲环（聆听 / 识别 / 说话时）
        if (state == "listening" || state == "recognizing" || isSpeaking) {
            val baseColor = when {
                isSpeaking -> Color.rgb(56, 189, 248)
                state == "listening" -> Color.rgb(14, 165, 233)
                else -> Color.rgb(192, 132, 252)
            }
            for (i in 0 until 2) {
                val phase = ((t * (if (isSpeaking) 1.3f else 0.9f) + i * 0.5f) % 1.0f)
                val r = minDim * (0.28f + phase * 0.22f + smoothLevel * 0.05f)
                val alpha = ((1f - phase) * (if (isSpeaking) 160 else 130)).toInt().coerceIn(0, 255)
                ringPaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                ringPaint.strokeWidth = 3.5f + smoothLevel * 3f
                canvas.drawCircle(cx, cy, r, ringPaint)
            }
        }

        // 3. 呼吸浮动、倾听前倾、说话轻弹动画参数
        val floatY = when {
            isSpeaking -> sin(t * 6.5f) * (minDim * 0.014f) - smoothLevel * (minDim * 0.018f)
            state == "listening" -> sin(t * 3.5f) * (minDim * 0.012f) - minDim * 0.01f
            else -> sin(t * 2.1f) * (minDim * 0.016f)
        }
        val scale = when {
            isSpeaking -> 1.02f + smoothLevel * 0.035f
            state == "listening" -> 1.04f
            else -> 1.0f + sin(t * 2.1f) * 0.008f
        }
        val tiltDeg = when {
            isSpeaking -> sin(t * 4.2f) * 2.6f
            state == "listening" -> 3.5f * sin(t * 1.6f)
            else -> sin(t * 1.1f) * 1.4f
        }

        // 4. 脚底柔和悬浮投影
        val shadowW = minDim * 0.24f * (1f - floatY / (minDim * 0.15f))
        val shadowH = minDim * 0.032f
        val shadowY = h * 0.87f
        shadowPaint.color = Color.argb(95, 2, 6, 23)
        canvas.drawOval(cx - shadowW, shadowY - shadowH, cx + shadowW, shadowY + shadowH, shadowPaint)

        // 5. 选择当前口型帧（由 TTS 实时振幅驱动）
        val activeBmp = when {
            isSpeaking && smoothLevel > 0.36f -> bmpOpen
            isSpeaking && smoothLevel > 0.12f -> bmpMid
            state == "listening" -> bmpIdle
            else -> bmpIdle
        }

        val targetH = h * 0.74f * scale
        val targetW = targetH * (activeBmp.width.toFloat() / activeBmp.height.toFloat())
        val left = cx - targetW / 2f
        val top = cy - targetH / 2f + floatY
        dstRect.set(left, top, left + targetW, top + targetH)

        canvas.save()
        canvas.rotate(tiltDeg, cx, cy + floatY)
        canvas.drawBitmap(activeBmp, null, dstRect, bmpPaint)
        canvas.restore()

        // 6. 脚边迷你圆形状态灯（与 Windows 版一致，清爽不占额外方块）
        val dotColor = when (state) {
            "loading" -> Color.parseColor("#F59E0B")
            "idle" -> Color.parseColor("#22C55E")
            "followup" -> Color.parseColor("#06B6D4")
            "listening" -> Color.parseColor("#38BDF8")
            "recognizing" -> Color.parseColor("#A855F7")
            "error" -> Color.parseColor("#EF4444")
            else -> Color.parseColor("#94A3B8")
        }
        val dotR = (minDim * 0.048f).coerceIn(5f, 10f)
        val dotX = w - dotR * 2.2f
        val dotY = h - dotR * 2.2f
        dotFillPaint.color = dotColor
        dotStrokePaint.strokeWidth = maxOf(2f, dotR * 0.28f)
        canvas.drawCircle(dotX, dotY, dotR, dotFillPaint)
        canvas.drawCircle(dotX, dotY, dotR, dotStrokePaint)
    }
}
