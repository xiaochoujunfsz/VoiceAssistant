"""全双工音频中心及频域分块自适应回声消除。"""

from collections import deque
import threading
import time
from typing import Callable, Optional

import numpy as np
import sounddevice as sd

AUDIO_SAMPLE_RATE = 16000
AUDIO_BLOCK_SIZE = 512  # 32ms @ 16kHz，兼顾低延迟打断与低 CPU 占用


class PBFDAF:
    """纯 NumPy 频域分块自适应回声消除器（含双讲冻结保护）"""

    def __init__(
        self,
        block_size: int = 256,
        num_blocks: int = 20,
        mu: float = 0.75,
        reg: float = 1e-2,
    ):
        self.B = block_size
        self.N = block_size * 2
        self.M = num_blocks
        self.mu = mu
        self.reg = reg
        self.n_freq = self.N // 2 + 1

        self.W = np.zeros((self.M, self.n_freq), dtype=np.complex64)
        self.X_hist = np.zeros((self.M, self.n_freq), dtype=np.complex64)
        self.x_prev = np.zeros(self.B, dtype=np.float32)
        self.power = np.full(self.n_freq, 1e-2, dtype=np.float32)

        self.erle_db: float = 0.0
        self._smooth_mic: float = 1e-6
        self._smooth_err: float = 1e-6
        self.last_is_double_talk: bool = False

    def reset_history(self) -> None:
        """清空参考帧历史（保留已收敛的房间声学权重 W，下次播报瞬间生效）"""
        self.X_hist.fill(0)
        self.x_prev.fill(0)
        self.last_is_double_talk = False

    def process_frame(self, mic: np.ndarray, ref: np.ndarray) -> np.ndarray:
        """处理任意长度（B 的整数倍，如 512 点）的同步 (mic, ref) 帧，返回消除回声后的音频"""
        n = len(mic)
        if n == self.B:
            return self._process_block(mic, ref)
        out = np.empty(n, dtype=np.float32)
        pos = 0
        while pos + self.B <= n:
            out[pos : pos + self.B] = self._process_block(
                mic[pos : pos + self.B], ref[pos : pos + self.B]
            )
            pos += self.B
        if pos < n:
            out[pos:] = mic[pos:]
        return out

    def _process_block(self, mic_block: np.ndarray, ref_block: np.ndarray) -> np.ndarray:
        x_full = np.concatenate([self.x_prev, ref_block])
        self.x_prev = ref_block.copy()
        X_new = np.fft.rfft(x_full).astype(np.complex64)
        self.X_hist[1:] = self.X_hist[:-1]
        self.X_hist[0] = X_new

        Y_spec = np.sum(self.W * self.X_hist, axis=0)
        y_time = np.fft.irfft(Y_spec, n=self.N)[self.B :].astype(np.float32)
        err = mic_block - y_time

        ref_e = float(np.mean(ref_block * ref_block))
        if ref_e > 1e-6:
            mic_e = float(np.mean(mic_block * mic_block)) + 1e-8
            y_e = float(np.mean(y_time * y_time)) + 1e-8
            err_e = float(np.mean(err * err)) + 1e-8

            # 双讲保护：滤波器已收敛且残差能量显著高于回声估计时，冻结权重防发散
            is_dt = (self.erle_db > 6.0) and (err_e > 0.12 * y_e)
            self.last_is_double_talk = is_dt
            if not is_dt:
                self._smooth_mic = 0.92 * self._smooth_mic + 0.08 * mic_e
                self._smooth_err = 0.92 * self._smooth_err + 0.08 * err_e
                self.erle_db = float(
                    10.0 * np.log10((self._smooth_mic + 1e-9) / (self._smooth_err + 1e-9))
                )
                eff_mu = self.mu
            else:
                eff_mu = 0.005

            E_spec = np.fft.rfft(
                np.concatenate([np.zeros(self.B, dtype=np.float32), err])
            ).astype(np.complex64)
            cur_pow = np.sum(np.abs(self.X_hist) ** 2, axis=0)
            self.power = 0.72 * self.power + 0.28 * cur_pow
            step = eff_mu / (self.power + self.reg)
            grad = (step * E_spec)[None, :] * np.conj(self.X_hist)
            g_time = np.fft.irfft(grad, n=self.N, axis=1)
            g_time[:, self.B :] = 0.0
            self.W += np.fft.rfft(g_time, n=self.N, axis=1).astype(np.complex64)
        else:
            self.last_is_double_talk = False

        return err


