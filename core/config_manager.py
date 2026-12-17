"""配置管理与中文唤醒词拼音转换工具"""

from copy import deepcopy
import json
import os
import shutil
import tempfile
import re
import sys
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple
from pypinyin import Style, pinyin

if getattr(sys, "frozen", False):
    BASE_DIR = Path(sys.executable).resolve().parent
else:
    BASE_DIR = Path(__file__).resolve().parent.parent

CONFIG_PATH = BASE_DIR / "config.json"
MODELS_DIR = BASE_DIR / "models"


def get_user_desktop() -> Path:
    """获取当前 Windows 用户的真实桌面路径（兼容 OneDrive 桌面与自定义 D 盘桌面）"""
    try:
        import ctypes
        from ctypes import wintypes

        CSIDL_DESKTOPDIRECTORY = 0x0010
        buf = ctypes.create_unicode_buffer(wintypes.MAX_PATH)
        if ctypes.windll.shell32.SHGetFolderPathW(None, CSIDL_DESKTOPDIRECTORY, None, 0, buf) == 0:
            p = Path(buf.value)
            if p.exists():
                return p
    except Exception:
        pass

    for candidate in (Path.home() / "Desktop", Path.home() / "OneDrive" / "Desktop"):
        if candidate.exists():
            return candidate
    return BASE_DIR


DEFAULT_CONFIG: Dict = {
    "wake_words": ["小智助手"],
    "kws_threshold": 0.25,
    "kws_score": 1.5,
    "listen_timeout_sec": 4.5,
    "follow_up_sec": 8.0,
    "barge_threshold": 0.016,
    "duck_percent": 25,
    "input_device": None,
    "output_device": None,
    "max_command_sec": 6.0,
    "silence_duration_sec": 0.4,
    "tts_enabled": True,
    "tts_speaker_id": 1,
    "tts_speed": 1.15,
    "beep_enabled": True,
    "wake_reply": "我在",
    "auto_fullscreen": True,
    "loop_video": False,
    "fullscreen_delay_sec": 1.3,
    "fallback_reply": "抱歉，我暂时没有对应的操作，您可以说“帮我播放医药视频”或“打开医药文件夹”。",
    "qa_pairs": [
        {
            "question": "你是谁",
            "similar_questions": ["你叫什么名字", "介绍一下你自己", "你是哪个助手"],
            "answer": "你好，我是离线语音助手小智，可以帮你播放各行业视频，也可以回答你的问题。",
        },
        {
            "question": "你能做什么",
            "similar_questions": ["你有什么功能", "怎么用你", "你会干什么"],
            "answer": "你可以让我播放不同行业的视频，或者控制播放器的暂停、全屏、音量和切换下一个视频，也可以直接向我提问。",
        },
    ],
    "video_player_path": "",
    "video_root_dir": str(Path.home() / "Desktop"),
    "industries": [],
    "hotkeys": {
        "play_pause": "space",
        "fullscreen": "f",
        "exit_fullscreen": "esc",
        "forward": "right",
        "backward": "left",
        "volume_up": "volumeup",
        "volume_down": "volumedown",
        "mute": "volumemute",
    },
    "ui": {
        "always_on_top": True,
        "alpha": 0.92,
    },
}


def _write_config(path: Path, data: Dict) -> None:
    # 临时文件与目标同目录，写入失败时保留上一份完整配置。
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent,
                                         prefix=f".{path.name}.", suffix=".tmp", delete=False) as f:
            tmp = Path(f.name)
            json.dump(data, f, ensure_ascii=False, indent=2, allow_nan=False)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    finally:
        if tmp is not None:
            tmp.unlink(missing_ok=True)


