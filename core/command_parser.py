"""离线语音指令解析模块：将识别出的中文文本解析为结构化操作指令"""

import difflib
import re
from functools import lru_cache
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional


CN_NUM_MAP = {
    "零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
    "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
}


@dataclass
class ParsedCommand:
    """解析后的结构化指令"""
    action: str
    industry_name: str = ""
    target_dir: str = ""
    video_index: Optional[int] = None  # 1-based 序号
    sort_mode: str = "default"  # default, latest, random
    keyword: str = ""  # 额外文件名关键字
    raw_text: str = ""
    extra: Dict = field(default_factory=dict)


def _extract_index(text: str) -> Optional[int]:
    """提取文本中的“第X个/第X部/第X条”序号"""
    m = re.search(r"第\s*(\d+)\s*[个部条段首集]?", text)
    if m:
        return max(1, int(m.group(1)))

    m_cn = re.search(r"第\s*([一二两三四五六七八九十]+)\s*[个部条段首集]?", text)
    if m_cn:
        s = m_cn.group(1)
        if s == "十":
            return 10
        if s.startswith("十") and len(s) == 2 and s[1] in CN_NUM_MAP:
            return 10 + CN_NUM_MAP[s[1]]
        if s.endswith("十") and len(s) == 2 and s[0] in CN_NUM_MAP:
            return CN_NUM_MAP[s[0]] * 10
        if len(s) == 3 and s[1] == "十" and s[0] in CN_NUM_MAP and s[2] in CN_NUM_MAP:
            return CN_NUM_MAP[s[0]] * 10 + CN_NUM_MAP[s[2]]
        if s in CN_NUM_MAP:
            return max(1, CN_NUM_MAP[s])
    return None


@lru_cache(maxsize=16)
def _subfolders(root, modified):
    return tuple(child for child in root.iterdir() if child.is_dir())


def _collect_industry_entries(config: Dict) -> List[Dict]:
    """汇总配置文件中的行业映射 + 视频总目录下的子文件夹"""
    entries: List[Dict] = []
    seen_names = set()

    for item in config.get("industries", []):
        name = str(item.get("name", "")).strip()
        path = str(item.get("path", "")).strip()
        aliases = [str(a).strip() for a in item.get("aliases", []) if str(a).strip()]
        if name and path:
            entries.append({"name": name, "aliases": aliases, "path": path})
            seen_names.add(name.lower())

    # 自动扫描视频总目录下的子文件夹作为补充行业
    root_dir_str = str(config.get("video_root_dir", "")).strip()
    if root_dir_str:
        root_dir = Path(root_dir_str)
        try:
            for child in _subfolders(root_dir, root_dir.stat().st_mtime_ns):
                if child.name.lower() not in seen_names:
                    entries.append({"name": child.name, "aliases": [], "path": str(child)})
                    seen_names.add(child.name.lower())
        except OSError:
            pass

    return entries


def _match_industry(text: str, config: Dict) -> Optional[Dict]:
    """只有行业名和通用视频描述组成的短句才选行业，避免片名中的 AI 等别名抢先命中。"""
    subject = re.sub(r"第[\d一二两三四五六七八九十]+[个部条段首集]?", "", text)
    subject = re.sub(r"^(?:桌面上?的?|最新的?|最近的?|随机的?|随便|一个|一部|关于)+", "", subject)
    subject = subject.casefold()
    candidates = []
    for entry in _collect_industry_entries(config):
        for keyword in [entry["name"], *entry["aliases"]]:
            if subject.startswith(keyword.casefold()) and re.fullmatch(
                r"(?:的|行业|领域|文件夹|目录|路径|视频|电影|影片|宣传片|短片|片子|录像|演示|最新|最近|随机)*",
                subject[len(keyword):],
            ):
                candidates.append((len(keyword), entry))
    return max(candidates, key=lambda item: item[0])[1] if candidates else None


