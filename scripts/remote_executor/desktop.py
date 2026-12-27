"""Tk desktop for a signed-in operator. All network and build work runs off the UI thread."""
import json
import os
import uuid
from pathlib import Path
from queue import Empty, Queue
from threading import Event, Thread
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk
from tkinter.scrolledtext import ScrolledText

from . import runner, proposal, history, monitor, tray, checkpoint, environment, batch, workspace
from .local import LocalTask
from .build import Builder, DOCKER, IMAGES, frontend, head, snapshot
from .cloud import Cloud, eligible, uid, digest
from .device import Device
from .updates import UpdateCheck

ROOT = Path.home() / ".insightops" / "remote-runs"
LABEL = dict(CLAIM="已领取", BASELINE="正在执行基线测试", PROPOSE="DeepSeek Pro 正在试改",
             TEST="正在执行候选测试", RETRY="正在重试", REVIEW="等待复核", RELEASE="已释放任务")


def fields(value):
    return [p.strip() for p in value.split(";") if p.strip()]


class Desktop:
    def __init__(self, root):
        self.root = root
        root.title("InsightOps   /   桌面工程执行器")
        root.geometry("940x750")
        root.minsize(760, 610)
        root.protocol("WM_DELETE_WINDOW", self.close)
        self.events = Queue()
        self.pause = Event()
        self.icon = self.watching = None
        self.hidden = False
        self.running_job = False
        self.monitor_text = tk.StringVar(value="未监控")
        self.busy = False
        self.cloud = self.device = self.folder = self.task = self.preview_hash = None
        self.status = tk.StringVar(value="请使用工作台账号连接")
        bar = ttk.Frame(root, padding=(14, 8))
        bar.pack(fill="x")
        self.button(bar, "环境检测与修复", lambda: environment.dialog(self))
        self.updates = UpdateCheck(self)
        self.button(bar, "更新", self.updates.dialog)
        for name, fn in (("任务历史与续跑", self.history_window), ("暂停任务", self.request_pause),
                         ("站点监控", self.watch), ("收至托盘", self.background)):
            ttk.Button(bar, text=name, command=fn).pack(side="left", padx=3)
        ttk.Label(bar, textvariable=self.monitor_text).pack(side="right")
        self.page = ttk.Frame(root, padding=18)
        self.page.pack(fill="both", expand=True)
        ttk.Label(root, textvariable=self.status, padding=(18, 10), foreground="#095f74").pack(fill="x")
        self.form()
        root.after(80, self.poll)

    def notify(self, text):
        self.events.put((self.status.set, LABEL.get(text, text)))

    def request_pause(self):
        if self.running_job:
            self.pause.set()
            self.status.set("本步骤结束后暂停，请勿关闭程序")
        else:
            self.status.set("当前没有可暂停的 Agent 任务")

    def restore(self):
        self.hidden = False
        self.root.deiconify()
        self.root.lift()

    def background(self):
        def ready():
            self.hidden = True
            self.root.withdraw()
        if self.icon and self.icon.visible:
            ready()
            return
        try:
            self.icon = tray.start(self.events, self.restore, self.request_pause, self.close)
            self.icon.on_ready = ready
        except (ImportError, OSError):
            self.status.set("托盘组件不可用，请安装 pystray 和 Pillow 或使用 Windows 安装包")
            self.restore()

    def announce(self, text):
        if self.hidden and self.icon and self.icon.visible:
            try:
                self.icon.notify(text, "InsightOps")
            except Exception:
                self.restore()

    def watch(self):
        if self.watching:
            self.watching.set()
            self.watching = None
            self.monitor_text.set("已停止监控")
            return
        site = simpledialog.askstring("匿名站点监控", "每分钟匿名检查一次。再次点击停止。\n请输入站点根地址",
                                      initialvalue=self.cloud.origin if self.cloud else "http://127.0.0.1:18080")
        if not site:
            return
        try:
            Cloud(site).close()
        except ValueError as exc:
            self.status.set(str(exc))
            return
        self.watching = stop = Event()
        self.monitor_text.set("检查中…")
        def receive(pair):
            if self.watching is not stop:
                return
            state, sample = pair
            self.monitor_text.set({"OK":"站点正常", "FAILED":"检查异常", "ALERT":"连续异常", "RECOVERED":"已恢复"}[state])
            if state in ("ALERT", "RECOVERED"):
                self.root.bell()
                self.announce(self.monitor_text.get())
            if sample["issues"]:
                self.status.set(" · ".join(sample["issues"]))
        def check():
            alarm = monitor.Alarm()
            while not stop.is_set():
                sample = monitor.probe(site)
                self.events.put((receive, (alarm.update(sample), sample)))
                stop.wait(60)
        Thread(target=check, daemon=True).start()

    def history_window(self):
        local = self.cloud is None
        root = ROOT.parent / "local-runs" if local else ROOT
        popup = tk.Toplevel(self.root)
        popup.title("本机 Agent 记录" if local else "当前工作区 · 本机执行记录")
        popup.geometry("780x390")
        tree = ttk.Treeview(popup, columns=("at", "state", "name"), show="headings", selectmode="browse")
        for column, label, width in (("at","更新时间",155),("state","进度",150),("name","任务",440)):
            tree.heading(column, text=label)
            tree.column(column, width=width)
        tree.pack(fill="both", expand=True, padx=12, pady=10)
        identity = {"origin":"local"} if local else self.cloud.identity()
        rows = {}
        def refresh():
            tree.delete(*tree.get_children())
            rows.clear()
            for at, phase, title, folder in history.records(root, identity):
                rows[tree.insert("", "end", values=(at, phase, title))] = folder
        def select():
            if local != (self.cloud is None):
                popup.destroy()
                return
            if self.busy or not tree.selection() or (self.device and self.device.version):
                self.status.set("请选择任务，当前执行结束并释放后才能切换")
                return
            folder = rows[tree.selection()[0]]
            popup.destroy()
            if local:
                self.agent_form()
            if (folder / "packet.json").exists():
                if (folder / "job.json").is_file():
                    self.repo.set(checkpoint.read(folder / "job.json")["repo"])
                self.preview(folder)
            else:
                self.continue_task(folder)
        actions = ttk.Frame(popup, padding=8)
        actions.pack(fill="x")
        ttk.Button(actions, text="刷新", command=refresh).pack(side="left")
        ttk.Button(actions, text="打开结果 / 继续未完成任务", command=select).pack(side="right")
        tree.bind("<Double-1>", lambda _: select())
        refresh()

    def continue_task(self, folder):
        try:
            loaded = history.load(folder, self.cloud)
            _, job, task = loaded
            if not messagebox.askokcancel("核对原授权后续跑", history.describe(folder, job, task)):
                return
            if (job["edit"] or job["create"]) and not self.authorize_model(allow_empty=True):
                return
            if job.get("cache"):
                self.cache.set(job["cache"])
            self.repo.set(job["repo"])
            self.tool.set(job["tool"])
            self.edit.set(";".join(job["edit"]))
            self.context.set(";".join(job["context"]))
            self.create.set(";".join(job["create"]))
            self.fix.set(job["repair_failed"])
            self.limit.set(str(job["attempts"]))
            self.regression.set(job["regression"])
            if not self.cloud:
                self.question.set(task["fields"]["question"])
                self.planned.set(job.get("planned", False))
                self.paths.set(";".join(job.get("scope", ())))
        except (KeyError, ValueError, OSError, TypeError):
            self.status.set("断点信息损坏或工作区、模型不符，无法继续")
            return
        def run():
            if self.device:
                self.device.progress("CLAIM", task["id"])
            try:
                history.resume(folder, loaded, self.device.progress if self.device else self.notify, self.pause)
                if self.device:
                    self.device.progress("REVIEW")
                return folder
            except Exception:
                if self.device:
                    self.device.progress("RELEASE")
                raise
        self.run_job(run)

    def run_job(self, fn):
        self.folder = None
        self.pause.clear()
        self.running_job = True
        self.work(fn, self.preview, "正在执行工程任务…")

    def poll(self):
        try:
            while True:
                fn, arg = self.events.get_nowait()
                fn(arg)
        except Empty:
            pass
        self.root.after(80, self.poll)

    def work(self, job, done, text="正在读取…"):
        if self.busy:
            return
        self.busy = True
        self.status.set(text)
        def finish(pair):
            self.busy = False
            if self.running_job:
                self.running_job = False
                self.announce(pair[1] or "任务已结束，请打开窗口复核结果")
            value, err = pair
            if err:
                self.status.set(err)
                if not self.hidden and not err.startswith("已在安全步骤暂停"):
                    messagebox.showerror("操作未完成", err)
            else:
                self.status.set("已完成")
                done(value)
        def run():
            try:
                value = job()
            except Exception as exc:
                err = str(exc) if type(exc) in (ValueError, RuntimeError, checkpoint.Paused) else type(exc).__name__
                self.events.put((finish, (None, err[:260])))
            else:
                self.events.put((finish, (value, "")))
        Thread(target=run, daemon=True).start()

    def button(self, parent, title, fn):
        ttk.Button(parent, text=title, command=lambda: None if self.busy else fn()).pack(side="left", padx=4)

    def line(self, title=""):
        row = ttk.Frame(self.page)
        row.pack(fill="x", pady=4)
        if title:
            ttk.Label(row, text=title, width=14).pack(side="left")
        return row

    def entry(self, title, value="", secret=False, browse=False, action=None):
        row = self.line(title)
        var = tk.StringVar(value=value)
        ttk.Entry(row, textvariable=var, show="*" if secret else "").pack(side="left", fill="x", expand=True)
        if browse:
            self.button(row, "浏览", lambda: var.set(filedialog.askdirectory() or var.get()))
        if action:
            self.button(row, *action)
        return var

    def heading(self, title):
        for w in self.page.winfo_children():
            w.destroy()
        ttk.Label(self.page, text=title, font=("Microsoft YaHei UI", 16, "bold")).pack(anchor="w", pady=(0, 8))

    def form(self):
        self.status.set("请使用工作台账号连接，或选择免登录本机测试")
        self.heading("连接工作台")
        self.site = self.entry("站点", "https://insightops.canghaior.com")
        self.user = self.entry("用户名", "alpha-owner")
        self.password = self.entry("密码", secret=True)
        self.mfa = self.entry("动态码（可选）", secret=True)
        self.name = self.entry("设备名", "我的电脑")
        actions = self.line()
        self.button(actions, "登录并连接", self.connect)
        self.button(actions, "免登录 · 本机测试", self.local_form)
        self.button(actions, "免登录 · Agent 编程", self.agent_form)
        ttk.Label(self.page, text="仅连接你信任的站点。密码不会保存到磁盘。").pack(anchor="w", pady=12)

    def agent_form(self):
        self.password.set("")
        self.mfa.set("")
        self.folder = None
        self.heading("本机 Agent   /   DeepSeek Pro")
        self.status.set("不连接工作台 · 确认后仅发送任务和授权源码到 DeepSeek")
        self.question = self.entry("编程需求")
        self.scope()
        row = self.line()
        self.button(row, "检查并试改", self.start)
        self.button(row, "批量任务 / 续跑", self.batch_dialog)
        self.button(row, "生成交付包", self.review_branch)
        self.button(row, "打开本机记录", self.open_record)
        self.button(row, "创建本机分支", self.branch)
        self.button(row, "返回登录", self.form)
        self.text = ScrolledText(self.page, wrap="word", height=9, padx=10, pady=8)
        self.text.pack(fill="both", expand=True, pady=8)
        self.show("仅在隔离副本中改动。可以同时指定多个模块的可改路径和新文件路径。")

    def analyze(self):
        if not self.repo.get().strip():
            self.status.set("请先选择 Git 仓库")
            return
        repo = Path(self.repo.get()).resolve()
        query = simpledialog.askstring("工程分析", "输入符号、路径或关键词，留空只查看目录与工程清单")
        if query is not None:
            self.work(lambda: workspace.describe(workspace.analyze(repo, query)), self.show, "正在本机检索提交…")

    def review_branch(self):
        from . import handoff
        if not self.folder or not self.repo.get().strip() or not (self.folder / "candidate.patch").exists():
            self.status.set("请先打开已创建本机分支的试改记录")
            return
        name = simpledialog.askstring("本机交付", "填写 PR 的目标分支名称。只生成本地审阅材料，不联网。")
        if name:
            folder, repo = self.folder, Path(self.repo.get()).resolve()
            self.work(lambda: handoff.prepare(repo, folder, name),
                      lambda dest: self.show(str(dest) + "\n\n" + (dest / "review.md").read_text("utf8")))

    def dependencies(self):
        from . import impact
        if not self.repo.get().strip():
            self.status.set("请先选择仓库")
            return
        repo, targets = Path(self.repo.get()).resolve(), fields(self.edit.get())
        query = "" if targets else simpledialog.askstring("依赖与测试", "按关键词查找起点，或返回填写可改文件")
        if query is None:
            return
        def review(result):
            self.show(impact.display(result))
            if result["context"] and messagebox.askyesno("关联路径", "将建议只读路径填入表单？执行前请核对，尚未向模型发送。"):
                self.context.set(";".join(dict.fromkeys(fields(self.context.get()) + result["context"])))
            if result["suggestedScope"] and not self.paths.get() and messagebox.askyesno(
                    "局部构建", "填入建议构建范围？动态引用和资源可能遗漏，选否仍构建全仓。"):
                self.paths.set(";".join(result["suggestedScope"]))
        self.work(lambda: impact.trace(repo, targets, query), review, "正在本机分析静态依赖…")

    def batch_dialog(self):
        name = filedialog.askopenfilename(title="选择本机任务单", filetypes=[("任务单", "*.json")])
        if not name:
            return
        try:
            plan = batch.load(Path(name))
        except (ValueError, OSError) as exc:
            messagebox.showerror("任务单无效", str(exc)[:240])
            return
        popup = tk.Toplevel(self.root)
        popup.title("核对每项授权后再执行")
        popup.transient(self.root)
        popup.grab_set()
        view = ScrolledText(popup, width=85, height=26, wrap="word")
        view.insert("1.0", batch.describe(plan))
        view.configure(state="disabled")
        view.pack(fill="both", expand=True)

        def start():
            popup.destroy()
            if self.busy or (batch.calls(plan) and not self.authorize_model()):
                return
            self.folder = None
            self.pause.clear()
            self.running_job = True
            def done(rows):
                self.show("请在任务历史中逐项复核。\n" + json.dumps(rows, ensure_ascii=False, indent=2))
                self.status.set(f"通过 {sum(r['status'] == 'PASS' for r in rows)} / {len(plan['tasks'])} 项")
            self.work(lambda: batch.run(plan, ROOT.parent / "local-runs", self.notify, self.pause),
                      done, "正在执行任务单…")
        ttk.Button(popup, text="按以上范围执行或续跑", command=start).pack(pady=8)

    def authorize_model(self, allow_empty=False):
        if proposal.configured_key(False):
            return True
        choice = messagebox.askyesnocancel("DeepSeek Pro",
            "从自己信任的 InsightOps 安装目录中选择 .env 读取 DEEPSEEK_API_KEY？\n"
            "选择“否”手动输入。密钥只留在本次进程内，不会写入任务记录。")
        if choice is None:
            return False
        if choice:
            filename = filedialog.askopenfilename(title="选择自己的 InsightOps 配置", filetypes=[("配置", ".env"), ("所有文件", "*")])
            if not filename:
                return False
            try:
                key = proposal.read_key(Path(filename))
            except (ValueError, OSError):
                key = ""
            if not key:
                self.status.set("配置文件没有可用的 DEEPSEEK_API_KEY")
                return False
        else:
            tip = "输入 API Key，退出后清除" + ("。留空仅复用已有结果" if allow_empty else "")
            key = simpledialog.askstring("DeepSeek Pro", tip, show="*")
        if key is None:
            return False
        proposal.session_key = key.strip()
        return bool(proposal.session_key or allow_empty)

    def local_form(self):
        self.password.set("")
        self.mfa.set("")
        self.heading("免登录   /   本机测试")
        self.status.set("本机模式 · 不连接工作台，不调用模型")
        self.repo = self.entry("Git 仓库", browse=True)
        self.tools()
        self.cache = self.entry("构建缓存", str(Path.home() / ".m2/repository"), browse=True)
        ttk.Label(self.page, text="仅在断网 Docker 容器运行可信工程已提交的测试。结果保存在本机。").pack(anchor="w", pady=10)
        actions = self.line()
        self.button(actions, "运行测试", self.local_test)
        self.button(actions, "返回登录", self.form)
        self.text = ScrolledText(self.page, wrap="word", height=10)
        self.text.pack(fill="both", expand=True, pady=12)
        self.show("")

    def tools(self):
        row = self.line("工具链")
        self.tool = ttk.Combobox(row, state="readonly", values=tuple(
            k for k in IMAGES if self.cloud is None or k != "maven8"))
        self.tool.pack(side="left", expand=True, fill="x")
        self.tool.current(0)
        self.button(row, "准备前端依赖", self.prepare_frontend)
        if self.cloud is None:
            self.paths = self.entry("构建范围（可选）")
            self.button(row, "工程分析", self.analyze)

    def prepare_frontend(self):
        if not self.repo.get().strip():
            self.status.set("请先选择前端 Git 仓库")
            return
        repo = Path(self.repo.get()).resolve()
        if not messagebox.askokcancel("准备前端依赖", f"{repo}\n仅根据已提交的 npm 清单与锁文件下载公共依赖，禁用安装脚本。"):
            return
        browser = self.tool.get() == "browser"
        if not browser:
            self.tool.set("frontend")
        scope = fields(self.paths.get()) if self.cloud is None else []
        self.work(lambda: frontend.prepare(snapshot(repo, head(repo), scope)[0], DOCKER, browser),
                  lambda tag: self.status.set("依赖已准备 " + tag), "正在准备 npm 依赖…")

    def local_test(self):
        if not self.repo.get().strip():
            self.status.set("请先选择 Git 仓库根目录")
            return
        repo = Path(self.repo.get()).resolve()
        tool, cache = self.tool.get(), Path(self.cache.get())
        scope = fields(self.paths.get())
        def confirm(rev):
            if not messagebox.askokcancel("确认测试", f"{repo}\n{rev}\n构建范围 {scope or '全仓'}\n仅运行 {tool} 测试？"):
                return
            def check():
                files, executable = snapshot(repo, rev, scope)
                folder = ROOT.parent / "local-checks" / uuid.uuid4().hex
                folder.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                result = Builder(tool, cache, files).run(files, executable, folder)
                (folder / "revision.txt").write_text(rev, encoding="ascii")
                status = "测试通过" if result["passed"] else "测试未通过，请检查 build.log 和用例报告"
                return f"{status}\n\n{runner.describe(result)}\n\n提交 {rev}\n记录 {folder}"
            self.work(check, self.show, "正在本机运行测试…")
        self.work(lambda: head(repo), confirm)

    def connect(self):
        site, name = self.site.get().strip(), self.name.get().strip()
        creds = self.user.get().strip(), self.password.get(), self.mfa.get().strip() or None
        self.password.set("")
        self.mfa.set("")
        def login():
            cloud = Cloud(site)
            try:
                cloud.login(*creds)
                return cloud, Device(cloud, name, self.notify)
            except Exception:
                cloud.close()
                raise
        self.work(login, self.dashboard, "正在登录并登记设备…")

    def dashboard(self, pair):
        self.cloud, self.device = pair
        self.heading("工程任务   /   " + self.name.get())
        row = self.line()
        self.button(row, "刷新报告", self.reports)
        self.button(row, "打开本机记录", self.open_record)
        self.button(row, "断开并退出", self.close)
        self.report = ttk.Combobox(self.line("业务报告"), state="readonly")
        self.report.pack(fill="x")
        self.report.bind("<<ComboboxSelected>>", self.tasks)
        self.choice = ttk.Combobox(self.line("就绪任务"), state="readonly")
        self.choice.pack(fill="x")
        self.choice.bind("<<ComboboxSelected>>", self.choose)
        self.scope()
        row = self.line()
        self.button(row, "检查并执行", self.start)
        self.button(row, "回传已预览的结果", self.send)
        self.button(row, "创建本机分支", self.branch)
        self.button(row, "释放任务", self.release)
        self.text = ScrolledText(self.page, wrap="word", height=9, padx=10, pady=8)
        self.text.pack(fill="both", expand=True, pady=8)
        self.reports()

    def scope(self):
        self.repo = self.entry("Git 仓库", browse=True)
        self.tools()
        self.cache = self.entry("构建缓存", str(Path.home() / ".m2/repository"), browse=True)
        self.edit = self.entry("可改文件", action=("依赖与测试", self.dependencies) if self.cloud is None else None)
        self.create = self.entry("新建文件")
        self.context = self.entry("只读文件")
        options = self.line("最多试改次数")
        self.limit = ttk.Combobox(options, values=("1", "2", "3"), width=4, state="readonly")
        self.limit.current(0)
        self.limit.pack(side="left")
        self.regression = tk.BooleanVar()
        self.fix = tk.BooleanVar()
        self.planned = tk.BooleanVar()
        if self.cloud is None:
            ttk.Checkbutton(options, text="连续规划", variable=self.planned,
                            command=lambda: self.regression.set(False) if self.planned.get() else None).pack(side="left")
        ttk.Checkbutton(options, text="修复已有失败用例", variable=self.fix,
                        command=lambda: self.regression.set(False) if self.fix.get() else None).pack(side="left", padx=6)
        ttk.Checkbutton(options, text="生成隔离回归用例，要求原版失败、候选通过",
                        command=lambda: self.fix.set(False) if self.regression.get() else None,
                        variable=self.regression).pack(side="left", padx=12)
        ttk.Label(self.page, text="路径相对 Git 根目录，用 / 分隔目录，多个文件用分号分隔。").pack(anchor="w")

    def show(self, value):
        self.text.configure(state="normal")
        self.text.delete("1.0", "end")
        self.text.insert("1.0", value)
        self.text.configure(state="disabled")

    def reports(self):
        if self.device.version:
            self.status.set("先回传或释放当前任务")
            return
        self.report.set("")
        self.report["values"] = ()
        self.reset()
        def loaded(items):
            self.rows = [r for r in items if r["reportType"] == "RESEARCH"]
            self.report["values"] = [r["title"] + " · " + r["id"][:8] for r in self.rows]
            self.status.set("请选择报告" if self.rows else "最近 50 份报告没有研究报告")
        self.work(lambda: self.cloud.call("reports?page=0&size=50")["items"], loaded)

    def reset(self):
        self.task = self.folder = self.preview_hash = None
        self.choice.set("")
        self.choice["values"] = ()
        self.edit.set("")
        self.create.set("")
        self.context.set("")
        self.show("")

    def tasks(self, _):
        if self.busy or self.device.version:
            self.report.set("")
            self.status.set("等待操作结束，回传或释放后再切换")
            return
        report = self.rows[self.report.current()]["id"]
        self.reset()
        def loaded(items):
            self.items = items
            self.choice["values"] = [t["fields"]["question"][:80] + " · " + t["id"][:8] for t in items]
            self.status.set("请选择任务" if items else "该报告暂无就绪任务")
        self.work(lambda: eligible(self.cloud.history(report)), loaded)

    def choose(self, _):
        if self.busy or self.device.version:
            self.choice.set("")
            return
        self.task = self.items[self.choice.current()]
        self.folder = None
        self.edit.set("")
        self.create.set("")
        self.context.set("")
        self.tool.set("maven" if self.task.get("engineeringBaselineId") else "pytest")
        self.show(json.dumps(self.task["fields"], ensure_ascii=False, indent=2))

    def start(self):
        local = self.cloud is None
        if not self.repo.get().strip() or (not local and
                (not self.task or self.device.version or not self.choice.get())):
            self.status.set("请选择任务与仓库，先释放已领取的任务")
            return
        try:
            session = LocalTask(self.question.get()) if local else self.cloud
        except ValueError as exc:
            self.status.set(str(exc))
            return
        task = session.task if local else self.task
        repo = Path(self.repo.get()).resolve()
        tool, cache = self.tool.get(), Path(self.cache.get())
        edit, context = fields(self.edit.get()), fields(self.context.get())
        create = fields(self.create.get())
        scope = fields(self.paths.get()) if local else []
        planned = local and self.planned.get()
        if planned and self.regression.get():
            self.status.set("连续规划使用已有测试，请取消生成独立回归用例")
            return
        if local and not (edit or create):
            self.status.set("请先填写可改或新建的文件路径")
            return
        limit = int(self.limit.get()) if edit or create else 1
        regression = bool((edit or create) and self.regression.get())
        fix = bool((edit or create) and self.fix.get())
        folder = (ROOT.parent / "local-runs" if local else ROOT) / uid(task["id"])
        if (folder / "packet.json").exists():
            self.preview(folder)
            return
        def confirm(rev):
            detail = f"{task['fields']['question']}\n{tool} · {repo}\n{rev}\n"
            detail += f"构建范围 {scope or '全仓'}\n"
            detail += (f"将任务和以下文件发给 DeepSeek Pro\n试改 {edit}\n新建 {create}\n只读 {context}"
                       if edit or create else "只跑基线测试")
            if edit or create:
                detail += (f"\n连续规划 {limit} 轮，每轮最多 4 步，共至多 {5*limit} 次模型调用"
                           if planned else f"\n最多调用 {limit} 次，独立回归用例{'开启' if regression else '关闭'}")
                if fix:
                    detail += "\n允许修复已有失败用例，测试文件保持只读。"
            if not messagebox.askokcancel("确认本机执行范围", detail):
                return
            if (edit or create) and not self.authorize_model():
                return
            self.folder = None
            def run():
                if local:
                    runner.execute(session, task, repo, rev, tool, folder, edit, context, cache,
                                   progress=self.notify, attempts=limit, regression=regression, create=create,
                                   repair_failed=fix, pause=self.pause, scope=scope, planned=planned)
                    return folder
                self.device.progress("CLAIM", task["id"])
                try:
                    runner.execute(self.cloud, task, repo, rev, tool, folder, edit, context, cache,
                                   progress=self.device.progress, attempts=limit, regression=regression, create=create,
                                   repair_failed=fix, pause=self.pause)
                    self.device.progress("REVIEW")
                    return folder
                except Exception:
                    self.device.progress("RELEASE")
                    raise
            self.run_job(run)
        self.work(lambda: head(repo), confirm)

    def open_record(self):
        if self.device and self.device.version:
            self.status.set("先回传或释放当前任务")
            return
        root = ROOT if self.cloud else ROOT.parent / "local-runs"
        path = filedialog.askdirectory(initialdir=root if root.is_dir() else Path.home())
        if path:
            if self.cloud:
                self.reset()
            self.preview(Path(path))

    def preview(self, folder):
        self.folder = None
        try:
            raw = (folder / "packet.json").read_bytes()
            packet = json.loads(raw)
            if packet["identity"] != (self.cloud.identity() if self.cloud else {"origin": "local"}):
                raise ValueError()
            patch = folder / "candidate.patch"
            content = patch.read_bytes() if patch.exists() else b""
            if digest(content) != packet["patchSha256"]:
                raise ValueError()
            issue = folder / "issue.txt"
            note = issue.read_text(encoding="utf8") + "\n" if issue.is_file() else ""
            self.show(str(folder) + "\n" + note + json.dumps(packet, ensure_ascii=False, indent=2) + "\n" + content.decode())
            self.preview_hash = digest(raw)
            self.folder = folder
            if not self.cloud:
                self.status.set("已保存在本机，请检查结果和补丁" if content else "没有可交付的补丁，请检查测试与诊断")
                return
            self.status.set("已回传" if (folder / "receipt.json").exists() else "请复核测试结果和补丁，确认后回传")
        except (ValueError, KeyError, OSError, TypeError):
            self.status.set("记录不完整、摘要不符或账号不匹配")

    def approved(self):
        if not self.folder:
            raise ValueError("请先预览执行记录")
        raw = (self.folder / "packet.json").read_bytes()
        if digest(raw) != self.preview_hash:
            raise ValueError("记录已变更，请重新预览")
        return json.loads(raw)

    def send(self):
        if not self.folder or not messagebox.askyesno("发送结果", "向原任务回传上方记录和补丁？"):
            return
        def submit():
            self.approved()
            if self.device.version:
                self.device.progress("REVIEW")
            runner.publish(self.cloud, self.folder)
            if self.device.version:
                self.device.progress("RELEASE")
        self.work(submit, lambda _: self.status.set("结果已回传，云端回执已核对"))

    def branch(self):
        if not self.folder or not self.repo.get().strip() or not (self.folder / "candidate.patch").is_file():
            self.status.set("请打开含补丁的记录并指定仓库")
            return
        repo = Path(self.repo.get()).resolve()
        if messagebox.askyesno("新建分支", f"在 {repo} 新建分支？当前工作目录保持不变。"):
            self.work(lambda: runner.create_branch(repo, self.folder, self.approved()["patchSha256"]),
                      lambda pair: self.status.set("已创建 " + pair[0]))

    def release(self):
        if self.device.version:
            self.work(lambda: self.device.progress("RELEASE"), lambda _: self.reports())

    def close(self):
        if self.busy:
            self.status.set("当前操作结束后可退出")
            return
        if self.watching:
            self.watching.set()
        if self.icon:
            self.icon.stop()
            self.icon = None
        proposal.session_key = ""
        if not self.cloud:
            self.root.destroy()
            return
        def logout():
            for resource in (self.device, self.cloud):
                try:
                    resource.close()
                except Exception:
                    self.notify("连接异常，请在工作台检查并注销当前会话")
        self.work(logout, lambda _: self.root.destroy(), "正在断开设备并注销…")


if __name__ == "__main__":
    os.umask(0o077)
    window = tk.Tk()
    Desktop(window)
    window.mainloop()
