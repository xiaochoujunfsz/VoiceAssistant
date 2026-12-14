package com.voiceassistant.app.core

import com.voiceassistant.app.model.AppConfig
import com.voiceassistant.app.model.IndustryConfig
import com.voiceassistant.app.model.QaPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommandParserTest {
    private fun config() = AppConfig(
        wakeWords = mutableListOf("小智"),
        videoRootDir = "",
        industries = mutableListOf(
            IndustryConfig("医药", mutableListOf("医疗"), "/videos/医药"),
            IndustryConfig("金融", mutableListOf("银行"), "/videos/金融")
        ),
        qaPairs = mutableListOf(
            QaPair("你是谁", mutableListOf("介绍一下你自己"), "离线语音助手")
        )
    )

    @Test
    fun rejectsNegativeAndQuestionLikePlayerPhrases() {
        val cfg = config()

        assertEquals("unknown", CommandParser.parse("不要关闭视频", cfg).action)
        assertEquals("unknown", CommandParser.parse("我不想暂停", cfg).action)
        assertEquals("unknown", CommandParser.parse("能不能关闭视频", cfg).action)
    }

    @Test
    fun distinguishesPauseResumeAndMuteActions() {
        val cfg = config()

        assertEquals("pause", CommandParser.parse("请暂停一下", cfg).action)
        assertEquals("resume", CommandParser.parse("继续播放", cfg).action)
        assertEquals("unmute", CommandParser.parse("取消静音", cfg).action)
        assertEquals("mute", CommandParser.parse("静音", cfg).action)
    }

    @Test
    fun parsesIndustryAndVideoOrdinal() {
        val command = CommandParser.parse("小智，帮我播放第 2 个金融视频", config())

        assertEquals("play_video", command.action)
        assertEquals("金融", command.industryName)
        assertEquals(2, command.videoIndex)

        val keywordCommand = CommandParser.parse("播放不能错过的AI视频", config())
        assertEquals("play_video", keywordCommand.action)
        assertEquals("不能错过AI", keywordCommand.keyword)
    }

    @Test
    fun questionIndexMatchesCanonicalSimilarAndMinorRecognitionErrors() {
        val index = QuestionIndex(config().qaPairs)

        assertEquals("离线语音助手", index.exact("你是谁")?.answer)
        assertEquals("你是谁", index.exact("介绍一下你自己")?.question)
        assertEquals("你是谁", index.match("介绍下你自己")?.question)
        assertNull(index.match("好"))
    }

    @Test
    fun commandAudioBufferRetainsNewestSamplesWhenFull() {
        val buffer = CommandAudioBuffer(4)
        buffer.append(floatArrayOf(1f, 2f, 3f))
        buffer.append(floatArrayOf(4f, 5f, 6f))

        assertEquals(listOf(3f, 4f, 5f, 6f), buffer.toArrayIfLongEnough(4)?.toList())
    }

    @Test
    fun commandAudioBufferKeepsTailOfOversizedFrame() {
        val buffer = CommandAudioBuffer(3)
        buffer.append(floatArrayOf(1f, 2f, 3f, 4f, 5f))

        assertEquals(listOf(3f, 4f, 5f), buffer.toArrayIfLongEnough(3)?.toList())
    }
}