def _extract_search_keyword(text: str) -> str:
    """从播放指令中提取用于匹配视频文件名的核心关键词"""
    s = text
    # 去掉序号词（如“第2个”“第三个”）
    s = re.sub(r"第\s*[\d一二两三四五六七八九十]+\s*[个部条段首集]?", "", s)
    # 去掉常见的礼貌词、动词、位置词和后缀
    stop_phrases = [
        "请你帮我", "请帮我", "帮我", "给我", "麻烦", "我想看", "我要看", "想看", "要看",
        "继续播放", "随机播放", "播放一下", "放一下", "播一下", "看一下", "打开一下",
        "播放", "打开", "放个", "播个", "看个", "来个",
        "桌面上的", "桌面的", "桌面上", "桌面", "目录下的", "文件夹里的", "里的", "中的",
        "关于", "有关", "最新的", "最新", "最近的", "最近", "随机的", "随机", "随便",
        "行业的", "行业", "领域的", "领域", "类的", "类型的",
        "视频文件", "视频", "片子", "短片", "录像", "一下", "一个", "那个", "这个", "的",
    ]
    for phrase in stop_phrases:
        s = s.replace(phrase, "")
    return s.strip()


def _normalize_qa_text(s: str) -> str:
    """去除标点和空白，统一小写用于问答匹配"""
    return re.sub(r"[，。！？、,.!?\s；;：:\"'“”‘’（）()]+", "", s.strip()).lower()


class QuestionIndex:
    def __init__(self, pairs):
        self.exact = {}
        self.postings = {}
        for pair in pairs:
            main = str(pair.get("question", "")).strip()
            answer = str(pair.get("answer", "")).strip()
            if not main or not answer:
                continue
            for question in [main, *pair.get("similar_questions", [])]:
                key = _normalize_qa_text(str(question))
                if not key or key in self.exact:
                    continue
                self.exact[key] = dict(question=main, matched=question, answer=answer)
                for ch in set(key):
                    self.postings.setdefault(ch, []).append(key)

    def match(self, text):
        value = _normalize_qa_text(text)
        if value in self.exact:
            return self.exact[value]
        if len(value) < 2:
            return None
        chars = set(value)
        candidates = dict.fromkeys(q for ch in dict.fromkeys(value) for q in self.postings.get(ch, ()))
        best, score = None, (0,)
        for q in candidates:
            short = min(len(value), len(q))
            long = max(len(value), len(q))
            if short < 2 or short / long < 0.25:
                continue
            if (q in value or value in q) and short / long >= 0.45:
                current = (2, len(q), short / long)
            else:
                if score[0] == 2:
                    continue
                other = set(q)
                overlap = len(chars & other) / len(chars | other)
                if 0.65 * (2 * short / (short + long)) + 0.35 * overlap < 0.62:
                    continue
                similarity = 0.65 * difflib.SequenceMatcher(None, value, q).ratio() + 0.35 * overlap
                if similarity < 0.62:
                    continue
                current = (1, similarity)
            if current > score:
                best, score = q, current
        return self.exact.get(best)


_CONTROLS = {
    "exit_fullscreen": ("退出全屏", "取消全屏", "缩小屏幕", "小屏"),
    "fullscreen": ("全屏", "全屏播放", "放大屏幕", "最大化"),
    "close_video": (
        "关闭视频", "关闭播放", "停止播放", "关掉视频", "退出播放", "退出视频", "结束播放", "关闭播放器",
        "返回主界面", "回到主界面", "返回首页", "回到首页", "返回主页", "回到主页", "退回主界面",
        "把视频关掉", "把视频关闭", "把视频停掉",
    ),
    "next_video": ("下一个", "下一部", "下一条", "下一集", "换一个", "切下一个", "切到下一个"),
    "prev_video": ("上一个", "上一部", "上一条", "上一集", "切上一个", "切到上一个"),
    "pause": ("暂停", "暂停播放", "停一下"),
    "resume": ("继续", "继续播放", "恢复播放", "继续放"),
    "volume_up": ("声音大", "音量大", "调高音量", "调大声音", "调大音量", "大声", "把声音调大", "把音量调高"),
    "volume_down": ("声音小", "音量小", "调低音量", "调小声音", "调小音量", "小声", "把声音调小", "把音量调低"),
    "mute": ("静音", "闭麦"),
    "unmute": ("取消静音", "恢复声音"),
    "forward": ("快进", "往后跳", "前进"),
    "backward": ("快退", "后退", "倒退", "往前跳"),
}


