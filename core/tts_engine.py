"""离线 AI 真人音色语音合成引擎（基于 sherpa-onnx VITS + 磁盘持久化缓存 + 后台自动预热 + 流式分段边合边播）"""

from collections import OrderedDict, deque
import hashlib
from pathlib import Path
import queue
import re
import tempfile
import threading
import time
from typing import Callable, List, Optional, Tuple
import wave

import numpy as np
import sherpa_onnx
import sounddevice as sd

from core.audio_hub import FullDuplexAudioHub
from core.config_manager import BASE_DIR, MODELS_DIR

TTS_CACHE_DIR = BASE_DIR / "tts_cache"
MAX_DISK_CACHE_FILES = 250
Voice = Tuple[int, float]


def _voice(speaker_id: int, speed: float) -> Voice:
    return max(0, min(186, int(speaker_id))), round(max(0.7, min(1.6, float(speed))), 2)


def _split_sentences(text: str) -> List[str]:
    """智能切分短句：首段控制在 8~12 字实现极速首字出声，后续段 14~20 字保持自然流畅"""
    clean = text.strip()
    if len(clean) <= 10:
        return [clean] if clean else []

    raw_parts = [
        p.strip()
        for p in re.findall(r"[^，、。！？；,;!?\n]+[，、。！？；,;!?\n]?", clean)
        if p.strip()
    ]
    if not raw_parts:
        raw_parts = [clean]

    # 若单个子句过长（无标点超过 16 字），温和切分避免首段合成耗时过长
    pieces: List[str] = []
    for part in raw_parts:
        if len(part) <= 16:
            pieces.append(part)
        else:
            step = 11 if not pieces else 15
            pos = 0
            while pos < len(part):
                rem = len(part) - pos
                if rem <= step + 3:
                    pieces.append(part[pos:])
                    break
                pieces.append(part[pos : pos + step])
                pos += step

    merged: List[str] = []
    buf = ""
    for part in pieces:
        is_first = len(merged) == 0
        max_len = 12 if is_first else 18
        min_flush = 6 if is_first else 10
        if buf and len(buf) + len(part) > max_len:
            merged.append(buf)
            buf = ""
        buf += part
        if len(buf) >= min_flush:
            merged.append(buf)
            buf = ""
    if buf:
        if merged and len(buf) <= 3:
            merged[-1] += buf
        else:
            merged.append(buf)
    return merged or [clean]


