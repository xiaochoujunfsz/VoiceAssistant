"""音频测试通过生成的波形和模拟设备运行，不使用实际声卡。"""

from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import numpy as np

from core.audio_hub import MicResampler
from core.tts_engine import OfflineTtsEngine
from core.voice_engine import OfflineVoiceEngine


class SpeechTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        cache = patch("core.tts_engine.TTS_CACHE_DIR", Path(tmp.name))
        cache.start()
        self.addCleanup(cache.stop)
        self.progress = Mock()
        self.engine = OfflineTtsEngine(on_prewarm_progress=self.progress, audio_hub=Mock(is_duplex=True))
        self.engine.tts = Mock()
        self.engine.tts.generate.return_value = Mock(samples=[0.0, 0.05, 0.1], sample_rate=16000)

    def test_preview_does_not_change_saved_voice(self):
        e = self.engine
        e.speak("试听", voice=(60, 0.9))
        e.speak("正式", interrupt=False)
        self.assertEqual(e._queue.get_nowait()[2], (60, 0.9))
        self.assertEqual(e._queue.get_nowait()[2], (1, 1.15))

    def test_segments_keep_original_voice(self):
        e = self.engine
        e._play_with_lipsync = Mock()
        def generate(*args, **kwargs):
            e.update_voice_params(8, 1.4)
            return Mock(samples=[0.01, 0.04], sample_rate=16000)
        e.tts.generate.side_effect = generate
        phrase = "今天为您介绍展厅服务内容。您可以随时叫我播放其他介绍视频。"
        e._play_streaming(phrase, e._gen, (2, 1.1))
        self.assertGreater(e.tts.generate.call_count, 1)
        for call in e.tts.generate.call_args_list:
            self.assertEqual(call.kwargs, dict(sid=2, speed=1.1))
        self.assertIsNotNone(e._get_ram_cache(e._cache_key(phrase, (2, 1.1))))
        self.assertIsNone(e._get_ram_cache(e._cache_key(phrase, e._voice)))

    def test_prewarm_failure_does_not_block_following_items(self):
        e = self.engine
        e.prewarm_texts(["缺失", "失败", "成功", "成功"])
        e.tts.generate.side_effect = [
            Mock(samples=[]), RuntimeError("测试异常"), Mock(samples=[0.1], sample_rate=16000)
        ]
        for _ in range(3):
            self.assertTrue(e._prewarm_one_item())
        self.progress.assert_called_with(3, 3, 2)
        self.assertFalse(e._prewarm_one_item())

    def test_prewarm_interrupted_and_retried(self):
        e = self.engine
        phrase = "今天为您介绍展厅服务内容。您可以随时叫我播放其他介绍视频。"
        e.prewarm_texts([phrase])
        def interrupt(*args, **kwargs):
            e.speak("即时回复")
            return Mock(samples=[0.1], sample_rate=16000)
        e.tts.generate.side_effect = interrupt
        self.assertFalse(e._prewarm_one_item())
        self.assertEqual(list(e._prewarm_queue), [phrase])
        e._queue.get_nowait()
        e.tts.generate.side_effect = None
        self.assertTrue(e._prewarm_one_item())
        self.progress.assert_called_with(1, 1, 0)

    def test_prewarm_reset_empty(self):
        e = self.engine
        e.prewarm_texts(["旧问题"])
        e.prewarm_texts([], reset=True)
        self.assertFalse(e._prewarm_one_item())
        self.progress.assert_called_with(0, 0, 0)

    def test_corrupt_wave_regenerated(self):
        e = self.engine
        key = e._cache_key("我在", e._voice)
        path = e._disk_path(key)
        path.write_bytes(b"corrupt")
        e.prewarm_texts(["我在"])
        self.assertTrue(e._prewarm_one_item())
        samples, rate = e._load_disk_cache(key)
        self.assertEqual((len(samples), rate), (3, 16000))


class InputTests(unittest.TestCase):
    def setUp(self):
        self.engine = OfflineVoiceEngine(Mock(), Mock(), Mock(), Mock())

    def test_fallback_sample_rates(self):
        for rate in (44100, 48000):
            resampler = MicResampler(rate)
            chunks = []
            tone = np.sin(np.arange(rate * 4) * 2 * np.pi * 400 / rate).astype(np.float32)
            for block in np.split(tone, 200):
                chunks.extend(resampler.frames(block))
            self.assertEqual(len(chunks), 125)
            self.assertTrue(all(len(c) == 512 and c.dtype == np.float32 for c in chunks))
            signal = np.concatenate(chunks)
            self.assertAlmostEqual(float(np.mean(signal * signal)), 0.5, delta=0.02)

    def test_stream_start_failure_closes_previous_attempt(self):
        bad = Mock()
        bad.start.side_effect = OSError("不支持")
        good = Mock()
        with patch("core.voice_engine.sd.InputStream", side_effect=[bad, good]) as opened:
            self.engine._open_input()
            bad.close.assert_called_once()
            self.assertEqual(opened.call_args.kwargs["samplerate"], 48000)
            self.engine.stop()
            good.close.assert_called_once()

    def test_shutdown_during_loading(self):
        with patch.object(self.engine, "_init_models", side_effect=self.engine.stop), \
                patch("core.voice_engine.sd.InputStream") as opened:
            self.engine._run_loop()
        opened.assert_not_called()

    def test_wake_word_only_removed_at_start(self):
        e = self.engine
        e.cfg_mgr.get_wake_words.return_value = ["小智", "小智助手"]
        e.asr = Mock()
        stream = e.asr.create_stream.return_value
        stream.result.text = "不要小智助手播放医药视频"
        samples = np.zeros(4000, dtype=np.float32)
        self.assertEqual(e._recognize_audio(samples), stream.result.text)
        stream.result.text = "小智助手，暂停播放"
        self.assertEqual(e._recognize_audio(samples), "暂停播放")
