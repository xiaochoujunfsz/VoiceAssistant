package com.voiceassistant.app.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * 线程安全的 16kHz TTS 播放参考音频环形缓冲区：
 * OfflineTtsEngine 每写入 AudioTrack 一段 PCM，同步写入此处供 SoftwareAec 实时回声消除。
 */
class TtsRefRingBuffer(private val capacity: Int = 16000 * 2) {
    private val buf = FloatArray(capacity)
    private var readPos = 0
    private var writePos = 0
    private var count = 0

    @Synchronized
    fun write(samples: FloatArray, offset: Int, len: Int) {
        for (i in 0 until len) {
            if (count == capacity) {
                readPos = (readPos + 1) % capacity
                count--
            }
            buf[writePos] = samples[offset + i]
            writePos = (writePos + 1) % capacity
            count++
        }
    }

    @Synchronized
    fun readInto(dst: FloatArray): Boolean {
        val n = dst.size
        if (count == 0) {
            dst.fill(0f)
            return false
        }
        val toRead = minOf(n, count)
        for (i in 0 until toRead) {
            dst[i] = buf[readPos]
            readPos = (readPos + 1) % capacity
        }
        count -= toRead
        for (i in toRead until n) {
            dst[i] = 0f
        }
        return true
    }

    @Synchronized
    fun clear() {
        readPos = 0
        writePos = 0
        count = 0
    }
}

/**
 * 纯 Kotlin 轻量频域分块自适应回声消除器 (PBFDAF)：
 * - 零外部依赖，适配所有安卓展厅大屏/平板（无需依赖厂商 HAL AEC）
 * - 20 块 × 256 点 = 320ms 回声尾长，实时消除扬声器 TTS 回声，支持播报期 0 延迟打断
 */
