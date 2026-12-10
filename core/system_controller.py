"""系统操作执行模块：打开文件夹、扫描并播放视频、控制播放器与语音提示"""

import os
import random
import subprocess
import threading
import time
import winsound
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import pyautogui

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

# 常见 Windows 视频播放器进程名（切换视频时自动先关掉上一个播放器）
KNOWN_PLAYER_PROCESSES = [
    "Microsoft.Media.Player.exe",
    "Video.UI.exe",
    "wmplayer.exe",
    "PotPlayerMini64.exe",
    "PotPlayerMini.exe",
    "PotPlayer64.exe",
    "PotPlayer.exe",
    "vlc.exe",
    "mpv.exe",
    "QQPlayer.exe",
    "APlayer.exe",
    "ShooterPlayer.exe",
    "mpc-hc64.exe",
    "mpc-be64.exe",
    "XMP.exe",
    "StormPlayer.exe",
]

CREATE_NO_WINDOW = 0x08000000


class SystemController:
    """执行文件夹打开、视频播放与播放器控制"""

    def __init__(self, config_getter, tts_engine=None):
        self._get_config = config_getter
        self.tts_engine = tts_engine
        self.current_playlist: List[Path] = []
        self.current_index: int = -1
        self.current_industry: str = ""
        self._tts_lock = threading.Lock()
        self._last_player_proc: Optional[subprocess.Popen] = None
        self._video_opened: bool = False
        # 禁用 pyautogui 角落防误触抛异常
        pyautogui.FAILSAFE = False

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

    def _scan_videos(
        self,
        directory: Path,
        recursive: bool = True,
        max_depth: int = 3,
        max_entries: int = 4000,
        timeout_sec: float = 2.0,
    ) -> List[Path]:
        """使用 os.scandir 安全快速扫描视频文件（限制深度与耗时，防止卡死）"""
        if not directory.exists() or not directory.is_dir():
            return []

        files: List[Path] = []
        scanned = 0
        deadline = time.monotonic() + timeout_sec

        def _walk(cur_dir: Path, depth: int) -> None:
            nonlocal scanned
            if scanned >= max_entries or time.monotonic() > deadline:
                return
            try:
                with os.scandir(cur_dir) as it:
                    for entry in it:
                        scanned += 1
                        if scanned >= max_entries or time.monotonic() > deadline:
                            break
                        try:
                            if entry.is_file(follow_symlinks=False):
                                _, ext = os.path.splitext(entry.name)
                                if ext.lower() in VIDEO_EXTENSIONS:
                                    files.append(Path(entry.path))
                            elif recursive and depth < max_depth and entry.is_dir(follow_symlinks=False):
                                name_lower = entry.name.lower()
                                if entry.name.startswith(".") or name_lower in SKIP_DIR_NAMES:
                                    continue
                                _walk(Path(entry.path), depth + 1)
                        except OSError:
                            continue
            except OSError:
                return

        _walk(directory, 0)
        files.sort(key=lambda x: x.name.lower())
        return files

    def _search_videos_by_keywords(self, cfg: Dict, keywords: List[str]) -> List[Path]:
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
            for v in self._scan_videos(root, recursive=True):
                key = str(v.resolve()).lower()
                if key not in seen:
                    seen.add(key)
                    candidates.append(v)

        # 1. 精确子串匹配（文件名优先于父目录名，浅层路径优先）
        exact_scored: List[Tuple[int, int, str, Path]] = []
        for v in candidates:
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

    def _get_running_players(self) -> List[str]:
        """查询当前正在运行的已知视频播放器进程名（无黑框）"""
        try:
            out = subprocess.check_output(
                ["tasklist", "/FO", "CSV", "/NH"],
                creationflags=CREATE_NO_WINDOW,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="gbk",
                errors="ignore",
                timeout=3,
            )
            running_lower = set()
            for line in out.splitlines():
                line = line.strip()
                if line.startswith('"'):
                    proc_name = line.split('"', 2)[1]
                    running_lower.add(proc_name.lower())
            return [p for p in KNOWN_PLAYER_PROCESSES if p.lower() in running_lower]
        except Exception:
            return []

    def _close_previous_video(self) -> bool:
        """关闭上一个正在播放的视频播放器，返回是否关闭了进程"""
        closed = False
        if self._last_player_proc is not None:
            try:
                if self._last_player_proc.poll() is None:
                    self._last_player_proc.terminate()
                    closed = True
            except Exception:
                pass
            self._last_player_proc = None

        running = self._get_running_players()
        for proc_name in running:
            try:
                subprocess.run(
                    ["taskkill", "/F", "/IM", proc_name],
                    creationflags=CREATE_NO_WINDOW,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=3,
                )
                closed = True
            except Exception:
                pass

        if closed:
            time.sleep(0.35)
        self._video_opened = False
        return closed

    def _send_fullscreen_key(self) -> None:
        """根据当前播放器类型发送对应的全屏快捷键"""
        running = [p.lower() for p in self._get_running_players()]
        if any("vlc" in p for p in running):
            pyautogui.press("f")
        elif any("potplayer" in p for p in running):
            pyautogui.press("enter")
        elif any(p in ("microsoft.media.player.exe", "video.ui.exe", "wmplayer.exe") for p in running):
            pyautogui.hotkey("alt", "enter")
        else:
            # 通用播放器默认优先使用 Alt+Enter
            pyautogui.hotkey("alt", "enter")

    def _launch_video(self, video_path: Path) -> None:
        """先关闭上一个视频，再打开新视频并按配置默认全屏播放"""
        cfg = self._get_config()

        # 若已有打开的视频播放器，先关掉再播放新视频
        if self._video_opened or self._last_player_proc is not None or self._get_running_players():
            self._close_previous_video()

        player = str(cfg.get("video_player_path", "")).strip()
        if player and Path(player).exists():
            self._last_player_proc = subprocess.Popen([player, str(video_path)])
        else:
            os.startfile(str(video_path))
        self._video_opened = True

        # 默认自动全屏打开（异步延迟触发，等待播放器窗口加载完成）
        if cfg.get("auto_fullscreen", True):
            delay = float(cfg.get("fullscreen_delay_sec", 1.3))

            def _do_fullscreen():
                time.sleep(max(0.5, delay))
                try:
                    self._send_fullscreen_key()
                except Exception:
                    pass

            threading.Thread(target=_do_fullscreen, daemon=True).start()

    def execute(self, cmd: ParsedCommand) -> Tuple[bool, str]:
        """执行解析后的指令，返回 (是否成功, 显示在屏幕上的反馈信息)"""
        cfg = self._get_config()
        hotkeys: Dict[str, str] = cfg.get("hotkeys", {})

        if cmd.action == "open_folder":
            target = Path(cmd.target_dir)
            if not target.exists():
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
                # 1. 优先扫描该行业的专属目录
                if target and target.exists():
                    videos = self._scan_videos(target, recursive=True)
                # 2. 若专属目录不存在或暂无视频，按行业名/同义词搜索桌面/视频总目录中的文件名
                if not videos:
                    search_kws = [cmd.industry_name]
                    for item in cfg.get("industries", []):
                        if str(item.get("name", "")).strip().lower() == cmd.industry_name.lower():
                            search_kws.extend(
                                [str(a).strip() for a in item.get("aliases", []) if str(a).strip()]
                            )
                    videos = self._search_videos_by_keywords(cfg, search_kws)
            elif cmd.keyword:
                # 按任意语音关键词直接搜索桌面/目录下的视频文件名
                videos = self._search_videos_by_keywords(cfg, [cmd.keyword])
            else:
                # 未指定行业与关键词（如“播放最新视频”），直接扫描视频总目录
                if target and target.exists():
                    videos = self._scan_videos(target, recursive=True)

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
                videos.sort(key=lambda p: p.stat().st_mtime, reverse=True)

            self.current_playlist = videos
            self.current_industry = label

            if cmd.sort_mode == "random":
                self.current_index = random.randint(0, len(videos) - 1)
            elif cmd.video_index is not None:
                idx = cmd.video_index - 1
                if idx >= len(videos):
                    idx = len(videos) - 1
                self.current_index = max(0, idx)
            else:
                self.current_index = 0

            chosen = self.current_playlist[self.current_index]
            self._launch_video(chosen)
            msg = f"正在播放 [{self.current_industry}] ({self.current_index + 1}/{len(videos)})：{chosen.name}"
            self.speak(f"正在播放{self.current_industry}视频")
            return True, msg

        if cmd.action == "next_video":
            if not self.current_playlist:
                return False, "当前没有正在播放的视频列表"
            self.current_index = (self.current_index + 1) % len(self.current_playlist)
            chosen = self.current_playlist[self.current_index]
            self._launch_video(chosen)
            msg = f"切换下一个 [{self.current_industry}] ({self.current_index + 1}/{len(self.current_playlist)})：{chosen.name}"
            return True, msg

        if cmd.action == "prev_video":
            if not self.current_playlist:
                return False, "当前没有正在播放的视频列表"
            self.current_index = (self.current_index - 1) % len(self.current_playlist)
            chosen = self.current_playlist[self.current_index]
            self._launch_video(chosen)
            msg = f"切换上一个 [{self.current_industry}] ({self.current_index + 1}/{len(self.current_playlist)})：{chosen.name}"
            return True, msg

        if cmd.action == "play_pause":
            pyautogui.press(hotkeys.get("play_pause", "space"))
            return True, "已执行：暂停 / 继续播放"

        if cmd.action == "fullscreen":
            self._send_fullscreen_key()
            return True, "已执行：切换全屏"

        if cmd.action == "exit_fullscreen":
            pyautogui.press(hotkeys.get("exit_fullscreen", "esc"))
            return True, "已执行：退出全屏"

        if cmd.action == "forward":
            pyautogui.press(hotkeys.get("forward", "right"))
            return True, "已执行：快进"

        if cmd.action == "backward":
            pyautogui.press(hotkeys.get("backward", "left"))
            return True, "已执行：快退"

        if cmd.action == "volume_up":
            key = hotkeys.get("volume_up", "volumeup")
            for _ in range(5):
                pyautogui.press(key)
            return True, "已执行：调高音量"

        if cmd.action == "volume_down":
            key = hotkeys.get("volume_down", "volumedown")
            for _ in range(5):
                pyautogui.press(key)
            return True, "已执行：调低音量"

        if cmd.action == "mute":
            pyautogui.press(hotkeys.get("mute", "volumemute"))
            return True, "已执行：静音 / 取消静音"

        if cmd.action == "qa_reply":
            answer = str(cmd.extra.get("answer", "")).strip()
            if answer:
                self.speak(answer)
                return True, answer

        if cmd.action == "close_video":
            if not self._close_previous_video():
                pyautogui.hotkey("alt", "f4")
            self.speak("已关闭视频")
            return True, "已执行：关闭当前播放器窗口"

        fallback = str(cfg.get("fallback_reply", "")).strip() or "抱歉，我暂时没有对应的操作，您可以说“帮我播放医药视频”或“打开医药文件夹”。"
        self.speak(fallback)
        return False, fallback
