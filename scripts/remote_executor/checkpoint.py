"""Small atomic checkpoints. No stored credentials, executable commands or raw API traffic."""
from contextlib import contextmanager
from datetime import datetime, timezone
import json
import os
import uuid

from .cloud import canonical, digest


class Paused(Exception):
    pass


def write(path, data):
    tmp = path.with_name("." + path.name + "." + uuid.uuid4().hex)
    with tmp.open("xb") as stream:
        stream.write(canonical(data))
        stream.flush()
        os.fsync(stream.fileno())
    tmp.replace(path)


def read(path):
    return json.loads(path.read_bytes())


@contextmanager
def exclusive(folder):
    with (folder / "run.lock").open("a+b") as lock:
        lock.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise RuntimeError("此任务正在其他进程运行") from exc
        yield


def status(folder, stage):
    write(folder / "state.json", dict(stage=stage, at=datetime.now(timezone.utc).isoformat()))


@contextmanager
def session(folder, spec, task, resume, notify, pause):
    folder.mkdir(mode=0o700, parents=True, exist_ok=resume)
    if folder.is_symlink():
        raise ValueError("运行目录不能是符号链接")
    with exclusive(folder):
        manifest = folder / "job.json"
        if resume:
            if not manifest.exists() or read(manifest) != spec or read(folder / "task.json") != task:
                raise ValueError("任务、模型、身份、提交或授权参数与断点不一致")
            if (folder / "packet.json").exists():
                raise ValueError("该任务已完成，请直接打开原记录")
        else:
            write(folder / "task.json", task)
            write(manifest, spec)

        def advance(stage):
            if pause and pause.is_set():
                raise Paused("已在安全步骤暂停，可从历史记录继续")
            status(folder, stage)
            notify(stage)

        try:
            yield advance
        except Paused:
            status(folder, "PAUSED")
            raise
        except Exception:
            status(folder, "INTERRUPTED")
            raise
        else:
            status(folder, "FINISHED")


class CachedBuild:
    def __init__(self, builder, folder):
        self.inner = builder
        self.tool = builder.tool
        self.image = builder.image
        pin = folder / "image.json"
        if isinstance(self.image, str):
            if pin.exists() and read(pin) != self.image:
                raise ValueError("测试镜像已经改变，无法继续此断点")
            write(pin, self.image)

    def run(self, files, executable, output):
        if not isinstance(self.image, str):
            return self.inner.run(files, executable, output)
        source = digest(canonical([[key, key in executable, digest(files[key])] for key in sorted(files)]))
        stamp = output / "checkpoint.json"
        result = output / "result.json"
        if stamp.exists():
            saved = read(stamp)
            if (saved["source"] != source or saved["result"] != digest(result.read_bytes())
                    or read(result)["image"] != self.image
                    or read(result)["xmlArchiveSha256"] != digest((output / "junit.tar").read_bytes())
                    or any(name not in ("desktop.png", "mobile.png") or digest((output / name).read_bytes()) != sha
                           for name, sha in read(result).get("screenshots", {}).items())
                    or saved["log"] != digest((output / "build.log").read_bytes())):
                raise ValueError("已完成步骤的输入或证据发生变化，停止续跑")
            return read(result)
        if output.exists():
            output.rename(output.with_name(output.name + ".partial-" + uuid.uuid4().hex))
        value = self.inner.run(files, executable, output)
        if not value.get("invalidEvidence") and value["exitCode"] not in (125, 126, 127, 137):
            write(stamp, dict(source=source, result=digest(result.read_bytes()),
                              log=digest((output / "build.log").read_bytes())))
        return value
