package com.voiceassistant.app.core

import android.content.res.AssetManager
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType

/**
 * 将任意中文唤醒词转换为 sherpa-onnx WenetSpeech KWS 所需的声母 + 带声调韵母格式
 * 例如："小智助手" -> "x iǎo zh ì zh ù sh ǒu @小智助手"
 */
object PinyinKwsConverter {
    private val initials = listOf(
        "zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l",
        "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w"
    )

    private val format = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITH_TONE_MARK
        vCharType = HanyuPinyinVCharType.WITH_U_UNICODE
    }

    fun loadTokens(assets: AssetManager, assetPath: String): Set<String> {
        val set = HashSet<String>()
        assets.open(assetPath).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val token = line.trim().split(Regex("\\s+")).firstOrNull()
                if (!token.isNullOrEmpty()) set.add(token)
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
            for (ch in clean) {
                val pyArr = try {
                    PinyinHelper.toHanyuPinyinStringArray(ch, format)
                } catch (_: Exception) {
                    null
                }
                val py = pyArr?.firstOrNull()?.trim() ?: continue
                val (ini, fin) = splitInitialFinal(py)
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
                    if ((cIni.isEmpty() || cIni in tokensSet) && cFin in tokensSet) {
                        chosen = cIni to cFin
                        break
                    }
                }
                if (chosen == null && (ini == "y" || ini == "w")) {
                    val combined = ini + fin
                    when {
                        combined in tokensSet -> chosen = "" to combined
                        fin in tokensSet -> chosen = "" to fin
                    }
                }
                val finalPair = chosen ?: (ini to fin)
                if (finalPair.first.isNotEmpty()) tokenList.add(finalPair.first)
                if (finalPair.second.isNotEmpty()) tokenList.add(finalPair.second)
            }
            if (tokenList.isNotEmpty()) {
                lines.add("${tokenList.joinToString(" ")} @$clean")
            }
        }
        return lines.joinToString("\n")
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
