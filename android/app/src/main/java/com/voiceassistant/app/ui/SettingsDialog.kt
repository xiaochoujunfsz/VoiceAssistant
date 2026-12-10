package com.voiceassistant.app.ui

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast
import com.voiceassistant.app.R
import com.voiceassistant.app.model.ConfigRepository

object SettingsDialog {
    fun show(
        context: Context,
        repo: ConfigRepository,
        onSaved: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings, null)
        val cfg = repo.config

        val etWake = view.findViewById<EditText>(R.id.etSetWakeWords)
        val etWakeReply = view.findViewById<EditText>(R.id.etSetWakeReply)
        val cbTts = view.findViewById<CheckBox>(R.id.cbSetTts)
        val cbFs = view.findViewById<CheckBox>(R.id.cbSetFullscreen)
        val etFallback = view.findViewById<EditText>(R.id.etSetFallback)
        val etRoot = view.findViewById<EditText>(R.id.etSetVideoRoot)

        etWake.setText(cfg.wakeWords.joinToString("，"))
        etWakeReply.setText(cfg.wakeReply)
        cbTts.isChecked = cfg.ttsEnabled
        cbFs.isChecked = cfg.autoFullscreen
        etFallback.setText(cfg.fallbackReply)
        etRoot.setText(cfg.videoRootDir)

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
