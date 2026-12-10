package com.voiceassistant.app.ui

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast
import com.voiceassistant.app.R
import com.voiceassistant.app.model.ConfigRepository

object SettingsDialog {
    fun show(
        context: Context,
        repo: ConfigRepository,
        onPreviewVoice: (speakerId: Int, speed: Float) -> Unit,
        onSaved: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings, null)
        val cfg = repo.config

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

        AlertDialog.Builder(context)
            .setTitle("系统设置")
            .setView(view)
            .setPositiveButton("保存并生效") { _, _ ->
                val words = etWake.text.toString()
                    .replace("，", ",")
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (words.isEmpty()) {
                    Toast.makeText(context, "请至少填写一个中文唤醒词", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                cfg.wakeWords = words.toMutableList()
                cfg.wakeReply = etWakeReply.text.toString().trim()
                cfg.ttsEnabled = cbTts.isChecked
                cfg.autoFullscreen = cbFs.isChecked
                cfg.loopVideo = cbLoop.isChecked
                cfg.ttsSpeakerId = etSpeakerId.text.toString().trim().toIntOrNull()?.coerceIn(0, 186) ?: cfg.ttsSpeakerId
                cfg.ttsSpeed = etSpeed.text.toString().trim().toFloatOrNull()?.coerceIn(0.7f, 1.6f) ?: cfg.ttsSpeed
                val fb = etFallback.text.toString().trim()
                if (fb.isNotEmpty()) cfg.fallbackReply = fb
                val root = etRoot.text.toString().trim()
                if (root.isNotEmpty()) cfg.videoRootDir = root

                repo.save()
                onSaved()
                Toast.makeText(context, "设置已保存并立即生效", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
