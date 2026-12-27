"""Sequential, independent jobs. An identical approved plan resumes the same queue."""
import json
from pathlib import Path
import re
import subprocess
import uuid

from . import build, checkpoint, proposal, runner
from .cloud import canonical, digest
from .local import LocalTask


def load(file):
    if file.stat().st_size > 65536:
        raise ValueError("任务单不能超过 64 KB")
    plan = json.loads(file.read_text(encoding="utf-8-sig"))
    if (not isinstance(plan, dict) or set(plan) - {"tasks", "continueOnFailure", "name"}
            or not isinstance(plan.get("tasks"), list) or not 1 <= len(plan["tasks"]) <= 20
            or type(plan.get("continueOnFailure", False)) is not bool
            or not isinstance(plan.get("name", ""), str)):
        raise ValueError("每个任务单需要 1 至 20 个本机任务")
    for item in plan["tasks"]:
        keys = {"repo", "revision", "tool", "question"}
        if (not isinstance(item, dict) or not keys.issubset(item)
                or set(item) - keys - {"edit", "create", "context", "scope", "attempts",
                                       "regression", "repair_failed", "cache"}
                or any(not isinstance(item[k], str) for k in keys)
                or not re.fullmatch("[0-9a-f]{40}", item["revision"]) or item["tool"] not in build.IMAGES):
            raise ValueError("需要绝对仓库路径、40 位提交、工具链与任务说明，禁止自定义命令")
        LocalTask(item["question"])
        for key in ("repo", "cache"):
            if key in item:
                if not isinstance(item[key], str) or not Path(item[key]).is_absolute():
                    raise ValueError("请使用绝对路径")
                item[key] = str(Path(item[key]).resolve(strict=True))
        for key in ("edit", "create", "context", "scope"):
            paths = item.get(key, [])
            if not isinstance(paths, list) or not all(isinstance(p, str) for p in paths):
                raise ValueError("路径必须为字符串数组")
            build.scopes(paths)
        count = item.get("attempts", 1)
        if (type(count) is not int or count not in (1, 2, 3)
                or any(type(item.get(flag, False)) is not bool for flag in ("regression", "repair_failed"))
                or (item.get("regression") and (item.get("repair_failed") or item["tool"] == "browser"))
                or (not assisted(item) and (count > 1 or any(item.get(x) for x in
                    ("regression", "repair_failed", "context"))))):
            raise ValueError("试改参数无效")
    return plan


def assisted(item):
    return bool(item.get("edit") or item.get("create"))


def calls(plan):
    return sum(t.get("attempts", 1) for t in plan["tasks"] if assisted(t))


def describe(plan):
    return (f"本机独立任务 {len(plan['tasks'])} 个，按顺序运行。相同任务单自动续跑，已完成项跳过。\n"
            f"试改会将需求和授权源码发给 {proposal.MODEL}，最多 {calls(plan)} 次。"
            "上次未收到回执的请求可能重复计费。失败后" +
            ("继续。" if plan.get("continueOnFailure") else "停止。") + "\n" +
            json.dumps(plan, ensure_ascii=False, indent=2))


def run(plan, root, notify=lambda stage: None, pause=None):
    key = digest(canonical([plan, proposal.MODEL]))
    folder = root / "queues" / key
    folder.mkdir(mode=0o700, exist_ok=True, parents=True)
    with checkpoint.exclusive(folder):
        state = folder / "progress.json"
        results = []
        for number, item in enumerate(plan["tasks"], 1):
            if pause and pause.is_set():
                raise checkpoint.Paused("已在安全步骤暂停，重新选择同一任务单即可继续")
            label = f"{number}/{len(plan['tasks'])} "
            session = LocalTask(item["question"], str(uuid.uuid5(uuid.NAMESPACE_URL, f"{key}/{number}")))
            job = root / session.task["id"]
            if job.is_symlink():
                raise ValueError("任务目录不能是符号链接")
            entry = dict(id=job.name, number=number, status="RUNNING")
            results.append(entry)
            checkpoint.write(state, results)
            try:
                if not (job / "packet.json").exists():
                    params = dict(item)
                    params.pop("question")
                    repo, rev = Path(params.pop("repo")), params.pop("revision")
                    if "cache" in params:
                        params["cache"] = Path(params["cache"])
                    if job.exists() and not (job / "job.json").exists():
                        with checkpoint.exclusive(job):
                            if any(p.name not in {"task.json", "run.lock"} for p in job.iterdir()):
                                raise ValueError("未完成任务目录存在其他数据")
                        job.rename(folder / ("partial-" + uuid.uuid4().hex))
                    runner.execute(session, session.task, repo, rev, folder=job, resume=job.exists(),
                                   pause=pause, progress=lambda s: notify(label + s), **params)
                packet = checkpoint.read(job / "packet.json")
                if (packet["version"] != job.name or packet["identity"] != session.identity()
                        or packet["command"]["sourceRevision"] != item["revision"]
                        or packet["taskSha256"] != digest(canonical(session.task))):
                    raise ValueError("任务记录无法匹配")
                ok = (bool(packet["patchSha256"] == digest((job / "candidate.patch").read_bytes()))
                      if assisted(item) and (job / "candidate.patch").exists() else
                      not assisted(item) and checkpoint.read(job / "baseline/result.json")["passed"])
                entry.update(status="PASS" if ok else "FAIL")
            except checkpoint.Paused:
                entry.update(status="PAUSED")
                raise
            except (ValueError, OSError, RuntimeError, KeyError, subprocess.SubprocessError) as exc:
                entry.update(status="ERROR", error=str(exc)[:180] if type(exc) in (ValueError, RuntimeError)
                             else type(exc).__name__)
            finally:
                checkpoint.write(state, results)
            notify(label + entry["status"])
            if entry["status"] != "PASS" and not plan.get("continueOnFailure"):
                break
        return results
