package com.voiceassistant.app.model

import android.content.Context
import android.os.Environment
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class IndustryConfig(
    var name: String,
    var aliases: MutableList<String> = mutableListOf(),
    var path: String = ""
)

data class QaPair(
    var question: String,
    var similarQuestions: MutableList<String> = mutableListOf(),
    var answer: String
)

data class AppConfig(
    var wakeWords: MutableList<String> = mutableListOf("小智助手"),
    var wakeReply: String = "我在",
    var kwsThreshold: Float = 0.25f,
    var kwsScore: Float = 1.5f,
    var listenTimeoutSec: Float = 4.5f,
    var maxCommandSec: Float = 6.0f,
    var silenceDurationSec: Float = 0.40f,
    var followUpSec: Float = 8f,
    var bargeThreshold: Float = 0.016f,
    var duckPercent: Int = 25,
    var inputDevice: String = "",
    var outputDevice: String = "",
    var ttsEnabled: Boolean = true,
    var ttsSpeakerId: Int = 1,
    var ttsSpeed: Float = 1.15f,
    var beepEnabled: Boolean = true,
    var autoFullscreen: Boolean = true,
    var loopVideo: Boolean = false,
    var fallbackReply: String = "抱歉，我暂时没有对应的操作，您可以说“帮我播放医药视频”或“打开医药文件夹”。",
    var videoRootDir: String = "",
    var industries: MutableList<IndustryConfig> = mutableListOf(),
    var qaPairs: MutableList<QaPair> = mutableListOf()
) {
    fun toJson(): JSONObject {
        val root = JSONObject()
        root.put("wake_words", JSONArray(wakeWords))
        root.put("wake_reply", wakeReply)
        root.put("kws_threshold", kwsThreshold.toDouble())
        root.put("kws_score", kwsScore.toDouble())
        root.put("listen_timeout_sec", listenTimeoutSec.toDouble())
        root.put("max_command_sec", maxCommandSec.toDouble())
        root.put("silence_duration_sec", silenceDurationSec.toDouble())
        root.put("follow_up_sec", followUpSec.toDouble())
        root.put("barge_threshold", bargeThreshold.toDouble())
        root.put("duck_percent", duckPercent)
        root.put("android_input_device", inputDevice)
        root.put("android_output_device", outputDevice)
        root.put("tts_enabled", ttsEnabled)
        root.put("tts_speaker_id", ttsSpeakerId)
        root.put("tts_speed", ttsSpeed.toDouble())
        root.put("beep_enabled", beepEnabled)
        root.put("auto_fullscreen", autoFullscreen)
        root.put("loop_video", loopVideo)
        root.put("fallback_reply", fallbackReply)
        root.put("video_root_dir", videoRootDir)

        val indArr = JSONArray()
        for (ind in industries) {
            val obj = JSONObject()
            obj.put("name", ind.name)
            obj.put("aliases", JSONArray(ind.aliases))
            obj.put("path", ind.path)
            indArr.put(obj)
        }
        root.put("industries", indArr)

        val qaArr = JSONArray()
        for (qa in qaPairs) {
            val obj = JSONObject()
            obj.put("question", qa.question)
            obj.put("similar_questions", JSONArray(qa.similarQuestions))
            obj.put("answer", qa.answer)
            qaArr.put(obj)
        }
        root.put("qa_pairs", qaArr)
        return root
    }

    companion object {
        fun defaultMoviesDir(): String {
            return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).absolutePath
        }

        fun createDefault(): AppConfig {
            val moviesDir = defaultMoviesDir()
            return AppConfig(
                wakeWords = mutableListOf("小智助手"),
                wakeReply = "我在",
                videoRootDir = moviesDir,
                industries = mutableListOf(
                    IndustryConfig("医药", mutableListOf("医疗", "制药", "药品", "医院", "健康"), "$moviesDir/医药"),
                    IndustryConfig("金融", mutableListOf("银行", "证券", "保险", "理财"), "$moviesDir/金融"),
                    IndustryConfig("科技", mutableListOf("人工智能", "AI", "互联网", "软件"), "$moviesDir/科技")
                ),
                qaPairs = mutableListOf(
                    QaPair(
                        question = "你是谁",
                        similarQuestions = mutableListOf("你叫什么名字", "介绍一下你自己", "你是哪个助手"),
                        answer = "你好，我是离线语音助手小智，可以帮你播放各行业视频，也可以回答你的问题。"
                    ),
                    QaPair(
                        question = "你能做什么",
                        similarQuestions = mutableListOf("你有什么功能", "怎么用你", "你会干什么"),
                        answer = "你可以让我播放不同行业的视频，或者控制播放器的暂停、全屏、音量和切换下一个视频，也可以直接向我提问。"
                    )
                )
            )
        }

        /**
         * 从 JSON 解析配置（完全兼容 Windows 版导出的 config.json）
         */
        fun fromJson(jsonStr: String): AppConfig {
            val obj = JSONObject(jsonStr)
            val cfg = createDefault()

            obj.optJSONArray("wake_words")?.let { arr ->
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val w = arr.optString(i).trim()
                    if (w.isNotEmpty()) list.add(w)
                }
                if (list.isNotEmpty()) cfg.wakeWords = list
            }
            if (obj.has("wake_reply")) cfg.wakeReply = obj.optString("wake_reply", cfg.wakeReply)
            cfg.kwsThreshold = obj.optDouble("kws_threshold", 0.25).toFloat().coerceIn(0.05f, 0.8f)
            if (obj.has("kws_score")) cfg.kwsScore = obj.optDouble("kws_score", 1.5).toFloat()
            if (obj.has("listen_timeout_sec")) cfg.listenTimeoutSec = obj.optDouble("listen_timeout_sec", 4.5).toFloat()
            if (obj.has("max_command_sec")) cfg.maxCommandSec = obj.optDouble("max_command_sec", 6.0).toFloat()
            if (obj.has("silence_duration_sec")) cfg.silenceDurationSec = obj.optDouble("silence_duration_sec", 0.40).toFloat()
            cfg.followUpSec = obj.optDouble("follow_up_sec", 8.0).toFloat().coerceIn(0f, 60f)
            cfg.bargeThreshold = obj.optDouble("barge_threshold", 0.016).toFloat().coerceIn(0.004f, 0.08f)
            cfg.duckPercent = obj.optInt("duck_percent", 25).coerceIn(0, 100)
            cfg.inputDevice = obj.optString("android_input_device")
            cfg.outputDevice = obj.optString("android_output_device")
            if (obj.has("tts_enabled")) cfg.ttsEnabled = obj.optBoolean("tts_enabled", true)
            if (obj.has("tts_speaker_id")) cfg.ttsSpeakerId = obj.optInt("tts_speaker_id", 1).coerceIn(0, 186)
            if (obj.has("tts_speed")) cfg.ttsSpeed = obj.optDouble("tts_speed", 1.15).toFloat().coerceIn(0.7f, 1.6f)
            if (obj.has("beep_enabled")) cfg.beepEnabled = obj.optBoolean("beep_enabled", true)
            if (obj.has("auto_fullscreen")) cfg.autoFullscreen = obj.optBoolean("auto_fullscreen", true)
            if (obj.has("loop_video")) cfg.loopVideo = obj.optBoolean("loop_video", false)
            if (obj.has("fallback_reply")) {
                val fb = obj.optString("fallback_reply").trim()
                if (fb.isNotEmpty()) cfg.fallbackReply = fb
            }

            // 跨平台导入：若导入的是 Windows 路径（如 C:\...）或不存在，自动回退到安卓 Movies 目录
            val rawRoot = obj.optString("video_root_dir", "").trim()
            val moviesDir = defaultMoviesDir()
            val rootValid = rawRoot.isNotEmpty() && !rawRoot.contains(":\\") && File(rawRoot).exists()
            cfg.videoRootDir = if (rootValid) rawRoot else moviesDir

            obj.optJSONArray("industries")?.let { arr ->
                val list = mutableListOf<IndustryConfig>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val name = item.optString("name").trim()
                    if (name.isEmpty()) continue
                    val aliases = mutableListOf<String>()
                    item.optJSONArray("aliases")?.let { aArr ->
                        for (j in 0 until aArr.length()) {
                            val a = aArr.optString(j).trim()
                            if (a.isNotEmpty()) aliases.add(a)
                        }
                    }
                    val rawPath = item.optString("path", "").trim()
                    val validPath = if (rawPath.isNotEmpty() && !rawPath.contains(":\\") && File(rawPath).exists()) {
                        rawPath
                    } else {
                        "${cfg.videoRootDir}/$name"
                    }
                    list.add(IndustryConfig(name, aliases, validPath))
                }
                cfg.industries = list
            }

            obj.optJSONArray("qa_pairs")?.let { arr ->
                val list = mutableListOf<QaPair>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val q = item.optString("question").trim()
                    val ans = item.optString("answer").trim()
                    if (q.isEmpty() || ans.isEmpty()) continue
                    val sims = mutableListOf<String>()
                    item.optJSONArray("similar_questions")?.let { sArr ->
                        for (j in 0 until sArr.length()) {
                            val s = sArr.optString(j).trim()
                            if (s.isNotEmpty()) sims.add(s)
                        }
                    }
                    list.add(QaPair(q, sims, ans))
                }
                cfg.qaPairs = list
            }

            return cfg
        }
    }
}

class ConfigRepository(context: Context) {
    private val configFile = File(context.filesDir, "config.json")
    private val atomicConfigFile = AtomicFile(configFile)
    @Volatile
    var config: AppConfig = load()
        private set

    fun load(): AppConfig {
        return try {
            val text = atomicConfigFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
            AppConfig.fromJson(text).also { config = it }
        } catch (_: Exception) {
            AppConfig.createDefault().also {
                config = it
                runCatching { save() }
            }
        }
    }

    @Synchronized
    fun save() {
        val stream = atomicConfigFile.startWrite()
        try {
            stream.write(config.toJson().toString(2).toByteArray(Charsets.UTF_8))
            atomicConfigFile.finishWrite(stream)
        } catch (error: Throwable) {
            atomicConfigFile.failWrite(stream)
            throw error
        }
    }

    fun exportJsonString(): String = config.toJson().toString(2)

    fun importFromJsonString(jsonStr: String): AppConfig {
        val parsed = AppConfig.fromJson(jsonStr)
        config = parsed
        save()
        return parsed
    }
}
