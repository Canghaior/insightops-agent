"""One frozen version, one durable outbox entry. The source checkout is never written."""
from datetime import datetime, timezone
import json
from pathlib import Path
import subprocess
import tempfile
import uuid

import requests

from . import proposal, trial, diagnosis, checkpoint
from .build import Builder, git, head, snapshot, scopes, included
from .cloud import canonical, digest, uid


def describe(result):
    return (f'退出码 {result["exitCode"]}，执行 {result["executed"]}，'
            f'失败或错误 {result["failed"]}，跳过 {result["skipped"]}，'
            f'报告包 SHA256 {result["xmlArchiveSha256"]}')


def check_task(cloud, task):
    actual = cloud.pending(task["reportId"], task["id"])
    if actual != task:
        raise ValueError("远程任务内容已变化")


def save(folder, identity, task, rev, tool, first, second, reason, patch):
    executed = first is not None and first["executed"] > 0
    verified = executed or bool(patch and identity == {"origin": "local"} and second and second["passed"])
    details = []
    if first:
        details.append("基线 " + describe(first))
        if (folder / "baseline/diagnosis.json").is_file():
            details.append(json.loads((folder / "baseline/diagnosis.json").read_bytes())["hint"])
    if second:
        details.append("候选 " + describe(second))
    if reason:
        details.append(reason)
    if (folder / "attempts.json").is_file():
        attempts = json.loads((folder / "attempts.json").read_bytes())
        for row in attempts:
            details.append(f'第 {row["attempt"]} 次请求 {row["requested"]}，返回 {row["returned"]}，'
                           f'估算人民币 {row["estimatedCny"]}。{row["problem"]}')
            if row.get("diagnosis"):
                details.append(row["diagnosis"]["hint"])
        if patch and attempts[-1]["regression"]:
            details.append("独立回归用例已在原提交复现问题，在候选版本通过。用例保留在本机。")
    elif (folder / "model.json").is_file():
        model = json.loads((folder / "model.json").read_bytes())
        details.append(f'请求 {model["requested"]}，返回 {model["returned"]}，'
                       f'估算人民币 {model.get("estimatedCny", "未知")}')
    review = "需维护者复核业务验收条件。未更改原仓库。"
    if patch:
        details.append("候选构建通过，基线实际执行的用例均再次执行。" if executed else
                       "原版编译或收集失败，候选已运行测试并通过，无法逐项对照原版。")
    if not second and not reason:
        details.append("仅验证原提交，未试改。")
    version = uid(task["id"])
    request = str(uuid.uuid5(uuid.NAMESPACE_URL, "insightops:desktop:v1:" + version))
    command = dict(requestId=request, previousVerificationVersionId=None,
                   status="EXECUTED" if verified else "BLOCKED", impact="INCONCLUSIVE",
                   method="桌面执行器 / 断网 Docker / " + tool,
                   environment=first["image"] if first else tool,
                   observation="\n".join(details) if verified else "",
                   limits=review, blocker="" if verified else "\n".join(details)[:1000],
                   executedBy="InsightOps 桌面执行器" if verified else None,
                   executedAt=datetime.now(timezone.utc).isoformat() if verified else None,
                   sourceRevision=rev, candidateRevision="patch sha256 " + digest(patch) if patch else "",
                   unfinished=reason or review, uploadIds=[])
    packet = dict(identity=identity, report=uid(task["reportId"]), version=version,
                  taskSha256=digest(canonical(task)), command=command, patchSha256=digest(patch))
    if patch:
        (folder / "candidate.patch").write_bytes(patch)
    tmp = folder / "packet.tmp"
    tmp.write_bytes(canonical(packet))
    tmp.replace(folder / "packet.json")
    return packet


def execute(cloud, task, repo, rev, tool, folder, edit=(), context=(), cache=None,
            progress=lambda stage: None, attempts=1, regression=False, create=(), repair_failed=False,
            resume=False, pause=None, scope=(), planned=False):
    if planned and (cloud.identity() != {"origin": "local"} or regression or not (edit or create)):
        raise ValueError("连续规划仅供本机试改，使用已提交的测试")
    if attempts not in (1, 2, 3) or ((attempts != 1 or regression) and not (edit or create)):
        raise ValueError("请指定试改范围，尝试次数限 1 到 3 次")
    if repair_failed and regression:
        raise ValueError("修复已有失败与生成回归用例请分开执行")
    if tool == "browser" and regression:
        raise ValueError("浏览器模式使用固定页面步骤，请关闭生成独立回归用例")
    check_task(cloud, task)
    scope = scopes(scope)
    if scope and (not isinstance(cloud.identity(), dict) or cloud.identity().get("origin") != "local"):
        raise ValueError("缩小构建范围仅允许本机任务")
    if any(not included(name, scope) for name in [*create, *edit, *context]):
        raise ValueError("授权文件超出构建范围")
    files, executable = snapshot(repo, rev, scope) if scope else snapshot(repo, rev)
    cloud.check_baseline(task, tool, files)
    chosen = proposal.selection(files, edit, context, create, planned=planned) if edit or create else None
    for name in create:
        path = repo / name
        if path.exists() or path.is_symlink() or not path.resolve().is_relative_to(repo.resolve()):
            raise ValueError("本机已有同名文件或新增路径不属于该仓库")
    spec = dict(repo=str(repo.resolve()), revision=rev, tool=tool, cache=str(cache.resolve()) if cache else None,
                edit=list(edit), context=list(context), create=list(create), modelChoice=proposal.MODEL,
                identity=cloud.identity(), attempts=attempts, regression=regression, repair_failed=repair_failed,
                taskHash=digest(canonical(task)))
    if scope:
        spec["scope"] = list(scope)
    if planned:
        spec["planned"] = True
    with checkpoint.session(folder, spec, task, resume, progress, pause) as advance:
        return _run(cloud, task, repo, rev, tool, folder, [*edit, *create], chosen, files,
                    executable, cache, advance, attempts, regression, repair_failed, planned)