def audio_devices(kind):
    try:
        return {f"{d['name']} ({sd.query_hostapis(d['hostapi'])['name']})": d["index"]
                for d in sd.query_devices() if d[f"max_{kind}_channels"] > 0}
    except Exception:
        return {}


class MicResampler:
    """独立输入流按设备采样率录入，转换成识别器所需的 16 kHz、512 点音频帧。"""

    def __init__(self, rate: int):
        self.rate = rate
        self._pending = np.empty(0, dtype=np.float32)
        self._offset = 0
        # 降采样前先滤除高频，保留上一块的末尾，避免块边界出现杂音。
        taps = np.arange(-31, 32)
        kernel = np.sinc(taps * 14500 / rate) * np.hamming(len(taps))
        self._kernel = (kernel / kernel.sum()).astype(np.float32)
        self._tail = np.zeros(len(taps) - 1, dtype=np.float32)

    def frames(self, data):
        if not len(data):
            return
        source = np.concatenate((self._tail, data))
        filtered = np.convolve(source, self._kernel, "valid")
        self._tail = source[-len(self._tail):].copy()
        # 用整数记录采样位置，44.1 kHz 下长时间运行也不会逐帧累积舍入误差。
        limit = len(data) * AUDIO_SAMPLE_RATE
        indices = np.arange(self._offset, limit, self.rate)
        self._offset += len(indices) * self.rate - limit
        samples = np.interp(indices / AUDIO_SAMPLE_RATE, np.arange(len(data)), filtered)
        self._pending = np.concatenate((self._pending, samples.astype(np.float32)))
        while len(self._pending) >= AUDIO_BLOCK_SIZE:
            frame = self._pending[:AUDIO_BLOCK_SIZE]
            self._pending = self._pending[AUDIO_BLOCK_SIZE:]
            yield frame


