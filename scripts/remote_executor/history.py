"""Read only local job metadata. Every continuation is explicitly reauthorized."""
from datetime import datetime
from pathlib import Path

from .checkpoint import read
from .cloud import canonical, digest, uid
from .local import LocalTask
from .proposal import MODEL
from .runner import execute

STAGES = {"BASELINE": "基线测试", "PROPOSE": "模型请求", "RETRY": "重试", "TEST": "验证候选",
          "INTERRUPTED": "受阻", "PAUSED": "已暂停", "FINISHED": "完成"}


def records(root, identity):
    if not root.is_dir():
        return []
    rows = []
    for folder in root.iterdir():
        if not folder.is_dir() or folder.is_symlink():
            continue
        try:
            state = folder / "state.json"
            done = (folder / "packet.json").is_file()
            entry = read(folder / ("packet.json" if done else "job.json"))
            if entry["identity"] != identity:
                continue
            task = read(folder / "task.json")
            name = str(task["fields"]["question"]).replace("\n", " ")[:80]
            if done:
                phase = "已回传" if (folder / "receipt.json").exists() else (
                    "可复核" if (folder / "candidate.patch").is_file() else "查看结果")
            else:
                step = read(state)["stage"] if state.exists() else "INTERRUPTED"
                phase = STAGES.get(step, step) + " · 未完成"
            stamp = datetime.fromtimestamp((state if state.exists() else folder).stat().st_mtime)
            rows.append((stamp.strftime("%Y-%m-%d %H:%M:%S"), phase, name, folder))
        except (KeyError, TypeError, ValueError, OSError):
            continue
    return sorted(rows, reverse=True)


def load(folder, cloud=None):
    job, task = read(folder / "job.json"), read(folder / "task.json")
    if job["modelChoice"] != MODEL or digest(canonical(task)) != job["taskHash"]:
        raise ValueError("断点的模型或任务不匹配")
    session = cloud or LocalTask(task["fields"]["question"], uid(task["id"]))
    if job["identity"] != session.identity():
        raise ValueError("请使用原工作台和工作区登录")
    if (folder / "packet.json").is_file():
        raise ValueError("已有结果，请直接打开")
    return session, job, task


def describe(folder, job, task):
    detail = [task["fields"]["question"], job["repo"], job["revision"], job["tool"],
              "构建范围 " + str(job.get("scope", "全仓")),
              "试改 " + str(job["edit"]), "新增 " + str(job["create"]), "只读 " + str(job["context"]),
              "离线缓存 " + str(job["cache"]), f"原任务最多 {job['attempts']} 轮 · {MODEL}",
              "将复用已保存的测试和模型结果，尚未完成的步骤可能调用模型。"]
    if job.get("planned"):
        detail.append(f"连续规划，每轮最多 5 次请求，总上限 {job['attempts'] * 5} 次。")
    if any(not (p.parent / "proposal.json").exists() for p in folder.rglob("request.json")):
        detail.append("上次请求没有完整回执。继续将重新请求，可能重复计费。")
    return "\n".join(detail)


def resume(folder, loaded, progress, pause=None):
    session, spec, task = loaded
    return execute(session, task, Path(spec["repo"]), spec["revision"], spec["tool"], folder,
                   spec["edit"], spec["context"], Path(spec["cache"]) if spec["cache"] else None,
                   progress=progress, attempts=spec["attempts"], regression=spec["regression"],
                   create=spec["create"], repair_failed=spec["repair_failed"], resume=True, pause=pause,
                   scope=spec.get("scope", ()), planned=spec.get("planned", False))
