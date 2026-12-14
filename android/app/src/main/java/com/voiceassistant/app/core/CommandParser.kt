package com.voiceassistant.app.core

import com.voiceassistant.app.model.AppConfig
import com.voiceassistant.app.model.IndustryConfig
import com.voiceassistant.app.model.QaPair
import java.io.File

data class ParsedCommand(
    val action: String,
    val industryName: String = "",
    val targetDir: String = "",
    val videoIndex: Int? = null,
    val sortMode: String = "default",
    val keyword: String = "",
    val qaAnswer: String = "",
    val qaQuestion: String = "",
    val rawText: String = ""
)

object CommandParser {
    private val cnNumMap = mapOf(
        '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10
    )

    private val playKeywords = listOf("播放", "放一下", "放个", "播一下", "播个", "打开", "看", "来个", "来一个")
    private val videoKeywords = listOf("视频", "影片", "电影", "宣传片", "短片", "录像", "片段", "演示")

    private val nonCommand = Regex("不要|不想|别再|别[关播放停切打]|不用|不必|不能[关播放停切打]|不需要|不准|不可以|禁止|怎么|如何|为什么|是不是|能否|能不能|可不可以|可以不可以|(?:吗|呢|么)$")
    private val polite = Regex("^(?:(?:请你|请|帮我|给我|麻烦你|麻烦|你可以|可以|能帮我)|(?:现在|马上))+")
    private val filler = Regex("(?:吧|啦|啊|谢谢)+$")
    private val punctuation = Regex("[，。！？、,.!?：:；;\\s]+")

