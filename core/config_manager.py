"""配置管理与中文唤醒词拼音转换工具"""

import json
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
    """获取当前 Windows 用户的桌面路径"""
    desktop = Path.home() / "Desktop"
    return desktop if desktop.exists() else Path.home()


DEFAULT_CONFIG: Dict = {
    "wake_words": ["小智助手"],
    "kws_threshold": 0.25,
    "kws_score": 1.5,
    "listen_timeout_sec": 6.0,
    "max_command_sec": 10.0,
    "silence_duration_sec": 0.9,
    "tts_enabled": False,
    "beep_enabled": True,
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


class ConfigManager:
    """负责加载、保存配置以及生成 KWS 唤醒词文件"""

    def __init__(self, config_path: Path = CONFIG_PATH):
        self.config_path = config_path
        self.data: Dict = self.load()

    def load(self) -> Dict:
        desktop = get_user_desktop()
        need_save = False

        if not self.config_path.exists():
            self.data = json.loads(json.dumps(DEFAULT_CONFIG, ensure_ascii=False))
            self.data["video_root_dir"] = str(desktop)
            self.data["industries"] = [
                {"name": "医药", "aliases": ["医疗", "制药", "药品", "医院", "健康"], "path": str(desktop / "医药")},
                {"name": "金融", "aliases": ["银行", "证券", "保险", "理财"], "path": str(desktop / "金融")},
                {"name": "科技", "aliases": ["人工智能", "AI", "互联网", "软件"], "path": str(desktop / "科技")},
            ]
            self.save()
            return self.data

        with open(self.config_path, "r", encoding="utf-8") as f:
            loaded = json.load(f)
        # 补全缺失字段
        merged = json.loads(json.dumps(DEFAULT_CONFIG, ensure_ascii=False))
        merged.update(loaded)

        # 跨电脑兼容：若视频总目录为空或不存在，自动切换为当前用户的桌面
        root_str = str(merged.get("video_root_dir", "")).strip()
        if not root_str or not Path(root_str).exists():
            merged["video_root_dir"] = str(desktop)
            need_save = True

        # 若行业路径为空，自动补全为“当前视频总目录/行业名”
        cur_root = Path(merged["video_root_dir"])
        for ind in merged.get("industries", []):
            name = str(ind.get("name", "")).strip()
            p_str = str(ind.get("path", "")).strip()
            if name and not p_str:
                ind["path"] = str(cur_root / name)
                need_save = True

        self.data = merged
        if need_save:
            self.save()
        return self.data

    def save(self) -> None:
        with open(self.config_path, "w", encoding="utf-8") as f:
            json.dump(self.data, f, ensure_ascii=False, indent=2)

    def get_wake_words(self) -> List[str]:
        words = self.data.get("wake_words", ["小智助手"])
        return [w.strip() for w in words if w and w.strip()]

    def set_wake_words(self, words: List[str]) -> None:
        cleaned = [w.strip() for w in words if w and w.strip()]
        if not cleaned:
            cleaned = ["小智助手"]
        self.data["wake_words"] = cleaned
        self.save()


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
