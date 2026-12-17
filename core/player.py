"""独立播放会话。内置播放器只通过自己的 libmpv 句柄接收命令。"""

import ctypes as ct
import subprocess
import threading
import time
from pathlib import Path

from core.config_manager import MODELS_DIR


class _Event(ct.Structure):
    _fields_ = [("event", ct.c_int), ("error", ct.c_int),
                ("reply", ct.c_uint64), ("data", ct.c_void_p)]


def _library():
    path = MODELS_DIR / "libmpv-2.dll"
    if not path.is_file():
        raise FileNotFoundError("缺少内置播放器，请运行 setup_models.py 或配置外部播放器")
    lib = ct.CDLL(str(path))
    handle = ct.c_void_p
    string = ct.c_char_p
    for name, result, args in [
        ("mpv_create", handle, []),
        ("mpv_initialize", ct.c_int, [handle]),
        ("mpv_set_option_string", ct.c_int, [handle, string, string]),
        ("mpv_command", ct.c_int, [handle, ct.POINTER(string)]),
        ("mpv_wait_event", ct.POINTER(_Event), [handle, ct.c_double]),
        ("mpv_terminate_destroy", None, [handle]),
        ("mpv_error_string", string, [ct.c_int]),
    ]:
        fn = getattr(lib, name)
        fn.restype = result
        fn.argtypes = args
    return lib


class Player:
    def __init__(self, on_end):
        self.on_end = on_end
        self._lock = threading.RLock()
        self._lib = None
        self._handle = None
        self._external = None
        self._volume = 100
        self._muted = False
        self._shutdown = False
        self._gain = 1.0
        self._session = 0
        self._loaded = threading.Event()

    def _check(self, code):
        if code < 0:
            raise RuntimeError(self._lib.mpv_error_string(code).decode("utf-8", "replace"))

    def _command(self, *args):
        argv = (ct.c_char_p * (len(args) + 1))(*(str(a).encode("utf-8") for a in args))
        self._check(self._lib.mpv_command(self._handle, argv))

    def open(self, path: Path, cfg: dict):
        with self._lock:
            if self._shutdown:
                raise RuntimeError("播放器已退出")
            self.close()
            self._loaded = threading.Event()
            external = str(cfg.get("video_player_path", "")).strip()
            if external:
                self._external = subprocess.Popen([external, str(path)])
            else:
                self._lib = self._lib or _library()
                h = self._handle = self._lib.mpv_create()
                if not h:
                    raise RuntimeError("无法创建内置播放器")
                try:
                    for key, value in {
                        "config": "no", "input-default-bindings": "yes", "osc": "yes",
                        "idle": "yes", "fullscreen": "yes" if cfg.get("auto_fullscreen", True) else "no",
                        "volume": str(self._volume * self._gain),
                        "mute": "yes" if self._muted else "no",
                        "loop-file": "inf" if cfg.get("loop_video", False) else "no",
                    }.items():
                        self._check(self._lib.mpv_set_option_string(h, key.encode(), value.encode()))
                    self._check(self._lib.mpv_initialize(h))
                    self._command("loadfile", str(path.absolute()))
                except Exception:
                    self.close()
                    raise
            threading.Thread(target=self._watch, args=(self._session,), daemon=True).start()

    def _watch(self, session):
        while True:
            with self._lock:
                if session != self._session:
                    return
                if self._external is not None:
                    result = self._external.poll()
                    finished = result is not None
                    failed = bool(result)
                else:
                    event = self._lib.mpv_wait_event(self._handle, 0).contents
                    if event.event == 8:  # 文件已加载
                        self._loaded.set()
                    finished = event.event in (1, 7)
                    failed = False
                    if event.event == 7 and event.data:
                        failed = ct.cast(event.data, ct.POINTER(ct.c_int))[1] < 0
                    if not finished and event.event:
                        continue
                if finished:
                    # 检查会话和关闭句柄必须持有同一把锁，避免旧视频结束时关掉新视频。
                    self.close()
            if finished:
                self.on_end(failed)
                return
            time.sleep(0.05)

    def shutdown(self):
        with self._lock:
            self._shutdown = True
            self.close()

    def close(self):
        with self._lock:
            self._session += 1
            self._loaded.set()
            if self._external is not None:
                proc = self._external
                if proc.poll() is None:
                    proc.terminate()
                self._external = None
                return True
            if self._handle:
                self._lib.mpv_terminate_destroy(self._handle)
                self._handle = None
                return True
            return False

    def duck(self, gain):
        with self._lock:
            self._gain = gain
            if self._handle:
                self._command("set", "volume", self._volume * gain)

    def control(self, action):
        with self._lock:
            if self._external is not None:
                return False, "当前为外部播放器，请在播放器内操作"
            if not self._handle:
                return False, "当前没有正在播放的视频"
            loaded = self._loaded
        if action in {"forward", "backward"} and not loaded.wait(timeout=1):
            return False, "视频仍在加载，请稍后重试"
        with self._lock:
            if loaded is not self._loaded or not self._handle:
                return False, "视频已切换或关闭"
            if action in ("volume_up", "volume_down"):
                if action == "volume_up" and self._muted:
                    self._command("set", "mute", "no")
                    self._muted = False
                self._volume = max(0, min(100, self._volume + (10 if action == "volume_up" else -10)))
                self.duck(self._gain)
                return True, f"视频音量 {self._volume}%"
            command, label = {
                "pause": (("set", "pause", "yes"), "已暂停"),
                "resume": (("set", "pause", "no"), "已继续播放"),
                "fullscreen": (("set", "fullscreen", "yes"), "已全屏"),
                "exit_fullscreen": (("set", "fullscreen", "no"), "已退出全屏"),
                "forward": (("seek", "10", "relative"), "已快进 10 秒"),
                "backward": (("seek", "-10", "relative"), "已快退 10 秒"),
                "mute": (("set", "mute", "yes"), "已静音"),
                "unmute": (("set", "mute", "no"), "已取消静音"),
            }[action]
            self._command(*command)
            if action in ("mute", "unmute"):
                self._muted = action == "mute"
            return True, label
