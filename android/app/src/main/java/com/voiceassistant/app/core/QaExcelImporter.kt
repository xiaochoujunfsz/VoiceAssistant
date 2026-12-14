package com.voiceassistant.app.core

import com.voiceassistant.app.model.QaPair
import org.xml.sax.Attributes
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/**
 * 安卓纯原生 Excel (.xlsx) / CSV 问答对批量导入器（零第三方重型依赖）：
 * 支持两种表格列结构：
 * - 3 列：标准问 | 相似问（逗号/分号/斜杠/换行分隔） | 回复内容
 * - 2 列：标准问 | 回复内容
 * 自动识别并跳过表头行。
 */
object QaExcelImporter {

    private const val MAX_CSV_BYTES = 12 * 1024 * 1024
    private const val MAX_XML_ENTRY_BYTES = 24 * 1024 * 1024
    private const val MAX_COLS = 16
    private const val MAX_ROWS = 50_000

    data class ImportResult(
        val pairs: List<QaPair>,
        val skippedRows: Int
    )

    fun parseFile(file: File): ImportResult {
        return file.inputStream().use { parse(it, file.name) }
    }

    fun parse(inputStream: InputStream, fileName: String?): ImportResult {
        val bis = BufferedInputStream(inputStream, 16 * 1024)
        val head = peekMagic(bis, 4)
        if (head.isEmpty()) {
            throw IllegalArgumentException("文件内容为空")
        }

        val lower = (fileName ?: "").lowercase()
        val isZip = head.size >= 2 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
        val isOldXls = head.size >= 4 &&
            head[0] == 0xD0.toByte() &&
            head[1] == 0xCF.toByte() &&
            head[2] == 0x11.toByte() &&
            head[3] == 0xE0.toByte()

        if (isOldXls || (lower.endsWith(".xls") && !isZip)) {
            throw IllegalArgumentException("暂不支持旧版 .xls 格式，请在 Excel/WPS 中「另存为 .xlsx 或 .csv」后再导入")
        }

        val rows = if (lower.endsWith(".xlsx") || isZip) {
            if (!isZip) {
                throw IllegalArgumentException("该 .xlsx 文件不是有效的 Excel 压缩包，可能已损坏或实为其他格式")
            }
            parseXlsxRows(bis)
        } else {
            val bytes = readBoundedBytes(bis, MAX_CSV_BYTES, "CSV 文件过大（超过 12MB），请确认未选错文件")
            parseCsvRows(bytes)
        }
        return rowsToQaPairs(rows)
    }

