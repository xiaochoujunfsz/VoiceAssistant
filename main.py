"""离线语音视频控制助手 - 主程序入口"""

import os
import sys
import time
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from typing import List

from core.audio_hub import FullDuplexAudioHub
from core.command_parser import parse_command, QuestionIndex
from core.config_manager import BASE_DIR, ConfigManager
from core.system_controller import SystemController
from core.tts_engine import OfflineTtsEngine
from core.voice_engine import OfflineVoiceEngine
from ui.overlay_window import VoiceOverlayWindow


def main() -> None:
    cfg_mgr = ConfigManager()

    questions = QuestionIndex(cfg_mgr.data.get("qa_pairs", []))
    history = deque(maxlen=100)
    parse_worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="Parse")
    actions = ThreadPoolExecutor(max_workers=1, thread_name_prefix="Commands")
    revision = 0
    closed = False
    engine_holder = {"engine": None}
    ui_holder = {"ui": None}

    def collect_prewarm_texts() -> List[str]:
        """收集需要后台预合成缓存的高频回复与全部问答对答案"""
        texts: List[str] = []
        wake_reply = str(cfg_mgr.data.get("wake_reply", "我在")).strip()
        if wake_reply:
            texts.append(wake_reply)
        fallback_reply = str(cfg_mgr.data.get("fallback_reply", "")).strip()
        if fallback_reply:
            texts.append(fallback_reply)
        for qa in cfg_mgr.data.get("qa_pairs", []):
            ans = str(qa.get("answer", "")).strip()
            if ans:
                texts.append(ans)
        return texts

    def handle_speaking_change(is_speaking: bool) -> None:
        """同步 AI 播报状态：播报期全双工 AEC 消除回声并随时支持 0 延迟打断"""
        engine = engine_holder["engine"]
        if engine is not None:
            cur_text = getattr(tts_engine, "current_text", "") or ""
            has_ww = bool(is_speaking and any(w and w in cur_text for w in cfg_mgr.get_wake_words()))
            engine.set_tts_speaking(is_speaking, contains_wake_word=has_ww)
        gain = float(cfg_mgr.data.get("duck_percent", 25)) / 100 if is_speaking else 1.0
        controller.player.duck(max(0, min(gain, 1)))
        if ui_holder["ui"] is not None:
            ui_holder["ui"].set_mascot_speaking(is_speaking)

    def handle_tts_level(level: float) -> None:
        if ui_holder["ui"] is not None:
            ui_holder["ui"].set_mascot_audio_level(level)

    def handle_prewarm_progress(done: int, total: int, failed: int) -> None:
        if ui_holder["ui"] is not None:
            ui_holder["ui"].update_qa_cache_status(done, total, failed)

    audio_hub = FullDuplexAudioHub(input_device=cfg_mgr.data.get("input_device"),
                                   output_device=cfg_mgr.data.get("output_device"))
    audio_hub.set_tts_level_callback(handle_tts_level)

    tts_engine = OfflineTtsEngine(
        on_speaking_change=handle_speaking_change,
        on_audio_level=handle_tts_level,
        on_prewarm_progress=handle_prewarm_progress,
        audio_hub=audio_hub,
        speaker_id=int(cfg_mgr.data.get("tts_speaker_id", 1)),
        speed=float(cfg_mgr.data.get("tts_speed", 1.15)),
    )
    def player_finished(failed):
        if not closed and ui_holder["ui"]:
            msg = "视频播放失败" if failed else "播放结束"
            ui_holder["ui"].update_recognized_text(msg, "已返回待机", not failed)

    controller = SystemController(lambda: cfg_mgr.data, tts_engine, player_finished)

    def handle_text_command(text: str, is_follow_up: bool = False) -> None:
        if not closed:
            parse_worker.submit(prepare, text, is_follow_up)

    def prepare(text, is_follow_up):
        nonlocal revision
        if closed:
            return
        try:
            cmd = parse_command(text, cfg_mgr.data, questions)
            if cmd.action in ("unknown", "qa_reply"):
                history.appendleft((time.strftime("%H:%M:%S"), text, cmd.extra.get("question", "未命中")))
                if is_follow_up and cmd.action == "unknown":
                    return
            if cmd.action in ("play_video", "close_video"):
                revision += 1
            if cmd.action != "unknown":
                tts_engine.stop_speaking()
            if not closed:
                actions.submit(execute, cmd, revision, is_follow_up)
        except Exception as exc:
            if not closed:
                ui.update_recognized_text(text, f"解析失败：{exc}", False)

    def execute(cmd, ticket, is_follow_up):
        def cancelled():
            return closed or (ticket != revision and cmd.action in ("play_video", "next_video", "prev_video"))

        if cancelled():
            return
        try:
            if not is_follow_up:
                ui.update_recognized_text(cmd.raw_text, "正在查找并执行...", True)
            ok, feedback = controller.execute(cmd, cancelled)
            if not cancelled() and cmd.action != "unknown":
                engine.request_follow_up(wait_for_tts=controller.last_spoke)
        except Exception as exc:
            ok, feedback = False, f"执行出错：{exc}"
        if not cancelled():
            ui.update_recognized_text(cmd.raw_text, feedback, ok)

    def handle_wake(wake_word: str) -> None:
        controller.play_wake_beep()
        reply = str(cfg_mgr.data.get("wake_reply", "我在")).strip()
        if reply and cfg_mgr.data.get("tts_enabled", True):
            controller.speak(reply)

    def handle_qa_changed() -> None:
        """问答对新增、修改或 Excel 批量导入后，立即在后台静默预合成语音缓存"""
        nonlocal questions
        questions = QuestionIndex(cfg_mgr.data.get("qa_pairs", []))
        tts_engine.prewarm_texts(collect_prewarm_texts(), reset=True)

    def handle_settings_saved() -> None:
        tts_engine.update_voice_params(
            int(cfg_mgr.data.get("tts_speaker_id", 1)),
            float(cfg_mgr.data.get("tts_speed", 1.15)),
        )
        handle_qa_changed()
        controller.refresh_videos()
        engine = engine_holder["engine"]
        if engine is not None:
            try:
                warnings = engine.reload_keywords()
                if warnings and ui_holder["ui"]:
                    ui_holder["ui"].show_info("唤醒词提示", "\n".join(warnings))
            except Exception as e:
                if ui_holder["ui"]:
                    ui_holder["ui"].show_info("重载失败", f"唤醒词重载出错：{e}")

    def handle_preview_voice(speaker_id: int, speed: float) -> None:
        tts_engine.speak("您好，欢迎光临展厅，正在为您演示当前语音音色效果。", voice=(speaker_id, speed))

    def handle_manual_wake() -> None:
        tts_engine.stop_speaking()
        engine = engine_holder["engine"]
        if engine is not None:
            engine.trigger_manual_wake()

    def handle_close() -> None:
        nonlocal closed
        closed = True
        parse_worker.shutdown(wait=False, cancel_futures=True)
        actions.shutdown(wait=False, cancel_futures=True)
        controller.shutdown()
        tts_engine.stop()
        engine = engine_holder["engine"]
        if engine is not None:
            engine.stop()

    ui = VoiceOverlayWindow(
        cfg_mgr=cfg_mgr,
        on_manual_wake=handle_manual_wake,
        on_simulate_text=handle_text_command,
        on_settings_saved=handle_settings_saved,
        on_close=handle_close,
        on_preview_voice=handle_preview_voice,
        on_qa_changed=handle_qa_changed,
    )
    ui_holder["ui"] = ui

    engine = OfflineVoiceEngine(
        config_manager=cfg_mgr,
        on_status_change=ui.update_status,
        on_wake=handle_wake,
        on_text_recognized=handle_text_command,
        on_volume_level=ui.update_volume,
        on_barge_in=tts_engine.stop_speaking,
        audio_hub=audio_hub,
    )
    engine_holder["engine"] = engine
    ui.history = history
    ui.refresh_videos = controller.refresh_videos
    ui.diagnostics = lambda: (
        f"{audio_hub.device_info}\n"
        f"识别 {engine.last_asr_ms} ms    回声衰减 {engine._aec.erle_db:.1f} dB    "
        f"丢帧 {engine.dropped_frames}    缓冲 {engine._audio_queue.qsize()} 帧\n"
        f"问句 {len(questions.exact)}    视频索引 {controller.video_count} 个文件"
    )
    controller.refresh_videos()
    tts_engine.start(warmup_phrases=collect_prewarm_texts())
    engine.start()

    ui.run()


