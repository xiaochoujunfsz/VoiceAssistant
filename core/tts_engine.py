"""离线 AI 真人音色语音合成引擎（基于 sherpa-onnx VITS + 流式分段边合边播）"""

from collections import OrderedDict
import queue
import re
import threading
import time
from typing import Callable, List, Optional, Tuple

import numpy as np
import sherpa_onnx
import sounddevice as sd

from core.config_manager import MODELS_DIR


def _split_sentences(text: str) -> List[str]:
    """按中文/英文标点切分短句，首小句快速出声"""
    if len(text) <= 14:
        return [text]
    raw_parts = [p.strip() for p in re.findall(r"[^，。！？；,;!?\n]+[，。！？；,;!?\n]?", text) if p.strip()]
    if len(raw_parts) <= 1:
        return [text]

    merged: List[str] = []
    buf = ""
    for part in raw_parts:
        if buf and len(buf) + len(part) > 18:
            merged.append(buf)
            buf = ""
        buf += part
        if len(buf) >= 8:
            merged.append(buf)
            buf = ""
    if buf:
        if merged and len(buf) <= 3:
            merged[-1] += buf
        else:
            merged.append(buf)
    return merged or [text]


class OfflineTtsEngine:
    """完全离线的 AI 语音回复引擎，支持流式分段边合边播、LRU 缓存与防回声静音"""

    def __init__(
        self,
        on_speaking_change: Optional[Callable[[bool], None]] = None,
        on_audio_level: Optional[Callable[[float], None]] = None,
        speaker_id: int = 1,
        speed: float = 1.15,
    ):
        self.on_speaking_change = on_speaking_change
        self.on_audio_level = on_audio_level
        self.speaker_id = max(0, min(186, int(speaker_id)))
        self.speed = max(0.7, min(1.6, float(speed)))
        self.tts: Optional[sherpa_onnx.OfflineTts] = None
        self._ready = threading.Event()
        self._stop_event = threading.Event()
        self._queue: "queue.Queue[Tuple[int, str]]" = queue.Queue()
        self._cache: "OrderedDict[str, Tuple[np.ndarray, int]]" = OrderedDict()
        self._cache_lock = threading.Lock()
        self._play_lock = threading.Lock()
        self._gen = 0
        self._worker_thread: Optional[threading.Thread] = None

    def update_voice_params(self, speaker_id: int, speed: float) -> None:
        sid = max(0, min(186, int(speaker_id)))
        spd = max(0.7, min(1.6, float(speed)))
        if sid != self.speaker_id or abs(spd - self.speed) > 1e-3:
            self.speaker_id = sid
            self.speed = spd
            with self._cache_lock:
                self._cache.clear()

    def start(self, warmup_phrases: Optional[list] = None) -> None:
        """启动后台加载与播报线程"""
        self._stop_event.clear()
        self._worker_thread = threading.Thread(
            target=self._run_worker,
            args=(warmup_phrases or ["我在"],),
            daemon=True,
        )
        self._worker_thread.start()

    def stop(self) -> None:
        """停止播报并退出线程"""
        self._stop_event.set()
        self._gen += 1
        try:
            sd.stop()
        except Exception:
            pass
        self._queue.put((0, ""))

    def _init_model(self) -> None:
        tts_dir = MODELS_DIR / "tts"
        onnx_files = sorted(tts_dir.glob("*.onnx"))
        lexicon_path = tts_dir / "lexicon.txt"
        tokens_path = tts_dir / "tokens.txt"

        if not onnx_files or not lexicon_path.exists() or not tokens_path.exists():
            return

        model_path = onnx_files[0]
        fst_files = []
        for name in ("phone.fst", "date.fst", "number.fst", "new_heteronym.fst"):
            p = tts_dir / name
            if p.exists():
                fst_files.append(str(p))

        tts_config = sherpa_onnx.OfflineTtsConfig(
            model=sherpa_onnx.OfflineTtsModelConfig(
                vits=sherpa_onnx.OfflineTtsVitsModelConfig(
                    model=str(model_path),
                    lexicon=str(lexicon_path),
                    tokens=str(tokens_path),
                ),
                provider="cpu",
                num_threads=4,
                debug=False,
            ),
            rule_fsts=",".join(fst_files),
            max_num_sentences=1,
        )
        if tts_config.validate():
            self.tts = sherpa_onnx.OfflineTts(tts_config)

    def _get_cache(self, key: str) -> Optional[Tuple[np.ndarray, int]]:
        with self._cache_lock:
            val = self._cache.get(key)
            if val is not None:
                self._cache.move_to_end(key)
            return val

    def _put_cache(self, key: str, val: Tuple[np.ndarray, int]) -> None:
        if len(key) > 120:
            return
        with self._cache_lock:
            self._cache[key] = val
            self._cache.move_to_end(key)
            while len(self._cache) > 64:
                self._cache.popitem(last=False)

    @staticmethod
    def _normalize_loudness(samples: np.ndarray) -> np.ndarray:
        """响度增强与软限幅，让语音饱满清晰有力"""
        if len(samples) == 0:
            return samples
        peak = float(np.max(np.abs(samples)))
        if peak < 1e-4:
            return samples
        rms = float(np.sqrt(np.mean(samples * samples)))
        gain = min(4.0, max(1.0, 0.17 / max(rms, 0.01)))
        boosted = samples * gain
        over = np.abs(boosted) > 0.85
        if np.any(over):
            boosted[over] = 0.92 * np.tanh(boosted[over] / 0.92)
        return boosted.astype(np.float32)

    def _synthesize(self, text: str) -> Optional[Tuple[np.ndarray, int]]:
        """合成单段文本为音频数组（自动 LRU 缓存）"""
        clean = text.strip()
        if not clean or self.tts is None:
            return None
        cache_key = f"{self.speaker_id}_{self.speed:.2f}_{clean}"
        cached = self._get_cache(cache_key)
        if cached is not None:
            return cached

        audio = self.tts.generate(clean, sid=self.speaker_id, speed=self.speed)
        samples = np.array(audio.samples, dtype=np.float32)
        if len(samples) == 0:
            return None

        samples = self._normalize_loudness(samples)
        res = (samples, audio.sample_rate)
        self._put_cache(cache_key, res)
        return res

    def speak(self, text: str, interrupt: bool = True) -> None:
        """异步播报离线 AI 语音"""
        clean = text.strip()
        if not clean:
            return
        if interrupt:
            self._gen += 1
            while not self._queue.empty():
                try:
                    self._queue.get_nowait()
                except queue.Empty:
                    break
            try:
                sd.stop()
            except Exception:
                pass
        self._queue.put((self._gen, clean))

    def _notify_speaking(self, speaking: bool) -> None:
        if self.on_speaking_change:
            try:
                self.on_speaking_change(speaking)
            except Exception:
                pass

    def _fallback_pyttsx3(self, text: str) -> None:
        """当离线 AI TTS 模型缺失时退回系统自带离线语音"""
        try:
            import pyttsx3
            engine = pyttsx3.init()
            engine.setProperty("rate", 185)
            engine.say(text)
            engine.runAndWait()
            engine.stop()
        except Exception:
            pass

    def _play_with_lipsync(self, samples: np.ndarray, sample_rate: int, gen: int) -> None:
        """播放音频并按 45ms 步进推送实时振幅，驱动数字人嘴型同步"""
        if len(samples) == 0:
            return
        sd.play(samples, samplerate=sample_rate, blocking=False)
        step = max(1, int(sample_rate * 0.045))
        t0 = time.perf_counter()
        total_dur = len(samples) / float(sample_rate)
        try:
            while not self._stop_event.is_set() and gen == self._gen:
                elapsed = time.perf_counter() - t0
                if elapsed >= total_dur:
                    break
                if self.on_audio_level:
                    idx = int(elapsed * sample_rate)
                    seg = samples[idx : idx + step]
                    if len(seg) > 0:
                        rms = float(np.sqrt(np.mean(seg * seg)))
                        try:
                            self.on_audio_level(min(1.0, rms * 3.8))
                        except Exception:
                            pass
                time.sleep(0.04)
        finally:
            if self.on_audio_level:
                try:
                    self.on_audio_level(0.0)
                except Exception:
                    pass

    def _play_streaming(self, text: str, gen: int) -> None:
        """长句流式边合成边播，播完自动合并缓存整句"""
        whole_key = f"{self.speaker_id}_{self.speed:.2f}_{text}"
        cached_whole = self._get_cache(whole_key)
        if cached_whole is not None:
            self._play_with_lipsync(cached_whole[0], cached_whole[1], gen)
            return

        segments = _split_sentences(text)
        if len(segments) == 1:
            res = self._synthesize(segments[0])
            if res is not None and gen == self._gen:
                self._play_with_lipsync(res[0], res[1], gen)
            return

        chunk_q: "queue.Queue[Optional[Tuple[np.ndarray, int]]]" = queue.Queue()
        all_chunks: List[np.ndarray] = []
        sample_rate_holder = [0]

        def _producer():
            try:
                for seg in segments:
                    if self._stop_event.is_set() or gen != self._gen:
                        break
                    res = self._synthesize(seg)
                    if res is not None and not self._stop_event.is_set() and gen == self._gen:
                        sample_rate_holder[0] = res[1]
                        all_chunks.append(res[0])
                        chunk_q.put(res)
            finally:
                chunk_q.put(None)

        t = threading.Thread(target=_producer, daemon=True)
        t.start()

        while not self._stop_event.is_set() and gen == self._gen:
            item = chunk_q.get()
            if item is None:
                break
            self._play_with_lipsync(item[0], item[1], gen)

        t.join(timeout=1.0)
        if gen == self._gen and sample_rate_holder[0] > 0 and len(all_chunks) == len(segments):
            combined = np.concatenate(all_chunks)
            self._put_cache(whole_key, (combined, sample_rate_holder[0]))

    def _run_worker(self, warmup_phrases: list) -> None:
        try:
            self._init_model()
            if self.tts is not None:
                for phrase in warmup_phrases:
                    if phrase and phrase.strip():
                        self._synthesize(phrase.strip())
        except Exception:
            self.tts = None
        finally:
            self._ready.set()

        while not self._stop_event.is_set():
            try:
                gen, text = self._queue.get(timeout=0.2)
            except queue.Empty:
                continue

            if self._stop_event.is_set() or not text or gen != self._gen:
                continue

            with self._play_lock:
                self._notify_speaking(True)
                try:
                    if self.tts is not None:
                        self._play_streaming(text, gen)
                    else:
                        self._fallback_pyttsx3(text)
                except Exception:
                    pass
                finally:
                    time.sleep(0.22)
                    self._notify_speaking(False)
