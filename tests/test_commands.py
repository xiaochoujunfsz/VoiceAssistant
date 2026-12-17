"""Windows 端指令、播放与视频索引回归测试。"""

from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

from core.command_parser import ParsedCommand, QuestionIndex, parse_command
from core.config_manager import default_config
from core.player import Player
from core.system_controller import SystemController


class CommandTests(unittest.TestCase):
    def setUp(self):
        self.cfg = default_config("测试目录")

    def test_play_folder_and_selection(self):
        cmd = parse_command("小智助手，请帮我播放医药行业第2个视频", self.cfg)
        self.assertEqual((cmd.action, cmd.industry_name, cmd.video_index), ("play_video", "医药", 2))
        self.assertEqual(parse_command("播放第二个金融视频", self.cfg).video_index, 2)
        self.assertEqual(parse_command("随机播放视频", self.cfg).sort_mode, "random")
        self.assertEqual(parse_command("播放最新的医疗视频", self.cfg).sort_mode, "latest")
        self.assertEqual(parse_command("请打开医药文件夹", self.cfg).action, "open_folder")
        self.assertEqual(parse_command("打开视频目录", self.cfg).target_dir, "测试目录")

    def test_controls(self):
        for text, action in {
            "把视频暂停一下": "pause", "继续": "resume", "播放下一个视频": "next_video",
            "上一部": "prev_video", "小智助手，取消静音。": "unmute", "关掉视频": "close_video",
            "请快进10秒": "forward", "音量大一点": "volume_up", "退出全屏": "exit_fullscreen",
        }.items():
            with self.subTest(text=text):
                self.assertEqual(parse_command(text, self.cfg).action, action)

    def test_not_commands(self):
        for text in ("我们正在前进", "不要小智助手播放医药视频", "我想了解金融视频的内容",
                     "请不要暂停", "如何打开医药文件夹", "视频暂停了吗", "别播放下一个视频"):
            with self.subTest(text=text):
                self.assertEqual(parse_command(text, self.cfg).action, "unknown")

    def test_video_titles_and_aliases(self):
        self.assertEqual(parse_command("播放暂停键的故事", self.cfg).keyword, "暂停键故事")
        cmd = parse_command("播放不能错过的AI视频", self.cfg)
        self.assertEqual((cmd.keyword, cmd.industry_name), ("不能错过AI", ""))
        self.assertEqual(parse_command("播放AI视频", self.cfg).industry_name, "科技")

    def test_exact_qa_wins_over_controls(self):
        index = QuestionIndex([dict(question="暂停", similar_questions=["暂停一下"], answer="好的")])
        self.assertEqual(parse_command("暂停一下", self.cfg, index).extra["answer"], "好的")


class PlayerTests(unittest.TestCase):
    def test_previous_session_cannot_close_new_player(self):
        notify = Mock()
        player = Player(notify)
        previous = player._session
        player.close()
        player._external = Mock()
        player._watch(previous)
        player._external.poll.assert_not_called()
        notify.assert_not_called()

    def test_external_failure_and_shutdown(self):
        notify = Mock()
        player = Player(notify)
        player._external = Mock()
        player._external.poll.return_value = 1
        player._watch(player._session)
        notify.assert_called_once_with(True)
        self.assertFalse(player.control("forward")[0])
        player.shutdown()
        with self.assertRaises(RuntimeError):
            player.open(Path("test.mp4"), {})

    def test_seek_during_switch(self):
        player = Player(Mock())
        player._handle = 1
        def switch(timeout):
            player._loaded = threading.Event()
            return True
        with patch.object(player._loaded, "wait", side_effect=switch), patch.object(player, "_command") as send:
            self.assertFalse(player.control("forward")[0])
            send.assert_not_called()

    def test_muting_and_ducking(self):
        player = Player(Mock())
        player._handle = 1
        with patch.object(player, "_command") as send:
            player.control("mute")
            player.duck(0.25)
            player.control("volume_up")
            send.assert_any_call("set", "mute", "no")
            send.assert_called_with("set", "volume", 25.0)


class IndexTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.cfg = default_config(str(self.root))
        self.cfg["tts_enabled"] = False
        self.ctrl = SystemController(lambda: self.cfg)
        self.addCleanup(self.ctrl.shutdown)

    def test_scanning_and_sorting(self):
        folder = self.root / "医药"
        folder.mkdir()
        for name in ("zz.MP4", "aa.mkv", "bb.txt"):
            (folder / name).touch()
        ignored = folder / "node_modules"
        ignored.mkdir()
        (ignored / "sample.mp4").touch()
        self.assertEqual(self.ctrl._scan_videos(self.root), [folder / "aa.mkv", folder / "zz.MP4"])
        matches = self.ctrl._search_videos_by_keywords(self.cfg, ["医药"])
        self.assertEqual(len(matches), 2)
        self.assertEqual(self.ctrl._scan_videos(self.root, lambda: True), [])

    def test_cancelled_scan_does_not_publish_partial_files(self):
        (self.root / "1.mp4").touch()
        cancelled = Mock(side_effect=[False, False, True])
        self.assertEqual(self.ctrl._scan_videos(self.root, cancelled), [])
        self.assertNotIn(self.root, self.ctrl._videos)
        self.assertEqual(len(self.ctrl._scan_videos(self.root)), 1)

    def test_switch_commits_only_after_open(self):
        for name in ("a.mp4", "b.mp4"):
            (self.root / name).touch()
        with patch.object(self.ctrl.player, "open") as op:
            self.assertTrue(self.ctrl.execute(parse_command("播放视频", self.cfg))[0])
            op.side_effect = OSError
            with self.assertRaises(OSError):
                self.ctrl.execute(ParsedCommand("next_video"))
            self.assertEqual(self.ctrl.current_index, 0)
            self.ctrl.execute(ParsedCommand("close_video"))
            self.assertFalse(self.ctrl.current_playlist)