def _self_test() -> None:
    """在发布目录离线自检，整个过程无需打开麦克风或扬声器。"""
    from pathlib import Path
    import tempfile
    import tkinter as tk
    import numpy as np
    from PIL import Image, ImageTk
    from core.player import _library

    _library()
    root = tk.Tk()
    root.withdraw()
    try:
        for name in ("mascot_idle", "mascot_talk_mid", "mascot_talk_open"):
            with Image.open(BASE_DIR / "assets" / "mascot" / f"{name}.png") as image:
                ImageTk.PhotoImage(image, master=root)
    finally:
        root.destroy()

    with tempfile.TemporaryDirectory() as tmp:
        cfg = ConfigManager()
        if cfg.load_warning:
            raise ValueError(cfg.load_warning)
        voice = OfflineVoiceEngine(cfg, lambda *_: None, lambda *_: None, lambda *_: None)
        voice._init_models(Path(tmp) / "keywords.txt")
        tts = OfflineTtsEngine()
        tts._init_model()
        audio = tts.tts.generate("暂停播放", sid=1, speed=1.15)
        result = voice._recognize_audio(np.pad(np.asarray(audio.samples, dtype=np.float32), (3200, 4000)))
        if parse_command(result, {}).action != "pause":
            raise RuntimeError(f"语音识别自检失败，识别结果为「{result}」")


if __name__ == "__main__":
    # 快捷方式的起始目录可能与程序不同，先固定模型资源的相对路径。
    os.chdir(BASE_DIR)
    if sys.argv[1:] == ["--self-test"]:
        _self_test()
    else:
        main()