def _run(cloud, task, repo, rev, tool, folder, edit, chosen, files, executable, cache,
         progress, attempts, regression, repair_failed, planned):
    first = second = None
    reason = ""
    patch = b""
    try:
        builder = checkpoint.CachedBuild(Builder(tool, cache, files), folder)
        progress("BASELINE")
        first = builder.run(files, executable, folder / "baseline")
        initial = None
        if not first["passed"]:
            initial = diagnosis.analyze(folder / "baseline", first, chosen or {})
        if initial and not (repair_failed and edit and not regression and
                            diagnosis.can_repair(first, initial, edit, cloud.identity() == {"origin": "local"})):
            reason = "基线失败，未试改。" + initial["hint"]
        elif first["executed"] != len(set(map(tuple, first["cases"]))):
            reason = "基线有重复的用例标识，无法逐项核对，未试改。"
        elif edit:
            def guard(stage):
                check_task(cloud, task)
                if head(repo) != rev:
                    raise ValueError("仓库已更新")
                progress(stage)
            if planned:
                from . import sequence
                second, patch, reason = sequence.run(task, files, executable, builder, folder, chosen,
                                                     edit, first, attempts, guard, initial)
            else:
                second, patch, reason = trial.repair(
                    task, files, executable, builder, folder, chosen, edit, first, attempts, regression, guard,
                    initial=initial)
    except (ValueError, RuntimeError, KeyError, IndexError, TypeError, OSError,
            subprocess.SubprocessError, requests.RequestException) as err:
        # Never forward raw exceptions, headers, local paths or build logs to the cloud.
        reason = f"执行受阻（{type(err).__name__}），请在本机核对环境、授权范围和记录。"
        if type(err) in (ValueError, RuntimeError):
            (folder / "issue.txt").write_text(str(err)[:300], encoding="utf8")
        raise RuntimeError(str(err)[:240] if type(err) in (ValueError, RuntimeError) else reason) from err
    check_task(cloud, task)
    if patch and head(repo) != rev:
        raise ValueError("提交已更新，不能交付旧补丁")
    return save(folder, cloud.identity(), task, rev, tool, first, second, reason, patch)


def publish(cloud, folder):
    if (folder / "receipt.json").exists():
        raise ValueError("此目录已有云端回执，无需重发")
    packet = json.loads((folder / "packet.json").read_bytes())
    patch = (folder / "candidate.patch").read_bytes() if (folder / "candidate.patch").exists() else b""
    if digest(patch) != packet["patchSha256"]:
        raise ValueError("本地补丁摘要与待提交记录不符")
    receipt = cloud.submit(packet, patch)
    history = cloud.history(packet["report"])
    if receipt not in history["results"]:
        raise RuntimeError("云端回读未匹配，请使用同一目录重试")
    checkpoint.write(folder / "receipt.json", receipt)
    print("已核对云端回执", uid(receipt["verificationVersionId"]))
    return receipt


def create_branch(repo, folder, approved_hash):
    """Create a new branch with an isolated index. Never move HEAD or overwrite a ref."""
    packet = json.loads((folder / "packet.json").read_bytes())
    patch = (folder / "candidate.patch").read_bytes()
    version = uid(packet["version"])
    rev = packet["command"]["sourceRevision"]
    if not patch or digest(patch) != approved_hash or packet["patchSha256"] != approved_hash:
        raise ValueError("补丁与预览不一致")
    if head(repo) != rev or packet["command"]["candidateRevision"] != "patch sha256 " + approved_hash:
        raise ValueError("基线或候选版本已变化")
    name = "insightops/" + version
    with tempfile.TemporaryDirectory() as tmp:
        index = Path(tmp) / "index"
        git(repo, "read-tree", rev, index=index)
        git(repo, "apply", "--cached", "--whitespace=nowarn", "-", input=patch, index=index)
        tree = git(repo, "write-tree", index=index).decode().strip()
        commit = git(repo, "-c", "user.name=InsightOps Desktop", "-c", "user.email=desktop@insightops.invalid",
                     "commit-tree", tree, "-p", rev, "-m", "Trial for task " + version, index=index).decode().strip()
        try:
            git(repo, "update-ref", "refs/heads/" + name, commit, "0" * 40, stderr=subprocess.PIPE)
        except subprocess.CalledProcessError as error:
            raise ValueError("无法创建分支。请检查同名分支及仓库写入权限。") from error
    return name, commit