    fun parse(rawText: String, config: AppConfig, index: QuestionIndex = QuestionIndex(config.qaPairs)): ParsedCommand {
        val text = stripWakePrefix(rawText, config.wakeWords).replace(punctuation, "")
        if (text.isEmpty()) return ParsedCommand("unknown", rawText = rawText)

        fun qaResult(hit: QuestionIndex.Hit?): ParsedCommand =
            if (hit == null) ParsedCommand("unknown", rawText = rawText)
            else ParsedCommand("qa_reply", qaAnswer = hit.answer, qaQuestion = hit.question, rawText = rawText)

        index.exact(text)?.let { return qaResult(it) }
        if (nonCommand.containsMatchIn(text)) return qaResult(index.match(text))
        val wording = text.replace(polite, "").replace(filler, "")
        fun control(vararg phrases: String): Boolean = phrases.any {
            val variants = listOf(it, "${it}视频", "视频$it", "把视频$it", "把声音$it")
            wording in variants || wording.removeSuffix("一下") in variants
        }

        // 1. 播放器控制类指令
        when {
            control("退出全屏", "取消全屏", "小屏", "还原窗口") ->
                return ParsedCommand("exit_fullscreen", rawText = rawText)
            control("全屏", "放大屏幕", "最大化") ->
                return ParsedCommand("fullscreen", rawText = rawText)
            control("取消静音", "恢复声音") ->
                return ParsedCommand("unmute", rawText = rawText)
            control("静音", "闭嘴") ->
                return ParsedCommand("mute", rawText = rawText)
            control("声音大", "音量大", "大声", "调高音量", "增大音量", "音量加", "声音大一点", "大声一点", "大声点") ->
                return ParsedCommand("volume_up", rawText = rawText)
            control("声音小", "音量小", "小声", "调低音量", "减小音量", "音量减", "声音小一点", "小声一点", "小声点") ->
                return ParsedCommand("volume_down", rawText = rawText)
            control("下一个", "下一部", "下一集", "换一个", "切歌", "切视频") ->
                return ParsedCommand("next_video", rawText = rawText)
            control("上一个", "上一部", "上一集") ->
                return ParsedCommand("prev_video", rawText = rawText)
            control("快进", "往后跳", "前进一点") ->
                return ParsedCommand("forward", rawText = rawText)
            control("快退", "后退", "倒退", "往前跳") ->
                return ParsedCommand("backward", rawText = rawText)
            control(
                "关闭视频", "关闭播放", "停止播放", "关掉视频", "退出播放", "退出视频", "结束播放", "关闭播放器",
                "返回主界面", "回到主界面", "返回首页", "回到首页", "返回主页", "回到主页", "退回主界面"
            ) ->
                return ParsedCommand("close_video", rawText = rawText)
            control("暂停", "停一下") ->
                return ParsedCommand("pause", rawText = rawText)
            control("继续播放", "继续", "恢复播放") ->
                return ParsedCommand("resume", rawText = rawText)
        }

        // 2. 行业匹配（配置 + 视频总目录下子文件夹）
        val hasPlay = playKeywords.any { wording.startsWith(it) } ||
            listOf("随机", "随便", "我想看", "我要看").any { wording.startsWith(it) }
        val hasVideo = videoKeywords.any { it in wording }
        val isOpenFolder = listOf("文件夹", "目录", "路径").any { it in wording } &&
            listOf("打开", "进入", "查看", "浏览").any { wording.startsWith(it) }
        val matchedInd = if (hasPlay || isOpenFolder) matchIndustry(text, config) else null
        val idx = extractVideoIndex(text)
        val sortMode = when {
            listOf("最新", "最近").any { it in wording } -> "latest"
            listOf("随机", "随便").any { it in wording } -> "random"
            else -> "default"
        }

        if (isOpenFolder && (matchedInd != null || config.videoRootDir.isNotBlank())) {
            return ParsedCommand(
                action = "open_folder",
                industryName = matchedInd?.name ?: "视频总目录",
                targetDir = matchedInd?.path ?: config.videoRootDir,
                rawText = rawText
            )
        }
        if (matchedInd != null && hasPlay) {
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
        if (hasPlay && (hasVideo || idx != null || sortMode != "default" ||
                listOf("播放", "放一下", "放个", "播一下", "播个", "我想看", "我要看").any { wording.startsWith(it) })) {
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

        return qaResult(index.match(text))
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
            VideoScanner.industryDirectories(rootFile).forEach { dir ->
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

}

/** 问答配置变更后重建，先查精确问句，再对有公共字符的候选评分。 */
class QuestionIndex(pairs: List<QaPair>) {
    data class Hit(val question: String, val answer: String)

    private data class Entry(val text: String, val chars: Set<Char>, val hit: Hit)
    private val exact = LinkedHashMap<String, Entry>()
    private val postings = HashMap<Char, MutableList<Entry>>()
    private val punctuation = Regex("[，。！？、,.!?\\s；;：:\"'“”‘’（）()]+")
    val size: Int get() = exact.size

    init {
        for (pair in pairs) {
            val hit = Hit(pair.question.trim(), pair.answer.trim())
            if (hit.question.isEmpty() || hit.answer.isEmpty()) continue
            for (wording in listOf(hit.question) + pair.similarQuestions) {
                val text = normalize(wording)
                if (text.isEmpty() || text in exact) continue
                val entry = Entry(text, text.toSet(), hit)
                exact[text] = entry
                for (c in entry.chars) postings.getOrPut(c) { mutableListOf() }.add(entry)
            }
        }
    }

    private fun normalize(text: String) = text.replace(punctuation, "").trim().lowercase()

    fun exact(text: String): Hit? = exact[normalize(text)]?.hit

    fun match(text: String): Hit? {
        val input = normalize(text)
        exact[input]?.let { return it.hit }
        if (input.length < 2) return null
        val chars = input.toSet()
        val candidates = LinkedHashSet<Entry>()
        for (c in chars) postings[c]?.let(candidates::addAll)

        var subset: Entry? = null
        var subsetLength = 0
        var fuzzy: Entry? = null
        var bestScore = 0.0
        for (entry in candidates) {
            val other = entry.text
            val short = minOf(input.length, other.length)
            val long = maxOf(input.length, other.length)
            if (short < 2 || short * 4 < long) continue
            if ((input in other || other in input) && short.toDouble() / long >= 0.45) {
                if (other.length > subsetLength) {
                    subset = entry
                    subsetLength = other.length
                }
                continue
            }
            if (subset != null) continue
            val overlap = chars.count { it in entry.chars }
            val charScore = overlap.toDouble() / (chars.size + entry.chars.size - overlap)
            val span = input.length + other.length
            if (0.65 * (2.0 * short / span) + 0.35 * charScore < 0.62) continue
            val score = 0.65 * (2.0 * longestCommonSubsequence(input, other) / span) + 0.35 * charScore
            if (score >= 0.62 && score > bestScore) {
                bestScore = score
                fuzzy = entry
            }
        }
        return (subset ?: fuzzy)?.hit
    }

    private fun longestCommonSubsequence(a: String, b: String): Int {
        val dp = IntArray(b.length + 1)
        for (left in a) {
            var previous = 0
            for (index in b.indices) {
                val j = index + 1
                val temp = dp[j]
                dp[j] = if (left == b[index]) previous + 1 else maxOf(dp[j], dp[j - 1])
                previous = temp
            }
        }
        return dp[b.length]
    }
}