def _validate_config(data: Dict) -> None:
    for key in ("wake_words", "industries", "qa_pairs"):
        if not isinstance(data[key], list):
            raise ValueError(f"{key} 必须是列表")
    if not data["wake_words"] or not all(isinstance(w, str) and re.search(r"[\u4e00-\u9fff]", w)
                                         for w in data["wake_words"]):
        raise ValueError("每个唤醒词都需要包含中文汉字")
    for key, required, items in [("industries", ("name",), "aliases"),
                                  ("qa_pairs", ("question", "answer"), "similar_questions")]:
        for i, entry in enumerate(data[key], 1):
            if not isinstance(entry, dict) or not all(
                isinstance(entry.get(k), str) and entry[k].strip() for k in required
            ):
                raise ValueError(f"{key} 的第 {i} 项缺少必要内容")
            values = entry.get(items, [])
            if not isinstance(values, list) or not all(isinstance(s, str) for s in values):
                raise ValueError(f"{key} 的第 {i} 项中 {items} 必须是文字列表")
            if key == "industries" and not isinstance(entry.get("path", ""), str):
                raise ValueError(f"第 {i} 个行业目录无效")
    for key in ("wake_reply", "fallback_reply", "video_player_path", "video_root_dir"):
        if not isinstance(data[key], str):
            raise ValueError(f"{key} 必须是文字")
    for key in ("input_device", "output_device"):
        if data[key] is not None and not isinstance(data[key], str):
            raise ValueError(f"{key} 必须是设备名称或留空")
    for key in ("tts_enabled", "auto_fullscreen", "loop_video", "beep_enabled"):
        if not isinstance(data[key], bool):
            raise ValueError(f"{key} 必须是布尔值")
    if not isinstance(data["ui"], dict):
        raise ValueError("界面配置格式无效")
    ranges = {
        "tts_speaker_id": (0, 186), "tts_speed": (0.7, 1.6), "kws_threshold": (0.05, 0.8),
        "kws_score": (0, 100), "follow_up_sec": (0, 60), "duck_percent": (0, 100),
        "barge_threshold": (0.004, 0.08), "listen_timeout_sec": (0, 120),
        "max_command_sec": (0, 120), "silence_duration_sec": (0, 60), "subtitle_auto_hide_sec": (0, 3600),
    }
    for key, (low, high) in ranges.items():
        value = data["ui"].get(key, 3.2) if key == "subtitle_auto_hide_sec" else data[key]
        if type(value) not in (int, float) or not low <= value <= high:
            raise ValueError(f"{key} 需要填写 {low} 到 {high} 之间的数字")
    if type(data["tts_speaker_id"]) is not int:
        raise ValueError("音色编号必须是整数")


def default_config(root: str) -> Dict:
    data = deepcopy(DEFAULT_CONFIG)
    data["video_root_dir"] = root
    for name, aliases in (
        ("医药", ["医疗", "制药", "药品", "医院", "健康"]),
        ("金融", ["银行", "证券", "保险", "理财"]),
        ("科技", ["人工智能", "AI", "互联网", "软件"]),
    ):
        data["industries"].append({"name": name, "aliases": aliases,
                                   "path": str(Path(root) / name) if root else ""})
    return data


class ConfigManager:
    """负责加载、保存配置以及生成 KWS 唤醒词文件"""

    def __init__(self, config_path: Path = CONFIG_PATH):
        self.config_path = Path(config_path)
        self.load_warning = ""
        self._backup_needed = False
        self.data = self.load()

    def load(self) -> Dict:
        defaults = default_config(str(get_user_desktop()))
        try:
            if not self.config_path.exists():
                _write_config(self.config_path, defaults)
                return defaults
            return self._read_config(self.config_path)
        except (OSError, ValueError) as exc:
            self._backup_needed = True
            self.load_warning = f"配置读取失败，已临时使用默认设置。再次保存时将备份原文件。\n{exc}"
            return defaults

    @staticmethod
    def _read_config(path: Path) -> Dict:
        with path.open("r", encoding="utf-8-sig") as f:
            loaded = json.load(f)
        if not isinstance(loaded, dict) or not DEFAULT_CONFIG.keys() & loaded.keys():
            raise ValueError("未找到有效的语音助手配置")
        merged = deepcopy(DEFAULT_CONFIG)
        merged.update(loaded)
        _validate_config(merged)

        # 跨电脑导入时按路径层级判断从属关系，保留独立的自定义目录。
        root_str = merged["video_root_dir"].strip()
        root = Path(root_str) if root_str else None
        if not root or not root.is_dir() or root.resolve() == Path.home().resolve():
            merged["video_root_dir"] = str(get_user_desktop())
        new_root = Path(merged["video_root_dir"])
        for ind in merged["industries"]:
            folder = ind.get("path", "").strip()
            if not folder:
                ind["path"] = str(new_root / ind["name"])
            elif root and root != new_root and Path(folder).is_relative_to(root):
                ind["path"] = str(new_root / Path(folder).relative_to(root))
        return merged

    def save(self, **changes) -> None:
        candidate = {**self.data, **changes}
        _validate_config(candidate)
        if self._backup_needed and self.config_path.exists():
            with tempfile.NamedTemporaryFile(dir=self.config_path.parent, prefix="config-original-",
                                             suffix=".json.bak", delete=False) as backup:
                with self.config_path.open("rb") as original:
                    shutil.copyfileobj(original, backup)
            self._backup_needed = False
        _write_config(self.config_path, candidate)
        self.data = candidate

    def export_to_file(self, dest_path: Path) -> None:
        _write_config(Path(dest_path), self.data)

    def import_from_file(self, src_path: Path) -> Dict:
        """通过校验且写入成功后，才让新配置生效。"""
        merged = self._read_config(Path(src_path))
        self.save(**merged)
        return self.data

    def get_wake_words(self) -> List[str]:
        words = self.data.get("wake_words", ["小智助手"])
        return [w.strip() for w in words if w and w.strip()]

    def set_wake_words(self, words: List[str]) -> None:
        cleaned = [w.strip() for w in words if w and w.strip()]
        if not cleaned:
            cleaned = ["小智助手"]
        self.save(wake_words=cleaned)


