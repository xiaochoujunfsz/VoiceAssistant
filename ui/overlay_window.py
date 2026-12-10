"""桌面置顶悬浮字幕窗与配置管理界面（Tkinter 纯标准库，零额外依赖）"""

import datetime
from pathlib import Path
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from typing import Callable, Dict, List

from core.config_manager import ConfigManager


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
        parent: tk.Tk,
        cfg_mgr: ConfigManager,
        on_saved: Callable[[], None],
    ):
        super().__init__(parent)
        self.title("离线语音助手 - 设置")
        self.geometry("680x560")
        self.configure(bg="#1e293b")
        self.resizable(True, True)
        self.transient(parent)
        self.grab_set()

        self.cfg_mgr = cfg_mgr
        self.on_saved = on_saved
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
            row1, textvariable=self.var_wake, width=38,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 10)
        ).pack(side="left", padx=6, fill="x", expand=True)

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

        # 底部保存/取消按钮
        btn_row = tk.Frame(self, bg="#1e293b")
        btn_row.pack(fill="x", padx=12, pady=10)
        tk.Button(
            btn_row, text="保存并立即生效", command=self._save,
            bg="#16a34a", fg="#ffffff", font=("Microsoft YaHei UI", 10, "bold"),
            relief="flat", padx=18, pady=5
        ).pack(side="right", padx=6)
        tk.Button(
            btn_row, text="取消", command=self.destroy,
            bg="#475569", fg="#f8fafc", font=("Microsoft YaHei UI", 10),
            relief="flat", padx=14, pady=5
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

        # 1. 更新已有行业的目录路径（如果原本在旧总目录下，或用户在手动点击同步按钮时全部切换到新总目录）
        existing_names = set()
        for ind in self.industries_data:
            name = ind.get("name", "").strip()
            existing_names.add(name.lower())
            cur_path = str(ind.get("path", "")).strip()
            cur_norm = str(Path(cur_path)).lower() if cur_path else ""
            if (not silent) or (old_root_norm and cur_norm.startswith(old_root_norm)):
                ind["path"] = str(new_root / name)

        # 2. 自动把新总目录下真实存在的子文件夹补充到列表里（不重复）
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
        # 若同名则覆盖更新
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

    def _save(self) -> None:
        raw_wake = self.var_wake.get().replace("，", ",")
        wake_words = [w.strip() for w in raw_wake.split(",") if w.strip()]
        if not wake_words:
            messagebox.showwarning("提示", "请至少填写一个中文唤醒词", parent=self)
            return

        new_root = self.var_root_dir.get().strip()
        if new_root and self._old_root_dir and str(Path(new_root)).lower() != str(Path(self._old_root_dir)).lower():
            self._sync_root_to_industries(silent=True)

        self.cfg_mgr.data["wake_words"] = wake_words
        self.cfg_mgr.data["kws_threshold"] = round(float(self.var_threshold.get()), 2)
        self.cfg_mgr.data["beep_enabled"] = bool(self.var_beep.get())
        self.cfg_mgr.data["tts_enabled"] = bool(self.var_tts.get())
        self.cfg_mgr.data["video_root_dir"] = new_root
        self.cfg_mgr.data["industries"] = self.industries_data
        self.cfg_mgr.save()

        self.on_saved()
        self.destroy()


class VoiceOverlayWindow:
    """置顶悬浮字幕窗口：在屏幕上实时显示语音识别文字与执行结果"""

    def __init__(
        self,
        cfg_mgr: ConfigManager,
        on_manual_wake: Callable[[], None],
        on_simulate_text: Callable[[str], None],
        on_settings_saved: Callable[[], None],
        on_close: Callable[[], None],
    ):
        self.cfg_mgr = cfg_mgr
        self.on_manual_wake = on_manual_wake
        self.on_simulate_text = on_simulate_text
        self.on_settings_saved = on_settings_saved
        self.on_close = on_close

        self.root = tk.Tk()
        self.root.title("离线语音视频控制助手")
        self.root.configure(bg="#0f172a")
        self.root.attributes("-alpha", float(cfg_mgr.data.get("ui", {}).get("alpha", 0.92)))
        self.always_on_top = bool(cfg_mgr.data.get("ui", {}).get("always_on_top", True))
        self.root.attributes("-topmost", self.always_on_top)

        # 默认停靠屏幕底部居中
        win_w, win_h = 760, 210
        screen_w = self.root.winfo_screenwidth()
        screen_h = self.root.winfo_screenheight()
        pos_x = (screen_w - win_w) // 2
        pos_y = screen_h - win_h - 70
        self.root.geometry(f"{win_w}x{win_h}+{pos_x}+{pos_y}")
        self.root.minsize(560, 175)

        self._history: List[str] = []
        self._build_ui()
        self.root.protocol("WM_DELETE_WINDOW", self._handle_close)

    def _build_ui(self) -> None:
        # 顶部状态与工具栏
        top = tk.Frame(self.root, bg="#1e293b", height=36)
        top.pack(fill="x", side="top")

        self.dot_canvas = tk.Canvas(top, width=14, height=14, bg="#1e293b", highlightthickness=0)
        self.dot_canvas.pack(side="left", padx=(12, 6), pady=10)
        self.dot_id = self.dot_canvas.create_oval(2, 2, 12, 12, fill="#f59e0b", outline="")

        self.lbl_state = tk.Label(
            top, text="正在初始化离线语音引擎...", bg="#1e293b", fg="#f8fafc",
            font=("Microsoft YaHei UI", 10, "bold")
        )
        self.lbl_state.pack(side="left", padx=2)

        # 右侧快捷按钮
        btn_style = {"bg": "#334155", "fg": "#f8fafc", "relief": "flat", "font": ("Microsoft YaHei UI", 9), "padx": 8, "pady": 2}
        tk.Button(top, text="设置", command=self._open_settings, **btn_style).pack(side="right", padx=(4, 10), pady=5)
        self.btn_topmost = tk.Button(
            top, text="已置顶" if self.always_on_top else "未置顶",
            command=self._toggle_topmost, **btn_style
        )
        self.btn_topmost.pack(side="right", padx=4, pady=5)
        tk.Button(
            top, text="手动唤醒", command=self.on_manual_wake,
            bg="#0284c7", fg="#ffffff", relief="flat",
            font=("Microsoft YaHei UI", 9), padx=8, pady=2
        ).pack(side="right", padx=4, pady=5)

        # 音量波形进度条
        self.vol_canvas = tk.Canvas(self.root, height=4, bg="#0f172a", highlightthickness=0)
        self.vol_canvas.pack(fill="x")
        self.vol_bar = self.vol_canvas.create_rectangle(0, 0, 0, 4, fill="#38bdf8", outline="")

        # 中间：大号语音识别文字显示区（核心需求）
        mid = tk.Frame(self.root, bg="#0f172a")
        mid.pack(fill="both", expand=True, padx=16, pady=(8, 4))

        tk.Label(
            mid, text="语音识别内容：", bg="#0f172a", fg="#64748b",
            font=("Microsoft YaHei UI", 9)
        ).pack(anchor="w")

        self.lbl_recognized = tk.Label(
            mid,
            text="等待唤醒词（默认：小智助手）...",
            bg="#0f172a",
            fg="#38bdf8",
            font=("Microsoft YaHei UI", 18, "bold"),
            wraplength=720,
            justify="left",
            anchor="w",
        )
        self.lbl_recognized.pack(fill="x", pady=(2, 4))

        self.lbl_feedback = tk.Label(
            mid,
            text="提示：可说「小智助手，帮我播放医药视频」「打开医药文件夹」「暂停」「全屏」「下一个视频」",
            bg="#0f172a",
            fg="#94a3b8",
            font=("Microsoft YaHei UI", 10),
            wraplength=720,
            justify="left",
            anchor="w",
        )
        self.lbl_feedback.pack(fill="x")

        # 底部：快速文本指令测试栏（方便静音调试或无麦测试）
        bottom = tk.Frame(self.root, bg="#1e293b")
        bottom.pack(fill="x", side="bottom", padx=0, pady=0)

        tk.Label(
            bottom, text="模拟指令:", bg="#1e293b", fg="#94a3b8",
            font=("Microsoft YaHei UI", 9)
        ).pack(side="left", padx=(10, 4), pady=6)

        self.var_test = tk.StringVar()
        entry = tk.Entry(
            bottom, textvariable=self.var_test,
            bg="#0f172a", fg="#f8fafc", insertbackground="#f8fafc",
            font=("Microsoft YaHei UI", 9), relief="flat"
        )
        entry.pack(side="left", fill="x", expand=True, padx=4, pady=6)
        entry.bind("<Return>", lambda e: self._submit_test())

        tk.Button(
            bottom, text="发送测试", command=self._submit_test,
            bg="#334155", fg="#f8fafc", relief="flat",
            font=("Microsoft YaHei UI", 9), padx=10
        ).pack(side="left", padx=(4, 10), pady=5)

    def _toggle_topmost(self) -> None:
        self.always_on_top = not self.always_on_top
        self.root.attributes("-topmost", self.always_on_top)
        self.btn_topmost.config(text="已置顶" if self.always_on_top else "未置顶")
        self.cfg_mgr.data.setdefault("ui", {})["always_on_top"] = self.always_on_top
        self.cfg_mgr.save()

    def _open_settings(self) -> None:
        SettingsDialog(self.root, self.cfg_mgr, self.on_settings_saved)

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
            self.lbl_state.config(text=message)
            if state == "listening":
                self.lbl_recognized.config(text="正在聆听，请说出指令...", fg="#38bdf8")

        self.root.after(0, _do)

    def update_recognized_text(self, text: str, feedback: str, ok: bool) -> None:
        def _do():
            now_str = datetime.datetime.now().strftime("%H:%M:%S")
            self.lbl_recognized.config(text=f"“{text}”", fg="#f8fafc")
            self.lbl_feedback.config(
                text=f"[{now_str}] {feedback}",
                fg="#4ade80" if ok else "#fbbf24",
            )

        self.root.after(0, _do)

    def update_volume(self, level: float) -> None:
        def _do():
            w = self.vol_canvas.winfo_width()
            bar_w = int(w * max(0.0, min(1.0, level)))
            self.vol_canvas.coords(self.vol_bar, 0, 0, bar_w, 4)

        self.root.after(0, _do)

    def show_info(self, title: str, msg: str) -> None:
        self.root.after(0, lambda: messagebox.showinfo(title, msg, parent=self.root))

    def run(self) -> None:
        self.root.mainloop()
