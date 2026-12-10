package com.voiceassistant.app.core

import android.content.res.AssetManager
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType
import java.text.Normalizer

/**
 * 将任意中文唤醒词转换为 sherpa-onnx WenetSpeech KWS 所需的声母 + 带声调韵母格式
 * 例如："小智助手" -> "x iǎo zh ì zh ù sh ǒu @小智助手"
 * 多条唤醒词用 "/" 分隔（sherpa-onnx createStream(keywords) 规范）
 */
object PinyinKwsConverter {
    private val initials = listOf(
        "zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l",
        "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w"
    )

    private val toneMap = mapOf(
        'a' to charArrayOf('a', 'ā', 'á', 'ǎ', 'à'),
        'o' to charArrayOf('o', 'ō', 'ó', 'ǒ', 'ò'),
        'e' to charArrayOf('e', 'ē', 'é', 'ě', 'è'),
        'i' to charArrayOf('i', 'ī', 'í', 'ǐ', 'ì'),
        'u' to charArrayOf('u', 'ū', 'ú', 'ǔ', 'ù'),
        'ü' to charArrayOf('ü', 'ǖ', 'ǘ', 'ǚ', 'ǜ')
    )

    // 使用数字声调 + v，避免 pinyin4j WITH_TONE_MARK 在安卓上的编码兼容问题
    private val format = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITH_TONE_NUMBER
        vCharType = HanyuPinyinVCharType.WITH_V
    }

    fun loadTokens(assets: AssetManager, assetPath: String): Set<String> {
        val set = HashSet<String>()
        assets.open(assetPath).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val token = line.trim().split(Regex("\\s+")).firstOrNull()
                if (!token.isNullOrEmpty()) {
                    set.add(Normalizer.normalize(token, Normalizer.Form.NFC))
                }
            }
        }
        return set
    }

    fun buildKeywordsString(wakeWords: List<String>, tokensSet: Set<String>): String {
        val lines = mutableListOf<String>()
        for (raw in wakeWords) {
            val clean = raw.filter { it in '\u4e00'..'\u9fff' }
            if (clean.isEmpty()) continue
            val tokenList = mutableListOf<String>()
            var allValid = true

            for (ch in clean) {
                val pyArr = try {
                    PinyinHelper.toHanyuPinyinStringArray(ch, format)
                } catch (_: Exception) {
                    null
                }
                val rawPy = pyArr?.firstOrNull()?.trim()
                if (rawPy.isNullOrEmpty()) {
                    allValid = false
                    break
                }
                val markedPy = numberPinyinToToneMark(rawPy)
                val (ini, fin) = splitInitialFinal(markedPy)

                val candidates = mutableListOf<Pair<String, String>>()
                if (ini.isNotEmpty()) {
                    candidates.add(ini to fin)
                    candidates.add(ini to fin.replace("ü", "v"))
                    candidates.add(ini to fin.replace("ü", "u"))
                } else {
                    candidates.add("" to fin)
                    candidates.add("" to fin.replace("ü", "v"))
                }

                var chosen: Pair<String, String>? = null
                for ((cIni, cFin) in candidates) {
                    val nFin = Normalizer.normalize(cFin, Normalizer.Form.NFC)
                    if ((cIni.isEmpty() || cIni in tokensSet) && nFin in tokensSet) {
                        chosen = cIni to nFin
                        break
                    }
                }
                if (chosen == null && (ini == "y" || ini == "w")) {
                    val combined = Normalizer.normalize(ini + fin, Normalizer.Form.NFC)
                    val nFin = Normalizer.normalize(fin, Normalizer.Form.NFC)
                    when {
                        combined in tokensSet -> chosen = "" to combined
                        nFin in tokensSet -> chosen = "" to nFin
                    }
                }

                if (chosen == null) {
                    allValid = false
                    break
                }
                if (chosen.first.isNotEmpty()) tokenList.add(chosen.first)
                if (chosen.second.isNotEmpty()) tokenList.add(chosen.second)
            }

            if (allValid && tokenList.isNotEmpty()) {
                lines.add("${tokenList.joinToString(" ")} @$clean")
            }
        }
        // sherpa-onnx createStream(keywords) 要求多条唤醒词用 "/" 分隔
        return lines.joinToString("/")
    }

    /**
     * 将数字声调拼音（如 xiao3, zhi4, lv4）按汉语拼音标调规则转为标准 NFC 声调拼音
     */
    private fun numberPinyinToToneMark(pyNum: String): String {
        val last = pyNum.lastOrNull() ?: return pyNum
        val tone = if (last in '1'..'5') last - '0' else 5
        val base = (if (last in '1'..'5') pyNum.dropLast(1) else pyNum)
            .replace("u:", "ü")
            .replace("v", "ü")

        if (tone !in 1..4) return base

        // 汉语拼音标调规则：a > o > e > (iu标u, ui标i) > i/u/ü
        val targetIdx = when {
            'a' in base -> base.indexOf('a')
            'o' in base -> base.indexOf('o')
            'e' in base -> base.indexOf('e')
            "iu" in base -> base.indexOf("iu") + 1
            "ui" in base -> base.indexOf("ui") + 1
            'i' in base -> base.indexOf('i')
            'u' in base -> base.indexOf('u')
            'ü' in base -> base.indexOf('ü')
            else -> -1
        }
        if (targetIdx < 0) return base

        val ch = base[targetIdx]
        val marked = toneMap[ch]?.getOrNull(tone) ?: ch
        val result = base.substring(0, targetIdx) + marked + base.substring(targetIdx + 1)
        return Normalizer.normalize(result, Normalizer.Form.NFC)
    }

    private fun splitInitialFinal(py: String): Pair<String, String> {
        for (ini in initials) {
            if (py.startsWith(ini) && py.length > ini.length) {
                return ini to py.substring(ini.length)
            }
        }
        return "" to py
    }
}