def load_tokens_set(tokens_path: Path) -> Set[str]:
    """读取 sherpa-onnx tokens.txt 中的所有合法 token"""
    tokens: Set[str] = set()
    if not tokens_path.exists():
        return tokens
    with open(tokens_path, "r", encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split()
            if parts:
                tokens.add(parts[0])
    return tokens


def chinese_word_to_kws_line(word: str, tokens_set: Optional[Set[str]] = None) -> Tuple[str, List[str]]:
    """
    将中文唤醒词转换为 sherpa-onnx WenetSpeech KWS 所需的声母+韵母格式。
    例如: "小智助手" -> "x iǎo zh ì zh ù sh ǒu @小智助手"
    返回: (转换后的行文本, 无法识别的 token 列表)
    """
    clean_word = re.sub(r"[^\u4e00-\u9fff]", "", word.strip())
    if not clean_word:
        raise ValueError("唤醒词必须包含中文汉字")

    initials_list = pinyin(clean_word, style=Style.INITIALS, strict=False)
    finals_list = pinyin(clean_word, style=Style.FINALS_TONE, strict=False)

    result_tokens: List[str] = []
    missing_tokens: List[str] = []

    for init_item, final_item in zip(initials_list, finals_list):
        ini = init_item[0]
        fin = final_item[0]

        # 处理 pypinyin 中 v/ü 与 sherpa-onnx tokens 的常见映射差异
        candidates = []
        if ini:
            candidates.append((ini, fin))
            # 某些模型使用 v 替代 ü，或者 u 替代 ü
            candidates.append((ini, fin.replace("ü", "v")))
            candidates.append((ini, fin.replace("ü", "u")))
        else:
            candidates.append(("", fin))
            candidates.append(("", fin.replace("ü", "v")))

        chosen = None
        if tokens_set:
            for c_ini, c_fin in candidates:
                if (not c_ini or c_ini in tokens_set) and (c_fin in tokens_set):
                    chosen = (c_ini, c_fin)
                    break
            # 兜底：部分零声母在 strict=False 下可能拆出了 y/w，尝试去掉声母或整体查
            if chosen is None and ini in ("y", "w"):
                combined = ini + fin
                if combined in tokens_set:
                    chosen = ("", combined)
                elif fin in tokens_set:
                    chosen = ("", fin)
        else:
            chosen = candidates[0]

        if chosen is not None:
            if chosen[0]:
                result_tokens.append(chosen[0])
            if chosen[1]:
                result_tokens.append(chosen[1])
        else:
            # 仍然保留原值并记录缺失，方便提示用户
            if ini:
                result_tokens.append(ini)
                if tokens_set and ini not in tokens_set:
                    missing_tokens.append(ini)
            if fin:
                result_tokens.append(fin)
                if tokens_set and fin not in tokens_set:
                    missing_tokens.append(fin)

    line = f"{' '.join(result_tokens)} @{clean_word}"
    return line, missing_tokens


def generate_keywords_file(
    wake_words: List[str],
    tokens_path: Path,
    output_path: Path,
) -> Tuple[Path, List[str]]:
    """根据中文唤醒词列表生成 sherpa-onnx 的 keywords.txt"""
    tokens_set = load_tokens_set(tokens_path)
    lines: List[str] = []
    warnings: List[str] = []

    for w in wake_words:
        w = w.strip()
        if not w:
            continue
        line, missing = chinese_word_to_kws_line(w, tokens_set)
        lines.append(line)
        if missing:
            warnings.append(f"唤醒词「{w}」包含词表未覆盖音素: {missing}")

    if not lines:
        line, _ = chinese_word_to_kws_line("小智助手", tokens_set)
        lines.append(line)

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

    return output_path, warnings
