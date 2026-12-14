package com.voiceassistant.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class QaExcelImporterTest {
    @Test
    fun skipsMissingAnswersInThreeColumnSheets() {
        val csv = "标准问,相似问,回复内容\n开门时间,几点开门,\n地址,在哪里\n票价,多少钱,免费"
        val result = QaExcelImporter.parse(csv.byteInputStream(), "问答.csv")
        assertEquals(2, result.skippedRows)
        assertEquals("免费", result.pairs.single().answer)
    }

    @Test
    fun acceptsTwoColumnAnswers() {
        val csv = "问题,答案\n地址,一楼"
        assertEquals("一楼", QaExcelImporter.parse(csv.byteInputStream(), "问答.csv").pairs.single().answer)
    }

    @Test
    fun parsesCsvWithBomMultilineQuotesAndGbk() {
        val utf8Csv = "\uFEFF标准问,相似问,回复内容\r\n" +
            "你是谁,\"你叫什么\n介绍一下自己\",我是离线语音助手。\r\n" +
            "展厅在哪,地址,在一楼大厅。\r\n"
        val res = QaExcelImporter.parse(ByteArrayInputStream(utf8Csv.toByteArray(Charsets.UTF_8)), "qa.csv")

        assertEquals(2, res.pairs.size)
        assertEquals("你是谁", res.pairs[0].question)
        assertEquals(listOf("你叫什么", "介绍一下自己"), res.pairs[0].similarQuestions)
        assertEquals("我是离线语音助手。", res.pairs[0].answer)

        val gbkCsv = "问题,回答\r\n营业时间,早上九点到下午六点\r\n"
        val gbkRes = QaExcelImporter.parse(
            ByteArrayInputStream(gbkCsv.toByteArray(Charset.forName("GBK"))),
            "qa_gbk.csv"
        )
        assertEquals(1, gbkRes.pairs.size)
        assertEquals("营业时间", gbkRes.pairs[0].question)
        assertEquals("早上九点到下午六点", gbkRes.pairs[0].answer)
    }

    @Test
    fun rejectsOldBinaryXlsWithClearMessage() {
        val oleHeader = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        try {
            QaExcelImporter.parse(ByteArrayInputStream(oleHeader), "old.xls")
            fail("应当拒绝旧版 .xls 二进制格式")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message?.contains(".xls") == true)
        }
    }

    @Test
    fun colRefToIndexRejectsHugeOrNonAsciiRefs() {
        assertEquals(0, QaExcelImporter.colRefToIndex("A1", 0))
        assertEquals(2, QaExcelImporter.colRefToIndex("C2", 0))
        assertEquals(26, QaExcelImporter.colRefToIndex("AA5", 0))
        assertEquals(16383, QaExcelImporter.colRefToIndex("XFD1", 0))
        assertEquals(-1, QaExcelImporter.colRefToIndex("AAAA1", 0))
        // 非 ASCII 字符不应当被当成列字母参与运算
        assertEquals(1, QaExcelImporter.colRefToIndex("中文1", 1))
    }

    @Test
    fun parsesXlsxWithNamespacesPhoneticTagsAndFarEmptyColumns() {
        val sharedStringsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <x:sst xmlns:x="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <x:si><x:t>标准问</x:t></x:si>
              <x:si><x:t>相似问</x:t></x:si>
              <x:si><x:t>回复内容</x:t></x:si>
              <x:si><x:t>你是谁</x:t><x:rPh sb="0" eb="1"><x:t>NI</x:t></x:rPh></x:si>
              <x:si><x:t>介绍自己，你叫什么</x:t></x:si>
              <x:si><x:t>我是展厅助手。</x:t></x:si>
            </x:sst>
        """.trimIndent()

        val sheetXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <x:worksheet xmlns:x="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <x:sheetData>
                <x:row r="1">
                  <x:c r="A1" t="s"><x:v>0</x:v></x:c>
                  <x:c r="B1" t="s"><x:v>1</x:v></x:c>
                  <x:c r="C1" t="s"><x:v>2</x:v></x:c>
                  <x:c r="XFD1" s="1"/>
                </x:row>
                <x:row r="2">
                  <x:c r="A2" t="s"><x:v>3</x:v></x:c>
                  <x:c r="B2" t="s"><x:v>4</x:v></x:c>
                  <x:c r="C2" t="s"><x:v>5</x:v></x:c>
                  <x:c r="XFD2" t="inlineStr"><x:is><x:t>忽略远端列</x:t></x:is></x:c>
                </x:row>
                <x:row r="3">
                  <x:c r="A3" t="inlineStr"><x:is><x:t>展厅开放时间</x:t></x:is></x:c>
                  <x:c r="C3" t="inlineStr"><x:is><x:r><x:t>全天开放</x:t></x:r></x:is></x:c>
                </x:row>
                <x:row r="999">
                  <x:c r="A999" s="2"/>
                </x:row>
              </x:sheetData>
            </x:worksheet>
        """.trimIndent()

        val zipBytes = buildZip(
            mapOf(
                "xl/sharedStrings.xml" to sharedStringsXml.toByteArray(Charsets.UTF_8),
                "xl/worksheets/sheet1.xml" to sheetXml.toByteArray(Charsets.UTF_8)
            )
        )

        val res = QaExcelImporter.parse(ByteArrayInputStream(zipBytes), "qa.xlsx")
        assertEquals(2, res.pairs.size)
        assertEquals("你是谁", res.pairs[0].question)
        assertEquals(listOf("介绍自己", "你叫什么"), res.pairs[0].similarQuestions)
        assertEquals("我是展厅助手。", res.pairs[0].answer)
        assertEquals("展厅开放时间", res.pairs[1].question)
        assertEquals("全天开放", res.pairs[1].answer)
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }
}
