"""离线语音指令解析模块：将识别出的中文文本解析为结构化操作指令"""

import difflib
import re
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
    action: str  # play_video, open_folder, play_pause, fullscreen, exit_fullscreen, volume_up, volume_down, mute, forward, backward, next_video, prev_video, close_video, unknown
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
        if root_dir.exists() and root_dir.is_dir():
            for child in root_dir.iterdir():
                if child.is_dir() and child.name.lower() not in seen_names:
                    entries.append({"name": child.name, "aliases": [], "path": str(child)})
                    seen_names.add(child.name.lower())

    return entries


def _match_industry(text: str, config: Dict) -> Optional[Dict]:
    """从语音文本中匹配行业/目录（优先按最长关键词匹配）"""
    entries = _collect_industry_entries(config)
    text_lower = text.lower()
    candidates = []

    for entry in entries:
        keywords = [entry["name"]] + entry["aliases"]
        for kw in keywords:
            if kw and kw.lower() in text_lower:
                candidates.append((len(kw), entry))

    if not candidates:
        return None
    # 优先匹配名称更长的行业关键词
    candidates.sort(key=lambda x: x[0], reverse=True)
    return candidates[0][1]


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


def _match_qa_pair(text: str, config: Dict) -> Optional[Dict]:
    """
    在配置的问答对（含相似问）中匹配最合适的回复：
    1. 精确相等或包含匹配（优先匹配更长的问句）
    2. 模糊相似度匹配（SequenceMatcher + 字符重合率综合 >= 0.62）
    """
    qa_pairs = config.get("qa_pairs", [])
    if not qa_pairs or not text:
        return None

    norm_input = _normalize_qa_text(text)
    if not norm_input:
        return None

    best_exact: Optional[tuple] = None
    best_fuzzy: Optional[tuple] = None

    for item in qa_pairs:
        q_main = str(item.get("question", "")).strip()
        answer = str(item.get("answer", "")).strip()
        if not q_main or not answer:
            continue
        similar_list = [str(s).strip() for s in item.get("similar_questions", []) if str(s).strip()]
        all_questions = [q_main] + similar_list

        for q in all_questions:
            norm_q = _normalize_qa_text(q)
            if not norm_q:
                continue

            # 1. 完全相等或高度包含
            if norm_input == norm_q:
                return {"question": q_main, "matched": q, "answer": answer}
            if len(norm_q) >= 2 and (norm_q in norm_input or norm_input in norm_q):
                # 防止单字/超短词误命中
                overlap_ratio = min(len(norm_q), len(norm_input)) / max(len(norm_q), len(norm_input))
                if overlap_ratio >= 0.45:
                    score = (len(norm_q), overlap_ratio)
                    if best_exact is None or score > best_exact[0]:
                        best_exact = (score, {"question": q_main, "matched": q, "answer": answer})

            # 2. 模糊相似度（支持口语差异或个别识别错字）
            seq_ratio = difflib.SequenceMatcher(None, norm_input, norm_q).ratio()
            set_in = set(norm_input)
            set_q = set(norm_q)
            char_ratio = len(set_in & set_q) / max(1, len(set_in | set_q))
            combined = 0.65 * seq_ratio + 0.35 * char_ratio
            if combined >= 0.62:
                if best_fuzzy is None or combined > best_fuzzy[0]:
                    best_fuzzy = (combined, {"question": q_main, "matched": q, "answer": answer})

    if best_exact is not None:
        return best_exact[1]
    if best_fuzzy is not None:
        return best_fuzzy[1]
    return None