def _control_phrases():
    phrases = {}
    for action, variants in _CONTROLS.items():
        prefixes = ["", "视频", "把视频"]
        suffixes = ["", "一下"]
        if action in ("next_video", "prev_video"):
            prefixes.extend(("播放", "放", "切换到"))
        elif action in ("volume_up", "volume_down"):
            suffixes.extend(("一点", "点", "一些"))
        elif action in ("forward", "backward"):
            suffixes.extend(("一点", "十秒", "10秒"))
        for phrase in variants:
            for suffix in suffixes:
                for prefix in prefixes:
                    phrases[prefix + phrase + suffix] = action
                phrases[phrase + "视频" + suffix] = action
                phrases[phrase + suffix + "视频"] = action
            if action in ("next_video", "prev_video"):
                for prefix in prefixes:
                    phrases[prefix + phrase + "视频"] = action
    return phrases


_CONTROL_PHRASES = _control_phrases()
_PLAY = re.compile(r"^(?:(?:随机|随便)(?:给我)?)?(?:我想看|我要看|想看|播放一下|播放|放一下|放个|播一下|播个|打开|看一下|看看|看|来一个|来个)")
_FOLDER = re.compile(r"^(?:打开|进入|查看|浏览)(.*?)(?:文件夹|目录|路径)$")


def parse_command(raw_text: str, config: Dict, index: Optional[QuestionIndex] = None) -> ParsedCommand:
    """精确问答优先，只有完整控制短句或明确播放请求才操作播放器。"""
    text = re.sub(r"[，。！？、,.!?\s：:；;]+", "", raw_text)
    words = sorted((str(w).strip() for w in config.get("wake_words", [])), key=len, reverse=True)
    for word in words:
        if word and text.startswith(word):
            text = text[len(word):]
            break
    if not text:
        return ParsedCommand(action="unknown", raw_text=raw_text)

    index = index or QuestionIndex(config.get("qa_pairs", []))
    exact = index.exact.get(_normalize_qa_text(text))
    if exact:
        return ParsedCommand(action="qa_reply", raw_text=raw_text, extra=exact)

    def question():
        hit = index.match(text)
        return ParsedCommand(action="qa_reply" if hit else "unknown", raw_text=raw_text, extra=hit or {})

    wording = re.sub(r"^(?:请你|请|帮我|给我|麻烦你|麻烦|你可以|可以|能帮我|现在|马上)+", "", text)
    wording = re.sub(r"(?:吧|啦|啊|谢谢)+$", "", wording)
    if re.search(r"^(?:不要|不想|别|不用|不必|不能|不需要|不准|不可以|禁止|怎么|如何|为什么|是不是|能否|能不能|可不可以)|(?:吗|呢|么|没|没有)$", wording):
        return question()

    action = _CONTROL_PHRASES.get(wording)
    if action:
        return ParsedCommand(action=action, raw_text=raw_text)

    folder = _FOLDER.fullmatch(wording)
    play = _PLAY.match(wording)
    root = str(config.get("video_root_dir", "")).strip()
    if folder:
        industry = _match_industry(folder[1], config)
        if industry or (root and folder[1] in ("", "视频", "视频总")):
            return ParsedCommand(action="open_folder", raw_text=raw_text,
                                 industry_name=industry["name"] if industry else "视频总目录",
                                 target_dir=industry["path"] if industry else root)
        return question()

    if not play and not wording.endswith(("视频", "片子", "短片", "影片", "宣传片")):
        return question()
    subject = wording[play.end():] if play else wording
    industry = _match_industry(subject, config)
    if wording.startswith("打开") and not any(k in wording for k in ("播放", "视频", "片子", "短片", "影片", "宣传片", "录像")):
        if industry:
            return ParsedCommand(action="open_folder", raw_text=raw_text,
                                 industry_name=industry["name"], target_dir=industry["path"])
        return question()
    if not industry and (not play or (play[0] in ("看", "看看", "看一下") and "视频" not in subject)):
        return question()
    mode = "default"
    if "最新" in wording or "最近" in wording:
        mode = "latest"
    elif "随机" in wording or "随便" in wording:
        mode = "random"
    return ParsedCommand(
        action="play_video",
        industry_name=industry["name"] if industry else "",
        target_dir=industry["path"] if industry else root,
        keyword="" if industry else _extract_search_keyword(subject),
        video_index=_extract_index(wording),
        sort_mode=mode,
        raw_text=raw_text,
    )