class SoftwareAec(
    private val blockSize: Int = 256,
    private val numBlocks: Int = 20,
    private val mu: Float = 0.72f,
    private val reg: Float = 1e-2f
) {
    private val n = blockSize * 2 // 512 点 FFT
    private val nFreq = n / 2 + 1

    private val wRe = Array(numBlocks) { FloatArray(nFreq) }
    private val wIm = Array(numBlocks) { FloatArray(nFreq) }
    private val xHistRe = Array(numBlocks) { FloatArray(nFreq) }
    private val xHistIm = Array(numBlocks) { FloatArray(nFreq) }

    private val xPrev = FloatArray(blockSize)
    private val power = FloatArray(nFreq) { 1e-2f }

    // 复用 FFT 工作区，零 GC 分配
    private val fftRe = FloatArray(n)
    private val fftIm = FloatArray(n)
    private val ySpecRe = FloatArray(nFreq)
    private val ySpecIm = FloatArray(nFreq)
    private val eSpecRe = FloatArray(nFreq)
    private val eSpecIm = FloatArray(nFreq)

    private val cosTable = FloatArray(n / 2)
    private val sinTable = FloatArray(n / 2)
    private val bitRev = IntArray(n)

    @Volatile
    var erleDb: Float = 0f
        private set

    private var smoothMic = 1e-6f
    private var smoothErr = 1e-6f

    init {
        for (i in 0 until n / 2) {
            val angle = -2.0 * PI * i / n
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) {
            var rev = 0
            var x = i
            for (b in 0 until bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }
    }

    fun processFrame(mic: FloatArray, ref: FloatArray): FloatArray {
        val len = mic.size
        if (len < blockSize) return mic
        val out = FloatArray(len)
        var pos = 0
        while (pos + blockSize <= len) {
            processBlock(mic, ref, out, pos)
            pos += blockSize
        }
        if (pos < len) {
            System.arraycopy(mic, pos, out, pos, len - pos)
        }
        return out
    }

    private fun processBlock(mic: FloatArray, ref: FloatArray, out: FloatArray, offset: Int) {
        // 1. 构造 overlap-save 输入 [xPrev, refBlock] 并做正变换
        System.arraycopy(xPrev, 0, fftRe, 0, blockSize)
        System.arraycopy(ref, offset, fftRe, blockSize, blockSize)
        System.arraycopy(ref, offset, xPrev, 0, blockSize)
        fftIm.fill(0f)
        fft(fftRe, fftIm, inverse = false)

        // 历史频谱右移一格
        val recycledRe = xHistRe[numBlocks - 1]
        val recycledIm = xHistIm[numBlocks - 1]
        for (m in numBlocks - 1 downTo 1) {
            xHistRe[m] = xHistRe[m - 1]
            xHistIm[m] = xHistIm[m - 1]
        }
        for (k in 0 until nFreq) {
            recycledRe[k] = fftRe[k]
            recycledIm[k] = fftIm[k]
        }
        xHistRe[0] = recycledRe
        xHistIm[0] = recycledIm

        // 2. 频域卷积估计回声 Y = sum(W * X)
        ySpecRe.fill(0f)
        ySpecIm.fill(0f)
        for (m in 0 until numBlocks) {
            val wr = wRe[m]
            val wi = wIm[m]
            val xr = xHistRe[m]
            val xi = xHistIm[m]
            for (k in 0 until nFreq) {
                ySpecRe[k] += wr[k] * xr[k] - wi[k] * xi[k]
                ySpecIm[k] += wr[k] * xi[k] + wi[k] * xr[k]
            }
        }
        unpackHermitian(ySpecRe, ySpecIm, fftRe, fftIm)
        fft(fftRe, fftIm, inverse = true)

        // 3. 计算残差 err = mic - y
        var refE = 0f
        var micE = 0f
        var yE = 0f
        var errE = 0f
        for (i in 0 until blockSize) {
            val mVal = mic[offset + i]
            val rVal = ref[offset + i]
            val yVal = fftRe[blockSize + i]
            val eVal = mVal - yVal
            out[offset + i] = eVal
            refE += rVal * rVal
            micE += mVal * mVal
            yE += yVal * yVal
            errE += eVal * eVal
        }
        val invB = 1f / blockSize
        refE *= invB
        micE = micE * invB + 1e-8f
        yE = yE * invB + 1e-8f
        errE = errE * invB + 1e-8f

        if (refE > 1e-6f) {
            // 双讲保护：滤波器已收敛且残差高于回声估计 12% 时冻结权重防发散
            val isDoubleTalk = (erleDb > 6f) && (errE > 0.12f * yE)
            val effMu = if (!isDoubleTalk) {
                smoothMic = 0.92f * smoothMic + 0.08f * micE
                smoothErr = 0.92f * smoothErr + 0.08f * errE
                erleDb = (10.0 * log10(((smoothMic + 1e-9f) / (smoothErr + 1e-9f)).toDouble())).toFloat()
                mu
            } else {
                0.005f
            }

            // 4. 误差频谱 E = FFT([0..0, err])
            for (i in 0 until blockSize) fftRe[i] = 0f
            System.arraycopy(out, offset, fftRe, blockSize, blockSize)
            fftIm.fill(0f)
            fft(fftRe, fftIm, inverse = false)
            for (k in 0 until nFreq) {
                eSpecRe[k] = fftRe[k]
                eSpecIm[k] = fftIm[k]
            }

            // 5. 更新频点能量并更新各块权重（带时域截断约束）
            for (k in 0 until nFreq) {
                var p = 0f
                for (m in 0 until numBlocks) {
                    val xr = xHistRe[m][k]
                    val xi = xHistIm[m][k]
                    p += xr * xr + xi * xi
                }
                power[k] = 0.72f * power[k] + 0.28f * p
            }

            for (m in 0 until numBlocks) {
                val xr = xHistRe[m]
                val xi = xHistIm[m]
                val wr = wRe[m]
                val wi = wIm[m]
                for (k in 0 until nFreq) {
                    val step = effMu / (power[k] + reg)
                    val er = eSpecRe[k] * step
                    val ei = eSpecIm[k] * step
                    // E * conj(X)
                    val gr = er * xr[k] + ei * xi[k]
                    val gi = ei * xr[k] - er * xi[k]
                    ySpecRe[k] = gr
                    ySpecIm[k] = gi
                }
                unpackHermitian(ySpecRe, ySpecIm, fftRe, fftIm)
                fft(fftRe, fftIm, inverse = true)
                for (i in blockSize until n) fftRe[i] = 0f
                fftIm.fill(0f)
                fft(fftRe, fftIm, inverse = false)
                for (k in 0 until nFreq) {
                    wr[k] += fftRe[k]
                    wi[k] += fftIm[k]
                }
            }
        }
    }

    private fun unpackHermitian(specRe: FloatArray, specIm: FloatArray, outRe: FloatArray, outIm: FloatArray) {
        outRe[0] = specRe[0]
        outIm[0] = 0f
        outRe[n / 2] = specRe[n / 2]
        outIm[n / 2] = 0f
        for (k in 1 until n / 2) {
            outRe[k] = specRe[k]
            outIm[k] = specIm[k]
            outRe[n - k] = specRe[k]
            outIm[n - k] = -specIm[k]
        }
    }

    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size ushr 1
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in 0 until half) {
                    val idx1 = i + j
                    val idx2 = idx1 + half
                    val c = cosTable[k]
                    val s = if (inverse) -sinTable[k] else sinTable[k]
                    val tr = re[idx2] * c - im[idx2] * s
                    val ti = re[idx2] * s + im[idx2] * c
                    re[idx2] = re[idx1] - tr
                    im[idx2] = im[idx1] - ti
                    re[idx1] += tr
                    im[idx1] += ti
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
        if (inverse) {
            val invN = 1f / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}
