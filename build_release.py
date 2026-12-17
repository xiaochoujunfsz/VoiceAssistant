"""构建 Windows 绿色版，验证完成后才更新 release 下的压缩包。"""

from datetime import datetime
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

from core.config_manager import default_config
from core.voice_engine import _find_onnx

BASE_DIR = Path(__file__).resolve().parent
APP_NAME = "离线语音视频控制助手"
DIST_DIR = BASE_DIR / "dist"
RELEASE_DIR = BASE_DIR / "release"
MASCOT_DIR = BASE_DIR / "assets" / "mascot"


def _copy_resources(app_dir: Path) -> None:
    models = BASE_DIR / "models"
    files = [
        models / "libmpv-2.dll", models / "vad" / "silero_vad.onnx",
        _find_onnx(models / "asr", "model"), models / "asr" / "tokens.txt",
        models / "kws" / "tokens.txt", models / "tts" / "tokens.txt",
        models / "tts" / "lexicon.txt", *sorted((models / "tts").glob("*.fst")),
    ]
    files.extend(_find_onnx(models / "kws", prefix) for prefix in ("encoder", "decoder", "joiner"))
    tts_models = sorted((models / "tts").glob("*.onnx"))
    if not tts_models:
        raise FileNotFoundError("未找到语音合成模型，请先运行 setup_models.py")
    files.append(tts_models[0])
    files.extend(MASCOT_DIR / name for name in (
        "app_icon.ico", "app_icon.png", "mascot_idle.png", "mascot_talk_mid.png", "mascot_talk_open.png"
    ))
    for source in files:
        target = app_dir / source.relative_to(BASE_DIR)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)

    with (app_dir / "config.json").open("w", encoding="utf-8") as f:
        json.dump(default_config(""), f, ensure_ascii=False, indent=2)
    (app_dir / "使用说明.txt").write_text(GUIDE, encoding="utf-8")


GUIDE = """离线语音视频控制助手（Windows 绿色版）

请完整解压到有写入权限的文件夹，双击「离线语音视频控制助手.exe」启动。
旧版用户请先导出配置，再在新版控制台导入。更换音频设备后请重启。

左键点击屏幕左下角的数字人可展开或隐藏控制台，右键可进入设置或退出。
首次启动默认从桌面查找视频，可在设置中更改视频总目录、行业目录、默认全屏和循环播放。
问答对管理支持两列表格（标准问、回复内容）或三列表格（标准问、相似问、回复内容）。

等待就绪提示后说「小智助手」，再试试以下指令。
「播放医药视频」「打开医药文件夹」「播放第二个金融视频」「随机播放视频」
「暂停」「继续播放」「下一个视频」「上一个视频」「快进」「快退」
「全屏」「退出全屏」「声音大一点」「静音」「取消静音」「关闭视频」
内置播放器支持以上播放控制。使用外部播放器时，请在播放器内操作。
"""


def build() -> None:
    python = BASE_DIR / ".venv" / "Scripts" / "python.exe"
    if not python.is_file():
        raise FileNotFoundError(f"未找到项目虚拟环境：{python}")
    DIST_DIR.mkdir(parents=True, exist_ok=True)
    RELEASE_DIR.mkdir(parents=True, exist_ok=True)
    zip_path = RELEASE_DIR / f"{APP_NAME}_离线版.zip"
    output = DIST_DIR / APP_NAME
    if output.exists():
        output = DIST_DIR / f"{APP_NAME}_{datetime.now():%Y%m%d_%H%M%S}"

    # 每次只清理本次创建的临时目录，保留已运行过的旧版目录及其中的用户配置。
    with tempfile.TemporaryDirectory(dir=DIST_DIR, prefix=".package-") as tmp:
        stage = Path(tmp)
        app = stage / APP_NAME
        cmd = [
            str(python), "-m", "PyInstaller", "--noconfirm", "--onedir", "--windowed",
            "--name", APP_NAME, "--icon", str(MASCOT_DIR / "app_icon.ico"),
            "--distpath", str(stage), "--workpath", str(stage / "work"), "--specpath", str(stage / "spec"),
            "--collect-all", "sherpa_onnx", "--collect-all", "pypinyin",
            "--hidden-import", "pyttsx3.drivers", "--hidden-import", "pyttsx3.drivers.sapi5",
            str(BASE_DIR / "main.py"),
        ]
        subprocess.run(cmd, check=True, cwd=BASE_DIR)
        _copy_resources(app)
        print("正在验证离线模型、播放器和数字人资源…", flush=True)
        subprocess.run([str(app / f"{APP_NAME}.exe"), "--self-test"], cwd=stage, timeout=90, check=True)
        print("程序自检通过，正在压缩并校验文件…", flush=True)

        archive = stage / zip_path.name
        with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=5) as zf:
            for path in app.rglob("*"):
                if path.is_file():
                    zf.write(path, path.relative_to(stage))
        with zipfile.ZipFile(archive) as zf:
            problem = zf.testzip()
            if problem:
                raise ValueError(f"压缩包文件校验失败：{problem}")
        app.rename(output)
        archive.replace(zip_path)

    print(f"绿色文件夹：{output}")
    print(f"离线压缩包：{zip_path} ({zip_path.stat().st_size / 1024**2:.1f} MB)")


if __name__ == "__main__":
    build()