    private fun peekMagic(bis: BufferedInputStream, maxLen: Int): ByteArray {
        bis.mark(maxLen + 4)
        val buf = ByteArray(maxLen)
        var offset = 0
        while (offset < maxLen) {
            val n = bis.read(buf, offset, maxLen - offset)
            if (n <= 0) break
            offset += n
        }
        bis.reset()
        return if (offset == maxLen) buf else buf.copyOf(offset)
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int, overflowMessage: String): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException(overflowMessage)
            }
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    private fun rowsToQaPairs(rows: List<List<String>>): ImportResult {
        val result = mutableListOf<QaPair>()
        var skipped = 0
        var headerChecked = false
        var hasSimilarColumn = false

        for (rawRow in rows) {
            val cols = rawRow.map { it.trim() }
            if (cols.all { it.isEmpty() }) continue

            // 自动跳过首行表头（如：标准问 / 问题 / 相似问 / 回复 / 答案）
            if (!headerChecked) {
                headerChecked = true
                val first = cols.getOrNull(0)?.lowercase() ?: ""
                val second = cols.getOrNull(1)?.lowercase() ?: ""
                val third = cols.getOrNull(2)?.lowercase() ?: ""
                val isHeader = first in listOf("标准问", "问题", "question", "主问题", "问") ||
                    second in listOf("相似问", "相似问题", "同义问", "回复", "回答", "答案", "回复内容", "answer") ||
                    third in listOf("回复", "回答", "答案", "回复内容", "answer")
                if (isHeader) {
                    hasSimilarColumn = second in listOf("相似问", "相似问题", "同义问", "similar", "similar_questions") ||
                        third in listOf("回复", "回答", "答案", "回复内容", "answer")
                    continue
                }
            }

            val q = cols.getOrNull(0)?.trim() ?: ""
            if (q.isEmpty()) {
                skipped++
                continue
            }

            val similarStr: String
            val answer: String
            if (cols.size >= 3 && cols[2].isNotEmpty()) {
                similarStr = cols[1]
                answer = cols[2]
            } else if (!hasSimilarColumn && cols.size >= 2 && cols[1].isNotEmpty()) {
                similarStr = ""
                answer = cols[1]
            } else {
                skipped++
                continue
            }

            val similars = similarStr
                .replace("，", ",")
                .replace("；", ",")
                .replace(";", ",")
                .replace("/", ",")
                .replace("、", ",")
                .replace("\r\n", ",")
                .replace("\n", ",")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != q }
                .distinct()
                .toMutableList()

            result.add(QaPair(question = q, similarQuestions = similars, answer = answer))
        }
        return ImportResult(result, skipped)
    }

    /**
     * 流式解析 .xlsx（OpenXML ZIP 中的 sharedStrings.xml 与第一个 worksheet），
     * 跳过图片/样式等无关条目，避免整包读入内存导致大屏 OOM 闪退。
     */
    private fun parseXlsxRows(inputStream: InputStream): List<List<String>> {
        var sharedStringsBytes: ByteArray? = null
        var sheetBytes: ByteArray? = null
        var hasSheet1 = false

        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.replace('\\', '/').trimStart('/').lowercase()
                    if (name == "xl/sharedstrings.xml") {
                        sharedStringsBytes = readBoundedBytes(
                            zis,
                            MAX_XML_ENTRY_BYTES,
                            "Excel 文本表过大（超过 24MB），请精简表格内容后再导入"
                        )
                    } else if (name == "xl/worksheets/sheet1.xml") {
                        sheetBytes = readBoundedBytes(
                            zis,
                            MAX_XML_ENTRY_BYTES,
                            "Excel 工作表数据过大（超过 24MB），请清理空白格式行/列或另存为 CSV 后导入"
                        )
                        hasSheet1 = true
                    } else if (!hasSheet1 && sheetBytes == null && name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml")) {
                        sheetBytes = readBoundedBytes(
                            zis,
                            MAX_XML_ENTRY_BYTES,
                            "Excel 工作表数据过大（超过 24MB），请清理空白格式行/列或另存为 CSV 后导入"
                        )
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val sharedStrings = if (sharedStringsBytes != null) {
            parseSharedStrings(sharedStringsBytes!!)
        } else {
            emptyList()
        }

        val sheetData = sheetBytes ?: throw IllegalArgumentException("未在 Excel 中找到工作表内容（请确保为标准 .xlsx 格式）")
        return parseWorksheet(sheetData, sharedStrings)
    }

    private class MaxRowsReachedException : SAXException("max rows reached")

    private fun newSaxFactory(): SAXParserFactory = SAXParserFactory.newInstance().apply {
        isNamespaceAware = true
    }

    private fun tagLocalName(localName: String?, qName: String?): String {
        if (!localName.isNullOrEmpty()) return localName
        return qName?.substringAfter(':') ?: ""
    }

    private fun parseSharedStrings(xmlBytes: ByteArray): List<String> {
        val list = mutableListOf<String>()
        val parser = newSaxFactory().newSAXParser()
        val handler = object : DefaultHandler() {
            var inSi = false
            var inT = false
            var inPhonetic = false
            val sb = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                when (tagLocalName(localName, qName)) {
                    "si" -> {
                        inSi = true
                        inPhonetic = false
                        sb.clear()
                    }
                    "rPh" -> if (inSi) inPhonetic = true
                    "t" -> if (inSi && !inPhonetic) inT = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inSi && inT && !inPhonetic) {
                    sb.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                when (tagLocalName(localName, qName)) {
                    "t" -> inT = false
                    "rPh" -> inPhonetic = false
                    "si" -> {
                        list.add(sb.toString())
                        inSi = false
                        inT = false
                        inPhonetic = false
                    }
                }
            }
        }
        parser.parse(ByteArrayInputStream(xmlBytes), handler)
        return list
    }

    private fun parseWorksheet(xmlBytes: ByteArray, sharedStrings: List<String>): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val parser = newSaxFactory().newSAXParser()
        val handler = object : DefaultHandler() {
            var currentRow = mutableListOf<String>()
            var inRow = false
            var inCell = false
            var cellType = ""
            var cellColIdx = -1
            var inV = false
            var inInlineStr = false
            var inInlineT = false
            val cellText = StringBuilder()

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                when (tagLocalName(localName, qName)) {
                    "row" -> {
                        inRow = true
                        currentRow = mutableListOf()
                    }
                    "c" -> if (inRow) {
                        inCell = true
                        cellType = attributes?.getValue("t") ?: ""
                        val ref = attributes?.getValue("r") ?: ""
                        cellColIdx = colRefToIndex(ref, currentRow.size)
                        inV = false
                        inInlineStr = false
                        inInlineT = false
                        cellText.clear()
                    }
                    "v" -> if (inCell) inV = true
                    "is" -> if (inCell && cellType == "inlineStr") inInlineStr = true
                    "t" -> if (inCell && (cellType == "inlineStr" || inInlineStr)) inInlineT = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inCell && (inV || inInlineT)) {
                    cellText.append(ch, start, length)
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                when (tagLocalName(localName, qName)) {
                    "v" -> inV = false
                    "t" -> inInlineT = false
                    "is" -> inInlineStr = false
                    "c" -> if (inCell) {
                        if (cellColIdx in 0 until MAX_COLS) {
                            val rawVal = cellText.toString()
                            val value = if (cellType == "s") {
                                val idx = rawVal.trim().toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                            } else {
                                rawVal
                            }
                            if (value.isNotEmpty() || cellColIdx < currentRow.size) {
                                while (currentRow.size <= cellColIdx) currentRow.add("")
                                currentRow[cellColIdx] = value
                            }
                        }
                        inCell = false
                        cellColIdx = -1
                        cellType = ""
                        inV = false
                        inInlineStr = false
                        inInlineT = false
                    }
                    "row" -> {
                        if (currentRow.any { it.isNotBlank() }) {
                            rows.add(currentRow)
                            if (rows.size >= MAX_ROWS) throw MaxRowsReachedException()
                        }
                        inRow = false
                        inCell = false
                    }
                }
            }
        }
        try {
            parser.parse(ByteArrayInputStream(xmlBytes), handler)
        } catch (_: MaxRowsReachedException) {
        }
        return rows
    }

    /**
     * 将 Excel 单元格坐标（如 "C2" -> 2, "AA5" -> 26）转为 0-based 列号，严格限制 ASCII 字母防越界 OOM
     */
    internal fun colRefToIndex(ref: String, fallbackIdx: Int): Int {
        val letters = ref.takeWhile { it in 'A'..'Z' || it in 'a'..'z' }.uppercase()
        if (letters.isEmpty()) return fallbackIdx
        if (letters.length > 3) return -1
        var idx = 0
        for (ch in letters) {
            idx = idx * 26 + (ch - 'A' + 1)
        }
        return idx - 1
    }

    /**
     * 兼容 CSV 文本文件（自动兼容 UTF-8 / UTF-8 BOM / GBK 及带引号多行字段）
     */
    private fun parseCsvRows(bytes: ByteArray): List<List<String>> {
        val text = decodeSmart(bytes).removePrefix("\uFEFF")
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0

        fun finishRow() {
            currentRow.add(sb.toString())
            sb.clear()
            if (currentRow.any { it.isNotBlank() } && rows.size < MAX_ROWS) {
                rows.add(currentRow.toList())
            }
            currentRow.clear()
        }

        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < text.length && text[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == ',' && !inQuotes -> {
                    currentRow.add(sb.toString())
                    sb.clear()
                }
                (ch == '\r' || ch == '\n') && !inQuotes -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
                        i++
                    }
                    finishRow()
                }
                else -> sb.append(ch)
            }
            i++
        }
        if (sb.isNotEmpty() || currentRow.isNotEmpty()) {
            finishRow()
        }
        return rows
    }

    private fun decodeSmart(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return try {
            String(bytes, Charset.forName("GBK"))
        } catch (_: Exception) {
            utf8
        }
    }
}
