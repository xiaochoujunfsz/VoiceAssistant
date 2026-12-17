"""纯原生 Excel (.xlsx) / CSV 问答对批量导入与模板生成模块（零第三方依赖）"""

import csv
import re
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Dict, Iterable, Iterator, List, Tuple


def _xml_items(source, tag):
    # 逐行移除已处理的节点，避免大表在内存中保留整棵 XML 树。
    stack = []
    for event, node in ET.iterparse(source, events=("start", "end")):
        if event == "start":
            stack.append(node)
            continue
        stack.pop()
        if node.tag.rsplit("}", 1)[-1] == tag:
            yield node
            if stack:
                stack[-1].remove(node)
            node.clear()


def _text_parts(node):
    return "".join(t.text or "" for t in node.iter() if t.tag.rsplit("}", 1)[-1] == "t")


def _parse_xlsx_rows(file_path: Path) -> Iterator[List[str]]:
    with zipfile.ZipFile(file_path) as zf:
        names = {n.lower(): n for n in zf.namelist()}
        shared = []
        if "xl/sharedstrings.xml" in names:
            with zf.open(names["xl/sharedstrings.xml"]) as source:
                shared = [_text_parts(si) for si in _xml_items(source, "si")]

        sheet = names.get("xl/worksheets/sheet1.xml") or next(
            (v for k, v in names.items() if k.startswith("xl/worksheets/sheet") and k.endswith(".xml")), None
        )
        if not sheet:
            raise ValueError("未在 Excel 中找到工作表，请使用标准 .xlsx 格式")

        with zf.open(sheet) as source:
            for row in _xml_items(source, "row"):
                values = []
                for cell in row:
                    if cell.tag.rsplit("}", 1)[-1] != "c":
                        continue
                    # 只读前三列，也兼容未填写单元格坐标的文件。
                    ref = cell.get("r", "")
                    if ref and not re.fullmatch(r"[A-Ca-c]\d*", ref):
                        continue
                    col = ord(ref[0].upper()) - ord("A") if ref else len(values)
                    if col >= 3:
                        continue
                    kind = cell.get("t")
                    if kind == "inlineStr":
                        value = _text_parts(cell)
                    else:
                        value = next((v.text or "" for v in cell if v.tag.rsplit("}", 1)[-1] == "v"), "")
                        if kind == "s":
                            idx = int(value) if value else -1
                            value = shared[idx] if 0 <= idx < len(shared) else ""
                        elif kind == "e":
                            value = ""
                    values.extend([""] * (col + 1 - len(values)))
                    values[col] = value
                yield values


def _parse_rows(rows: Iterable[List[str]]) -> Tuple[List[Dict], int]:
    pairs: List[Dict] = []
    skipped = 0
    answer_col = None
    answer_headers = {"回复", "回答", "答案", "回复内容", "回答内容", "answer"}

    for raw_row in rows:
        if not any(c.strip() for c in raw_row[:3]):
            continue
        q, second, third = [s.strip() for s in raw_row[:3]] + [""] * (3 - len(raw_row))
        if answer_col is None:
            first = q.lower() in ("标准问", "标准问题", "问题", "question", "主问题", "问")
            similar = second.startswith(("相似问", "同义问", "近似问"))
            if similar or third.lower() in answer_headers:
                answer_col = 2
                continue
            if second.lower() in answer_headers:
                answer_col = 1
                continue
            answer_col = 2 if len(raw_row) >= 3 else 1
            if first:
                continue

        # 列含义由整张表决定，三列表的相似问永远不能作为回复。
        sim_raw, ans = (second, third) if answer_col == 2 else ("", second)
        if not q or not ans:
            skipped += 1
            continue
        similars = []
        seen = {q}
        for value in re.split(r"[,，；;/、\r\n]+", sim_raw):
            value = value.strip()
            if value and value not in seen:
                seen.add(value)
                similars.append(value)
        pairs.append({"question": q, "similar_questions": similars, "answer": ans})
    return pairs, skipped


def import_qa_from_excel(file_path: Path) -> Tuple[List[Dict], int]:
    """按表头导入两列或三列问答，返回有效问答和缺少问题或回复的行数。"""
    if file_path.suffix.lower() == ".xlsx" or zipfile.is_zipfile(file_path):
        return _parse_rows(_parse_xlsx_rows(file_path))
    if file_path.suffix.lower() == ".xls":
        raise ValueError("不支持旧版 .xls 文件，请用 Excel 另存为 .xlsx 或 .csv 后导入")
    for encoding in ("utf-8-sig", "gb18030"):
        try:
            with file_path.open("r", encoding=encoding, newline="") as source:
                return _parse_rows(csv.reader(source))
        except UnicodeDecodeError:
            continue
    raise ValueError("CSV 文件编码无法识别，请另存为 UTF-8 CSV 后导入")


def export_qa_csv_template(file_path: Path, existing_pairs: List[Dict]) -> None:
    """导出可直接用 Excel 打开编辑的 UTF-8 BOM CSV 问答对模板"""
    with open(file_path, "w", encoding="utf-8-sig", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["标准问", "相似问（多个用逗号隔开）", "回复内容"])
        if existing_pairs:
            for item in existing_pairs:
                writer.writerow([
                    item.get("question", ""),
                    "，".join(item.get("similar_questions", [])),
                    item.get("answer", ""),
                ])
        else:
            writer.writerow(["你是谁", "你叫什么，介绍一下你自己", "我是离线智能语音助手，可以帮您播放视频和解答问题。"])
            writer.writerow(["公司是做什么的", "你们公司主营业务，介绍公司", "我们专注于智能展厅与数字化解决方案。"])
