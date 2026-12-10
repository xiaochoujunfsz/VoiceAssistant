"""离线语音视频控制助手 - 主程序入口"""

import sys
import threading
from pathlib import Path

from core.command_parser import parse_command
from core.config_manager import BASE_DIR, ConfigManager
from core.system_controller import SystemController
from core.tts_engine import OfflineTtsEngine
from core.voice_engine import OfflineVoiceEngine
from ui.overlay_window import VoiceOverlayWindow


def main() -> None:
    cfg_mgr = ConfigManager()

    engine_holder = {"engine": None}
    ui_holder = {"ui": None}

    def handle_speaking_change(is_speaking: bool) -> None:
        """播报 AI 语音时静音麦克风输入，并同步驱动数字人说话状态"""
        engine = engine_holder["engine"]
        if engine is not None:
            engine.set_muted(is_speaking)
        if ui_holder["ui"] is not None:
            ui_holder["ui"].set_mascot_speaking(is_speaking)

    def handle_tts_level(level: float) -> None:
        if ui_holder["ui"] is not None:
            ui_holder["ui"].set_mascot_audio_level(level)

    tts_engine = OfflineTtsEngine(
        on_speaking_change=handle_speaking_change,
        on_audio_level=handle_tts_level,
        speaker_id=int(cfg_mgr.data.get("tts_speaker_id", 1)),
        speed=float(cfg_mgr.data.get("tts_speed", 1.15)),
    )
    wake_reply = str(cfg_mgr.data.get("wake_reply", "我在")).strip()
    warmups = [wake_reply] if wake_reply else ["我在"]
    fallback_reply = str(cfg_mgr.data.get("fallback_reply", "")).strip()
    if fallback_reply:
        warmups.append(fallback_reply)
    tts_engine.start(warmup_phrases=warmups)

    controller = SystemController(
        config_getter=lambda: cfg_mgr.data,
        tts_engine=tts_engine,
    )

    def handle_text_command(text: str) -> None:
        """统一在后台线程处理语音识别结果或手动模拟文本，避免阻塞界面线程"""
        if ui_holder["ui"]:
            ui_holder["ui"].update_recognized_text(text, "正在查找并执行...", True)

        def _run():
            try:
                cmd = parse_command(text, cfg_mgr.data)
                ok, feedback = controller.execute(cmd)
            except Exception as e:
                ok, feedback = False, f"执行出错：{e}"
            if ui_holder["ui"]:
                ui_holder["ui"].update_recognized_text(text, feedback, ok)

        threading.Thread(target=_run, daemon=True).start()

    def handle_wake(wake_word: str) -> None:
        controller.play_wake_beep()
        reply = str(cfg_mgr.data.get("wake_reply", "我在")).strip()
        if reply and cfg_mgr.data.get("tts_enabled", True):
            controller.speak(reply)

    def handle_settings_saved() -> None:
        tts_engine.update_voice_params(
            int(cfg_mgr.data.get("tts_speaker_id", 1)),
            float(cfg_mgr.data.get("tts_speed", 1.15)),
        )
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
        tts_engine.update_voice_params(speaker_id, speed)
        tts_engine.speak("您好，欢迎光临展厅，正在为您演示当前语音音色效果。")

    def handle_manual_wake() -> None:
        engine = engine_holder["engine"]
        if engine is not None:
            engine.trigger_manual_wake()

    def handle_close() -> None:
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
    )
    ui_holder["ui"] = ui

    engine = OfflineVoiceEngine(
        config_manager=cfg_mgr,
        on_status_change=ui.update_status,
        on_wake=handle_wake,
        on_text_recognized=handle_text_command,
        on_volume_level=ui.update_volume,
    )
    engine_holder["engine"] = engine
    engine.start()

    ui.run()


if __name__ == "__main__":
    sys.path.insert(0, str(BASE_DIR))
    main()
