"""极简桌面悬浮字幕窗 + 可隐藏控制台 + 设置界面（Tkinter 纯标准库）"""

import datetime
import math
from pathlib import Path
import time
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from typing import Callable, Dict, List, Optional

from PIL import Image, ImageTk

from core.config_manager import BASE_DIR, ConfigManager


# 状态对应的颜色主题
STATE_STYLES = {
    "loading": ("#f59e0b", "加载中"),
    "idle": ("#22c55e", "待机监听"),
    "listening": ("#38bdf8", "已唤醒·请说话"),
    "recognizing": ("#a855f7", "识别中"),
    "error": ("#ef4444", "异常"),
}


class SettingsDialog(tk.Toplevel):
    """设置弹窗：修改唤醒词、配置行业视频目录、视频总目录及灵敏度"""

    def __init__(
        self,
        parent: tk.Misc,
        cfg_mgr: ConfigManager,
        on_saved: Callable[[], None],
        on_preview_voice: Optional[Callable[[int, float], None]] = None,
    ):
        super().__init__(parent)
        self.title("离线语音助手 - 设置")
        self.geometry("700x670")
        self.configure(bg="#1e293b")
        self.resizable(True, True)
        self.attributes("-topmost", True)
        self.grab_set()

        self.cfg_mgr = cfg_mgr
        self.on_saved = on_saved
        self.on_preview_voice = on_preview_voice
        self._old_root_dir = str(cfg_mgr.data.get("video_root_dir", "")).strip()
        self.industries_data: List[Dict] = [
            dict(item) for item in cfg_mgr.data.get("industries", [])
        ]

        self._build_ui()

    def _build_ui(self) -> None:
        pad = {"padx": 12, "pady": 6}

        # 1. 唤醒词设置
        frame_wake = tk.LabelFrame(
            self, text=" 唤醒词设置（支持修改为任意中文词，多个用逗号隔开） ",
            bg="#1e293b", fg="#e2e8f0", font=("Microsoft YaHei UI", 10, "bold")
        )
        frame_wake.pack(fill="x", **pad)

        row1 = tk.Frame(frame_wake, bg="#1e293b")
        row1.pack(fill="x", padx=10, pady=8)
        tk.Label(row1, text="唤醒词：", bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 10)).pack(side="left")
        self.var_wake = tk.StringVar(value="，".join(self.cfg_mgr.get_wake_words()))
        tk.Entry(
            row1, textvariable=self.var_wake, width=26,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 10)
        ).pack(side="left", padx=6, fill="x", expand=True)

        tk.Label(row1, text="唤醒回应：", bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 10)).pack(side="left", padx=(8, 2))
        self.var_wake_reply = tk.StringVar(value=str(self.cfg_mgr.data.get("wake_reply", "我在")))
        tk.Entry(
            row1, textvariable=self.var_wake_reply, width=12,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 10)
        ).pack(side="left", padx=4)

        row2 = tk.Frame(frame_wake, bg="#1e293b")
        row2.pack(fill="x", padx=10, pady=(0, 8))
        tk.Label(
            row2, text="唤醒阈值（越小越灵敏，默认 0.25）：",
            bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 9)
        ).pack(side="left")
        self.var_threshold = tk.DoubleVar(value=float(self.cfg_mgr.data.get("kws_threshold", 0.25)))
        tk.Spinbox(
            row2, from_=0.05, to=0.80, increment=0.05, textvariable=self.var_threshold,
            width=7, bg="#0f172a", fg="#f8fafc", font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=6)

        self.var_beep = tk.BooleanVar(value=bool(self.cfg_mgr.data.get("beep_enabled", True)))
        tk.Checkbutton(
            row2, text="唤醒提示音", variable=self.var_beep,
            bg="#1e293b", fg="#cbd5e1", selectcolor="#0f172a",
            activebackground="#1e293b", activeforeground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=12)

        self.var_tts = tk.BooleanVar(value=bool(self.cfg_mgr.data.get("tts_enabled", False)))
        tk.Checkbutton(
            row2, text="语音播报结果", variable=self.var_tts,
            bg="#1e293b", fg="#cbd5e1", selectcolor="#0f172a",
            activebackground="#1e293b", activeforeground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=6)

        self.var_auto_fs = tk.BooleanVar(value=bool(self.cfg_mgr.data.get("auto_fullscreen", True)))
        tk.Checkbutton(
            row2, text="默认全屏播放", variable=self.var_auto_fs,
            bg="#1e293b", fg="#cbd5e1", selectcolor="#0f172a",
            activebackground="#1e293b", activeforeground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=6)

        row3 = tk.Frame(frame_wake, bg="#1e293b")
        row3.pack(fill="x", padx=10, pady=(2, 8))
        tk.Label(
            row3, text="语音音色(0~186，推荐1/60/10/30)：", bg="#1e293b", fg="#cbd5e1",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left")
        self.var_speaker_id = tk.StringVar(value=str(self.cfg_mgr.data.get("tts_speaker_id", 1)))
        tk.Entry(
            row3, textvariable=self.var_speaker_id, width=6,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=(4, 12))

        tk.Label(
            row3, text="语速(0.8~1.5)：", bg="#1e293b", fg="#cbd5e1",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left")
        self.var_speed = tk.StringVar(value=str(self.cfg_mgr.data.get("tts_speed", 1.15)))
        tk.Entry(
            row3, textvariable=self.var_speed, width=6,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=(4, 12))

        tk.Button(
            row3, text="🔊 试听当前音色", command=self._preview_voice,
            bg="#0284c7", fg="#ffffff", relief="flat", padx=10, pady=2,
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left")

        # 1.5 兜底话术设置
        frame_fb = tk.LabelFrame(
            self, text=" 兜底话术（当指令没有对应可执行内容时显示） ",
            bg="#1e293b", fg="#e2e8f0", font=("Microsoft YaHei UI", 10, "bold")
        )
        frame_fb.pack(fill="x", **pad)
        fb_row = tk.Frame(frame_fb, bg="#1e293b")
        fb_row.pack(fill="x", padx=10, pady=8)
        self.var_fallback = tk.StringVar(
            value=str(
                self.cfg_mgr.data.get(
                    "fallback_reply",
                    "抱歉，我暂时没有对应的操作，您可以说“帮我播放医药视频”或“打开医药文件夹”。",
                )
            )
        )
        tk.Entry(
            fb_row, textvariable=self.var_fallback,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", fill="x", expand=True)

        # 2. 视频总目录设置
        frame_root = tk.LabelFrame(
            self, text=" 视频总目录（该目录下的子文件夹名会自动作为行业名称匹配） ",
            bg="#1e293b", fg="#e2e8f0", font=("Microsoft YaHei UI", 10, "bold")
        )
        frame_root.pack(fill="x", **pad)
        r_row = tk.Frame(frame_root, bg="#1e293b")
        r_row.pack(fill="x", padx=10, pady=8)
        self.var_root_dir = tk.StringVar(value=self.cfg_mgr.data.get("video_root_dir", ""))
        tk.Entry(
            r_row, textvariable=self.var_root_dir,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", fill="x", expand=True, padx=(0, 6))
        tk.Button(
            r_row, text="浏览...", command=self._choose_root_dir,
            bg="#334155", fg="#f8fafc", relief="flat", padx=10
        ).pack(side="left")
        tk.Button(
            r_row, text="同步到下方列表", command=self._sync_root_to_industries,
            bg="#0284c7", fg="#ffffff", relief="flat", padx=8
        ).pack(side="left", padx=(6, 0))

        # 3. 行业与目录映射管理
        frame_ind = tk.LabelFrame(
            self, text=" 行业与目录自定义映射（支持同义词，如“医药”匹配“医疗/制药”） ",
            bg="#1e293b", fg="#e2e8f0", font=("Microsoft YaHei UI", 10, "bold")
        )
        frame_ind.pack(fill="both", expand=True, **pad)

        cols = ("name", "aliases", "path")
        self.tree = ttk.Treeview(frame_ind, columns=cols, show="headings", height=7)
        self.tree.heading("name", text="行业名称")
        self.tree.heading("aliases", text="同义词（逗号分隔）")
        self.tree.heading("path", text="对应文件夹路径")
        self.tree.column("name", width=90)
        self.tree.column("aliases", width=160)
        self.tree.column("path", width=360)
        self.tree.pack(fill="both", expand=True, padx=10, pady=(8, 4))
        self.tree.bind("<<TreeviewSelect>>", self._on_tree_select)
        self._refresh_tree()

        # 新增/删除行业操作栏
        add_row = tk.Frame(frame_ind, bg="#1e293b")
        add_row.pack(fill="x", padx=10, pady=(4, 8))

        self.var_ind_name = tk.StringVar()
        self.var_ind_aliases = tk.StringVar()
        self.var_ind_path = tk.StringVar()

        tk.Label(add_row, text="行业:", bg="#1e293b", fg="#cbd5e1").pack(side="left")
        tk.Entry(add_row, textvariable=self.var_ind_name, width=8, bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc").pack(side="left", padx=3)
        tk.Label(add_row, text="同义词:", bg="#1e293b", fg="#cbd5e1").pack(side="left")
        tk.Entry(add_row, textvariable=self.var_ind_aliases, width=12, bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc").pack(side="left", padx=3)
        tk.Label(add_row, text="目录:", bg="#1e293b", fg="#cbd5e1").pack(side="left")
        tk.Entry(add_row, textvariable=self.var_ind_path, width=20, bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc").pack(side="left", padx=3, fill="x", expand=True)
        tk.Button(add_row, text="选目录", command=self._choose_ind_dir, bg="#334155", fg="#f8fafc", relief="flat").pack(side="left", padx=2)
        tk.Button(add_row, text="添加/更新", command=self._add_industry, bg="#0284c7", fg="#ffffff", relief="flat", padx=8).pack(side="left", padx=2)
        tk.Button(add_row, text="删除选中", command=self._delete_industry, bg="#dc2626", fg="#ffffff", relief="flat", padx=6).pack(side="left", padx=2)

        # 底部保存/取消 + 导入/导出按钮
        btn_row = tk.Frame(self, bg="#1e293b")
        btn_row.pack(fill="x", padx=12, pady=10)
        tk.Button(
            btn_row, text="导出配置备份...", command=self._export_config,
            bg="#334155", fg="#f8fafc", font=("Microsoft YaHei UI", 9),
            relief="flat", cursor="hand2", padx=12, pady=5
        ).pack(side="left", padx=(0, 6))
        tk.Button(
            btn_row, text="导入配置恢复...", command=self._import_config,
            bg="#0284c7", fg="#ffffff", font=("Microsoft YaHei UI", 9),
            relief="flat", cursor="hand2", padx=12, pady=5
        ).pack(side="left")
        tk.Button(
            btn_row, text="保存并立即生效", command=self._save,
            bg="#16a34a", fg="#ffffff", font=("Microsoft YaHei UI", 10, "bold"),
            relief="flat", cursor="hand2", padx=18, pady=5
        ).pack(side="right", padx=6)
        tk.Button(
            btn_row, text="取消", command=self.destroy,
            bg="#475569", fg="#f8fafc", font=("Microsoft YaHei UI", 10),
            relief="flat", cursor="hand2", padx=14, pady=5
        ).pack(side="right")

    def _refresh_tree(self) -> None:
        for item in self.tree.get_children():
            self.tree.delete(item)
        for ind in self.industries_data:
            aliases = "，".join(ind.get("aliases", []))
            self.tree.insert("", "end", values=(ind.get("name", ""), aliases, ind.get("path", "")))

    def _on_tree_select(self, _event=None) -> None:
        """选中某行时自动回填到下方输入框，方便直接修改"""
        sel = self.tree.selection()
        if not sel:
            return
        vals = self.tree.item(sel[0], "values")
        if vals and len(vals) >= 3:
            self.var_ind_name.set(vals[0])
            self.var_ind_aliases.set(vals[1])
            self.var_ind_path.set(vals[2])

    def _sync_root_to_industries(self, silent: bool = False) -> None:
        """将当前视频总目录同步到下方列表（更新已有行业路径，并补充新总目录下的子文件夹）"""
        new_root_str = self.var_root_dir.get().strip()
        if not new_root_str:
            return
        new_root = Path(new_root_str)
        old_root_norm = str(Path(self._old_root_dir)).lower() if self._old_root_dir else ""

        existing_names = set()
        for ind in self.industries_data:
            name = ind.get("name", "").strip()
            existing_names.add(name.lower())
            cur_path = str(ind.get("path", "")).strip()
            cur_norm = str(Path(cur_path)).lower() if cur_path else ""
            if (not silent) or (old_root_norm and cur_norm.startswith(old_root_norm)):
                ind["path"] = str(new_root / name)

        if new_root.exists() and new_root.is_dir():
            for child in sorted(new_root.iterdir(), key=lambda p: p.name.lower()):
                if child.is_dir() and not child.name.startswith(".") and child.name.lower() not in existing_names:
                    self.industries_data.append({
                        "name": child.name,
                        "aliases": [],
                        "path": str(child),
                    })
                    existing_names.add(child.name.lower())

        self._old_root_dir = str(new_root)
        self._refresh_tree()

    def _choose_root_dir(self) -> None:
        folder = filedialog.askdirectory(title="选择视频总目录")
        if folder:
            self.var_root_dir.set(str(Path(folder)))
            self._sync_root_to_industries(silent=True)

    def _choose_ind_dir(self) -> None:
        folder = filedialog.askdirectory(title="选择行业视频目录")
        if folder:
            self.var_ind_path.set(str(Path(folder)))

    def _add_industry(self) -> None:
        name = self.var_ind_name.get().strip()
        path = self.var_ind_path.get().strip()
        if not name or not path:
            messagebox.showwarning("提示", "请填写行业名称并选择目录", parent=self)
            return
        raw_aliases = self.var_ind_aliases.get().replace("，", ",")
        aliases = [a.strip() for a in raw_aliases.split(",") if a.strip()]
        self.industries_data = [x for x in self.industries_data if x.get("name") != name]
        self.industries_data.append({"name": name, "aliases": aliases, "path": path})
        self._refresh_tree()
        self.var_ind_name.set("")
        self.var_ind_aliases.set("")
        self.var_ind_path.set("")

    def _delete_industry(self) -> None:
        sel = self.tree.selection()
        if not sel:
            return
        vals = self.tree.item(sel[0], "values")
        if vals:
            target_name = vals[0]
            self.industries_data = [x for x in self.industries_data if x.get("name") != target_name]
            self._refresh_tree()

    def _parse_voice_params(self) -> tuple:
        try:
            sid = max(0, min(186, int(self.var_speaker_id.get().strip())))
        except Exception:
            sid = int(self.cfg_mgr.data.get("tts_speaker_id", 1))
        try:
            spd = round(max(0.7, min(1.6, float(self.var_speed.get().strip()))), 2)
        except Exception:
            spd = float(self.cfg_mgr.data.get("tts_speed", 1.15))
        self.var_speaker_id.set(str(sid))
        self.var_speed.set(str(spd))
        return sid, spd

    def _preview_voice(self) -> None:
        sid, spd = self._parse_voice_params()
        if self.on_preview_voice:
            self.on_preview_voice(sid, spd)

    def _reload_fields_from_config(self) -> None:
        """从 cfg_mgr 重新回填设置弹窗中的所有控件"""
        self.var_wake.set("，".join(self.cfg_mgr.get_wake_words()))
        self.var_wake_reply.set(str(self.cfg_mgr.data.get("wake_reply", "我在")))
        self.var_threshold.set(float(self.cfg_mgr.data.get("kws_threshold", 0.25)))
        self.var_beep.set(bool(self.cfg_mgr.data.get("beep_enabled", True)))
        self.var_tts.set(bool(self.cfg_mgr.data.get("tts_enabled", True)))
        self.var_auto_fs.set(bool(self.cfg_mgr.data.get("auto_fullscreen", True)))
        self.var_speaker_id.set(str(self.cfg_mgr.data.get("tts_speaker_id", 1)))
        self.var_speed.set(str(self.cfg_mgr.data.get("tts_speed", 1.15)))
        self.var_fallback.set(str(self.cfg_mgr.data.get("fallback_reply", "")))
        self.var_root_dir.set(str(self.cfg_mgr.data.get("video_root_dir", "")))
        self._old_root_dir = str(self.cfg_mgr.data.get("video_root_dir", "")).strip()
        self.industries_data = [dict(item) for item in self.cfg_mgr.data.get("industries", [])]
        self._refresh_tree()

    def _export_config(self) -> None:
        default_name = f"语音助手配置备份_{datetime.datetime.now().strftime('%Y%m%d_%H%M')}.json"
        file_path = filedialog.asksaveasfilename(
            parent=self,
            title="导出配置备份（含唤醒词、行业目录、问答对、兜底话术）",
            defaultextension=".json",
            initialfile=default_name,
            filetypes=[("JSON 配置文件", "*.json"), ("所有文件", "*.*")],
        )
        if not file_path:
            return
        try:
            self.cfg_mgr.export_to_file(Path(file_path))
            messagebox.showinfo(
                "导出成功",
                f"配置已完整导出到：\n{file_path}\n\n包含唤醒词、行业目录、问答对及兜底话术。\n更新或迁移软件后，点「导入配置恢复」即可一键还原。",
                parent=self,
            )
        except Exception as e:
            messagebox.showerror("导出失败", f"无法导出配置文件：\n{e}", parent=self)

    def _import_config(self) -> None:
        file_path = filedialog.askopenfilename(
            parent=self,
            title="选择要导入的配置备份文件",
            filetypes=[("JSON 配置文件", "*.json"), ("所有文件", "*.*")],
        )
        if not file_path:
            return
        try:
            data = self.cfg_mgr.import_from_file(Path(file_path))
            self._reload_fields_from_config()
            self.on_saved()
            wake_str = " / ".join(self.cfg_mgr.get_wake_words())
            ind_cnt = len(data.get("industries", []))
            qa_cnt = len(data.get("qa_pairs", []))
            messagebox.showinfo(
                "导入成功",
                f"配置已成功恢复并立即生效！\n\n"
                f"• 唤醒词：{wake_str}\n"
                f"• 行业映射：{ind_cnt} 项\n"
                f"• 自定义问答对：{qa_cnt} 条\n"
                f"• 视频总目录：{data.get('video_root_dir', '')}",
                parent=self,
            )
        except Exception as e:
            messagebox.showerror("导入失败", f"配置文件读取失败，请确认文件格式正确：\n{e}", parent=self)

    def _save(self) -> None:
        raw_wake = self.var_wake.get().replace("，", ",")
        wake_words = [w.strip() for w in raw_wake.split(",") if w.strip()]
        if not wake_words:
            messagebox.showwarning("提示", "请至少填写一个中文唤醒词", parent=self)
            return

        new_root = self.var_root_dir.get().strip()
        if new_root and self._old_root_dir and str(Path(new_root)).lower() != str(Path(self._old_root_dir)).lower():
            self._sync_root_to_industries(silent=True)

        sid, spd = self._parse_voice_params()
        self.cfg_mgr.data["wake_words"] = wake_words
        self.cfg_mgr.data["wake_reply"] = self.var_wake_reply.get().strip()
        self.cfg_mgr.data["kws_threshold"] = round(float(self.var_threshold.get()), 2)
        self.cfg_mgr.data["beep_enabled"] = bool(self.var_beep.get())
        self.cfg_mgr.data["tts_enabled"] = bool(self.var_tts.get())
        self.cfg_mgr.data["tts_speaker_id"] = sid
        self.cfg_mgr.data["tts_speed"] = spd
        self.cfg_mgr.data["auto_fullscreen"] = bool(self.var_auto_fs.get())
        self.cfg_mgr.data["fallback_reply"] = self.var_fallback.get().strip() or "抱歉，我暂时没有对应的操作，您可以说“帮我播放医药视频”或“打开医药文件夹”。"
        self.cfg_mgr.data["video_root_dir"] = new_root
        self.cfg_mgr.data["industries"] = self.industries_data
        self.cfg_mgr.save()

        self.on_saved()
        self.destroy()


class VoiceOverlayWindow:
    """
    极简悬浮字幕界面：
    - 默认隐藏控制台，只在屏幕底部正中间以无边框悬浮字幕显示语音识别文字
    - 右下角提供一个极小的状态小圆球（左键展开/隐藏控制台，右键菜单进设置/退出）
    """

    def __init__(
        self,
        cfg_mgr: ConfigManager,
        on_manual_wake: Callable[[], None],
        on_simulate_text: Callable[[str], None],
        on_settings_saved: Callable[[], None],
        on_close: Callable[[], None],
        on_preview_voice: Optional[Callable[[int, float], None]] = None,
    ):
        self.cfg_mgr = cfg_mgr
        self.on_manual_wake = on_manual_wake
        self.on_simulate_text = on_simulate_text
        self.on_settings_saved = on_settings_saved
        self.on_close = on_close
        self.on_preview_voice = on_preview_voice

        self.auto_hide_ms = int(float(cfg_mgr.data.get("ui", {}).get("subtitle_auto_hide_sec", 6.0)) * 1000)
        self._hide_after_id: Optional[str] = None
        self._console_visible = False
        self._drag_offset = (0, 0)

        # 主根窗口：屏幕底部正中间的纯净无边框字幕条
        self.root = tk.Tk()
        self.root.title("离线语音字幕")
        self.root.overrideredirect(True)
        self.root.attributes("-topmost", True)
        self.root.attributes("-alpha", 0.88)
        self.root.configure(bg="#0b1120")

        self._build_subtitle_ui()
        self._build_mini_badge()
        self._build_console_window()
        self._build_context_menu()

        # 初始居中停靠在屏幕底部正中间，显示启动加载状态
        self._position_subtitle_center()

    def _build_subtitle_ui(self) -> None:
        """构建屏幕底部正中间的纯净字幕条"""
        self.sub_frame = tk.Frame(self.root, bg="#0b1120", padx=26, pady=12)
        self.sub_frame.pack(fill="both", expand=True)

        self.lbl_sub_text = tk.Label(
            self.sub_frame,
            text="正在初始化离线语音引擎...",
            bg="#0b1120",
            fg="#f8fafc",
            font=("Microsoft YaHei UI", 22, "bold"),
            wraplength=900,
            justify="center",
        )
        self.lbl_sub_text.pack()

        self.lbl_sub_hint = tk.Label(
            self.sub_frame,
            text="",
            bg="#0b1120",
            fg="#94a3b8",
            font=("Microsoft YaHei UI", 10),
            wraplength=880,
            justify="center",
        )
        self.lbl_sub_hint.pack(pady=(4, 0))

        # 支持左键拖动字幕条、右键打开快捷菜单
        for widget in (self.root, self.sub_frame, self.lbl_sub_text, self.lbl_sub_hint):
            widget.bind("<ButtonPress-1>", self._start_drag_subtitle)
            widget.bind("<B1-Motion>", self._on_drag_subtitle)
            widget.bind("<Button-3>", self._show_context_menu)

    def _build_mini_badge(self) -> None:
        """构建屏幕右下角透明悬浮互动数字人（支持呼吸悬浮、实时对口型、拖动、点击开控制台）"""
        self.badge = tk.Toplevel(self.root)
        self.badge.overrideredirect(True)
        self.badge.attributes("-topmost", True)
        transparent_key = "#010101"
        self.badge.configure(bg=transparent_key)
        try:
            self.badge.attributes("-transparentcolor", transparent_key)
        except Exception:
            pass

        self._mascot_frames: Dict[str, ImageTk.PhotoImage] = {}
        self._mascot_level = 0.0
        self._mascot_speaking = False
        self._mascot_start_ts = time.perf_counter()
        self._badge_drag_pos = (0, 0)
        self._badge_moved = False

        mascot_dir = BASE_DIR / "assets" / "mascot"
        has_mascot = all((mascot_dir / f).exists() for f in ("mascot_idle.png", "mascot_talk_mid.png", "mascot_talk_open.png"))

        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()

        if has_mascot:
            win_w, win_h = 148, 206
            self.badge.geometry(f"{win_w}x{win_h}+{sw - win_w - 22}+{sh - win_h - 58}")
            self.badge_canvas = tk.Canvas(
                self.badge, width=win_w, height=win_h, bg=transparent_key, highlightthickness=0, cursor="hand2"
            )
            self.badge_canvas.pack()

            for key, fname in (("idle", "mascot_idle.png"), ("mid", "mascot_talk_mid.png"), ("open", "mascot_talk_open.png")):
                im = Image.open(mascot_dir / fname).convert("RGBA")
                im.thumbnail((128, 178), Image.Resampling.LANCZOS)
                self._mascot_frames[key] = ImageTk.PhotoImage(im)

            self._mascot_img_id = self.badge_canvas.create_image(
                win_w // 2, win_h // 2 - 4, image=self._mascot_frames["idle"]
            )
            # 脚边状态指示小灯
            self.badge_dot = self.badge_canvas.create_oval(
                win_w - 22, win_h - 22, win_w - 8, win_h - 8, fill="#f59e0b", outline="#0f172a", width=2
            )
            self._animate_mascot()
        else:
            size = 34
            self.badge.attributes("-alpha", 0.82)
            self.badge.geometry(f"{size}x{size}+{sw - size - 22}+{sh - size - 64}")
            self.badge_canvas = tk.Canvas(
                self.badge, width=size, height=size, bg=transparent_key, highlightthickness=0, cursor="hand2"
            )
            self.badge_canvas.pack()
            self.badge_bg = self.badge_canvas.create_oval(2, 2, size - 2, size - 2, fill="#0f172a", outline="#334155", width=2)
            self.badge_dot = self.badge_canvas.create_oval(10, 10, size - 10, size - 10, fill="#f59e0b", outline="")

        self.badge_canvas.bind("<ButtonPress-1>", self._on_badge_press)
        self.badge_canvas.bind("<B1-Motion>", self._on_badge_drag)
        self.badge_canvas.bind("<ButtonRelease-1>", self._on_badge_release)
        self.badge_canvas.bind("<Button-3>", self._show_context_menu)

    def _on_badge_press(self, event) -> None:
        self._badge_drag_pos = (event.x, event.y)
        self._badge_moved = False

    def _on_badge_drag(self, event) -> None:
        dx = event.x - self._badge_drag_pos[0]
        dy = event.y - self._badge_drag_pos[1]
        if abs(dx) > 4 or abs(dy) > 4:
            self._badge_moved = True
        x = self.badge.winfo_x() + dx
        y = self.badge.winfo_y() + dy
        self.badge.geometry(f"+{x}+{y}")

    def _on_badge_release(self, _event) -> None:
        if not self._badge_moved:
            self.toggle_console()

    def set_mascot_speaking(self, speaking: bool) -> None:
        self._mascot_speaking = speaking
        if not speaking:
            self._mascot_level = 0.0

    def set_mascot_audio_level(self, level: float) -> None:
        self._mascot_level = max(0.0, min(1.0, float(level)))

    def _animate_mascot(self) -> None:
        if not self._mascot_frames:
            return
        try:
            t = time.perf_counter() - self._mascot_start_ts
            if self._mascot_speaking:
                if self._mascot_level > 0.36:
                    key = "open"
                elif self._mascot_level > 0.12:
                    key = "mid"
                else:
                    key = "idle"
                dy = math.sin(t * 7.0) * 4.5 - self._mascot_level * 4.0
            else:
                key = "idle"
                dy = math.sin(t * 2.2) * 5.0
            self.badge_canvas.itemconfig(self._mascot_img_id, image=self._mascot_frames[key])
            self.badge_canvas.coords(self._mascot_img_id, 74, int(99 + dy))
            self.root.after(45, self._animate_mascot)
        except Exception:
            pass

    def _build_console_window(self) -> None:
        """构建默认隐藏的控制台窗口（左侧深色导航栏 + 右侧内容区，切换一目了然）"""
        self.console = tk.Toplevel(self.root)
        self.console.title("离线语音视频控制助手 - 控制台")
        self.console.configure(bg="#0f172a")
        self.console.attributes("-topmost", True)
        icon_ico = BASE_DIR / "assets" / "mascot" / "app_icon.ico"
        if icon_ico.exists():
            try:
                self.console.iconbitmap(str(icon_ico))
            except Exception:
                pass

        win_w, win_h = 880, 480
        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        self.console.geometry(f"{win_w}x{win_h}+{(sw - win_w) // 2}+{(sh - win_h) // 2}")
        self.console.minsize(740, 420)
        # 点击右上角 X 时仅隐藏控制台，不退出语音监听
        self.console.protocol("WM_DELETE_WINDOW", self.hide_console)

        # 深色表格样式（统一深色主题）
        style = ttk.Style(self.console)
        try:
            style.theme_use("clam")
        except Exception:
            pass
        style.configure(
            "Dark.Treeview",
            background="#0f172a",
            foreground="#f1f5f9",
            fieldbackground="#0f172a",
            rowheight=28,
            borderwidth=0,
            font=("Microsoft YaHei UI", 9),
        )
        style.configure(
            "Dark.Treeview.Heading",
            background="#334155",
            foreground="#f8fafc",
            relief="flat",
            font=("Microsoft YaHei UI", 9, "bold"),
        )
        style.map(
            "Dark.Treeview",
            background=[("selected", "#0284c7")],
            foreground=[("selected", "#ffffff")],
        )

        # 顶部状态栏
        top = tk.Frame(self.console, bg="#1e293b", height=44)
        top.pack(fill="x", side="top")

        self.dot_canvas = tk.Canvas(top, width=14, height=14, bg="#1e293b", highlightthickness=0)
        self.dot_canvas.pack(side="left", padx=(14, 6), pady=13)
        self.dot_id = self.dot_canvas.create_oval(2, 2, 12, 12, fill="#f59e0b", outline="")

        self.lbl_state = tk.Label(
            top, text="正在初始化离线语音引擎...", bg="#1e293b", fg="#f8fafc",
            font=("Microsoft YaHei UI", 10, "bold")
        )
        self.lbl_state.pack(side="left", padx=2)

        tk.Button(
            top, text="退出程序", command=self._handle_close,
            bg="#dc2626", fg="#ffffff", activebackground="#b91c1c", activeforeground="#ffffff",
            relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9), padx=10, pady=3
        ).pack(side="right", padx=(4, 12), pady=7)
        tk.Button(
            top, text="隐藏控制台", command=self.hide_console,
            bg="#334155", fg="#f8fafc", activebackground="#475569", activeforeground="#ffffff",
            relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9), padx=10, pady=3
        ).pack(side="right", padx=4, pady=7)
        tk.Button(
            top, text="手动唤醒", command=self.on_manual_wake,
            bg="#0284c7", fg="#ffffff", activebackground="#0369a1", activeforeground="#ffffff",
            relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9, "bold"), padx=12, pady=3
        ).pack(side="right", padx=4, pady=7)

        # 音量波形进度条
        self.vol_canvas = tk.Canvas(self.console, height=3, bg="#0f172a", highlightthickness=0)
        self.vol_canvas.pack(fill="x")
        self.vol_bar = self.vol_canvas.create_rectangle(0, 0, 0, 3, fill="#38bdf8", outline="")

        # 主体区：左侧导航栏 + 右侧内容区
        body = tk.Frame(self.console, bg="#0f172a")
        body.pack(fill="both", expand=True)

        sidebar = tk.Frame(body, bg="#162033", width=164)
        sidebar.pack(side="left", fill="y")
        sidebar.pack_propagate(False)

        tk.Label(
            sidebar, text="功能导航", bg="#162033", fg="#64748b",
            font=("Microsoft YaHei UI", 9, "bold"), anchor="w"
        ).pack(fill="x", padx=14, pady=(14, 8))

        self._nav_buttons: Dict[str, tk.Button] = {}
        self._nav_pages: Dict[str, tk.Frame] = {}

        def _make_nav_btn(key: str, text: str) -> tk.Button:
            btn = tk.Button(
                sidebar,
                text=text,
                anchor="w",
                padx=14,
                pady=10,
                relief="flat",
                bd=0,
                cursor="hand2",
                font=("Microsoft YaHei UI", 10, "bold"),
                command=lambda k=key: self._switch_console_page(k),
            )
            btn.pack(fill="x", padx=8, pady=4)
            self._nav_buttons[key] = btn
            return btn

        _make_nav_btn("run", "▶  运行监控与测试")
        self.btn_nav_qa = _make_nav_btn("qa", f"💬  问答对管理 ({len(self.cfg_mgr.data.get('qa_pairs', []))})")

        # 左侧分隔线 + 系统设置快捷入口
        tk.Frame(sidebar, bg="#263449", height=1).pack(fill="x", padx=12, pady=14)
        tk.Button(
            sidebar,
            text="⚙  系统设置",
            anchor="w",
            padx=14,
            pady=9,
            bg="#1e293b",
            fg="#cbd5e1",
            activebackground="#334155",
            activeforeground="#ffffff",
            relief="flat",
            bd=0,
            cursor="hand2",
            font=("Microsoft YaHei UI", 10),
            command=self._open_settings,
        ).pack(fill="x", padx=8, pady=4)

        tk.Label(
            sidebar,
            text="唤醒词 / 视频目录\n全屏开关 / 兜底话术",
            bg="#162033",
            fg="#64748b",
            font=("Microsoft YaHei UI", 8),
            justify="left",
            anchor="w",
        ).pack(fill="x", padx=16, pady=(2, 0))

        # 左侧底部：配置迁移备份（导出 / 导入）
        backup_box = tk.Frame(sidebar, bg="#162033")
        backup_box.pack(side="bottom", fill="x", padx=8, pady=12)
        tk.Frame(backup_box, bg="#263449", height=1).pack(fill="x", padx=4, pady=(0, 10))
        tk.Label(
            backup_box, text="配置备份与迁移", bg="#162033", fg="#64748b",
            font=("Microsoft YaHei UI", 8, "bold"), anchor="w"
        ).pack(fill="x", padx=6, pady=(0, 6))
        tk.Button(
            backup_box, text="📤  导出配置备份", anchor="w", padx=12, pady=6,
            bg="#1e293b", fg="#cbd5e1", activebackground="#334155", activeforeground="#ffffff",
            relief="flat", bd=0, cursor="hand2", font=("Microsoft YaHei UI", 9),
            command=self._export_config_from_console,
        ).pack(fill="x", pady=2)
        tk.Button(
            backup_box, text="📥  导入配置恢复", anchor="w", padx=12, pady=6,
            bg="#1e293b", fg="#38bdf8", activebackground="#334155", activeforeground="#ffffff",
            relief="flat", bd=0, cursor="hand2", font=("Microsoft YaHei UI", 9),
            command=self._import_config_from_console,
        ).pack(fill="x", pady=2)

        # 右侧内容区容器
        self.content_area = tk.Frame(body, bg="#0f172a")
        self.content_area.pack(side="left", fill="both", expand=True)

        # === 页面 1：运行监控与模拟测试 ===
        page_run = tk.Frame(self.content_area, bg="#0f172a")
        self._nav_pages["run"] = page_run

        mid = tk.Frame(page_run, bg="#0f172a")
        mid.pack(fill="both", expand=True, padx=18, pady=(16, 8))

        tk.Label(mid, text="最近识别内容：", bg="#0f172a", fg="#64748b", font=("Microsoft YaHei UI", 9)).pack(anchor="w")
        self.lbl_recognized = tk.Label(
            mid,
            text="等待唤醒词（默认：小智助手）...",
            bg="#0f172a",
            fg="#38bdf8",
            font=("Microsoft YaHei UI", 17, "bold"),
            wraplength=640,
            justify="left",
            anchor="w",
        )
        self.lbl_recognized.pack(fill="x", pady=(6, 14))

        tk.Label(mid, text="执行结果 / 语音回复：", bg="#0f172a", fg="#64748b", font=("Microsoft YaHei UI", 9)).pack(anchor="w")
        self.lbl_feedback = tk.Label(
            mid,
            text="提示：平时可隐藏本控制台，说话时仅在屏幕底部正中间显示字幕并用 AI 语音回复。点击右下角小圆点可随时呼出本窗口。",
            bg="#0f172a",
            fg="#94a3b8",
            font=("Microsoft YaHei UI", 10),
            wraplength=640,
            justify="left",
            anchor="w",
        )
        self.lbl_feedback.pack(fill="x", pady=(6, 0))

        bottom = tk.Frame(page_run, bg="#1e293b")
        bottom.pack(fill="x", side="bottom")

        tk.Label(bottom, text="模拟指令/提问:", bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 9)).pack(side="left", padx=(14, 6), pady=10)
        self.var_test = tk.StringVar()
        entry = tk.Entry(
            bottom, textvariable=self.var_test,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 10), relief="flat"
        )
        entry.pack(side="left", fill="x", expand=True, padx=4, pady=10, ipady=4)
        entry.bind("<Return>", lambda _e: self._submit_test())

        tk.Button(
            bottom, text="发送测试", command=self._submit_test,
            bg="#0284c7", fg="#ffffff", activebackground="#0369a1", activeforeground="#ffffff",
            relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9, "bold"), padx=16, pady=5
        ).pack(side="left", padx=(6, 14), pady=8)

        # === 页面 2：问答对管理（支持相似问） ===
        page_qa = tk.Frame(self.content_area, bg="#0f172a")
        self._nav_pages["qa"] = page_qa

        qa_header = tk.Frame(page_qa, bg="#0f172a")
        qa_header.pack(fill="x", padx=14, pady=(12, 6))
        tk.Label(
            qa_header, text="自定义问答对（支持相似问）",
            bg="#0f172a", fg="#f8fafc", font=("Microsoft YaHei UI", 11, "bold")
        ).pack(side="left")
        tk.Label(
            qa_header, text="未命中视频指令与问答对时，自动使用【系统设置】中的兜底话术",
            bg="#0f172a", fg="#94a3b8", font=("Microsoft YaHei UI", 8)
        ).pack(side="right")

        qa_cols = ("question", "similar", "answer")
        self.qa_tree = ttk.Treeview(page_qa, columns=qa_cols, show="headings", height=8, style="Dark.Treeview")
        self.qa_tree.heading("question", text="标准问")
        self.qa_tree.heading("similar", text="相似问（逗号分隔）")
        self.qa_tree.heading("answer", text="回复内容（字幕显示 + AI语音播报）")
        self.qa_tree.column("question", width=110)
        self.qa_tree.column("similar", width=210)
        self.qa_tree.column("answer", width=330)
        self.qa_tree.pack(fill="both", expand=True, padx=14, pady=(0, 8))
        self.qa_tree.bind("<<TreeviewSelect>>", self._on_qa_select)
        self._refresh_qa_tree()

        qa_form = tk.Frame(page_qa, bg="#1e293b", padx=12, pady=10)
        qa_form.pack(fill="x", padx=14, pady=(0, 12))

        self.var_qa_q = tk.StringVar()
        self.var_qa_sim = tk.StringVar()
        self.var_qa_ans = tk.StringVar()

        r_q = tk.Frame(qa_form, bg="#1e293b")
        r_q.pack(fill="x", pady=3)
        tk.Label(r_q, text="标准问:", width=8, anchor="e", bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 9)).pack(side="left")
        tk.Entry(r_q, textvariable=self.var_qa_q, width=18, bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc", relief="flat", font=("Microsoft YaHei UI", 9)).pack(side="left", padx=4, ipady=3)
        tk.Label(r_q, text="相似问(逗号分隔):", bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 9)).pack(side="left", padx=(8, 2))
        tk.Entry(r_q, textvariable=self.var_qa_sim, bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc", relief="flat", font=("Microsoft YaHei UI", 9)).pack(side="left", fill="x", expand=True, padx=4, ipady=3)

        r_a = tk.Frame(qa_form, bg="#1e293b")
        r_a.pack(fill="x", pady=5)
        tk.Label(r_a, text="回复内容:", width=8, anchor="e", bg="#1e293b", fg="#cbd5e1", font=("Microsoft YaHei UI", 9)).pack(side="left")
        tk.Entry(r_a, textvariable=self.var_qa_ans, bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc", relief="flat", font=("Microsoft YaHei UI", 9)).pack(side="left", fill="x", expand=True, padx=4, ipady=3)

        r_btn = tk.Frame(qa_form, bg="#1e293b")
        r_btn.pack(fill="x", pady=(6, 0))
        tk.Label(r_btn, text="点选上方表格中的某一行可直接编辑", bg="#1e293b", fg="#94a3b8", font=("Microsoft YaHei UI", 8)).pack(side="left", padx=4)
        tk.Button(r_btn, text="删除选中", command=self._delete_qa, bg="#dc2626", fg="#ffffff", relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9), padx=10, pady=3).pack(side="right", padx=4)
        tk.Button(r_btn, text="测试这条问答", command=self._test_selected_qa, bg="#334155", fg="#f8fafc", relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9), padx=10, pady=3).pack(side="right", padx=4)
        tk.Button(r_btn, text="添加 / 更新并保存", command=self._save_qa_item, bg="#16a34a", fg="#ffffff", relief="flat", cursor="hand2", font=("Microsoft YaHei UI", 9, "bold"), padx=14, pady=3).pack(side="right", padx=4)

        # 默认选中运行监控页
        self._switch_console_page("run")

        # 启动时默认隐藏控制台
        self.console.withdraw()

    def _switch_console_page(self, page_key: str) -> None:
        """切换控制台左侧导航对应的内容页"""
        for key, frame in self._nav_pages.items():
            if key == page_key:
                frame.pack(fill="both", expand=True)
            else:
                frame.pack_forget()
        for key, btn in self._nav_buttons.items():
            if key == page_key:
                btn.config(bg="#0284c7", fg="#ffffff", activebackground="#0369a1", activeforeground="#ffffff")
            else:
                btn.config(bg="#1e293b", fg="#cbd5e1", activebackground="#334155", activeforeground="#ffffff")

    def open_qa_manager(self) -> None:
        """直接打开控制台并切换到问答对管理页"""
        self.show_console()
        self._switch_console_page("qa")

    def _refresh_qa_tree(self) -> None:
        for item in self.qa_tree.get_children():
            self.qa_tree.delete(item)
        qa_pairs = self.cfg_mgr.data.get("qa_pairs", [])
        for qa in qa_pairs:
            sim = "，".join(qa.get("similar_questions", []))
            self.qa_tree.insert("", "end", values=(qa.get("question", ""), sim, qa.get("answer", "")))
        if hasattr(self, "btn_nav_qa"):
            self.btn_nav_qa.config(text=f"💬  问答对管理 ({len(qa_pairs)})")

    def _on_qa_select(self, _event=None) -> None:
        sel = self.qa_tree.selection()
        if not sel:
            return
        vals = self.qa_tree.item(sel[0], "values")
        if vals and len(vals) >= 3:
            self.var_qa_q.set(vals[0])
            self.var_qa_sim.set(vals[1])
            self.var_qa_ans.set(vals[2])

    def _save_qa_item(self) -> None:
        q = self.var_qa_q.get().strip()
        ans = self.var_qa_ans.get().strip()
        if not q or not ans:
            messagebox.showwarning("提示", "请填写标准问和回复内容", parent=self.console)
            return
        raw_sim = self.var_qa_sim.get().replace("，", ",")
        sims = [s.strip() for s in raw_sim.split(",") if s.strip()]
        qa_list = list(self.cfg_mgr.data.get("qa_pairs", []))
        qa_list = [x for x in qa_list if str(x.get("question", "")).strip() != q]
        qa_list.append({"question": q, "similar_questions": sims, "answer": ans})
        self.cfg_mgr.data["qa_pairs"] = qa_list
        self.cfg_mgr.save()
        self._refresh_qa_tree()
        self.var_qa_q.set("")
        self.var_qa_sim.set("")
        self.var_qa_ans.set("")

    def _delete_qa(self) -> None:
        sel = self.qa_tree.selection()
        if not sel:
            return
        vals = self.qa_tree.item(sel[0], "values")
        if vals:
            target_q = vals[0]
            qa_list = [x for x in self.cfg_mgr.data.get("qa_pairs", []) if str(x.get("question", "")).strip() != target_q]
            self.cfg_mgr.data["qa_pairs"] = qa_list
            self.cfg_mgr.save()
            self._refresh_qa_tree()

    def _test_selected_qa(self) -> None:
        q = self.var_qa_q.get().strip()
        if not q:
            sel = self.qa_tree.selection()
            if sel:
                vals = self.qa_tree.item(sel[0], "values")
                if vals:
                    q = vals[0]
        if q:
            self.on_simulate_text(q)

    def _build_context_menu(self) -> None:
        """构建右键快捷菜单"""
        self.menu = tk.Menu(self.root, tearoff=0)
        self.menu.add_command(label="打开 / 隐藏控制台", command=self.toggle_console)
        self.menu.add_command(label="问答对管理（支持相似问）", command=self.open_qa_manager)
        self.menu.add_command(label="系统设置（唤醒词 / 视频目录 / 兜底话术）", command=self._open_settings)
        self.menu.add_command(label="手动唤醒说话", command=self.on_manual_wake)
        self.menu.add_separator()
        self.menu.add_command(label="退出程序", command=self._handle_close)

    def _show_context_menu(self, event) -> None:
        try:
            self.menu.tk_popup(event.x_root, event.y_root)
        finally:
            self.menu.grab_release()

    def _start_drag_subtitle(self, event) -> None:
        self._drag_offset = (event.x_root - self.root.winfo_x(), event.y_root - self.root.winfo_y())

    def _on_drag_subtitle(self, event) -> None:
        x = event.x_root - self._drag_offset[0]
        y = event.y_root - self._drag_offset[1]
        self.root.geometry(f"+{x}+{y}")

    def _position_subtitle_center(self) -> None:
        """将字幕条自动居中停靠到屏幕底部正中间"""
        self.root.update_idletasks()
        w = self.root.winfo_reqwidth()
        h = self.root.winfo_reqheight()
        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        x = max(20, (sw - w) // 2)
        y = max(20, sh - h - 80)
        self.root.geometry(f"{w}x{h}+{x}+{y}")

    def _show_subtitle(self, main_text: str, main_color: str = "#f8fafc", hint_text: str = "", hint_color: str = "#94a3b8", auto_hide_ms: Optional[int] = None) -> None:
        """在屏幕底部正中间显示字幕，并按需设置自动隐藏定时器"""
        if self._hide_after_id is not None:
            try:
                self.root.after_cancel(self._hide_after_id)
            except Exception:
                pass
            self._hide_after_id = None

        self.lbl_sub_text.config(text=main_text, fg=main_color)
        if hint_text:
            self.lbl_sub_hint.config(text=hint_text, fg=hint_color)
            if not self.lbl_sub_hint.winfo_ismapped():
                self.lbl_sub_hint.pack(pady=(4, 0))
        else:
            self.lbl_sub_hint.pack_forget()

        self.root.deiconify()
        self._position_subtitle_center()

        if auto_hide_ms and auto_hide_ms > 0:
            self._hide_after_id = self.root.after(auto_hide_ms, self._hide_subtitle)

    def _hide_subtitle(self) -> None:
        self._hide_after_id = None
        self.root.withdraw()

    def toggle_console(self) -> None:
        if self._console_visible:
            self.hide_console()
        else:
            self.show_console()

    def show_console(self) -> None:
        self._console_visible = True
        self.console.deiconify()
        self.console.lift()

    def hide_console(self) -> None:
        self._console_visible = False
        self.console.withdraw()

    def _handle_settings_saved(self) -> None:
        self._refresh_qa_tree()
        self.on_settings_saved()

    def _open_settings(self) -> None:
        parent = self.console if self._console_visible else self.badge
        SettingsDialog(parent, self.cfg_mgr, self._handle_settings_saved, self.on_preview_voice)

    def _export_config_from_console(self) -> None:
        default_name = f"语音助手配置备份_{datetime.datetime.now().strftime('%Y%m%d_%H%M')}.json"
        file_path = filedialog.asksaveasfilename(
            parent=self.console,
            title="导出配置备份（含唤醒词、行业目录、问答对、兜底话术）",
            defaultextension=".json",
            initialfile=default_name,
            filetypes=[("JSON 配置文件", "*.json"), ("所有文件", "*.*")],
        )
        if not file_path:
            return
        try:
            self.cfg_mgr.export_to_file(Path(file_path))
            messagebox.showinfo(
                "导出成功",
                f"配置已完整导出到：\n{file_path}\n\n包含唤醒词、行业目录、问答对及兜底话术。\n更新或迁移软件后，点「导入配置恢复」即可一键还原。",
                parent=self.console,
            )
        except Exception as e:
            messagebox.showerror("导出失败", f"无法导出配置文件：\n{e}", parent=self.console)

    def _import_config_from_console(self) -> None:
        file_path = filedialog.askopenfilename(
            parent=self.console,
            title="选择要导入的配置备份文件",
            filetypes=[("JSON 配置文件", "*.json"), ("所有文件", "*.*")],
        )
        if not file_path:
            return
        try:
            data = self.cfg_mgr.import_from_file(Path(file_path))
            self._refresh_qa_tree()
            self.on_settings_saved()
            wake_str = " / ".join(self.cfg_mgr.get_wake_words())
            ind_cnt = len(data.get("industries", []))
            qa_cnt = len(data.get("qa_pairs", []))
            messagebox.showinfo(
                "导入成功",
                f"配置已成功恢复并立即生效！\n\n"
                f"• 唤醒词：{wake_str}\n"
                f"• 行业映射：{ind_cnt} 项\n"
                f"• 自定义问答对：{qa_cnt} 条\n"
                f"• 视频总目录：{data.get('video_root_dir', '')}",
                parent=self.console,
            )
        except Exception as e:
            messagebox.showerror("导入失败", f"配置文件读取失败，请确认文件格式正确：\n{e}", parent=self.console)

    def _submit_test(self) -> None:
        text = self.var_test.get().strip()
        if not text:
            return
        self.var_test.set("")
        self.on_simulate_text(text)

    def _handle_close(self) -> None:
        self.on_close()
        self.root.destroy()

    # 以下方法支持跨线程安全调用（通过 root.after 调度到主线程）
    def update_status(self, state: str, message: str) -> None:
        def _do():
            color, _ = STATE_STYLES.get(state, ("#94a3b8", state))
            self.dot_canvas.itemconfig(self.dot_id, fill=color)
            self.badge_canvas.itemconfig(self.badge_dot, fill=color)
            self.lbl_state.config(text=message)

            if state == "loading":
                self._show_subtitle(message, main_color="#fbbf24", hint_text="离线模型加载完成后将自动隐藏，不遮挡屏幕")
            elif state == "listening":
                self.lbl_recognized.config(text="正在聆听，请说出指令...", fg="#38bdf8")
                self._show_subtitle("正在聆听，请说话...", main_color="#38bdf8")
            elif state == "recognizing":
                self._show_subtitle("正在识别...", main_color="#c084fc")
            elif state == "error":
                self._show_subtitle(message, main_color="#f87171", auto_hide_ms=8000)
            elif state == "idle":
                # 首次加载完成进入待机时短暂提示后自动隐去；若正在显示识别结果则保持原定时隐藏
                if "待机监听中" in message and self.lbl_sub_text.cget("text").startswith("正在加载"):
                    wake_str = " / ".join(self.cfg_mgr.get_wake_words())
                    self._show_subtitle(
                        f"已就绪，请喊「{wake_str}」",
                        main_color="#4ade80",
                        hint_text="点击屏幕右下角小圆点可打开控制台或设置",
                        auto_hide_ms=3500,
                    )
                elif self.lbl_sub_text.cget("text") in ("正在聆听，请说话...", "正在识别..."):
                    self._hide_subtitle()

        self.root.after(0, _do)

    def update_recognized_text(self, text: str, feedback: str, ok: bool) -> None:
        def _do():
            now_str = datetime.datetime.now().strftime("%H:%M:%S")
            self.lbl_recognized.config(text=text, fg="#f8fafc")
            self.lbl_feedback.config(
                text=f"[{now_str}] {feedback}",
                fg="#4ade80" if ok else "#fbbf24",
            )
            # 在屏幕底部正中间大号显示语音识别文字，若干秒后自动隐藏
            self._show_subtitle(
                main_text=text,
                main_color="#ffffff",
                hint_text=feedback,
                hint_color="#4ade80" if ok else "#fbbf24",
                auto_hide_ms=self.auto_hide_ms,
            )

        self.root.after(0, _do)

    def update_volume(self, level: float) -> None:
        def _do():
            if not self._console_visible:
                return
            w = self.vol_canvas.winfo_width()
            bar_w = int(w * max(0.0, min(1.0, level)))
            self.vol_canvas.coords(self.vol_bar, 0, 0, bar_w, 4)

        self.root.after(0, _do)

    def show_info(self, title: str, msg: str) -> None:
        self.root.after(0, lambda: messagebox.showinfo(title, msg))

    def run(self) -> None:
        self.root.mainloop()
