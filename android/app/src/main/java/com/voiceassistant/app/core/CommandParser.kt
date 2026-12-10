package com.voiceassistant.app.core

import com.voiceassistant.app.model.AppConfig
import com.voiceassistant.app.model.IndustryConfig
import java.io.File

data class ParsedCommand(
    val action: String,
    val industryName: String = "",
    val targetDir: String = "",
    val videoIndex: Int? = null,
    val sortMode: String = "default",
    val keyword: String = "",
    val qaAnswer: String = "",
    val rawText: String = ""
)

object CommandParser {
    private val cnNumMap = mapOf(
        '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10
    )

    private val playKeywords = listOf("播放", "放一下", "放个", "播一下", "播个", "打开", "看", "来个", "来一个", "放")
    private val videoKeywords = listOf("视频", "影片", "电影", "宣传片", "短片", "录像", "片段", "演示")

    fun parse(rawText: String, config: AppConfig): ParsedCommand {
        val text = stripWakePrefix(rawText, config.wakeWords)
        if (text.isEmpty()) return ParsedCommand("unknown", rawText = rawText)

        // 1. 播放器控制类指令
        when {
            listOf("退出全屏", "取消全屏", "小屏", "还原窗口").any { it in text } ->
                return ParsedCommand("exit_fullscreen", rawText = rawText)
            listOf("全屏", "放大屏幕", "最大化").any { it in text } ->
                return ParsedCommand("fullscreen", rawText = rawText)
            listOf("静音", "取消静音", "闭嘴").any { it in text } ->
                return ParsedCommand("mute", rawText = rawText)
            listOf("声音大", "音量大", "大声", "调高音量", "增大音量", "音量加").any { it in text } ->
                return ParsedCommand("volume_up", rawText = rawText)
            listOf("声音小", "音量小", "小声", "调低音量", "减小音量", "音量减").any { it in text } ->
                return ParsedCommand("volume_down", rawText = rawText)
            listOf("下一个", "下一部", "下一集", "换一个", "切歌", "切视频").any { it in text } ->
                return ParsedCommand("next_video", rawText = rawText)
            listOf("上一个", "上一部", "上一集").any { it in text } ->
                return ParsedCommand("prev_video", rawText = rawText)
            listOf("快进", "往后跳", "前进一点").any { it in text } ->
                return ParsedCommand("forward", rawText = rawText)
            listOf("快退", "后退", "倒退", "往前跳").any { it in text } ->
                return ParsedCommand("backward", rawText = rawText)
            listOf(
                "关闭视频", "关闭播放", "停止播放", "关掉视频", "退出播放", "退出视频", "结束播放", "关闭播放器",
                "返回主界面", "回到主界面", "返回首页", "回到首页", "返回主页", "回到主页", "退回主界面"
            ).any { it in text } ->
                return ParsedCommand("close_video", rawText = rawText)
            listOf("暂停", "停一下", "继续播放", "继续", "恢复播放").any { it in text } ->
                return ParsedCommand("play_pause", rawText = rawText)
        }

        // 2. 行业匹配（配置 + 视频总目录下子文件夹）
        val matchedInd = matchIndustry(text, config)
        val hasPlay = playKeywords.any { it in text }
        val hasVideo = videoKeywords.any { it in text }
        val idx = extractVideoIndex(text)
        val sortMode = when {
            listOf("最新", "最近").any { it in text } -> "latest"
            listOf("随机", "随便").any { it in text } -> "random"
            else -> "default"
        }

        if (matchedInd != null) {
            return ParsedCommand(
                action = "play_video",
                industryName = matchedInd.name,
                targetDir = matchedInd.path,
                videoIndex = idx,
                sortMode = sortMode,
                rawText = rawText
            )
        }

        // 3. 通用视频关键词搜索（如“帮我播放产品演示视频”）
        if (hasVideo || (hasPlay && (idx != null || sortMode != "default"))) {
            val kw = extractVideoKeyword(text)
            return ParsedCommand(
                action = "play_video",
                targetDir = config.videoRootDir,
                videoIndex = idx,
                sortMode = sortMode,
                keyword = kw,
                rawText = rawText
            )
        }

        // 4. 自定义问答对（支持相似问 + 模糊匹配）
        val qaAns = matchQaPair(text, config)
        if (qaAns != null) {
            return ParsedCommand(
                action = "qa_reply",
                qaAnswer = qaAns,
                rawText = rawText
            )
        }

        return ParsedCommand("unknown", rawText = rawText)
    }

    private fun stripWakePrefix(raw: String, wakeWords: List<String>): String {
        var text = raw.trim()
        for (w in wakeWords) {
            val clean = w.trim()
            if (clean.isEmpty()) continue
            val idx = text.indexOf(clean)
            if (idx >= 0) {
                text = text.substring(idx + clean.length)
                    .trimStart(' ', '，', ',', '。', '！', '!', '？', '?', '、', '：', ':')
            }
        }
        return text.trim()
    }

