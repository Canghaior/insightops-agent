"""Opt-in signed Windows update feed. Only a fixed installer name may be staged."""
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
from threading import Thread
from urllib.parse import urlsplit

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
import requests

from . import checkpoint
from .cloud import canonical

VERSION = "1.1.0"
PUBLIC = "309311a82ac086cf55e086b6afa25ca9f74f4b1a3bcf6c6d6195b73df673d1c7"
INSTALLER = "InsightOps-Setup.exe"
MANIFEST = "desktop-update.json"
HOME = Path.home() / ".insightops" / "updates"
MAX_SIZE = 128 * 1024**2


def version(text):
    if not isinstance(text, str) or not re.fullmatch(r"(?:0|[1-9]\d{0,4})(?:\.(?:0|[1-9]\d{0,4})){2}", text, re.ASCII):
        raise ValueError("无效的客户端版本")
    return tuple(map(int, text.split(".")))


def verify(packet):
    try:
        release = packet["release"]
        sig = base64.b64decode(packet["signature"], validate=True)
        Ed25519PublicKey.from_public_bytes(bytes.fromhex(PUBLIC)).verify(sig, canonical(release))
        if (set(packet) != {"release", "signature"} or set(release) != {"file", "version", "size", "sha256"}
                or release["file"] != INSTALLER or type(release["size"]) is not int
                or not 0 < release["size"] <= MAX_SIZE or not re.fullmatch("[0-9a-f]{64}", release["sha256"])):
            raise ValueError()
        version(release["version"])
        return release
    except (KeyError, ValueError, TypeError, InvalidSignature) as exc:
        raise ValueError("更新清单或签名不正确") from exc


def channel(source):
    if not source or source.startswith(("\\\\", "//")) or any(ord(x) < 32 for x in source):
        raise ValueError("需要本地目录或 HTTPS 地址")
    if Path(source).is_absolute():
        return Path(source).resolve(strict=True)
    url = urlsplit(source)
    if (url.scheme != "https" or not url.hostname or url.username is not None or url.query or url.fragment
            or "\\" in source):
        raise ValueError("仅支持无凭据的 HTTPS 目录")
    return source.rstrip("/")


def chunks(base, name, limit):
    def bounded(stream):
        size = 0
        for data in stream:
            size += len(data)
            if size > limit:
                raise ValueError("下载超过清单上限")
            yield data
    if isinstance(base, Path):
        path = base / name
        if not path.is_file() or path.is_symlink():
            raise ValueError("更新目录缺少文件")
        with path.open("rb") as stream:
            yield from bounded(iter(lambda: stream.read(65536), b""))
    else:
        with requests.Session() as session:
            session.trust_env = False
            with session.get(base + "/" + name, stream=True, allow_redirects=False, timeout=(5, 20)) as res:
                if res.status_code != 200:
                    raise ValueError("更新源访问失败")
                yield from bounded(res.iter_content(65536))


def valid(path, release):
    if not path.is_file() or path.is_symlink() or path.stat().st_size != release["size"]:
        return False
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest() == release["sha256"]


def stage(source, home=HOME):
    import json
    base = channel(source)
    packet = json.loads(b"".join(chunks(base, MANIFEST, 16384)))
    info = verify(packet)
    if version(info["version"]) <= version(VERSION):
        return None
    directory = home / info["version"]
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = directory / INSTALLER
    if not valid(path, info):
        with tempfile.TemporaryDirectory(dir=directory) as tmp:
            partial = Path(tmp) / INSTALLER
            with partial.open("xb") as stream:
                for data in chunks(base, INSTALLER, info["size"]):
                    stream.write(data)
            if not valid(partial, info):
                raise ValueError("安装包校验未通过")
            partial.replace(path)
    return packet


def launch(packet, home=HOME):
    info = verify(packet)
    path = home / info["version"] / INSTALLER
    if version(info["version"]) <= version(VERSION) or not valid(path, info):
        raise ValueError("安装前复核失败，请重新检查更新")
    subprocess.Popen([str(path)], cwd=path.parent)


class UpdateCheck:
    def __init__(self, app):
        self.app = app
        self.settings = HOME / "source.json"
        self.busy = False
        self.source = ""
        self.notice = ""
        try:
            if self.settings.is_file():
                self.source = checkpoint.read(self.settings)["source"]
                if not isinstance(self.source, str):
                    self.source = ""
        except (OSError, KeyError, TypeError, ValueError):
            self.notice = "无法读取更新设置"
        app.root.after(5000, self.tick)

    def tick(self):
        self.app.root.after(6 * 3600000, self.tick)
        if self.source:
            self.check(False)

    def dialog(self):
        from tkinter import simpledialog, messagebox
        src = simpledialog.askstring(f"更新 · 当前 {VERSION}",
            self.notice + "\n填写签名更新目录（HTTPS 或本地绝对路径）。\n"
            "确定后立即检查，启动及每 6 小时自动检查和下载。清空关闭。", initialvalue=self.source)
        if src is None:
            return
        try:
            src = src.strip()
            if src:
                channel(src)
            HOME.mkdir(mode=0o700, parents=True, exist_ok=True)
            checkpoint.write(self.settings, {"source": src})
        except (OSError, ValueError):
            messagebox.showerror("更新设置", "目录或地址无效，或无法保存设置")
            return
        self.source = src
        self.notice = ""
        if src:
            self.check(True)
        else:
            self.app.status.set("已关闭更新检查")

    def check(self, manual):
        from tkinter import messagebox
        source = self.source
        if self.busy:
            if manual:
                self.app.status.set("正在检查更新，请稍后重试")
            return
        self.busy = True

        def finish(result):
            self.busy = False
            if source != self.source:
                if self.source:
                    self.check(True)
                return
            packet, error = result
            self.notice = error or ("已是最新版本" if not packet else "已下载 " + packet["release"]["version"])
            if self.app.busy or self.app.hidden or self.app.cloud:
                if packet:
                    self.app.announce(self.notice + "，请在空闲且未登录时打开更新")
                return
            if not packet:
                if manual:
                    messagebox.showinfo("客户端更新", self.notice)
                return
            if messagebox.askyesno("客户端更新", self.notice + " 并已验签，退出并打开安装向导？"):
                try:
                    launch(packet)
                except (OSError, ValueError):
                    messagebox.showerror("更新失败", "安装包无法启动或复核失败")
                else:
                    self.app.close()

        def worker():
            try:
                result = stage(source), ""
            except Exception as exc:
                result = None, "检查更新失败 · " + (str(exc) if type(exc) is ValueError else type(exc).__name__)
            self.app.events.put((finish, result))
        Thread(target=worker, daemon=True).start()
