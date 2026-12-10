"""离线 AI 真人音色语音合成引擎（基于 sherpa-onnx MeloTTS 中英文女声）"""

import queue
import threading
import time
from pathlib import Path
from typing import Callable, Dict, Optional, Tuple

import numpy as np
import sherpa_onnx
import sounddevice as sd

from core.config_manager import MODELS_DIR


class OfflineTtsEngine:
    """完全离线的 AI 语音回复引擎，支持防自听回声与短语缓存"""

    def __init__(
        self,
        on_speaking_change: Optional[Callable[[bool], None]] = None,
    ):
        self.on_speaking_change = on_speaking_change
        self.tts: Optional[sherpa_onnx.OfflineTts] = None
        self._ready = threading.Event()
        self._stop_event = threading.Event()
        self._queue: "queue.Queue[str]" = queue.Queue()
        self._cache: Dict[str, Tuple[np.ndarray, int]] = {}
        self._play_lock = threading.Lock()
        self._worker_thread: Optional[threading.Thread] = None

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
        try:
            sd.stop()
        except Exception:
            pass
        self._queue.put("")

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

    def _synthesize(self, text: str) -> Optional[Tuple[np.ndarray, int]]:
        """合成文本为音频数组（短语自动缓存）"""
        clean = text.strip()
        if not clean or self.tts is None:
            return None
        if clean in self._cache:
            return self._cache[clean]

        audio = self.tts.generate(clean, sid=0, speed=1.18)
        samples = np.array(audio.samples, dtype=np.float32)
        if len(samples) == 0:
            return None

        # 缓存常用短语（<= 12字），下次零延迟秒播
        if len(clean) <= 12 and len(self._cache) < 32:
            self._cache[clean] = (samples, audio.sample_rate)
        return samples, audio.sample_rate

    def speak(self, text: str, interrupt: bool = True) -> None:
        """异步播报离线 AI 语音"""
        clean = text.strip()
        if not clean:
            return
        if interrupt:
            # 清空待播队列并打断当前正在播的语音
            while not self._queue.empty():
                try:
                    self._queue.get_nowait()
                except queue.Empty:
                    break
            try:
                sd.stop()
            except Exception:
                pass
        self._queue.put(clean)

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
                text = self._queue.get(timeout=0.2)
            except queue.Empty:
                continue

            if self._stop_event.is_set() or not text:
                continue

            with self._play_lock:
                self._notify_speaking(True)
                try:
                    if self.tts is not None:
                        res = self._synthesize(text)
                        if res is not None:
                            samples, sr = res
                            sd.play(samples, samplerate=sr, blocking=True)
                    else:
                        self._fallback_pyttsx3(text)
                except Exception:
                    pass
                finally:
                    # 播报结束后短暂缓冲，防止尾音回声被麦克风录进去
                    time.sleep(0.25)
                    self._notify_speaking(False)
