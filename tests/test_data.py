"""Windows 端配置恢复与问答表格导入回归测试。"""

import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from core.config_manager import ConfigManager
from core.qa_excel_importer import export_qa_csv_template, import_qa_from_excel


class DataTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.config = self.root / "config.json"
        self.table = self.root / "问答.csv"

    def test_csv_template_missing_answer(self):
        export_qa_csv_template(self.table, [])
        with self.table.open("a", encoding="utf-8") as f:
            f.write("缺少答案,这是相似问\n缺少答案,这是相似问,\n")
        pairs, skipped = import_qa_from_excel(self.table)
        self.assertEqual((len(pairs), skipped), (2, 2))
        self.assertEqual(pairs[0]["similar_questions"], ["你叫什么", "介绍一下你自己"])

    def test_two_columns_and_chinese_encoding(self):
        self.table.write_text('问题,答案\n你是谁,"小智，您好"\n', encoding="gb18030")
        pairs, skipped = import_qa_from_excel(self.table)
        self.assertEqual(skipped, 0)
        self.assertEqual(pairs, [dict(question="你是谁", answer="小智，您好", similar_questions=[])])

    def test_headerless_and_multiline(self):
        self.table.write_text('谁呀,"谁，谁\n谁呀；你是谁",是我\n', encoding="utf-8")
        pairs, skipped = import_qa_from_excel(self.table)
        self.assertEqual(skipped, 0)
        self.assertEqual(pairs[0]["similar_questions"], ["谁", "你是谁"])

    def test_excel_sparse_shared_and_inline_cells(self):
        book = self.root / "表格.xlsx"
        with ZipFile(book, "w") as z:
            z.writestr("xl/sharedStrings.xml",
                       "<sst><si><t>标准问</t></si><si><t>相似问</t></si><si><t>回复内容</t></si></sst>")
            z.writestr("xl/worksheets/sheet1.xml", """
                <worksheet xmlns="urn:sheet"><sheetData>
                <row><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c></row>
                <row><c r="A2"><v>问题一</v></c><c r="B2"><v>不能当答案</v></c></row>
                <row><c r="A3"><v>问题二</v></c><c r="C3" t="inlineStr"><is><r><t>答</t></r><r><t>案</t></r></is></c>
                <c r="ZZZZZZZZ3"><v>忽略</v></c></row>
                </sheetData></worksheet>""")
        pairs, skipped = import_qa_from_excel(book)
        self.assertEqual((len(pairs), skipped), (1, 1))
        self.assertEqual(pairs[0], dict(question="问题二", similar_questions=[], answer="答案"))

    def test_xls_error(self):
        with self.assertRaisesRegex(ValueError, "另存为"):
            import_qa_from_excel(self.root / "旧版.xls")

    def test_failed_import_keeps_original(self):
        manager = ConfigManager(self.config)
        before = self.config.read_bytes()
        src = self.root / "source.json"
        src.write_text('{"wake_words":["小朋友"]}', encoding="utf-8")
        with patch("core.config_manager.os.replace", side_effect=OSError("写入失败")):
            with self.assertRaises(OSError):
                manager.import_from_file(src)
        self.assertEqual(manager.get_wake_words(), ["小智助手"])
        self.assertEqual(before, self.config.read_bytes())
        self.assertFalse(list(self.root.glob("*.tmp")))

    def test_malformed_import_does_not_overwrite(self):
        manager = ConfigManager(self.config)
        before = self.config.read_bytes()
        src = self.root / "source.json"
        for bad in ({}, [], {"wake_words": [1]}, {"qa_pairs": [None]}, {"tts_speed": "快"},
                    {"industries": [{"name": "医药", "aliases": None}]}, {"follow_up_sec": -1}):
            with self.subTest(bad=bad):
                src.write_text(json.dumps(bad), encoding="utf-8")
                with self.assertRaises(ValueError):
                    manager.import_from_file(src)
                self.assertEqual(self.config.read_bytes(), before)

    def test_corrupt_on_startup(self):
        self.config.write_bytes(b"{broken")
        manager = ConfigManager(self.config)
        self.assertTrue(manager.load_warning)
        self.assertEqual(self.config.read_bytes(), b"{broken")
        manager.save(loop_video=True)
        self.assertEqual(next(self.root.glob("*.bak")).read_bytes(), b"{broken")
        self.assertTrue(ConfigManager(self.config).data["loop_video"])

    def test_defaults_and_config_migration(self):
        folder = self.root / "旧路径"
        src = self.root / "backup.json"
        src.write_text(json.dumps(dict(video_root_dir=str(folder), industries=[
            dict(name="医药", path=str(folder / "医疗")),
            dict(name="金融", path=str(self.root / "旧路径2")),
        ])), encoding="utf-8-sig")
        manager = ConfigManager(self.config)
        with patch("core.config_manager.get_user_desktop", return_value=self.root):
            data = manager.import_from_file(src)
        self.assertFalse(data["loop_video"])
        self.assertEqual(data["industries"][0]["path"], str(self.root / "医疗"))
        self.assertEqual(data["industries"][1]["path"], str(self.root / "旧路径2"))
        self.assertFalse(self.config.read_bytes().startswith(b"\xef\xbb\xbf"))