class OfflineTtsEngine:
    """完全离线的 AI 语音回复引擎：支持磁盘持久化 WAV 缓存、问答对后台自动预合成、全双工 32ms 瞬时打断"""

    def __init__(
        self,
        on_speaking_change: Optional[Callable[[bool], None]] = None,
        on_audio_level: Optional[Callable[[float], None]] = None,
        on_prewarm_progress: Optional[Callable[[int, int, int], None]] = None,
        audio_hub: Optional[FullDuplexAudioHub] = None,
        speaker_id: int = 1,
        speed: float = 1.15,
    ):
        self.on_speaking_change = on_speaking_change
        self.on_audio_level = on_audio_level
        self.on_prewarm_progress = on_prewarm_progress
        self.audio_hub = audio_hub
        self._voice = _voice(speaker_id, speed)
        self._model_lock = threading.Lock()
        self._request_lock = threading.RLock()
        self.tts: Optional[sherpa_onnx.OfflineTts] = None
        self._ready = threading.Event()
        self._stop_event = threading.Event()
        self._queue: "queue.Queue[Tuple[int, str, Voice]]" = queue.Queue()

        # 内存缓存同时限制条数与 PCM 占用，避免长回答挤满内存
        self._cache: "OrderedDict[str, Tuple[np.ndarray, int]]" = OrderedDict()
        self._cache_bytes = 0
        self._cache_lock = threading.Lock()
        self._play_lock = threading.Lock()
        self._gen = 0
        self.current_text: str = ""
        self._worker_thread: Optional[threading.Thread] = None

        # 后台低优先级预合成队列（问答对导入/启动/换音色时自动静默预热，随时让路给实时播报）
        self._prewarm_lock = threading.Lock()
        self._prewarm_queue: "deque[str]" = deque()
        self._prewarm_gen: int = 0
        self._prewarm_total: int = 0
        self._prewarm_done: int = 0
        self._prewarm_failed = 0

        try:
            TTS_CACHE_DIR.mkdir(parents=True, exist_ok=True)
        except Exception:
            pass

    def update_voice_params(self, speaker_id: int, speed: float) -> None:
        # 音色与语速作为一个快照切换，已排队的长句仍使用原来的参数。
        self._voice = _voice(speaker_id, speed)

    def start(self, warmup_phrases: Optional[list] = None) -> None:
        """启动后台加载、播报与低优先级预热线程"""
        self._stop_event.clear()
        self.prewarm_texts(warmup_phrases if warmup_phrases is not None else ["我在"], reset=True)
        self._worker_thread = threading.Thread(
            target=self._run_worker,
            daemon=True,
        )
        self._worker_thread.start()

    def stop(self) -> None:
        """停止播报并退出线程"""
        self._stop_event.set()
        self.stop_speaking()
        with self._prewarm_lock:
            self._prewarm_gen += 1
            self._prewarm_queue.clear()
        self._queue.put((0, "", self._voice))

    def prewarm_texts(self, texts: List[str], reset: bool = False) -> None:
        """提交一批文本（如全部问答对回复）在后台空闲时自动预合成到磁盘缓存"""
        cleaned: List[str] = []
        seen = set()
        for t in texts:
            s = str(t or "").strip()
            if s and s not in seen:
                seen.add(s)
                cleaned.append(s)
        with self._prewarm_lock:
            if reset or self._prewarm_done == self._prewarm_total:
                self._prewarm_gen += 1
                self._prewarm_queue.clear()
                self._prewarm_total = self._prewarm_done = self._prewarm_failed = 0
            else:
                existing = set(self._prewarm_queue)
                cleaned = [s for s in cleaned if s not in existing]
            self._prewarm_queue.extend(cleaned)
            self._prewarm_total += len(cleaned)
            progress = self._prewarm_done, self._prewarm_total, self._prewarm_failed
        self._notify_prewarm(*progress)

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
                # kaldi 的 FST 读取器在 Windows 下可能无法打开中文绝对路径。
                fst_files.append(str(p.relative_to(BASE_DIR) if Path.cwd() == BASE_DIR else p))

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

    @staticmethod
    def _cache_key(text: str, voice: Voice) -> str:
        return f"{voice[0]}_{voice[1]:.2f}_{text}"

    def _disk_path(self, key: str) -> Path:
        digest = hashlib.md5(key.encode("utf-8")).hexdigest()
        return TTS_CACHE_DIR / f"{digest}.wav"

    def _load_disk_cache(self, key: str) -> Optional[Tuple[np.ndarray, int]]:
        path = self._disk_path(key)
        if not path.exists():
            return None
        try:
            with wave.open(str(path), "rb") as wf:
                sr = wf.getframerate()
                frames = wf.getnframes()
                if (wf.getnchannels() != 1 or wf.getsampwidth() != 2 or
                        not 8000 <= sr <= 192000 or not 0 < frames <= 12 * 1024 * 1024):
                    raise ValueError("语音缓存格式无效")
                raw = wf.readframes(frames)
                if len(raw) != frames * 2:
                    raise ValueError("语音缓存不完整")
            pcm = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
            self._put_ram_cache(key, (pcm, sr))
            return pcm, sr
        except Exception:
            try:
                path.unlink(missing_ok=True)
            except Exception:
                pass
            return None

    def _save_disk_cache(self, key: str, samples: np.ndarray, sample_rate: int) -> None:
        if len(samples) == 0:
            return
        tmp = None
        try:
            TTS_CACHE_DIR.mkdir(parents=True, exist_ok=True)
            pcm16 = np.clip(samples * 32767.0, -32768, 32767).astype(np.int16)
            with tempfile.NamedTemporaryFile(dir=TTS_CACHE_DIR, suffix=".tmp", delete=False) as f:
                tmp = Path(f.name)
                with wave.open(f, "wb") as wf:
                    wf.setnchannels(1)
                    wf.setsampwidth(2)
                    wf.setframerate(int(sample_rate))
                    wf.writeframes(pcm16.tobytes())
            tmp.replace(self._disk_path(key))
            self._prune_disk_cache_if_needed()
        except (OSError, wave.Error):
            if tmp is not None:
                try:
                    tmp.unlink(missing_ok=True)
                except OSError:
                    pass

    def _prune_disk_cache_if_needed(self) -> None:
        try:
            wavs = list(TTS_CACHE_DIR.glob("*.wav"))
            if len(wavs) <= MAX_DISK_CACHE_FILES:
                return
            wavs.sort(key=lambda p: p.stat().st_mtime)
            for old in wavs[: len(wavs) - MAX_DISK_CACHE_FILES]:
                old.unlink(missing_ok=True)
        except Exception:
            pass

    def _get_ram_cache(self, key: str) -> Optional[Tuple[np.ndarray, int]]:
        with self._cache_lock:
            val = self._cache.get(key)
            if val is not None:
                self._cache.move_to_end(key)
            return val

    def _put_ram_cache(self, key: str, val: Tuple[np.ndarray, int]) -> None:
        with self._cache_lock:
            if val[0].nbytes > 48 * 1024 * 1024:
                return
            old = self._cache.pop(key, None)
            self._cache_bytes += val[0].nbytes - (old[0].nbytes if old else 0)
            self._cache[key] = val
            while len(self._cache) > 128 or self._cache_bytes > 48 * 1024 * 1024:
                self._cache_bytes -= self._cache.popitem(last=False)[1][0].nbytes

    def _get_cached(self, key: str) -> Optional[Tuple[np.ndarray, int]]:
        val = self._get_ram_cache(key)
        if val is not None:
            return val
        return self._load_disk_cache(key)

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

    def _synthesize(self, text: str, voice: Voice, save_disk: bool = False) -> Optional[Tuple[np.ndarray, int]]:
        """合成单段文本为音频数组（自动命中内存/磁盘缓存）"""
        clean = text.strip()
        if not clean or self.tts is None:
            return None
        cache_key = self._cache_key(clean, voice)
        cached = self._get_cached(cache_key)
        if cached is not None:
            return cached

        # 上一段的生产线程可能还未退出，原生模型一次只接受一个合成请求。
        with self._model_lock:
            if self._stop_event.is_set():
                return None
            audio = self.tts.generate(clean, sid=voice[0], speed=voice[1])
            samples = np.array(audio.samples, dtype=np.float32)
        if len(samples) == 0:
            return None

        samples = self._normalize_loudness(samples)
        res = (samples, audio.sample_rate)
        self._put_ram_cache(cache_key, res)
        if save_disk:
            self._save_disk_cache(cache_key, samples, audio.sample_rate)
        return res

    def stop_speaking(self) -> None:
        """打断当前播报，同时清空待播队列。"""
        with self._request_lock:
            self._gen += 1
            while True:
                try:
                    self._queue.get_nowait()
                except queue.Empty:
                    break
            if self.audio_hub is not None and self.audio_hub.is_duplex:
                self.audio_hub.stop_playback()
            else:
                try:
                    sd.stop()
                except Exception:
                    pass
        if self.on_audio_level:
            try:
                self.on_audio_level(0.0)
            except Exception:
                pass

    def speak(self, text: str, interrupt: bool = True, *, voice: Optional[Voice] = None) -> None:
        """试听参数仅对这一次请求生效。"""
        clean = text.strip()
        with self._request_lock:
            if not clean or self._stop_event.is_set():
                return
            if interrupt:
                self.stop_speaking()
            self._queue.put((self._gen, clean, _voice(*voice) if voice is not None else self._voice))

    def _notify_speaking(self, speaking: bool) -> None:
        if self.on_speaking_change:
            try:
                self.on_speaking_change(speaking)
            except Exception:
                pass

    def _notify_prewarm(self, done: int, total: int, failed: int) -> None:
        if self.on_prewarm_progress:
            try:
                self.on_prewarm_progress(done, total, failed)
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
        """播放音频并实时推送振幅，优先走全双工同步通道以供 AEC 精确回声消除"""
        if len(samples) == 0 or gen != self._gen or self._stop_event.is_set():
            return
        if self.audio_hub is not None and self.audio_hub.is_duplex:
            self.audio_hub.play_samples_blocking(
                samples,
                sample_rate,
                should_continue=lambda: (not self._stop_event.is_set()) and (gen == self._gen),
            )
            return

        with self._request_lock:
            if gen != self._gen or self._stop_event.is_set():
                return
            sd.play(samples, samplerate=sample_rate, blocking=False,
                    device=self.audio_hub.output if self.audio_hub else None)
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

    def _play_streaming(self, text: str, gen: int, voice: Voice) -> None:
        """优先播放整句缓存，未命中时分段合成，完整播报后缓存。"""
        whole_key = self._cache_key(text, voice)
        cached_whole = self._get_cached(whole_key)
        if cached_whole is not None:
            self._notify_speaking(True)
            self._play_with_lipsync(cached_whole[0], cached_whole[1], gen)
            return

        segments = _split_sentences(text)
        if len(segments) == 1:
            res = self._synthesize(segments[0], voice, save_disk=True)
            if res is not None and not self._stop_event.is_set() and gen == self._gen:
                self._notify_speaking(True)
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
                    res = self._synthesize(seg, voice)
                    if res is not None and not self._stop_event.is_set() and gen == self._gen:
                        sample_rate_holder[0] = res[1]
                        all_chunks.append(res[0])
                        chunk_q.put(res)
            finally:
                chunk_q.put(None)

        t = threading.Thread(target=_producer, daemon=True)
        t.start()

        notified = False
        while not self._stop_event.is_set() and gen == self._gen:
            try:
                item = chunk_q.get(timeout=0.05)
            except queue.Empty:
                continue
            if item is None:
                break
            if not notified:
                notified = True
                self._notify_speaking(True)
            self._play_with_lipsync(item[0], item[1], gen)

        # 若被打断，不再死等后台合成线程 1 秒，确保下一条指令立刻接管
        if gen == self._gen:
            t.join(timeout=0.5)
            if sample_rate_holder[0] > 0 and len(all_chunks) == len(segments):
                combined = np.concatenate(all_chunks)
                self._put_ram_cache(whole_key, (combined, sample_rate_holder[0]))
                self._save_disk_cache(whole_key, combined, sample_rate_holder[0])

    def _prewarm_one_item(self) -> bool:
        """实时播报插队后重试，合成失败则计入已处理，避免进度停住。"""
        if self._stop_event.is_set() or not self._queue.empty():
            return False
        with self._prewarm_lock:
            if not self._prewarm_queue:
                return False
            text = self._prewarm_queue.popleft()
            p_gen = self._prewarm_gen
            voice = self._voice

        key = self._cache_key(text, voice)
        failed = False
        try:
            if self._get_cached(key) is None:
                chunks = []
                for seg in _split_sentences(text):
                    if self._stop_event.is_set() or p_gen != self._prewarm_gen:
                        return False
                    if not self._queue.empty():
                        with self._prewarm_lock:
                            if p_gen == self._prewarm_gen:
                                self._prewarm_queue.appendleft(text)
                        return False
                    res = self._synthesize(seg, voice)
                    if res is None:
                        failed = True
                        break
                    chunk, sr = res
                    chunks.append(chunk)
                if chunks and not failed and p_gen == self._prewarm_gen:
                    combined = chunks[0] if len(chunks) == 1 else np.concatenate(chunks)
                    self._put_ram_cache(key, (combined, sr))
                    self._save_disk_cache(key, combined, sr)
        except Exception:
            failed = True

        with self._prewarm_lock:
            if p_gen != self._prewarm_gen:
                return False
            self._prewarm_done += 1
            self._prewarm_failed += int(failed)
            progress = self._prewarm_done, self._prewarm_total, self._prewarm_failed
        self._notify_prewarm(*progress)
        return True

    def _run_worker(self) -> None:
        try:
            self._init_model()
        except Exception:
            self.tts = None
        finally:
            self._ready.set()

        while not self._stop_event.is_set():
            try:
                gen, text, voice = self._queue.get(timeout=0.05)
            except queue.Empty:
                # 空闲时悄悄预热一条问答对到磁盘缓存
                try:
                    self._prewarm_one_item()
                except Exception:
                    # 单条合成失败不能终止整条播报线程。
                    continue
                continue

            if self._stop_event.is_set() or not text or gen != self._gen:
                continue

            with self._play_lock:
                if self._stop_event.is_set() or gen != self._gen:
                    continue
                self.current_text = text
                try:
                    if self.tts is not None:
                        self._play_streaming(text, gen, voice)
                    else:
                        self._notify_speaking(True)
                        self._fallback_pyttsx3(text)
                except Exception:
                    pass
                finally:
                    if not self._stop_event.is_set() and gen == self._gen:
                        time.sleep(0.05)
                    self.current_text = ""
                    self._notify_speaking(False)
