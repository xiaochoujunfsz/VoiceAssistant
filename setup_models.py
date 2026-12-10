"""离线模型一键下载与校验脚本（仅首次部署时需要联网）"""

import sys
import tarfile
from pathlib import Path
import requests

BASE_DIR = Path(__file__).resolve().parent
MODELS_DIR = BASE_DIR / "models"

# 压缩包类模型（KWS）
ARCHIVE_MODELS = {
    "kws": {
        "name": "唤醒词模型 (KWS Zipformer WenetSpeech 3.3M)",
        "target_dir": MODELS_DIR / "kws",
        "check_file": "tokens.txt",
        "archive_name": "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01.tar.bz2",
        "extract_folder": "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01",
        "urls": [
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01.tar.bz2",
            "https://ghfast.top/https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01.tar.bz2",
        ],
    },
}

# 单文件直下类模型（只下载需要的 int8 量化版，省去 800MB 冗余文件）
SINGLE_FILES = [
    {
        "name": "语音识别模型 (SenseVoice int8, 约 228MB)",
        "dest": MODELS_DIR / "asr" / "model.int8.onnx",
        "urls": [
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
        ],
    },
    {
        "name": "语音识别词表 (SenseVoice tokens.txt)",
        "dest": MODELS_DIR / "asr" / "tokens.txt",
        "urls": [
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
        ],
    },
    {
        "name": "语音活动检测模型 (Silero VAD, 约 2MB)",
        "dest": MODELS_DIR / "vad" / "silero_vad.onnx",
        "urls": [
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
            "https://ghfast.top/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
        ],
    },
]

# VITS 中文真人音色离线 AI 语音合成模型（纯 VITS 结构，CPU 毫秒级极速出声，约 118MB）
TTS_REPO = "csukuangfj/vits-zh-hf-fanchen-C"
TTS_FILES = [
    "vits-zh-hf-fanchen-C.onnx",
    "lexicon.txt",
    "tokens.txt",
    "date.fst",
    "number.fst",
    "phone.fst",
    "new_heteronym.fst",
]
for _rel in TTS_FILES:
    SINGLE_FILES.append({
        "name": f"AI语音合成模型 ({_rel})",
        "dest": MODELS_DIR / "tts" / _rel,
        "urls": [
            f"https://hf-mirror.com/{TTS_REPO}/resolve/main/{_rel}",
            f"https://huggingface.co/{TTS_REPO}/resolve/main/{_rel}",
        ],
    })


def download_file(urls: list, dest_path: Path) -> bool:
    """按顺序尝试下载文件并显示进度"""
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    for url in urls:
        print(f"正在下载: {url}")
        try:
            with requests.get(url, stream=True, timeout=60, allow_redirects=True) as resp:
                resp.raise_for_status()
                total = int(resp.headers.get("content-length", 0))
                downloaded = 0
                last_pct = -1
                with open(dest_path, "wb") as f:
                    for chunk in resp.iter_content(chunk_size=1024 * 512):
                        if chunk:
                            f.write(chunk)
                            downloaded += len(chunk)
                            if total > 0:
                                pct = int(downloaded * 100 / total)
                                if pct >= last_pct + 10 or pct == 100:
                                    last_pct = pct
                                    mb_done = downloaded / (1024 * 1024)
                                    mb_tot = total / (1024 * 1024)
                                    print(f"  进度: {pct:3d}% ({mb_done:.1f}/{mb_tot:.1f} MB)", flush=True)
                return True
        except Exception as e:
            print(f"  下载失败 ({e})，尝试下一个源...")
            if dest_path.exists():
                dest_path.unlink()
    return False


def ensure_models() -> bool:
    """检查并下载所有缺失的离线模型"""
    MODELS_DIR.mkdir(parents=True, exist_ok=True)
    all_ok = True

    for _, info in ARCHIVE_MODELS.items():
        target_dir: Path = info["target_dir"]
        check_path = target_dir / info["check_file"]
        if check_path.exists():
            print(f"[已就绪] {info['name']}")
            continue

        print(f"\n[开始部署] {info['name']}")
        target_dir.mkdir(parents=True, exist_ok=True)
        archive_path = MODELS_DIR / info["archive_name"]
        if not archive_path.exists():
            if not download_file(info["urls"], archive_path):
                print(f"[错误] 无法下载 {info['name']}")
                all_ok = False
                continue

        print(f"  正在解压 {archive_path.name} ...")
        try:
            with tarfile.open(archive_path, "r:bz2") as tar:
                tar.extractall(path=MODELS_DIR)
            extracted_dir = MODELS_DIR / info["extract_folder"]
            for item in extracted_dir.iterdir():
                dest = target_dir / item.name
                if dest.exists():
                    if dest.is_dir():
                        continue
                    dest.unlink()
                item.rename(dest)
            try:
                extracted_dir.rmdir()
            except OSError:
                pass
            archive_path.unlink(missing_ok=True)
            print(f"[完成] {info['name']} 已部署至 {target_dir}")
        except Exception as e:
            print(f"[错误] 解压失败: {e}")
            all_ok = False

    for item in SINGLE_FILES:
        dest: Path = item["dest"]
        if dest.exists() and dest.stat().st_size > 0:
            print(f"[已就绪] {item['name']}")
            continue
        print(f"\n[开始部署] {item['name']}")
        if download_file(item["urls"], dest):
            print(f"[完成] {item['name']} 已部署至 {dest}")
        else:
            print(f"[错误] 无法下载 {item['name']}")
            all_ok = False

    return all_ok


if __name__ == "__main__":
    ok = ensure_models()
    if ok:
        print("\n所有离线模型均已准备完毕，现在可以完全断网运行主程序！")
        sys.exit(0)
    else:
        print("\n部分模型下载失败，请检查网络后重试。")
        sys.exit(1)
