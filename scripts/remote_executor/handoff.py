"""Generate a human-reviewable PR draft from an exact, tested local branch."""
from pathlib import Path
import os
import subprocess
import tempfile
import uuid

from . import build, checkpoint
from .cloud import canonical, digest, uid


def evidence(folder, repo, revision, scope):
    files, modes = build.at_revision(repo, revision, scope)
    source = digest(canonical([[k, k in modes, digest(files[k])] for k in sorted(files)]))
    for path in folder.glob("**/candidate/checkpoint.json"):
        job = path.parent
        saved = checkpoint.read(path)
        if saved["source"] != source:
            continue
        result = checkpoint.read(job / "result.json")
        if result["tool"] == "browser":
            shots = result.get("screenshots", {})
            if (set(shots) != {"desktop.png", "mobile.png"} or
                    any(not (job / key).is_file() or digest((job / key).read_bytes()) != sha
                        for key, sha in shots.items())):
                raise ValueError("浏览器截图缺失或已改变")
        if (result["passed"] and result["executed"] and not result["failed"]
                and digest((job / "result.json").read_bytes()) == saved["result"]
                and digest((job / "build.log").read_bytes()) == saved["log"]
                and digest((job / "junit.tar").read_bytes()) == result["xmlArchiveSha256"]):
            return {k: result[k] for k in ("tool", "executed", "failed", "skipped", "image", "xmlArchiveSha256")}
    raise ValueError("找不到与分支源码完全匹配的通过记录，请检查本机证据")


def verify_ci(ci, required):
    if not required:
        return
    if ci.get("truncated") or ci["status"] != "OBSERVED":
        raise ValueError("CI 记录不完整，无法确认指定工作流")
    for name in required:
        runs = [run for run in ci["runs"] if run["head_sha"] == ci["commit"] and run["name"] == name]
        if not runs or any(r.get("status") != "completed" or r.get("conclusion") != "success" for r in runs):
            raise ValueError(f"候选提交缺少工作流或存在未通过的运行记录 {name}")


def prepare(repo, folder, base_branch, github_name=None, publish=False, required=()):
    packet = checkpoint.read(folder / "packet.json")
    spec = checkpoint.read(folder / "job.json")
    base = spec["revision"]
    if Path(spec["repo"]).resolve() != repo.resolve() or build.head(repo) != base:
        raise ValueError("仓库或基线与任务不一致")
    branch = "insightops/" + uid(packet["version"])
    build.git(repo, "check-ref-format", "refs/heads/" + base_branch)
    rev = build.git(repo, "rev-parse", "--verify", "refs/heads/" + branch).decode().strip()
    if build.git(repo, "show", "-s", "--format=%P", rev).decode().strip() != base or base_branch == branch:
        raise ValueError("候选父提交或目标分支不匹配")
    patch = (folder / "candidate.patch").read_bytes()
    if digest(patch) != packet["patchSha256"]:
        raise ValueError("补丁摘要已改变")
    with tempfile.TemporaryDirectory() as tmp:
        index = Path(tmp) / "index"
        build.git(repo, "read-tree", base, index=index)
        build.git(repo, "apply", "--cached", "-", input=patch, index=index)
        if build.git(repo, "write-tree", index=index) != build.git(repo, "rev-parse", rev+"^{tree}"):
            raise ValueError("候选分支含额外变更")
    changed = build.git(repo, "diff", "--name-only", "-z", base, rev).decode().strip("\0").split("\0")
    if set(changed) - set(spec["edit"] + spec["create"]):
        raise ValueError("包含未授权文件")
    try:
        build.git(repo, "diff", "--check", base, rev)
    except subprocess.CalledProcessError as exc:
        raise ValueError("差异含冲突标记或空白错误，请先复核") from exc
    proof = evidence(folder, repo, rev, spec.get("scope", []))
    ci = dict(status="NOT_REQUESTED", runs=[], commit=rev)
    if publish and not github_name:
        raise ValueError("请指定 GitHub 仓库")
    if github_name:
        from scripts.github_upgrade_review import GitHub, read_ci, open_draft
        client = GitHub(github_name, os.getenv("GITHUB_TOKEN"))
        ci = read_ci(client, rev)
    verify_ci(ci, required)
    ci["required"] = list(required)
    text = (f"## 工程候选复核\n\n基线 {base}\n\n候选 {rev}\n\n"
            f"变更 {len(changed)} 个文件，补丁 SHA256 {digest(patch)}\n\n"
            f"断网 {proof['tool']} 执行 {proof['executed']} 项，失败 0，跳过 {proof['skipped']} 项。"
            f"{'本次只测试所选范围。' if spec.get('scope') else ''}\n\n"
            f"匹配该提交的 CI 记录共 {len(ci['runs'])} 条，状态 {ci['status']}。\n\n"
            "请复核实现、业务条件、测试范围和回退方案。")
    payload = dict(title=f"工程候选 {rev[:12]}", body=text, draft=True, base=base_branch, head=branch)
    dest = folder / ("review-" + uuid.uuid4().hex[:10])
    dest.mkdir()
    checkpoint.write(dest / "review.json", dict(files=changed, base=base, head=rev, proof=proof,
                                               scope=spec.get("scope", []), patch=digest(patch)))
    checkpoint.write(dest / "ci.json", ci)
    checkpoint.write(dest / "draft-pr.json", payload)
    (dest / "review.md").write_text(text, encoding="utf8")
    (dest / "candidate.patch").write_bytes(patch)
    if publish:
        checkpoint.write(dest / "receipt.json", open_draft(client, payload, base, rev))
    return dest
