"""Diagnostics and fixed repair actions, independent of any selected repository."""
from dataclasses import dataclass
from pathlib import Path
import os
import shutil
import subprocess

from .build import DOCKER, IMAGES

DOCKERFILE = Path(__file__).resolve().parents[2] / "infra/local-execution/Dockerfile"

LINKS = {"git": "https://git-scm.com/download/win",
         "docker": "https://www.docker.com/products/docker-desktop/",
         "cache": "https://maven.apache.org/plugins/maven-dependency-plugin/go-offline-mojo.html"}


@dataclass(frozen=True)
class Check:
    key: str
    name: str
    ok: bool
    info: str
    fixable: bool = False


def invoke(args, timeout=12, data=None):
    options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
    try:
        p = subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           timeout=timeout, **options)
        return p.returncode == 0, p.stdout.decode("utf8", "replace").strip()
    except (OSError, subprocess.TimeoutExpired) as exc:
        return False, type(exc).__name__


def docker_ready():
    ok, info = invoke([*DOCKER, "info", "--format", "{{.OSType}} {{.ServerVersion}}"])
    return ok and info.startswith("linux "), info


def image_exists(tag):
    ok, info = invoke([*DOCKER, "image", "inspect", tag, "--format", "{{.Id}}"])
    return ok and info.startswith("sha256:")


def check(cache=None):
    ok, info = invoke(["git", "--version"])
    yield Check("git", "Git", ok, info if ok else "安装 Git 并重启执行器")
    cli = shutil.which("docker") is not None
    ready, engine = docker_ready() if cli else (False, "")
    yield Check("docker", "Docker Linux 引擎", ready, engine if ready else
                "请启动 Docker Desktop 并切换到 Linux 容器" if cli else "请安装 Docker Desktop")
    names = {"pytest": "Python / C++", "maven": "Java 21 / Maven", "frontend": "Node.js 24"}
    for key, label in names.items():
        present = ready and image_exists(IMAGES[key])
        yield Check(key, label, present, IMAGES[key] if present else
                    ("可自动准备本机镜像" if ready else "请先解决 Docker 问题"), ready and not present)
    path = cache or Path.home() / ".m2/repository"
    ok = ((path / "org/apache/maven").is_dir() and not (path / "settings.xml").exists()
          and not (path / ".git").exists())
    yield Check("cache", "Maven 离线缓存", ok, "目录可用，具体依赖由项目测试验证" if ok
                else "请选择不含认证信息的独立 Maven 缓存目录")
    free = shutil.disk_usage(Path.home()).free
    yield Check("space", "用户目录磁盘", free >= 2**31, f"可用 {free / 2**30:.1f} GiB，建议至少 2 GiB")


def repair(keys, notify=lambda text: None):
    allowed = {"pytest", "maven", "maven8", "gradle", "frontend"}
    if not keys or not set(keys) <= allowed:
        raise ValueError("仅支持修复列出的工具链")
    if not docker_ready()[0]:
        raise RuntimeError("请先启动 Docker Linux 引擎")
    for key in dict.fromkeys(keys):
        target = IMAGES[key]
        if image_exists(target):
            continue
        notify("正在准备 " + target)
        if key == "pytest":
            ok, _ = invoke([*DOCKER, "build", "--pull=false", "-t", target, "-"], 900, DOCKERFILE.read_bytes())
        else:
            ok, _ = invoke([*DOCKER, "pull", target], 900)
        if not ok or not image_exists(target):
            raise RuntimeError(f"{target} 准备失败，请检查镜像源、磁盘与 Docker 网络后重试")
    checks = list(check())
    if "gradle" in keys:
        checks.append(Check("gradle", "Gradle 8 / Java 21", image_exists(IMAGES["gradle"]), IMAGES["gradle"]))
    if "maven8" in keys:
        checks.append(Check("maven8", "旧版 Java 8", image_exists(IMAGES["maven8"]), IMAGES["maven8"]))
    return checks


def dialog(app):
    import tkinter as tk
    import webbrowser
    from tkinter import ttk, messagebox

    popup = tk.Toplevel(app.root)
    popup.title("检查本机运行环境")
    popup.geometry("810x440")
    table = ttk.Treeview(popup, columns=("item", "status", "detail"), show="headings", height=9)
    for key, label, width in (("item", "组件", 160), ("status", "状态", 95), ("detail", "说明", 515)):
        table.heading(key, text=label)
        table.column(key, width=width)
    table.pack(fill="both", expand=True, padx=14, pady=12)
    bar = ttk.Frame(popup, padding=10)
    bar.pack(fill="x")
    hint = tk.StringVar(value="正在检测…")
    ttk.Label(popup, textvariable=hint, padding=10).pack(anchor="w")
    missing = []

    def display(rows):
        if not popup.winfo_exists():
            return
        table.delete(*table.get_children())
        missing.clear()
        for row in rows:
            table.insert("", "end", values=(row.name, "通过" if row.ok else "待处理", row.info))
            if row.fixable:
                missing.append(row.key)
        hint.set("全部通过" if all(r.ok for r in rows) else "只需准备所用工具链。系统软件请使用官方安装入口。")

    def refresh():
        if not app.busy:
            app.work(lambda: list(check()), display, "正在检测运行环境…")

    def fix():
        if app.busy or not missing:
            hint.set("当前没有可自动准备的镜像，请检查引擎并刷新")
            return
        selected = missing.copy()
        if messagebox.askokcancel("确认下载", "仅安装缺失的 Docker 工具链，可能下载数 GB 数据。\n"
                                  + "\n".join(IMAGES[k] for k in selected), parent=popup):
            hint.set("正在准备工具链，请稍候")
            app.work(lambda: repair(selected, app.notify), display, "正在准备运行环境…")
    for label, fn in (("重新检测", refresh), ("一键准备缺失镜像", fix),
                      ("安装 Git", lambda: webbrowser.open(LINKS["git"])),
                      ("安装 Docker", lambda: webbrowser.open(LINKS["docker"])),
                      ("Maven 离线指南", lambda: webbrowser.open(LINKS["cache"]))):
        ttk.Button(bar, text=label, command=fn).pack(side="left", padx=4)
    refresh()
