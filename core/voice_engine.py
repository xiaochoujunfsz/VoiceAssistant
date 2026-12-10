"""离线语音引擎：KWS 唤醒词持续监听 + Silero VAD 自动断句 + SenseVoice 中文语音识别"""

import queue
import re
import threading
import time
from pathlib import Path
from typing import Callable, List, Optional

import numpy as np
import sherpa_onnx
import sounddevice as sd

from core.config_manager import MODELS_DIR, ConfigManager, generate_keywords_file

SAMPLE_RATE = 16000
BLOCK_SIZE = 1600  # 100ms 一帧
VAD_WINDOW_SIZE = 512


def _find_onnx(directory: Path, prefix: str) -> Path:
    """在模型目录中查找指定前缀的 onnx 文件（优先 int8 量化版）"""
    int8_matches = sorted(directory.glob(f"{prefix}*.int8.onnx"))
    if int8_matches:
        return int8_matches[0]
    matches = sorted(directory.glob(f"{prefix}*.onnx"))
    if matches:
        return matches[0]
    raise FileNotFoundError(f"在 {directory} 中未找到 {prefix}*.onnx 模型文件")


class OfflineVoiceEngine:
    """完全离线的语音唤醒与识别引擎"""

    def __init__(
        self,
        config_manager: ConfigManager,
        on_status_change: Callable[[str, str], None],
        on_wake: Callable[[str], None],
        on_text_recognized: Callable[[str], None],
        on_volume_level: Optional[Callable[[float], None]] = None,
    ):
        """
        回调函数说明:
        - on_status_change(state, message): 状态切换 (loading / idle / listening / recognizing / error)
        - on_wake(wake_word): 命中唤醒词时回调
        - on_text_recognized(text): 识别出指令文字时回调
        - on_volume_level(level): 麦克风音量指示 (0.0 ~ 1.0)
        """
        self.cfg_mgr = config_manager
        self.on_status_change = on_status_change
        self.on_wake = on_wake
        self.on_text_recognized = on_text_recognized
        self.on_volume_level = on_volume_level

        self._audio_queue: "queue.Queue[np.ndarray]" = queue.Queue()
        self._stop_event = threading.Event()
        self._engine_lock = threading.Lock()
        self._worker_thread: Optional[threading.Thread] = None
        self._stream: Optional[sd.InputStream] = None

        self.kws: Optional[sherpa_onnx.KeywordSpotter] = None
        self.kws_stream = None
        self.asr: Optional[sherpa_onnx.OfflineRecognizer] = None
        self.vad: Optional[sherpa_onnx.VoiceActivityDetector] = None

        self._state = "loading"  # loading, idle, listening, recognizing
        self._manual_wake_flag = False
        self._muted = False

    def set_muted(self, muted: bool) -> None:
        """播报 AI 语音时短暂静音麦克风输入，防止喇叭回声被自己录进去"""
        self._muted = muted
        if muted:
            while not self._audio_queue.empty():
                try:
                    self._audio_queue.get_nowait()
                except queue.Empty:
                    break

    def _set_state(self, state: str, message: str) -> None:
        self._state = state
        try:
            self.on_status_change(state, message)
        except Exception:
            pass

    def _init_models(self) -> None:
        """加载本地离线 KWS、ASR、VAD 模型"""
        kws_dir = MODELS_DIR / "kws"
        asr_dir = MODELS_DIR / "asr"
        vad_path = MODELS_DIR / "vad" / "silero_vad.onnx"

        if not (kws_dir / "tokens.txt").exists() or not (asr_dir / "tokens.txt").exists() or not vad_path.exists():
            raise FileNotFoundError(
                "离线模型尚未就绪，请先运行一次 setup_models.py 下载离线模型到 models/ 目录。"
            )

        self._set_state("loading", "正在加载离线唤醒词模型...")
        self._load_kws_locked()

        self._set_state("loading", "正在加载离线语音识别模型 (SenseVoice)...")
        asr_model = _find_onnx(asr_dir, "model")
        self.asr = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(asr_model),
            tokens=str(asr_dir / "tokens.txt"),
            num_threads=4,
            language="zh",
            use_itn=True,
            provider="cpu",
        )

        self._set_state("loading", "正在加载离线语音端点检测模型 (VAD)...")
        vad_cfg = sherpa_onnx.VadModelConfig()
        vad_cfg.silero_vad.model = str(vad_path)
        vad_cfg.silero_vad.threshold = 0.45
        vad_cfg.silero_vad.min_silence_duration = float(
            self.cfg_mgr.data.get("silence_duration_sec", 0.9)
        )
        vad_cfg.silero_vad.min_speech_duration = 0.25
        vad_cfg.silero_vad.window_size = VAD_WINDOW_SIZE
        vad_cfg.sample_rate = SAMPLE_RATE
        vad_cfg.num_threads = 1
        vad_cfg.provider = "cpu"
        self.vad = sherpa_onnx.VoiceActivityDetector(vad_cfg, buffer_size_in_seconds=30)

    def _load_kws_locked(self) -> List[str]:
        """加载或热重载 KWS 唤醒词模型（需在 _engine_lock 内调用）"""
        kws_dir = MODELS_DIR / "kws"
        tokens_path = kws_dir / "tokens.txt"
        keywords_file = kws_dir / "custom_keywords.txt"

        wake_words = self.cfg_mgr.get_wake_words()
        _, warnings = generate_keywords_file(wake_words, tokens_path, keywords_file)

        encoder = _find_onnx(kws_dir, "encoder")
        decoder = _find_onnx(kws_dir, "decoder")
        joiner = _find_onnx(kws_dir, "joiner")

        threshold = float(self.cfg_mgr.data.get("kws_threshold", 0.25))
        score = float(self.cfg_mgr.data.get("kws_score", 1.5))

        self.kws = sherpa_onnx.KeywordSpotter(
            tokens=str(tokens_path),
            encoder=str(encoder),
            decoder=str(decoder),
            joiner=str(joiner),
            num_threads=2,
            keywords_file=str(keywords_file),
            keywords_threshold=threshold,
            keywords_score=score,
            provider="cpu",
        )
        self.kws_stream = self.kws.create_stream()
        return warnings

    def reload_keywords(self) -> List[str]:
        """用户修改唤醒词或灵敏度后热重载 KWS，无需重启程序"""
        with self._engine_lock:
            warnings = self._load_kws_locked()
        wake_str = " / ".join(self.cfg_mgr.get_wake_words())
        if self._state == "idle":
            self._set_state("idle", f"待机监听中，请喊「{wake_str}」")
        return warnings

    def trigger_manual_wake(self) -> None:
        """支持通过界面按钮手动触发唤醒（无需喊唤醒词）"""
        self._manual_wake_flag = True

    def start(self) -> None:
        """启动离线语音引擎与麦克风监听"""
        self._stop_event.clear()
        self._worker_thread = threading.Thread(target=self._run_loop, daemon=True)
        self._worker_thread.start()

    def stop(self) -> None:
        """停止麦克风与引擎线程"""
        self._stop_event.set()
        if self._stream is not None:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception:
                pass
            self._stream = None

    def _audio_callback(self, indata, frames, time_info, status) -> None:
        """sounddevice 麦克风采集回调"""
        if self._stop_event.is_set() or self._muted:
            return
        samples = indata[:, 0].copy().astype(np.float32)
        self._audio_queue.put(samples)

        if self.on_volume_level:
            rms = float(np.sqrt(np.mean(samples * samples)))
            level = min(1.0, rms * 10.0)
            try:
                self.on_volume_level(level)
            except Exception:
                pass

    def _recognize_audio(self, samples: np.ndarray) -> str:
        """调用离线 SenseVoice 识别整段语音"""
        if self.asr is None or len(samples) < int(SAMPLE_RATE * 0.25):
            return ""
        stream = self.asr.create_stream()
        stream.accept_waveform(SAMPLE_RATE, samples)
        self.asr.decode_stream(stream)
        text = stream.result.text.strip()
        # 去除 SenseVoice 可能输出的情感/语种标签（如 <|zh|><|NEUTRAL|>）
        text = re.sub(r"<\|[^|]+\|>", "", text).strip()
        # 去除句中包含的唤醒词，直接取唤醒词后面的命令
        for ww in self.cfg_mgr.get_wake_words():
            if ww and ww in text:
                idx = text.find(ww)
                text = text[idx + len(ww):].lstrip("，。！？、,.!?：: ")
        return text

    def _run_loop(self) -> None:
        """主音频处理循环"""
        try:
            with self._engine_lock:
                self._init_models()
        except Exception as e:
            self._set_state("error", f"模型加载失败：{e}")
            return

        try:
            self._stream = sd.InputStream(
                samplerate=SAMPLE_RATE,
                channels=1,
                dtype="float32",
                blocksize=BLOCK_SIZE,
                callback=self._audio_callback,
            )
            self._stream.start()
        except Exception as e:
            self._set_state("error", f"无法打开麦克风：{e}")
            return

        wake_str = " / ".join(self.cfg_mgr.get_wake_words())
        self._set_state("idle", f"待机监听中，请喊「{wake_str}」")

        vad_residual = np.array([], dtype=np.float32)
        command_chunks: List[np.ndarray] = []
        listen_start_time = 0.0
        last_speech_time = 0.0
        speech_started = False
        pending_wake_word = ""
        wake_reply_triggered = True

        while not self._stop_event.is_set():
            try:
                chunk = self._audio_queue.get(timeout=0.1)
            except queue.Empty:
                # 处理手动唤醒按键
                if self._state == "idle" and self._manual_wake_flag:
                    self._manual_wake_flag = False
                    self._enter_listening_state("手动唤醒", trigger_reply=True)
                    vad_residual = np.array([], dtype=np.float32)
                    command_chunks = []
                    listen_start_time = time.time()
                    last_speech_time = listen_start_time
                    speech_started = False
                    pending_wake_word = ""
                    wake_reply_triggered = True
                continue

            if self._state == "idle":
                if self._manual_wake_flag:
                    self._manual_wake_flag = False
                    self._enter_listening_state("手动唤醒", trigger_reply=True)
                    vad_residual = np.array([], dtype=np.float32)
                    command_chunks = []
                    listen_start_time = time.time()
                    last_speech_time = listen_start_time
                    speech_started = False
                    pending_wake_word = ""
                    wake_reply_triggered = True
                    continue

                with self._engine_lock:
                    if self.kws is None or self.kws_stream is None:
                        continue
                    self.kws_stream.accept_waveform(SAMPLE_RATE, chunk)
                    while self.kws.is_ready(self.kws_stream):
                        self.kws.decode_stream(self.kws_stream)
                    hit = self.kws.get_result(self.kws_stream)
                    if hit:
                        self.kws.reset_stream(self.kws_stream)

                if hit:
                    # One-shot 一句连说：先静默监听 0.55 秒，若用户紧接着说命令则直接执行，不抢着喊“我在”
                    self._enter_listening_state(hit, trigger_reply=False)
                    vad_residual = np.array([], dtype=np.float32)
                    command_chunks = []
                    listen_start_time = time.time()
                    last_speech_time = listen_start_time
                    speech_started = False
                    pending_wake_word = hit
                    wake_reply_triggered = False

            elif self._state == "listening":
                now = time.time()
                command_chunks.append(chunk)

                # 将音频按 512 采样点切块喂给 Silero VAD
                vad_buf = np.concatenate([vad_residual, chunk])
                offset = 0
                while offset + VAD_WINDOW_SIZE <= len(vad_buf):
                    win = vad_buf[offset : offset + VAD_WINDOW_SIZE]
                    self.vad.accept_waveform(win)
                    offset += VAD_WINDOW_SIZE
                vad_residual = vad_buf[offset:]

                if self.vad.is_speech_detected():
                    speech_started = True
                    last_speech_time = now
                    wake_reply_triggered = True
                    pending_wake_word = ""
                elif (not speech_started) and (not wake_reply_triggered) and (now - listen_start_time >= 0.55):
                    wake_reply_triggered = True
                    ww = pending_wake_word
                    pending_wake_word = ""
                    try:
                        self.on_wake(ww)
                    except Exception:
                        pass
                    listen_start_time = now
                    last_speech_time = now

                listen_timeout = float(self.cfg_mgr.data.get("listen_timeout_sec", 6.0))
                max_cmd_sec = float(self.cfg_mgr.data.get("max_command_sec", 10.0))
                silence_sec = float(self.cfg_mgr.data.get("silence_duration_sec", 0.9))

                should_finish = False
                is_timeout = False

                if not self.vad.empty():
                    # VAD 检测到完整语音段结束
                    should_finish = True
                elif speech_started and (now - last_speech_time >= silence_sec):
                    should_finish = True
                elif now - listen_start_time >= max_cmd_sec:
                    should_finish = True
                elif (not speech_started) and (now - listen_start_time >= listen_timeout):
                    is_timeout = True

                if is_timeout:
                    self.vad.reset()
                    wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                    self._set_state("idle", f"未听到指令，已返回待机（喊「{wake_str}」唤醒）")
                    continue

                if should_finish:
                    self._set_state("recognizing", "正在离线识别语音...")
                    # 优先取 VAD 切分出来的纯净语音，否则取整个指令录音缓存
                    vad_segments: List[np.ndarray] = []
                    while not self.vad.empty():
                        seg = self.vad.front.samples
                        vad_segments.append(np.array(seg, dtype=np.float32))
                        self.vad.pop()
                    self.vad.reset()

                    if vad_segments:
                        audio_to_asr = np.concatenate(vad_segments)
                    else:
                        audio_to_asr = np.concatenate(command_chunks) if command_chunks else np.array([], dtype=np.float32)

                    text = self._recognize_audio(audio_to_asr)
                    if text:
                        try:
                            self.on_text_recognized(text)
                        except Exception:
                            pass
                    else:
                        wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                        self._set_state("idle", f"未识别到有效内容，请喊「{wake_str}」重试")
                        continue

                    # 清空识别期间积压的旧音频，避免重复触发
                    while not self._audio_queue.empty():
                        try:
                            self._audio_queue.get_nowait()
                        except queue.Empty:
                            break

                    wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                    self._set_state("idle", f"待机监听中，请喊「{wake_str}」")

    def _enter_listening_state(self, wake_word: str, trigger_reply: bool = True) -> None:
        """切换到唤醒收音状态"""
        if self.vad is not None:
            self.vad.reset()
        self._set_state("listening", f"已唤醒（{wake_word}），请直接说出指令...")
        if trigger_reply:
            try:
                self.on_wake(wake_word)
            except Exception:
                pass