class FullDuplexAudioHub:
    """16kHz 单声道全双工音频中心（麦克风采集 + TTS 播放严格同步）"""

    def __init__(self, sample_rate: int = AUDIO_SAMPLE_RATE, block_size: int = AUDIO_BLOCK_SIZE,
                 input_device=None, output_device=None):
        inputs, outputs = audio_devices("input"), audio_devices("output")
        self.input = inputs.get(input_device)
        self.output = outputs.get(output_device)
        self.device_info = f"输入 {input_device if self.input is not None else '系统默认'}    输出 {output_device if self.output is not None else '系统默认'}"
        self.sample_rate = sample_rate
        self.block_size = block_size
        self._stream: Optional[sd.Stream] = None
        self._running = False
        self._is_duplex = False

        self._lock = threading.Lock()
        self._play_queue: "deque[np.ndarray]" = deque()
        self._cur_buf: Optional[np.ndarray] = None
        self._cur_pos: int = 0
        self._play_gen: int = 0
        self._is_playing: bool = False

        self._on_mic_ref: Optional[Callable[[np.ndarray, np.ndarray], None]] = None
        self._on_tts_level: Optional[Callable[[float], None]] = None

    @property
    def is_duplex(self) -> bool:
        return self._is_duplex

    def set_mic_callback(self, cb: Optional[Callable[[np.ndarray, np.ndarray], None]]) -> None:
        self._on_mic_ref = cb

    def set_tts_level_callback(self, cb: Optional[Callable[[float], None]]) -> None:
        self._on_tts_level = cb

    def start(self) -> bool:
        """启动全双工同步流；若驱动不支持则自动返回 False 由调用方回退独立流"""
        if self._running:
            return self._is_duplex
        try:
            self._stream = sd.Stream(
                device=(self.input, self.output),
                samplerate=self.sample_rate,
                channels=1,
                dtype="float32",
                blocksize=self.block_size,
                callback=self._callback,
            )
            self._stream.start()
            self._running = True
            self.device_info += "    全双工"
            self._is_duplex = True
            return True
        except Exception:
            self.device_info += "    独立音频流"
            self.stop()
            return False

    def stop(self) -> None:
        self._running = False
        self._is_duplex = False
        self.stop_playback()
        if self._stream is not None:
            try:
                try:
                    self._stream.stop()
                finally:
                    self._stream.close()
            except Exception:
                pass
            self._stream = None

    def _callback(self, indata, outdata, frames, time_info, status) -> None:
        mic = indata[:, 0].copy()
        ref = np.zeros(frames, dtype=np.float32)

        with self._lock:
            written = 0
            while written < frames:
                if self._cur_buf is None or self._cur_pos >= len(self._cur_buf):
                    if self._play_queue:
                        self._cur_buf = self._play_queue.popleft()
                        self._cur_pos = 0
                    else:
                        self._cur_buf = None
                        self._cur_pos = 0
                        break
                avail = len(self._cur_buf) - self._cur_pos
                take = min(frames - written, avail)
                ref[written : written + take] = self._cur_buf[self._cur_pos : self._cur_pos + take]
                self._cur_pos += take
                written += take

            self._is_playing = (written > 0) or bool(self._play_queue) or (
                self._cur_buf is not None and self._cur_pos < len(self._cur_buf)
            )

        outdata[:, 0] = ref

        # 实时推送数字人嘴型振幅
        if self._on_tts_level is not None:
            if np.any(ref):
                rms = float(np.sqrt(np.mean(ref * ref)))
                try:
                    self._on_tts_level(min(1.0, rms * 3.8))
                except Exception:
                    pass
            elif not self._is_playing:
                try:
                    self._on_tts_level(0.0)
                except Exception:
                    pass

        if self._on_mic_ref is not None:
            try:
                self._on_mic_ref(mic, ref)
            except Exception:
                pass

    def stop_playback(self) -> None:
        """32ms 内立即切断 TTS 播报输出"""
        with self._lock:
            self._play_gen += 1
            self._play_queue.clear()
            self._cur_buf = None
            self._cur_pos = 0
            self._is_playing = False
        if self._on_tts_level is not None:
            try:
                self._on_tts_level(0.0)
            except Exception:
                pass

    def play_samples_blocking(
        self,
        samples: np.ndarray,
        sample_rate: int,
        should_continue: Callable[[], bool],
    ) -> None:
        """将音频推送到全双工输出缓冲并等待播完（或被打断时立即返回）"""
        if len(samples) == 0 or not should_continue():
            return
        if sample_rate != self.sample_rate:
            n = int(len(samples) * self.sample_rate / sample_rate)
            if n <= 0:
                return
            arr = np.interp(
                np.linspace(0, len(samples) - 1, n), np.arange(len(samples)), samples
            ).astype(np.float32)
        else:
            arr = np.ascontiguousarray(samples, dtype=np.float32)

        with self._lock:
            if not self._running or not should_continue():
                return
            my_gen = self._play_gen
            self._play_queue.append(arr)
            self._is_playing = True

        # 轮询等待该片段播放结束或被打断（20ms 步进，打断响应极快）
        while should_continue():
            with self._lock:
                if my_gen != self._play_gen:
                    break
                if not self._is_playing and not self._play_queue and self._cur_buf is None:
                    break
            time.sleep(0.02)