    private fun matchIndustry(text: String, config: AppConfig): IndustryConfig? {
        val candidates = mutableListOf<Pair<String, IndustryConfig>>()
        for (ind in config.industries) {
            if (ind.name.isNotBlank()) candidates.add(ind.name to ind)
            for (alias in ind.aliases) {
                if (alias.isNotBlank()) candidates.add(alias to ind)
            }
        }
        // 自动补充视频总目录下的子文件夹作为行业候选
        val rootFile = File(config.videoRootDir)
        if (rootFile.exists() && rootFile.isDirectory) {
            rootFile.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { dir ->
                candidates.add(dir.name to IndustryConfig(dir.name, mutableListOf(), dir.absolutePath))
            }
        }
        candidates.sortByDescending { it.first.length }
        val lowerText = text.lowercase()
        for ((kw, ind) in candidates) {
            if (kw.lowercase() in lowerText) return ind
        }
        return null
    }

    private fun extractVideoIndex(text: String): Int? {
        Regex("第\\s*(\\d+)\\s*[个部集条]?").find(text)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("第\\s*([一二两三四五六七八九十])\\s*[个部集条]?").find(text)?.let {
            val ch = it.groupValues[1].firstOrNull()
            if (ch != null) return cnNumMap[ch]
        }
        return null
    }

    private fun extractVideoKeyword(text: String): String {
        var s = text
        val noise = listOf(
            "请帮我", "帮我", "给我", "麻烦", "请", "一下", "一个", "一部", "这个", "那个",
            "里面的", "里的", "里面", "桌面上的", "桌面的", "桌面", "电脑上的", "大屏上的",
            "播放", "放一下", "放个", "播一下", "播个", "打开", "来个", "来一个", "看看", "看",
            "最新", "最近", "随机", "随便", "的视频", "视频", "影片", "电影", "宣传片", "短片", "录像", "片段", "演示"
        )
        for (n in noise) s = s.replace(n, " ")
        s = s.replace(Regex("第\\s*[\\d一二两三四五六七八九十]+\\s*[个部集条]?"), " ")
        s = s.replace(Regex("[，。！？、,.!?\\s的]+"), "").trim()
        return if (s.length >= 2) s else ""
    }

    private fun normalizeQa(s: String): String {
        return s.trim().replace(Regex("[，。！？、,.!?\\s；;：:\"'“”‘’（）()]+"), "").lowercase()
    }

    private fun matchQaPair(text: String, config: AppConfig): String? {
        val normIn = normalizeQa(text)
        if (normIn.isEmpty() || config.qaPairs.isEmpty()) return null

        var bestExactScore = -1.0
        var bestExactAns: String? = null
        var bestFuzzyScore = 0.0
        var bestFuzzyAns: String? = null

        for (qa in config.qaPairs) {
            val allQs = listOf(qa.question) + qa.similarQuestions
            for (q in allQs) {
                val normQ = normalizeQa(q)
                if (normQ.isEmpty()) continue
                if (normIn == normQ) return qa.answer

                if (normQ.length >= 2 && (normQ in normIn || normIn in normQ)) {
                    val overlap = minOf(normQ.length, normIn.length).toDouble() / maxOf(normQ.length, normIn.length)
                    if (overlap >= 0.45) {
                        val score = normQ.length * 10.0 + overlap
                        if (score > bestExactScore) {
                            bestExactScore = score
                            bestExactAns = qa.answer
                        }
                    }
                }

                val sim = combinedSimilarity(normIn, normQ)
                if (sim >= 0.62 && sim > bestFuzzyScore) {
                    bestFuzzyScore = sim
                    bestFuzzyAns = qa.answer
                }
            }
        }
        return bestExactAns ?: bestFuzzyAns
    }

    private fun combinedSimilarity(a: String, b: String): Double {
        val lcs = longestCommonSubsequence(a, b)
        val seqRatio = (2.0 * lcs) / maxOf(1, a.length + b.length)
        val setA = a.toSet()
        val setB = b.toSet()
        val union = (setA + setB).size
        val charRatio = if (union == 0) 0.0 else (setA intersect setB).size.toDouble() / union
        return 0.65 * seqRatio + 0.35 * charRatio
    }

    private fun longestCommonSubsequence(a: String, b: String): Int {
        val dp = IntArray(b.length + 1)
        for (i in 1..a.length) {
            var prev = 0
            for (j in 1..b.length) {
                val temp = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev + 1 else maxOf(dp[j], dp[j - 1])
                prev = temp
            }
        }
        return dp[b.length]
    }
}
