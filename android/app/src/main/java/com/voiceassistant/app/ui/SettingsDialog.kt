package com.voiceassistant.app.ui

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.graphics.Color
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast
import com.voiceassistant.app.R
import com.voiceassistant.app.core.AudioDevices
import com.voiceassistant.app.model.ConfigRepository

object SettingsDialog {
    fun show(
        context: Context,
        repo: ConfigRepository,
        onPreviewVoice: (speakerId: Int, speed: Float) -> Unit,
        onSaved: () -> Unit,
        onCancelled: () -> Unit = {}
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings, null)
        val cfg = repo.config
        val fields = view.findViewById<LinearLayout>(R.id.settingsFields)
        val density = context.resources.displayMetrics.density
        fun addLabel(title: String) {
            fields.addView(TextView(context).apply {
                text = title
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                val gap = (10 * density).toInt()
                setPadding(0, gap, 0, 0)
            })
        }
        fun number(title: String, initial: Number): EditText {
            addLabel(title)
            val padH = (10 * density).toInt()
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (40 * density).toInt()
            ).apply {
                topMargin = (4 * density).toInt()
            }
            return EditText(context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(initial.toString())
                setSingleLine()
                setBackgroundColor(Color.parseColor("#0F172A"))
                setPadding(padH, 0, padH, 0)
                textSize = 13f
                setTextColor(Color.parseColor("#F8FAFC"))
                fields.addView(this, lp)
            }
        }
        fun device(title: String, input: Boolean, current: String): () -> String {
            addLabel(title)
            val choices = AudioDevices.list(context, input)
            val keys = listOf("") + choices.map(AudioDevices::key)
            val labels = listOf("系统默认") + choices.map(AudioDevices::label)
            val spinner = Spinner(context).apply {
                adapter = ArrayAdapter(context, R.layout.item_dark_list, labels).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                setSelection(keys.indexOf(current).coerceAtLeast(0))
            }
            fields.addView(spinner)
            return { keys.getOrElse(spinner.selectedItemPosition) { "" } }
        }
        val followUp = number("连续监听秒数（0 关闭）", cfg.followUpSec)
        val wakeThreshold = number("唤醒阈值（0.05–0.80，越低越灵敏）", cfg.kwsThreshold)
        val bargeThreshold = number("打断音量阈值（0.004–0.080，越低越灵敏）", cfg.bargeThreshold)
        val duckPercent = number("播报时视频音量（0–100%）", cfg.duckPercent)
        val inputDevice = device("麦克风", true, cfg.inputDevice)
        val outputDevice = device("播报扬声器", false, cfg.outputDevice)

        val etWake = view.findViewById<EditText>(R.id.etSetWakeWords)
        val etWakeReply = view.findViewById<EditText>(R.id.etSetWakeReply)
        val cbTts = view.findViewById<CheckBox>(R.id.cbSetTts)
        val cbFs = view.findViewById<CheckBox>(R.id.cbSetFullscreen)
        val cbLoop = view.findViewById<CheckBox>(R.id.cbSetLoopVideo)
        val etSpeakerId = view.findViewById<EditText>(R.id.etSetSpeakerId)
        val etSpeed = view.findViewById<EditText>(R.id.etSetSpeed)
        val btnPreview = view.findViewById<Button>(R.id.btnPreviewVoice)
        val etFallback = view.findViewById<EditText>(R.id.etSetFallback)
        val etRoot = view.findViewById<EditText>(R.id.etSetVideoRoot)

        etWake.setText(cfg.wakeWords.joinToString("，"))
        etWakeReply.setText(cfg.wakeReply)
        cbTts.isChecked = cfg.ttsEnabled
        cbFs.isChecked = cfg.autoFullscreen
        cbLoop.isChecked = cfg.loopVideo
        etSpeakerId.setText(cfg.ttsSpeakerId.toString())
        etSpeed.setText(cfg.ttsSpeed.toString())
        etFallback.setText(cfg.fallbackReply)
        etRoot.setText(cfg.videoRootDir)

        btnPreview.setOnClickListener {
            val sid = etSpeakerId.text.toString().trim().toIntOrNull()?.coerceIn(0, 186) ?: cfg.ttsSpeakerId
            val spd = etSpeed.text.toString().trim().toFloatOrNull()?.coerceIn(0.7f, 1.6f) ?: cfg.ttsSpeed
            etSpeakerId.setText(sid.toString())
            etSpeed.setText(spd.toString())
            onPreviewVoice(sid, spd)
        }

        var saved = false
        val dialog = AlertDialog.Builder(context)
            .setTitle("系统设置")
            .setView(view)
            .setPositiveButton("保存并生效", null)
            .setNegativeButton("取消", null)
            .show()
        dialog.setOnDismissListener {
            if (!saved) onCancelled()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val words = etWake.text.toString()
                    .replace("，", ",")
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (words.isEmpty()) {
                    Toast.makeText(context, "请至少填写一个中文唤醒词", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                fun read(field: EditText, low: Float, high: Float): Float? {
                    val value = field.text.toString().replace(',', '.').toFloatOrNull()
                    if (value == null || value !in low..high) {
                        field.error = "取值范围 $low–$high"
                        field.requestFocus()
                        return null
                    }
                    return value
                }
                fun readInteger(field: EditText, low: Int, high: Int): Int? {
                    val value = field.text.toString().trim().toIntOrNull()
                    if (value == null || value !in low..high) {
                        field.error = "请输入 $low–$high 的整数"
                        field.requestFocus()
                        return null
                    }
                    return value
                }
                val follow = read(followUp, 0f, 60f) ?: return@setOnClickListener
                val wake = read(wakeThreshold, 0.05f, 0.8f) ?: return@setOnClickListener
                val barge = read(bargeThreshold, 0.004f, 0.08f) ?: return@setOnClickListener
                val duck = readInteger(duckPercent, 0, 100) ?: return@setOnClickListener
                val speakerId = readInteger(etSpeakerId, 0, 186) ?: return@setOnClickListener
                val speed = read(etSpeed, 0.7f, 1.6f) ?: return@setOnClickListener
                cfg.wakeWords = words.toMutableList()
                cfg.wakeReply = etWakeReply.text.toString().trim()
                cfg.ttsEnabled = cbTts.isChecked
                cfg.autoFullscreen = cbFs.isChecked
                cfg.loopVideo = cbLoop.isChecked
                cfg.ttsSpeakerId = speakerId
                cfg.ttsSpeed = speed
                val fb = etFallback.text.toString().trim()
                if (fb.isNotEmpty()) cfg.fallbackReply = fb
                val root = etRoot.text.toString().trim()
                if (root.isNotEmpty()) cfg.videoRootDir = root
                cfg.followUpSec = follow
                cfg.kwsThreshold = wake
                cfg.bargeThreshold = barge
                cfg.duckPercent = duck
                cfg.inputDevice = inputDevice()
                cfg.outputDevice = outputDevice()

                repo.save()
                saved = true
                onSaved()
                dialog.dismiss()
                Toast.makeText(context, "设置已保存并立即生效", Toast.LENGTH_SHORT).show()
        }
    }
}
