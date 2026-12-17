"""离线语音识别、回声消除与连续指令监听。"""

from collections import deque
from concurrent.futures import ThreadPoolExecutor
import queue
import re
import threading
import time
from pathlib import Path
from typing import Callable, List, Optional, Tuple

import numpy as np
import sherpa_onnx
import sounddevice as sd

from core.audio_hub import AUDIO_BLOCK_SIZE, AUDIO_SAMPLE_RATE, FullDuplexAudioHub, MicResampler, PBFDAF
from core.config_manager import MODELS_DIR, ConfigManager, generate_keywords_file

SAMPLE_RATE = AUDIO_SAMPLE_RATE
BLOCK_SIZE = AUDIO_BLOCK_SIZE  # 512 点 = 32ms @ 16kHz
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
    """完全离线的语音唤醒与识别引擎（支持全双工 AEC 瞬时打断 + 免唤醒连续指令）"""

    def __init__(
        self,
        config_manager: ConfigManager,
        on_status_change: Callable[[str, str], None],
        on_wake: Callable[[str], None],
        on_text_recognized: Callable[[str, bool], None],
        on_volume_level: Optional[Callable[[float], None]] = None,
        on_barge_in: Optional[Callable[[], None]] = None,
        audio_hub: Optional[FullDuplexAudioHub] = None,
    ):
        self.cfg_mgr = config_manager
        self.on_status_change = on_status_change
        self.on_wake = on_wake
        self.on_text_recognized = on_text_recognized
        self.on_volume_level = on_volume_level
        self.on_barge_in = on_barge_in
        self.audio_hub = audio_hub

        self._audio_queue: "queue.Queue[Tuple[np.ndarray, Optional[np.ndarray]]]" = queue.Queue(maxsize=16)
        self.dropped_frames = 0
        self.last_asr_ms = 0
        self.last_asr_error = ""
        self._next_volume = 0.0
        self._stop_event = threading.Event()
        self._engine_lock = threading.Lock()
        self._audio_lock = threading.Lock()
        self._resampler = None
        self._worker_thread: Optional[threading.Thread] = None
        self._asr_executor: Optional[ThreadPoolExecutor] = None
        self._stream: Optional[sd.InputStream] = None
        self._aec = PBFDAF(block_size=256, num_blocks=20, mu=0.75, reg=1e-2)

        self.kws: Optional[sherpa_onnx.KeywordSpotter] = None
        self.kws_stream = None
        self.asr: Optional[sherpa_onnx.OfflineRecognizer] = None
        self.vad: Optional[sherpa_onnx.VoiceActivityDetector] = None
        self.barge_vad: Optional[sherpa_onnx.VoiceActivityDetector] = None

        self._state = "loading"  # loading, idle, followup, listening
        self._manual_wake_flag = False
        self._reset_kws_flag = False
        self._tts_speaking = False
        self._tts_has_wake_word = False
        self._follow_up_after_tts = False
        self._follow_up_wait_since = 0.0
        self._enter_follow_up_now = False
        self._extend_follow_up_now = False

    def set_tts_speaking(self, speaking: bool, contains_wake_word: bool = False) -> None:
        """同步 AI 播报状态：播报期间全双工 AEC 消除回声并全时监听打断，播完自动续开免唤醒连续窗口"""
        prev = self._tts_speaking
        self._tts_has_wake_word = bool(speaking and contains_wake_word)
        self._tts_speaking = bool(speaking)
        if prev and not speaking:
            self._reset_kws_flag = True
            if self._follow_up_after_tts:
                self._follow_up_after_tts = False
                self._follow_up_wait_since = 0.0
                self._enter_follow_up_now = True

    def set_muted(self, muted: bool) -> None:
        """兼容旧接口，转发至 set_tts_speaking"""
        self.set_tts_speaking(muted, contains_wake_word=False)

    def request_follow_up(self, wait_for_tts: bool = False) -> None:
        """指令执行完毕后请求立即开启/续期 8 秒免唤醒连续指令窗口"""
        if wait_for_tts:
            self._follow_up_after_tts = True
            self._follow_up_wait_since = time.monotonic()
            self._enter_follow_up_now = False
        else:
            self._follow_up_after_tts = False
            self._follow_up_wait_since = 0.0
            if self._state == "followup":
                self._extend_follow_up_now = True
            else:
                self._enter_follow_up_now = True

    def _set_state(self, state: str, message: str) -> None:
        self._state = state
        try:
            self.on_status_change(state, message)
        except Exception:
            pass

    def _init_models(self, keywords_file: Optional[Path] = None) -> None:
        """加载本地离线 KWS、ASR、VAD 模型"""
        kws_dir = MODELS_DIR / "kws"
        asr_dir = MODELS_DIR / "asr"
        vad_path = MODELS_DIR / "vad" / "silero_vad.onnx"

        if not (kws_dir / "tokens.txt").exists() or not (asr_dir / "tokens.txt").exists() or not vad_path.exists():
            raise FileNotFoundError(
                "离线模型尚未就绪，请先运行一次 setup_models.py 下载离线模型到 models/ 目录。"
            )

        self._set_state("loading", "正在加载离线唤醒词模型...")
        self._load_kws_locked(keywords_file)
        if self._stop_event.is_set():
            return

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

        if self._stop_event.is_set():
            return
        self._set_state("loading", "正在加载离线语音端点检测模型 (VAD)...")
        vad_cfg = sherpa_onnx.VadModelConfig()
        vad_cfg.silero_vad.model = str(vad_path)
        vad_cfg.silero_vad.threshold = 0.50
        vad_cfg.silero_vad.min_silence_duration = 0.35
        vad_cfg.silero_vad.min_speech_duration = 0.18
        vad_cfg.silero_vad.window_size = VAD_WINDOW_SIZE
        vad_cfg.sample_rate = SAMPLE_RATE
        vad_cfg.num_threads = 1
        vad_cfg.provider = "cpu"
        self.vad = sherpa_onnx.VoiceActivityDetector(vad_cfg, buffer_size_in_seconds=30)

        # 独立轻量 VAD 实例，用于播报期 AEC 残差人声打断检测
        barge_cfg = sherpa_onnx.VadModelConfig()
        barge_cfg.silero_vad.model = str(vad_path)
        barge_cfg.silero_vad.threshold = 0.62
        barge_cfg.silero_vad.min_silence_duration = 0.25
        barge_cfg.silero_vad.min_speech_duration = 0.16
        barge_cfg.silero_vad.window_size = VAD_WINDOW_SIZE
        barge_cfg.sample_rate = SAMPLE_RATE
        barge_cfg.num_threads = 1
        barge_cfg.provider = "cpu"
        self.barge_vad = sherpa_onnx.VoiceActivityDetector(barge_cfg, buffer_size_in_seconds=10)

    def _load_kws_locked(self, keywords_file: Optional[Path] = None) -> List[str]:
        """加载或热重载 KWS 唤醒词模型（需在 _engine_lock 内调用）"""
        kws_dir = MODELS_DIR / "kws"
        tokens_path = kws_dir / "tokens.txt"
        keywords_file = keywords_file or kws_dir / "custom_keywords.txt"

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
        self._tts_speaking = False
        self._tts_has_wake_word = False
        self._follow_up_after_tts = False
        self._follow_up_wait_since = 0.0
        self._enter_follow_up_now = False
        self._extend_follow_up_now = False
        self._manual_wake_flag = True

    def start(self) -> None:
        """启动离线语音引擎与麦克风监听"""
        self._stop_event.clear()
        self._asr_executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="OfflineAsr")
        self._worker_thread = threading.Thread(target=self._run_loop, daemon=True)
        self._worker_thread.start()

    def stop(self) -> None:
        """停止麦克风与引擎线程"""
        self._stop_event.set()
        with self._audio_lock:
            if self.audio_hub is not None:
                self.audio_hub.set_mic_callback(None)
                self.audio_hub.stop()
            self._close_input()
            if self._asr_executor is not None:
                self._asr_executor.shutdown(wait=False, cancel_futures=True)
                self._asr_executor = None

    def _close_input(self):
        stream, self._stream = self._stream, None
        if stream is not None:
            try:
                stream.close()
            except Exception:
                pass

    def _open_input(self):
        device = self.audio_hub.input if self.audio_hub else None
        for rate in (SAMPLE_RATE, 48000, 44100):
            if self._stop_event.is_set():
                return
            self._resampler = None if rate == SAMPLE_RATE else MicResampler(rate)
            try:
                self._stream = sd.InputStream(
                    samplerate=rate, channels=1, dtype="float32", device=device,
                    blocksize=BLOCK_SIZE if rate == SAMPLE_RATE else rate // 50,
                    callback=self._audio_callback,
                )
                if self._stop_event.is_set():
                    self._close_input()
                    return
                self._stream.start()
                if self.audio_hub:
                    self.audio_hub.device_info += f"    输入 {rate} Hz"
                return
            except Exception:
                self._close_input()
                if rate == 44100:
                    raise

    def _on_duplex_pair(self, mic: np.ndarray, ref: Optional[np.ndarray]) -> None:
        """来自全双工音频中心的严格同步 (mic, ref) 回调"""
        if self._stop_event.is_set():
            return
        try:
            self._audio_queue.put_nowait((mic, ref))
        except queue.Full:
            try:
                self._audio_queue.get_nowait()
                self.dropped_frames += 1
            except queue.Empty:
                pass
            self._audio_queue.put_nowait((mic, ref))
        if self.on_volume_level and time.monotonic() >= self._next_volume:
            self._next_volume = time.monotonic() + 0.10
            rms = float(np.sqrt(np.mean(mic * mic)))
            try:
                self.on_volume_level(min(1.0, rms * 10.0))
            except Exception:
                pass

    def _audio_callback(self, indata, frames, time_info, status) -> None:
        """回退模式下的独立麦克风采集回调"""
        if self._stop_event.is_set():
            return
        if self._resampler is None:
            self._on_duplex_pair(indata[:, 0].copy(), None)
        else:
            for chunk in self._resampler.frames(indata[:, 0]):
                self._on_duplex_pair(chunk, None)

    def _recognize_audio(self, samples: np.ndarray) -> str:
        """调用离线 SenseVoice 识别整段语音"""
        if self.asr is None or len(samples) < int(SAMPLE_RATE * 0.2):
            return ""
        stream = self.asr.create_stream()
        stream.accept_waveform(SAMPLE_RATE, samples)
        self.asr.decode_stream(stream)
        text = stream.result.text.strip()
        text = re.sub(r"<\|[^|]+\|>", "", text).strip()
        for ww in sorted(self.cfg_mgr.get_wake_words(), key=len, reverse=True):
            if text.startswith(ww):
                return text[len(ww):].lstrip("，。！？、,.!?：: ")
        return text

    def _dispatch_asr_async(self, audio_to_asr: np.ndarray, is_follow_up: bool = False) -> None:
        """在后台线程异步解码 ASR，绝不阻塞主监听循环"""
        def _worker():
            start = time.perf_counter()
            try:
                text = self._recognize_audio(audio_to_asr)
            except Exception as exc:
                self.last_asr_error = str(exc)
                self.on_status_change("error", f"识别失败：{exc}")
                return
            self.last_asr_ms = round((time.perf_counter() - start) * 1000)
            self.last_asr_error = ""
            if text and not self._stop_event.is_set():
                try:
                    self.on_text_recognized(text, is_follow_up)
                except Exception:
                    pass
            if not is_follow_up and not self._stop_event.is_set() and self._state == "idle":
                wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                try:
                    self.on_status_change("idle", f"待机监听中，请喊「{wake_str}」")
                except Exception:
                    pass

        with self._audio_lock:
            if self._asr_executor is not None and not self._stop_event.is_set():
                self._asr_executor.submit(_worker)

    def _detect_wake_word(self, chunk: np.ndarray) -> str:
        if self._manual_wake_flag:
            self._manual_wake_flag = False
            return "手动唤醒"
        if self._tts_speaking and self._tts_has_wake_word:
            return ""
        with self._engine_lock:
            if self.kws is None or self.kws_stream is None:
                return ""
            self.kws_stream.accept_waveform(SAMPLE_RATE, chunk)
            while self.kws.is_ready(self.kws_stream):
                self.kws.decode_stream(self.kws_stream)
            hit = self.kws.get_result(self.kws_stream)
            if hit:
                self.kws.reset_stream(self.kws_stream)
                return hit.strip()
        return ""

    def _run_loop(self) -> None:
        """主音频处理循环"""
        try:
            with self._engine_lock:
                self._init_models()
        except Exception as e:
            self._set_state("error", f"模型加载失败：{e}")
            return

        try:
            with self._audio_lock:
                if self._stop_event.is_set():
                    return
                if self.audio_hub is not None:
                    self.audio_hub.set_mic_callback(self._on_duplex_pair)
                if self.audio_hub is None or not (self.audio_hub.is_duplex or self.audio_hub.start()):
                    self._open_input()
        except Exception as exc:
            self._set_state("error", f"无法打开麦克风：{exc}")
            return
        if self._stop_event.is_set():
            return
        try:
            self._listen()
        except Exception as exc:
            self._set_state("error", f"语音监听异常：{exc}")
        finally:
            self.stop()

    def _listen(self) -> None:
        wake_str = " / ".join(self.cfg_mgr.get_wake_words())
        self._set_state("idle", f"待机监听中，请喊「{wake_str}」")

        vad_residual = np.array([], dtype=np.float32)
        command_chunks: List[np.ndarray] = []
        pre_roll: "deque[np.ndarray]" = deque(maxlen=12)  # ~384ms 预缓冲（32ms * 12）
        barge_pre_roll: "deque[np.ndarray]" = deque(maxlen=14)
        barge_speech_frames = 0
        last_ref_active_time = 0.0

        listen_start_time = 0.0
        last_speech_time = 0.0
        follow_up_end_time = 0.0
        speech_started = False
        pending_wake_word = ""
        wake_reply_triggered = True

        def _enter_explicit(woke_word: str) -> None:
            nonlocal vad_residual, command_chunks, listen_start_time, last_speech_time
            nonlocal speech_started, pending_wake_word, wake_reply_triggered, barge_speech_frames
            if self._tts_speaking and self.on_barge_in:
                try:
                    self.on_barge_in()
                except Exception:
                    pass
                self._tts_speaking = False
                self._tts_has_wake_word = False
            self._follow_up_after_tts = False
            self._follow_up_wait_since = 0.0
            self._enter_follow_up_now = False
            self._extend_follow_up_now = False
            barge_speech_frames = 0
            barge_pre_roll.clear()
            if self.barge_vad is not None:
                self.barge_vad.reset()
            vad_residual = np.array([], dtype=np.float32)
            command_chunks = []
            pre_roll.clear()
            listen_start_time = time.monotonic()
            last_speech_time = listen_start_time
            speech_started = False
            if woke_word == "手动唤醒":
                pending_wake_word = ""
                wake_reply_triggered = True
                self._enter_listening_state(woke_word, trigger_reply=True)
            else:
                pending_wake_word = woke_word
                wake_reply_triggered = False
                self._enter_listening_state(woke_word, trigger_reply=False)

        def _window():
            return min(60, max(0, float(self.cfg_mgr.data.get("follow_up_sec", 8))))

        def _enter_followup(seed_chunks: Optional[List[np.ndarray]] = None) -> None:
            nonlocal vad_residual, command_chunks, listen_start_time, last_speech_time
            nonlocal follow_up_end_time, speech_started
            if not seed_chunks and _window() == 0:
                self._enter_follow_up_now = False
                return
            if self.vad is not None:
                self.vad.reset()
            vad_residual = np.array([], dtype=np.float32)
            pre_roll.clear()
            now_f = time.monotonic()
            listen_start_time = now_f
            last_speech_time = now_f
            follow_up_end_time = now_f + _window()
            if seed_chunks:
                command_chunks = list(seed_chunks)
                speech_started = True
            else:
                command_chunks = []
                speech_started = False
            self._enter_follow_up_now = False
            self._extend_follow_up_now = False
            self._set_state("followup", "连续监听中（可直接说下一条指令，无需再喊唤醒词）")

        while not self._stop_event.is_set():
            if self._reset_kws_flag:
                self._reset_kws_flag = False
                with self._engine_lock:
                    if self.kws is not None and self.kws_stream is not None:
                        self.kws.reset_stream(self.kws_stream)
                if self.vad is not None and (self._state != "listening" or not speech_started):
                    self.vad.reset()
                if self.barge_vad is not None:
                    self.barge_vad.reset()
                barge_speech_frames = 0
                barge_pre_roll.clear()

            if self._follow_up_after_tts and (not self._tts_speaking):
                if self._follow_up_wait_since > 0 and (time.monotonic() - self._follow_up_wait_since) >= 0.35:
                    self._follow_up_after_tts = False
                    self._follow_up_wait_since = 0.0
                    self._enter_follow_up_now = True

            if self._extend_follow_up_now:
                self._extend_follow_up_now = False
                if self._state == "followup":
                    follow_up_end_time = time.monotonic() + _window()
                elif self._state == "idle" and not self._tts_speaking:
                    _enter_followup()

            if self._enter_follow_up_now:
                if self._state == "idle" and not self._tts_speaking:
                    self._enter_follow_up_now = False
                    _enter_followup()
                elif self._state == "followup":
                    self._enter_follow_up_now = False
                    follow_up_end_time = time.monotonic() + _window()

            try:
                mic_chunk, ref_chunk = self._audio_queue.get(timeout=0.05)
            except queue.Empty:
                if self._state in ("idle", "followup") and self._manual_wake_flag:
                    self._manual_wake_flag = False
                    _enter_explicit("手动唤醒")
                continue

            now_loop = time.monotonic()
            # 全双工实时回声消除：只要扬声器有 TTS 输出或其后 300ms 尾音窗口，实时消除回声
            if ref_chunk is not None:
                ref_active = float(np.mean(ref_chunk * ref_chunk)) > 1e-7
                if ref_active:
                    last_ref_active_time = now_loop
                if ref_active or (now_loop - last_ref_active_time) <= 0.30:
                    chunk = self._aec.process_frame(mic_chunk, ref_chunk)
                else:
                    chunk = mic_chunk
            else:
                chunk = mic_chunk

            if self._state == "idle":
                # 1. 经 AEC 消除回声后，KWS 在播报期间仍可 精准命中唤醒词打断
                hit = self._detect_wake_word(chunk)
                if hit:
                    _enter_explicit(hit)
                    continue

                # 2. 播报期间若 AEC 已收敛且检测到持续近端人声，直接 打断并无缝切入连续指令监听
                if self._tts_speaking and ref_chunk is not None and self.barge_vad is not None:
                    barge_pre_roll.append(chunk)
                    if self._aec.erle_db >= 7.0:
                        if len(chunk) == VAD_WINDOW_SIZE:
                            self.barge_vad.accept_waveform(chunk)
                        clean_rms = float(np.sqrt(np.mean(chunk * chunk)))
                        if self.barge_vad.is_speech_detected() and clean_rms > float(self.cfg_mgr.data.get("barge_threshold", 0.016)):
                            barge_speech_frames += 1
                        else:
                            barge_speech_frames = max(0, barge_speech_frames - 1)

                        # 连续 8 帧（~256ms）检测到近端清晰人声 -> 立即掐停 TTS 并无缝承接该句话
                        if barge_speech_frames >= 8:
                            if self.on_barge_in:
                                try:
                                    self.on_barge_in()
                                except Exception:
                                    pass
                            self._tts_speaking = False
                            self._tts_has_wake_word = False
                            self._follow_up_after_tts = False
                            self._follow_up_wait_since = 0.0
                            seed = list(barge_pre_roll)
                            barge_pre_roll.clear()
                            barge_speech_frames = 0
                            self.barge_vad.reset()
                            _enter_followup(seed_chunks=seed)
                            continue
                else:
                    barge_speech_frames = 0
                    barge_pre_roll.clear()

            elif self._state == "followup":
                hit = self._detect_wake_word(chunk)
                if hit:
                    _enter_explicit(hit)
                    continue

                if self._tts_speaking:
                    command_chunks = []
                    pre_roll.clear()
                    vad_residual = np.array([], dtype=np.float32)
                    if self.vad is not None:
                        self.vad.reset()
                    speech_started = False
                    self._follow_up_after_tts = True
                    self._follow_up_wait_since = time.monotonic()
                    wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                    self._set_state("idle", f"待机监听中，请喊「{wake_str}」")
                    continue

                now = time.monotonic()
                vad_buf = np.concatenate([vad_residual, chunk])
                offset = 0
                while offset + VAD_WINDOW_SIZE <= len(vad_buf):
                    win = vad_buf[offset : offset + VAD_WINDOW_SIZE]
                    self.vad.accept_waveform(win)
                    offset += VAD_WINDOW_SIZE
                vad_residual = vad_buf[offset:]

                is_speech = self.vad.is_speech_detected()
                has_seg = not self.vad.empty()

                if not speech_started:
                    pre_roll.append(chunk)
                    if is_speech:
                        speech_started = True
                        listen_start_time = now
                        last_speech_time = now
                        command_chunks = list(pre_roll)
                        pre_roll.clear()
                    elif now >= follow_up_end_time:
                        pre_roll.clear()
                        self.vad.reset()
                        wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                        self._set_state("idle", f"待机监听中，请喊「{wake_str}」")
                        continue
                else:
                    command_chunks.append(chunk)
                    if is_speech:
                        last_speech_time = now
                    silence_sec = min(0.42, max(0.25, float(self.cfg_mgr.data.get("silence_duration_sec", 0.4))))
                    if has_seg or (now - last_speech_time >= silence_sec) or (now - listen_start_time >= 4.5):
                        # VAD 只用于断句。打断前的语音已在缓冲中，取 VAD 分段会丢首字。
                        audio_to_asr = np.concatenate(command_chunks)
                        self.vad.reset()
                        command_chunks = []
                        pre_roll.clear()
                        vad_residual = np.array([], dtype=np.float32)
                        speech_started = False

                        if len(audio_to_asr) >= int(SAMPLE_RATE * 0.2):
                            self._dispatch_asr_async(audio_to_asr, is_follow_up=True)

                        if now >= follow_up_end_time:
                            wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                            self._set_state("idle", f"待机监听中，请喊「{wake_str}」")

            elif self._state == "listening":
                if self._tts_speaking and not speech_started:
                    now_m = time.monotonic()
                    listen_start_time = now_m
                    last_speech_time = now_m
                    continue

                now = time.monotonic()
                command_chunks.append(chunk)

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
                elif (not speech_started) and (not wake_reply_triggered) and (now - listen_start_time >= 0.36):
                    wake_reply_triggered = True
                    ww = pending_wake_word
                    pending_wake_word = ""
                    try:
                        self.on_wake(ww)
                    except Exception:
                        pass
                    listen_start_time = now
                    last_speech_time = now

                listen_timeout = min(5.5, max(3.0, float(self.cfg_mgr.data.get("listen_timeout_sec", 4.5))))
                max_cmd_sec = min(6.5, max(4.0, float(self.cfg_mgr.data.get("max_command_sec", 6.0))))
                silence_sec = min(0.42, max(0.25, float(self.cfg_mgr.data.get("silence_duration_sec", 0.4))))

                should_finish = False
                is_timeout = False

                if not self.vad.empty():
                    should_finish = True
                elif speech_started and (now - last_speech_time >= silence_sec):
                    should_finish = True
                elif now - listen_start_time >= max_cmd_sec:
                    should_finish = True
                elif (not speech_started) and (now - listen_start_time >= listen_timeout):
                    is_timeout = True

                if is_timeout:
                    self.vad.reset()
                    with self._engine_lock:
                        if self.kws is not None and self.kws_stream is not None:
                            self.kws.reset_stream(self.kws_stream)
                    wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                    self._set_state("idle", f"未听到指令，已返回待机（喊「{wake_str}」唤醒）")
                    continue

                if should_finish:
                    audio_to_asr = np.concatenate(command_chunks) if speech_started and command_chunks else np.array([], dtype=np.float32)
                    self.vad.reset()
                    command_chunks = []
                    vad_residual = np.array([], dtype=np.float32)
                    with self._engine_lock:
                        if self.kws is not None and self.kws_stream is not None:
                            self.kws.reset_stream(self.kws_stream)

                    self._state = "idle"
                    if len(audio_to_asr) >= int(SAMPLE_RATE * 0.2):
                        try:
                            self.on_status_change("recognizing", "正在离线识别语音...")
                        except Exception:
                            pass
                        self._dispatch_asr_async(audio_to_asr, is_follow_up=False)
                    else:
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
