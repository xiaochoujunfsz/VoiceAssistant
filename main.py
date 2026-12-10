"""离线语音视频控制助手 - 主程序入口"""

import sys
from pathlib import Path

from core.command_parser import parse_command
from core.config_manager import BASE_DIR, ConfigManager
from core.system_controller import SystemController
from core.voice_engine import OfflineVoiceEngine
from ui.overlay_window import VoiceOverlayWindow


def main() -> None:
    cfg_mgr = ConfigManager()

    controller = SystemController(config_getter=lambda: cfg_mgr.data)
    engine_holder = {"engine": None}
    ui_holder = {"ui": None}

    def handle_text_command(text: str) -> None:
        """统一处理语音识别结果或手动模拟文本"""
        cmd = parse_command(text, cfg_mgr.data)
        ok, feedback = controller.execute(cmd)
        if ui_holder["ui"]:
            ui_holder["ui"].update_recognized_text(text, feedback, ok)

    def handle_wake(wake_word: str) -> None:
        controller.play_wake_beep()

    def handle_settings_saved() -> None:
        engine = engine_holder["engine"]
        if engine is not None:
            try:
                warnings = engine.reload_keywords()
                if warnings and ui_holder["ui"]:
                    ui_holder["ui"].show_info("唤醒词提示", "\n".join(warnings))
            except Exception as e:
                if ui_holder["ui"]:
                    ui_holder["ui"].show_info("重载失败", f"唤醒词重载出错：{e}")

    def handle_manual_wake() -> None:
        engine = engine_holder["engine"]
        if engine is not None:
            engine.trigger_manual_wake()

    def handle_close() -> None:
        engine = engine_holder["engine"]
        if engine is not None:
            engine.stop()

    ui = VoiceOverlayWindow(
        cfg_mgr=cfg_mgr,
        on_manual_wake=handle_manual_wake,
        on_simulate_text=handle_text_command,
        on_settings_saved=handle_settings_saved,
        on_close=handle_close,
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
    # 保证工作目录指向项目根目录
    sys.path.insert(0, str(BASE_DIR))
    main()