def parse_command(raw_text: str, config: Dict) -> ParsedCommand:
    """将识别到的文本解析为可执行指令（若包含唤醒词则直接取唤醒词后面的内容）"""
    cleaned_raw = raw_text.strip()
    for ww in config.get("wake_words", []):
        ww_clean = str(ww).strip()
        if ww_clean and ww_clean in cleaned_raw:
            idx = cleaned_raw.find(ww_clean)
            cleaned_raw = cleaned_raw[idx + len(ww_clean):].lstrip("，。！？、,.!?：: ")
    text = re.sub(r"[，。！？、,.!?\s]+", "", cleaned_raw)
    if not text:
        return ParsedCommand(action="unknown", raw_text=raw_text)

    # 1. 优先判断播放器控制类短指令
    if any(k in text for k in ["退出全屏", "取消全屏", "缩小屏幕"]):
        return ParsedCommand(action="exit_fullscreen", raw_text=raw_text)
    if any(k in text for k in ["全屏", "最大化"]):
        return ParsedCommand(action="fullscreen", raw_text=raw_text)
    if any(k in text for k in [
        "关闭视频", "关闭播放", "停止播放", "关掉视频", "退出播放", "退出视频", "结束播放",
        "返回主界面", "回到主界面", "返回首页", "回到首页", "返回主页", "回到主页", "退回主界面"
    ]):
        return ParsedCommand(action="close_video", raw_text=raw_text)
    if any(k in text for k in ["下一个", "下一部", "下一条", "换一个", "切下一个"]):
        return ParsedCommand(action="next_video", raw_text=raw_text)
    if any(k in text for k in ["上一个", "上一部", "上一条", "切上一个"]):
        return ParsedCommand(action="prev_video", raw_text=raw_text)
    if any(k in text for k in ["暂停", "停一下"]):
        return ParsedCommand(action="play_pause", raw_text=raw_text)
    if any(k in text for k in ["继续播放", "恢复播放", "继续放"]):
        return ParsedCommand(action="play_pause", raw_text=raw_text)
    if any(k in text for k in ["声音大", "音量大", "调高音量", "调大声音", "大声点", "大声一点"]):
        return ParsedCommand(action="volume_up", raw_text=raw_text)
    if any(k in text for k in ["声音小", "音量小", "调低音量", "调小声音", "小声点", "小声一点"]):
        return ParsedCommand(action="volume_down", raw_text=raw_text)
    if any(k in text for k in ["静音", "取消静音", "闭麦"]):
        return ParsedCommand(action="mute", raw_text=raw_text)
    if any(k in text for k in ["快进", "往后跳", "前进"]):
        return ParsedCommand(action="forward", raw_text=raw_text)
    if any(k in text for k in ["快退", "后退", "倒退", "往前跳"]):
        return ParsedCommand(action="backward", raw_text=raw_text)

    # 2. 判断“打开文件夹/目录”指令
    matched_industry = _match_industry(text, config)
    is_open_folder = any(k in text for k in ["文件夹", "目录", "路径"]) and any(
        k in text for k in ["打开", "进入", "查看", "浏览"]
    )
    if is_open_folder:
        if matched_industry:
            return ParsedCommand(
                action="open_folder",
                industry_name=matched_industry["name"],
                target_dir=matched_industry["path"],
                raw_text=raw_text,
            )
        # 没指明具体行业，但说了“打开视频文件夹/打开目录” -> 打开总目录
        root_dir = str(config.get("video_root_dir", "")).strip()
        if root_dir:
            return ParsedCommand(
                action="open_folder",
                industry_name="视频总目录",
                target_dir=root_dir,
                raw_text=raw_text,
            )

    # 3. 判断“播放某行业视频”指令
    is_play_intent = any(k in text for k in ["播放", "放一下", "放个", "看", "播一下", "视频", "片子"])
    if matched_industry and (is_play_intent or "打开" in text):
        # 如果明确说“打开XX”且没有“视频/播放”，视作打开文件夹；否则播放视频
        if "打开" in text and not any(k in text for k in ["播放", "视频", "放"]):
            return ParsedCommand(
                action="open_folder",
                industry_name=matched_industry["name"],
                target_dir=matched_industry["path"],
                raw_text=raw_text,
            )

        sort_mode = "default"
        if any(k in text for k in ["最新", "最近"]):
            sort_mode = "latest"
        elif any(k in text for k in ["随机", "随便"]):
            sort_mode = "random"

        idx = _extract_index(text)
        return ParsedCommand(
            action="play_video",
            industry_name=matched_industry["name"],
            target_dir=matched_industry["path"],
            video_index=idx,
            sort_mode=sort_mode,
            raw_text=raw_text,
        )

    # 4. 未命中预设行业，但有明确播放意图 -> 提取关键词按文件名搜索桌面/视频总目录
    is_generic_play = any(k in text for k in ["播放", "放一下", "放个", "播一下", "播个", "我想看", "我要看"]) or (
        "打开" in text and any(k in text for k in ["视频", "片子", "短片", "录像"])
    )
    if is_generic_play:
        sort_mode = "default"
        if any(k in text for k in ["最新", "最近"]):
            sort_mode = "latest"
        elif any(k in text for k in ["随机", "随便"]):
            sort_mode = "random"
        idx = _extract_index(text)
        kw = _extract_search_keyword(text)
        return ParsedCommand(
            action="play_video",
            industry_name="",
            target_dir=str(config.get("video_root_dir", "")).strip(),
            video_index=idx,
            sort_mode=sort_mode,
            keyword=kw,
            raw_text=raw_text,
        )

    # 5. 未命中播放/控制类指令 -> 尝试匹配自定义问答对（支持相似问）
    qa_hit = _match_qa_pair(text, config)
    if qa_hit is not None:
        return ParsedCommand(
            action="qa_reply",
            raw_text=raw_text,
            extra=qa_hit,
        )

    return ParsedCommand(action="unknown", raw_text=raw_text)
