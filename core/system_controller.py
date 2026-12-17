"""系统操作执行模块：打开文件夹、扫描并播放视频、控制播放器与语音提示"""

import os
import random
import threading
import winsound
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from core.player import Player

from core.command_parser import ParsedCommand

VIDEO_EXTENSIONS = {
    ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm", ".m4v", ".ts", ".mpg", ".mpeg"
}

# 扫描时自动跳过的大型/系统目录，防止卡顿
SKIP_DIR_NAMES = {
    "node_modules", ".git", ".svn", ".venv", "venv", "__pycache__",
    "appdata", "$recycle.bin", "system volume information", "windows",
    "program files", "program files (x86)", "programdata",
}

class SystemController:
    """执行文件夹打开、视频播放与播放器控制"""

    def __init__(self, config_getter, tts_engine=None, on_end=lambda failed: None):
        self._get_config = config_getter
        self.tts_engine = tts_engine
        self.current_playlist: List[Path] = []
        self.current_index: int = -1
        self.current_industry: str = ""
        self._tts_lock = threading.Lock()
        self.player = Player(on_end)
        self.last_spoke = False
        self._scan_lock = threading.Lock()
        self._video_count = 0
        self._directories = {}
        self._videos = {}
        self._stop_scan = threading.Event()
        self._refresh = threading.Event()
        self._scan_thread = None

    @property
    def video_count(self):
        return self._video_count

    def refresh_videos(self):
        self._refresh.set()
        if self._scan_thread is None:
            self._scan_thread = threading.Thread(target=self._watch_videos, daemon=True)
            self._scan_thread.start()

    def shutdown(self):
        self._stop_scan.set()
        self._refresh.set()
        self.player.shutdown()

    def _watch_videos(self):
        while not self._stop_scan.is_set():
            force = self._refresh.wait(15)
            self._refresh.clear()
            if self._stop_scan.is_set():
                return
            cfg = self._get_config()
            roots = [cfg.get("video_root_dir")] + [i.get("path") for i in cfg.get("industries", [])]
            # 刷新期间读者仍可使用上一份完整清单，不必等所有磁盘扫描完。
            with self._scan_lock:
                if force:
                    self._directories.clear()
                snapshot = {}
                for root in dict.fromkeys(roots):
                    if not root or self._stop_scan.is_set():
                        continue
                    directory = Path(root)
                    files = self._update_root(directory)
                    snapshot[directory] = self._videos.get(directory, ()) if files is None else files
                if self._stop_scan.is_set():
                    return
                self._videos = snapshot
                self._video_count = len({v for paths in snapshot.values() for v in paths})
                self._directories = {d: data for d, data in self._directories.items()
                                     if any(d == r or r in d.parents for r in snapshot)}

    def _scan_videos(self, directory: Path, cancelled=lambda: False):
        while not cancelled() and not self._stop_scan.is_set():
            files = self._videos.get(directory)
            if files is not None:
                return list(files)
            if not self._scan_lock.acquire(timeout=0.05):
                continue
            try:
                files = self._videos.get(directory)
                if files is None:
                    files = self._update_root(directory, cancelled)
                    if files is not None:
                        self._videos[directory] = files
                return list(files or ())
            finally:
                self._scan_lock.release()
        return []

    def _update_root(self, root, cancelled=lambda: False):
        # 目录时间戳不变时复用清单，仍检查子目录，捕获深层新增文件。
        files = []
        pending = [(root, 0)]
        while pending:
            if self._stop_scan.is_set() or cancelled():
                return None
            directory, depth = pending.pop()
            try:
                mtime = directory.stat().st_mtime_ns
                cached = self._directories.get(directory)
                if cached is None or cached[0] != mtime:
                    videos, children = [], []
                    with os.scandir(directory) as entries:
                        for entry in entries:
                            if self._stop_scan.is_set() or cancelled():
                                return None
                            if entry.is_file(follow_symlinks=False):
                                if os.path.splitext(entry.name)[1].lower() in VIDEO_EXTENSIONS:
                                    videos.append(Path(entry.path))
                            elif (not entry.name.startswith(".") and entry.name.lower() not in SKIP_DIR_NAMES
                                  and entry.is_dir(follow_symlinks=False)):
                                children.append(Path(entry.path))
                    self._directories[directory] = (mtime, videos, children)
                else:
                    _, videos, children = cached
                files.extend(videos)
                if depth < 3:
                    pending.extend((child, depth + 1) for child in children)
            except OSError:
                self._directories.pop(directory, None)
        return sorted(files, key=lambda p: (p.name.casefold(), p))

    def play_wake_beep(self) -> None:
        """异步播放简短清脆的唤醒提示音，不阻塞录音线程"""
        cfg = self._get_config()
        if not cfg.get("beep_enabled", True):
            return

        def _beep():
            try:
                winsound.Beep(880, 90)
                winsound.Beep(1180, 110)
            except Exception:
                pass

        threading.Thread(target=_beep, daemon=True).start()

    def speak(self, text: str) -> None:
        """离线 AI 语音播报（优先使用本地 VITS 真人音色，未就绪时自动回退系统语音）"""
        cfg = self._get_config()
        if not cfg.get("tts_enabled", True) or not text:
            return
        self.last_spoke = True
        if self.tts_engine is not None:
            self.tts_engine.speak(text, interrupt=True)
            return

        def _run():
            with self._tts_lock:
                try:
                    import pyttsx3
                    engine = pyttsx3.init()
                    engine.setProperty("rate", 185)
                    engine.say(text)
                    engine.runAndWait()
                    engine.stop()
                except Exception:
                    pass

        threading.Thread(target=_run, daemon=True).start()

    def _search_videos_by_keywords(self, cfg: Dict, keywords: List[str], cancelled=lambda: False) -> List[Path]:
        """在视频总目录（默认桌面）及已配置目录中，按文件名/目录名关键词搜索视频"""
        clean_kws = [k.strip().lower() for k in keywords if k and k.strip()]
        if not clean_kws:
            return []

        search_roots: List[Path] = []
        root_dir_str = str(cfg.get("video_root_dir", "")).strip()
        if root_dir_str:
            p = Path(root_dir_str)
            if p.exists() and p.is_dir():
                search_roots.append(p)
        for item in cfg.get("industries", []):
            p_str = str(item.get("path", "")).strip()
            if p_str:
                p = Path(p_str)
                if p.exists() and p.is_dir():
                    search_roots.append(p)

        # 收集并去重候选视频
        seen = set()
        candidates: List[Path] = []
        for root in search_roots:
            for v in self._scan_videos(root, cancelled):
                if cancelled():
                    return []
                key = v
                if key not in seen:
                    seen.add(key)
                    candidates.append(v)

        # 1. 精确子串匹配（文件名优先于父目录名，浅层路径优先）
        exact_scored: List[Tuple[int, int, str, Path]] = []
        for v in candidates:
            if cancelled():
                return []
            stem = v.stem.lower()
            parent_name = v.parent.name.lower()
            if any(kw in stem for kw in clean_kws):
                exact_scored.append((0, len(v.parts), stem, v))
            elif any(kw in parent_name for kw in clean_kws):
                exact_scored.append((1, len(v.parts), stem, v))

        if exact_scored:
            exact_scored.sort(key=lambda x: (x[0], x[1], x[2]))
            return [x[3] for x in exact_scored]

        # 2. 模糊匹配兜底（关键词 >= 2 字时，按汉字/字符重合度 >= 60% 匹配）
        fuzzy_scored: List[Tuple[float, int, Path]] = []
        for v in candidates:
            if cancelled():
                return []
            target_text = f"{v.parent.name}{v.stem}".lower()
            best_ratio = 0.0
            for kw in clean_kws:
                if len(kw) < 2:
                    continue
                hit = sum(1 for ch in kw if ch in target_text)
                ratio = hit / len(kw)
                if ratio > best_ratio:
                    best_ratio = ratio
            if best_ratio >= 0.6:
                fuzzy_scored.append((-best_ratio, len(v.parts), v))

        if fuzzy_scored:
            fuzzy_scored.sort(key=lambda x: (x[0], x[1]))
            return [x[2] for x in fuzzy_scored]

        return []

    def execute(self, cmd: ParsedCommand, cancelled=lambda: False) -> Tuple[bool, str]:
        """执行解析后的指令，返回 (是否成功, 显示在屏幕上的反馈信息)"""
        self.last_spoke = False
        cfg = self._get_config()
        if cancelled():
            return False, "已取消"

        if cmd.action == "open_folder":
            target = Path(cmd.target_dir)
            if not cmd.target_dir or not target.is_dir():
                return False, f"目录不存在：{target}"
            os.startfile(str(target))
            msg = f"已打开文件夹：[{cmd.industry_name}] {target}"
            self.speak(f"已打开{cmd.industry_name}文件夹")
            return True, msg

        if cmd.action == "play_video":
            target = Path(cmd.target_dir) if cmd.target_dir else None
            videos: List[Path] = []
            label = cmd.industry_name or cmd.keyword or (target.name if target else "视频")

            if cmd.industry_name:
                if target:
                    videos = self._scan_videos(target, cancelled)
                # 2. 若专属目录不存在或暂无视频，按行业名/同义词搜索桌面/视频总目录中的文件名
                if not videos:
                    search_kws = [cmd.industry_name]
                    for item in cfg.get("industries", []):
                        if str(item.get("name", "")).strip().lower() == cmd.industry_name.lower():
                            search_kws.extend(
                                [str(a).strip() for a in item.get("aliases", []) if str(a).strip()]
                            )
                    videos = self._search_videos_by_keywords(cfg, search_kws, cancelled)
            elif cmd.keyword:
                # 按任意语音关键词直接搜索桌面/目录下的视频文件名
                videos = self._search_videos_by_keywords(cfg, [cmd.keyword], cancelled)
            else:
                if target:
                    videos = self._scan_videos(target, cancelled)

            if cancelled():
                return False, "已取消"
            if not videos:
                if cmd.keyword:
                    msg = f"在桌面/视频目录中未找到包含「{cmd.keyword}」的视频文件"
                    self.speak(f"没有找到包含{cmd.keyword}的视频")
                    return False, msg
                if not target or not target.exists():
                    msg = f"未找到 [{label}] 对应的文件夹或匹配的视频文件"
                    self.speak(f"没有找到{label}相关的视频")
                    return False, msg
                msg = f"目录 [{label}] 中暂无视频文件（支持 mp4/mkv/avi 等）"
                self.speak(f"{label}文件夹中暂时没有视频")
                return False, msg

            if cmd.sort_mode == "latest":
                def modified(path):
                    try:
                        return path.stat().st_mtime_ns if not cancelled() else 0
                    except OSError:
                        return 0

                videos.sort(key=modified, reverse=True)

            if cmd.sort_mode == "random":
                index = random.randint(0, len(videos) - 1)
            elif cmd.video_index is not None:
                idx = cmd.video_index - 1
                if idx >= len(videos):
                    idx = len(videos) - 1
                index = max(0, idx)
            else:
                index = 0

            if cancelled():
                return False, "已取消"
            chosen = videos[index]
            self.player.open(chosen, cfg)
            self.current_playlist, self.current_index, self.current_industry = videos, index, label
            msg = f"正在播放 [{self.current_industry}] ({self.current_index + 1}/{len(videos)})：{chosen.name}"
            self.speak(f"正在播放{self.current_industry}视频")
            return True, msg

        if cmd.action in {"next_video", "prev_video"}:
            if not self.current_playlist:
                return False, "当前没有正在播放的视频列表"
            step = 1 if cmd.action == "next_video" else -1
            index = (self.current_index + step) % len(self.current_playlist)
            chosen = self.current_playlist[index]
            if cancelled():
                return False, "已取消"
            self.player.open(chosen, cfg)
            self.current_index = index
            label = "下一个" if step == 1 else "上一个"
            return True, f"切换{label} [{self.current_industry}] ({index + 1}/{len(self.current_playlist)})：{chosen.name}"

        if cmd.action in {"pause", "resume", "fullscreen", "exit_fullscreen", "forward",
                          "backward", "volume_up", "volume_down", "mute", "unmute"}:
            return self.player.control(cmd.action)

        if cmd.action == "qa_reply":
            answer = str(cmd.extra.get("answer", "")).strip()
            if answer:
                self.speak(answer)
                return True, answer

        if cmd.action == "close_video":
            self.current_playlist = []
            self.current_index = -1
            self.current_industry = ""
            if not self.player.close():
                return False, "当前没有正在播放的视频"
            self.speak("已关闭视频")
            return True, "已执行：关闭当前播放器窗口"

        fallback = str(cfg.get("fallback_reply", "")).strip() or "抱歉，我暂时没有对应的操作，您可以说“帮我播放医药视频”或“打开医药文件夹”。"
        self.speak(fallback)
        return False, fallback
