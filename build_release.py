"""一键打包绿色免安装离线发布包（输出到 dist/ 和 release/）"""

import json
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
APP_NAME = "离线语音视频控制助手"
DIST_DIR = BASE_DIR / "dist"
BUILD_DIR = BASE_DIR / "build"
RELEASE_DIR = BASE_DIR / "release"
APP_DIST_DIR = DIST_DIR / APP_NAME


def build() -> None:
    pyinstaller_exe = BASE_DIR / ".venv" / "Scripts" / "pyinstaller.exe"
    if not pyinstaller_exe.exists():
        raise FileNotFoundError(f"未找到 PyInstaller: {pyinstaller_exe}")

    # 1. 清理旧的构建目录
    for d in (APP_DIST_DIR, BUILD_DIR):
        if d.exists():
            shutil.rmtree(d)

    # 2. 执行 PyInstaller 打包（绿色免安装文件夹模式，无控制台黑框）
    cmd = [
        str(pyinstaller_exe),
        "--noconfirm",
        "--clean",
        "--onedir",
        "--windowed",
        "--name", APP_NAME,
        "--distpath", str(DIST_DIR),
        "--workpath", str(BUILD_DIR),
        "--specpath", str(BUILD_DIR),
        "--collect-all", "sherpa_onnx",
        "--collect-all", "sherpa_onnx_core",
        "--collect-all", "sounddevice",
        "--collect-all", "pypinyin",
        "--hidden-import", "pyttsx3.drivers",
        "--hidden-import", "pyttsx3.drivers.sapi5",
        str(BASE_DIR / "main.py"),
    ]
    print("正在使用 PyInstaller 打包程序...")
    subprocess.run(cmd, check=True, cwd=str(BASE_DIR))

    # 3. 复制离线模型目录
    src_models = BASE_DIR / "models"
    dst_models = APP_DIST_DIR / "models"
    if not src_models.exists():
        raise FileNotFoundError("未找到 models 目录，请先运行 setup_models.py")
    print("正在复制离线语音模型到发布目录...")
    shutil.copytree(src_models, dst_models)

    # 4. 写入跨电脑通用配置（路径留空，首次在对方电脑运行时自动识别对方桌面）
    portable_config = {
        "wake_words": ["小智助手"],
        "kws_threshold": 0.25,
        "kws_score": 1.5,
        "listen_timeout_sec": 6.0,
        "max_command_sec": 10.0,
        "silence_duration_sec": 0.9,
        "tts_enabled": False,
        "beep_enabled": True,
        "video_player_path": "",
        "video_root_dir": "",
        "industries": [
            {"name": "医药", "aliases": ["医疗", "制药", "药品", "医院", "健康"], "path": ""},
            {"name": "金融", "aliases": ["银行", "证券", "保险", "理财"], "path": ""},
            {"name": "科技", "aliases": ["人工智能", "AI", "互联网", "软件"], "path": ""},
        ],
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
    with open(APP_DIST_DIR / "config.json", "w", encoding="utf-8") as f:
        json.dump(portable_config, f, ensure_ascii=False, indent=2)

    # 5. 写入给测试人员的简明使用说明
    guide = """离线语音视频控制助手（纯离线绿色版）

【使用方法】
1. 完整解压本压缩包到任意目录（不要在压缩包内直接双击运行）。
2. 双击「离线语音视频控制助手.exe」即可启动，无需安装 Python，也无需联网。
3. 等待顶部绿灯显示「待机监听中，请喊「小智助手」」后，对着麦克风说话即可：
   - 播放行业/桌面视频：「小智助手，帮我播放医药视频」「打开桌面的医药视频」「播放产品演示」
   - 打开文件夹：「打开医药文件夹」「打开视频目录」
   - 播放器控制：「暂停」「继续播放」「全屏」「退出全屏」「声音大一点」「声音小一点」「静音」「快进」「快退」「下一个视频」「上一个视频」「关闭视频」
4. 点击界面右上角【设置】可以修改唤醒词（如改为“小爱同学”）、修改视频总目录和行业映射，保存后立即生效。
5. 如果暂时没有麦克风，可直接在窗口底部的【模拟指令】输入框打字测试。
"""
    with open(APP_DIST_DIR / "使用说明.txt", "w", encoding="utf-8") as f:
        f.write(guide)

    # 6. 打包成 zip 压缩包方便发送给别人
    RELEASE_DIR.mkdir(parents=True, exist_ok=True)
    zip_path = RELEASE_DIR / f"{APP_NAME}_离线版.zip"
    if zip_path.exists():
        zip_path.unlink()

    print(f"正在压缩生成离线发布包: {zip_path} ...")
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for file_path in APP_DIST_DIR.rglob("*"):
            if file_path.is_file():
                arcname = Path(APP_NAME) / file_path.relative_to(APP_DIST_DIR)
                zf.write(file_path, arcname)

    size_mb = zip_path.stat().st_size / (1024 * 1024)
    print(f"\n打包完成！")
    print(f"绿色文件夹: {APP_DIST_DIR}")
    print(f"离线压缩包: {zip_path} ({size_mb:.1f} MB)")


if __name__ == "__main__":
    build()
