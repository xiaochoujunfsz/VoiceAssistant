package com.voiceassistant.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class PcmTo16kChunkerTest {
    @Test
    fun passesThrough16kMonoInFixedFrames() {
        val chunker = PcmTo16kChunker(captureRate = 16000, channels = 1, targetRate = 16000, frameSize = 4)
        val emitted = mutableListOf<FloatArray>()
        val input = shortArrayOf(16384, -16384, 8192, 0, 32767, -32768)

        chunker.push(input, 3) { emitted.add(it) }
        assertEquals(0, emitted.size)

        chunker.push(input.copyOfRange(3, 6), 3) { emitted.add(it) }
        assertEquals(1, emitted.size)
        assertEquals(4, emitted[0].size)
        assertEquals(0.5f, emitted[0][0], 1e-4f)
        assertEquals(-0.5f, emitted[0][1], 1e-4f)
        assertEquals(0.25f, emitted[0][2], 1e-4f)
        assertEquals(0.0f, emitted[0][3], 1e-4f)
    }

    @Test
    fun downsamples48kStereoTo16kMonoWithExactCount() {
        val chunker = PcmTo16kChunker(captureRate = 48000, channels = 2, targetRate = 16000, frameSize = 512)
        val frames = mutableListOf<FloatArray>()

        // 1 秒 48kHz 立体声（左声道 0.5，右声道 0.0 -> 混音均值应接近 0.25）
        val totalInFrames = 48000
        val pcm = ShortArray(totalInFrames * 2)
        for (i in 0 until totalInFrames) {
            pcm[i * 2] = 16384
            pcm[i * 2 + 1] = 0
        }

        // 按非对齐分片推送，验证跨边界状态连续性
        var offset = 0
        val stepShorts = 1002 // 501 stereo frames
        while (offset < pcm.size) {
            val len = minOf(stepShorts, pcm.size - offset)
            val slice = pcm.copyOfRange(offset, offset + len)
            chunker.push(slice, len) { frames.add(it) }
            offset += len
        }

        // 16000 / 512 = 31 帧（余 128 样本）
        assertEquals(31, frames.size)
        for (frame in frames) {
            assertEquals(512, frame.size)
            for (s in frame) {
                assertEquals(0.25f, s, 1e-4f)
            }
        }
    }

    @Test
    fun resamples44100StereoAcrossTinyChunksAndPreservesTone() {
        val chunker = PcmTo16kChunker(captureRate = 44100, channels = 2, targetRate = 16000, frameSize = 512)
        val out = ArrayList<Float>()

        val captureRate = 44100
        val freq = 1000.0
        val totalInFrames = captureRate // 1 秒
        val pcm = ShortArray(totalInFrames * 2)
        for (i in 0 until totalInFrames) {
            val v = (sin(2.0 * PI * freq * i / captureRate) * 20000.0).roundToInt().toShort()
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }

        // 包含最小 1 帧（2 short）以及普通块，验证不越界且无相位断裂
        var offset = 0
        val pattern = intArrayOf(2, 6, 14, 2822)
        var pIdx = 0
        while (offset < pcm.size) {
            val len = minOf(pattern[pIdx++ % pattern.size], pcm.size - offset)
            val slice = pcm.copyOfRange(offset, offset + len)
            chunker.push(slice, len) { frame ->
                assertEquals(512, frame.size)
                for (s in frame) out.add(s)
            }
            offset += len
        }

        // 1 秒 16kHz 约 31 帧 = 15872 点
        assertEquals(31 * 512, out.size)

        // 用与 1kHz 正弦波的相关性检查重采样波形质量
        var dot = 0.0
        var normRef = 0.0
        var normOut = 0.0
        for (i in 100 until out.size - 100) {
            val ref = sin(2.0 * PI * freq * i / 16000.0)
            val sample = out[i].toDouble()
            dot += ref * sample
            normRef += ref * ref
            normOut += sample * sample
        }
        val corr = abs(dot / kotlin.math.sqrt(normRef * normOut))
        assertTrue("1kHz 重采样相关性应高于 0.99，实际=$corr", corr > 0.99)
    }
}
