"""python -m scripts.remote_executor --help"""
import argparse
import getpass
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

import requests

from .build import DOCKER, frontend, head, IMAGES, snapshot
from .cloud import Cloud, eligible, uid
from .local import LocalTask
from . import batch, checkpoint, history, workspace
from .runner import create_branch, execute, publish


def display(value):
    # Do not print terminal control sequences embedded in remote task text or a diff.
    return re.sub(r"[\x00-\x08\x0b-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]", "?", str(value))


def preview(folder):
    packet = json.loads((folder / "packet.json").read_bytes())
    print(display(json.dumps(packet, indent=2, ensure_ascii=False)))
    if (folder / "candidate.patch").is_file():
        print(display((folder / "candidate.patch").read_text(encoding="utf-8")))
    return packet["patchSha256"]


def choose(items, label):
    if not items:
        raise ValueError("没有可选项。请先在云端的业务系统报告中保存一份就绪的单项任务。")
    for i, item in enumerate(items, 1):
        print(i, display(label(item)))
    index = int(input("选择序号 > "))
    if not 1 <= index <= len(items):
        raise ValueError("序号超出范围")
    return items[index-1]


def configure(cloud, args):
    reports = cloud.call("reports?page=0&size=50")["items"]
    report = choose([r for r in reports if r["reportType"] == "RESEARCH"], lambda r: r["title"])
    args.report = uid(report["id"])
    task = choose(eligible(cloud.history(args.report)), lambda t: t["fields"]["question"])
    args.version = uid(task["id"])
    print(display(json.dumps(task["fields"], indent=2, ensure_ascii=False)))
    directory = input("本机 Git 仓库根目录 > ").strip().strip('"')
    if not directory:
        raise ValueError("需要明确选择仓库")
    args.repo = Path(directory)
    args.tool = "maven" if task.get("engineeringBaselineId") else choose(["pytest", "cmake", "frontend", "browser"], str)
    args.maven_cache = (Path(input("专用 Maven 离线依赖缓存目录 > ").strip().strip('"'))
                        if args.tool == "maven" else None)
    edit = input("允许试改的实现文件，相对路径用分号分隔。直接回车只跑测试 > ")
    args.edit = [p.strip() for p in edit.split(";") if p.strip()]
    context = input("额外提供给模型的只读源文件，用分号分隔 > ") if args.edit else ""
    args.context = [p.strip() for p in context.split(";") if p.strip()]
    args.watch = False
    args.create = []
    args.attempts, args.regression = 1, False
    args.repair_failed = False
    args.out = Path.home() / ".insightops" / "remote-runs"


def cli(cloud, args):
    if args.action == "wizard":
        configure(cloud, args)
    if args.action == "submit":
        preview(args.folder)
        if input("核对上方记录和补丁，输入 SEND 回传至原任务 > ") == "SEND":
            publish(cloud, args.folder)
        return
    if args.action == "reports":
        page = cloud.call("reports?page=0&size=50")
        for report in page["items"]:
            print(uid(report["id"]), display(report["title"]))
        return
    if args.action == "tasks":
        for t in eligible(cloud.history(args.report)):
            print(uid(t["id"]), display(t["fields"]["question"]))
        return
    if args.watch and args.version:
        raise ValueError("监听报告和指定单个任务版本不能同时使用")
    if not args.watch and not args.version:
        raise ValueError("请用 --version 指定任务版本，或 --watch 监听该报告")
    if args.context and not (args.edit or args.create):
        raise ValueError("--context 只适用于试改")
    repo = args.repo.resolve(strict=True)
    done = set()
    while True:
        pending = ([cloud.pending(args.report, args.version)] if args.version
                   else eligible(cloud.history(args.report)))
        for task in pending:
            version = uid(task["id"])
            if version in done:
                continue
            done.add(version)
            rev = head(repo)
            print(display(json.dumps(task, ensure_ascii=False, indent=2)))
            print("本地仓库", repo, "提交", rev, "工具链", args.tool)
            print("构建范围", getattr(args, "scope", None) or "全仓")
            if args.edit or args.create:
                print("将任务说明与下列源码交给 DeepSeek Pro。本次调用使用本机额度。")
                print("允许试改", args.edit, "新建", args.create, "只读", args.context)
                print("最多调用次数", args.attempts * (5 if getattr(args, "plan", False) else 1), "独立回归测试", args.regression)
                print("修复已有失败用例", args.repair_failed)
            if input("确认任务、提交和范围后输入 RUN，其余输入跳过 > ") != "RUN":
                continue
            folder = args.out.resolve() / version
            if (folder / "packet.json").exists():
                print("检测到已有执行记录，请检查目录并使用 submit 重发", folder)
                continue
            execute(cloud, task, repo, rev, args.tool, folder, args.edit, args.context, args.maven_cache,
                    attempts=args.attempts, regression=args.regression, create=args.create,
                    repair_failed=args.repair_failed, scope=getattr(args, "scope", ()), planned=getattr(args, "plan", False))
            preview(folder)
            if isinstance(cloud, LocalTask):
                return
            if input("发送上方摘要及补丁至云端？输入 SEND 回传，其余输入只保留本地副本 > ") == "SEND":
                publish(cloud, folder)
        if not args.watch:
            break
        print("等待新任务，Ctrl+C 退出")
        time.sleep(30)


def main():
    os.umask(0o077)
    p = argparse.ArgumentParser(description="InsightOps 桌面工程执行器")
    p.add_argument("--site", default="https://insightops.canghaior.com")
    p.add_argument("--user", help="工作台用户名，默认交互输入")
    commands = p.add_subparsers(dest="action", required=True)
    commands.add_parser("wizard", help="交互选择报告、任务和本机仓库")
    branch = commands.add_parser("branch", help="仅在本机新建补丁分支，不切换分支或推送")
    branch.add_argument("folder", type=Path)
    branch.add_argument("--repo", type=Path, required=True)
    review = commands.add_parser("review", help="核对已测分支，生成交付包并可选关联 GitHub CI")
    review.add_argument("folder", type=Path)
    review.add_argument("--repo", type=Path, required=True)
    review.add_argument("--base-branch", required=True)
    review.add_argument("--repository", help="GitHub owner/name，省略则仅生成本地交付包")
    review.add_argument("--open-draft", action="store_true")
    review.add_argument("--require-ci", action="append", default=[], metavar="WORKFLOW",
                        help="仅当指定工作流在候选提交上的所有运行均成功才交付，可重复")
    commands.add_parser("reports", help="列出最近 50 份报告")
    commands.add_parser("tasks", help="查看最新就绪且没有回执的版本").add_argument("report", type=uid)
    commands.add_parser("submit", help="从原目录重试结果上传").add_argument("folder", type=Path)
    run = commands.add_parser("run", help="执行任务或监听报告")
    run.add_argument("report", type=uid)
    run.add_argument("--version", type=uid)
    run.add_argument("--watch", action="store_true")
    run.add_argument("--repo", required=True, type=Path)
    run.add_argument("--tool", choices=IMAGES, required=True)
    run.add_argument("--edit", action="append", default=[], help="授权 DeepSeek 试改一个已跟踪的实现文件，可重复")
    run.add_argument("--context", action="append", default=[], help="允许模型只读的文件，可重复")
    run.add_argument("--create", action="append", default=[], help="明确授权新建的实现文件，可重复")
    run.add_argument("--maven-cache", type=Path)
    run.add_argument("--attempts", type=int, choices=(1, 2, 3), default=1, help="模型试改总次数上限")
    run.add_argument("--regression", action="store_true", help="生成独立用例，要求原版失败、候选通过")
    run.add_argument("--out", type=Path, default=Path.home() / ".insightops" / "remote-runs")
    local = commands.add_parser("local", help="本机独立任务，不连接工作台")
    local.add_argument("--question", required=True)
    local.add_argument("--plan", action="store_true", help="连续规划与逐步验证，每轮最多 5 次模型调用")
    local.add_argument("--repo", type=Path, required=True)
    local.add_argument("--tool", choices=IMAGES, required=True)
    local.add_argument("--scope", action="append", default=[], help="按仓库相对路径限定构建目录或文件，可重复")
    analyze = commands.add_parser("analyze", help="按已提交版本检索文件及行号")
    analyze.add_argument("--repo", required=True, type=Path)
    analyze.add_argument("--query", default="")
    impact_cmd = commands.add_parser("impact", help="静态分析依赖、调用方和关联测试")
    impact_cmd.add_argument("--repo", required=True, type=Path)
    impact_cmd.add_argument("--target", action="append", default=[])
    impact_cmd.add_argument("--query", default="")
    impact_cmd.add_argument("--depth", type=int, default=4)
    queue = commands.add_parser("batch", help="确认并执行或续跑本机任务单")
    queue.add_argument("file", type=Path)
    queue.add_argument("--out", type=Path, default=Path.home() / ".insightops" / "local-runs")
    local.add_argument("--out", type=Path, default=Path.home() / ".insightops" / "local-runs")
    local.add_argument("--maven-cache", type=Path, default=Path.home() / ".m2/repository")
    for flag in ("edit", "context", "create"):
        local.add_argument("--" + flag, action="append", default=[])
    local.add_argument("--attempts", type=int, choices=(1, 2, 3), default=1)
    local.add_argument("--regression", action="store_true")
    for cmd in (local, run):
        cmd.add_argument("--repair-failed", action="store_true", help="授权修复已有失败的测试，不修改测试")
    prepare = commands.add_parser("prepare-frontend", help="准备公共 npm 依赖，不执行安装脚本")
    prepare.add_argument("--repo", required=True, type=Path)
    prepare.add_argument("--browser", action="store_true", help="准备离线 Chromium 与 Playwright")
    resume = commands.add_parser("resume", help="核对身份、任务和授权路径后从断点继续")
    resume.add_argument("folder", type=Path)
    doctor = commands.add_parser("doctor", help="检测本机环境，按需下载缺失镜像")
    doctor.add_argument("--repair", nargs="+", choices=("pytest", "maven", "maven8", "gradle", "frontend"))
    args = p.parse_args()
    if args.action == "review":
        from . import handoff
        if args.open_draft:
            preview(args.folder)
            print(display(args.repository), "目标分支", display(args.base_branch))
            if input("确认向以上 GitHub 仓库创建草稿 PR，请输入 DRAFT > ") != "DRAFT":
                return
        print(handoff.prepare(args.repo, args.folder, args.base_branch, args.repository, args.open_draft,
                              args.require_ci))
        return
    if args.action == "impact":
        from . import impact
        print(display(impact.display(impact.trace(args.repo, args.target, args.query, args.depth))))
        return
    if args.action == "analyze":
        print(display(workspace.describe(workspace.analyze(args.repo, args.query))))
        return
    if args.action == "batch":
        plan = batch.load(args.file)
        print(display(batch.describe(plan)))
        if input("输入 RUN 确认执行或续跑任务单 > ") == "RUN":
            results = batch.run(plan, args.out.resolve(), print)
            print(display(results))
            if any(row["status"] != "PASS" for row in results):
                sys.exit(1)
        return
    if args.action == "doctor":
        from . import environment
        checks = environment.repair(args.repair, print) if args.repair else environment.check()
        good = True
        for row in checks:
            good &= row.ok
            print("OK" if row.ok else "CHECK", row.name, display(row.info))
        sys.exit(0 if good else 1)
    if args.action == "resume":
        folder = args.folder.resolve(strict=True)
        cloud = None
        try:
            if checkpoint.read(folder / "job.json")["identity"] != {"origin": "local"}:
                cloud = Cloud(args.site)
                print("登录", cloud.origin)
                cloud.login(args.user or input("工作台用户名 > "), getpass.getpass("工作台密码 > "),
                            getpass.getpass("MFA 验证码，未开启请回车 > ") or None)
            loaded = history.load(folder, cloud)
            print(display(history.describe(folder, *loaded[1:])))
            if input("输入 RESUME 确认续跑 > ") == "RESUME":
                history.resume(folder, loaded, print)
                preview(folder)
        finally:
            if cloud:
                cloud.close()
        return
    if args.action == "prepare-frontend":
        print(frontend.prepare(snapshot(args.repo, head(args.repo))[0], DOCKER, args.browser))
        return
    if args.action == "local":
        session = LocalTask(args.question)
        args.version = args.report = session.task["id"]
        args.watch = False
        cli(session, args)
        return
    if args.action == "branch":
        approved = preview(args.folder)
        if input("核对补丁后输入 BRANCH 创建本机新分支 > ") == "BRANCH":
            print("本机分支和提交", *create_branch(args.repo, args.folder, approved))
        return
    cloud = Cloud(args.site)
    try:
        print("登录", cloud.origin)
        cloud.login(args.user or input("工作台用户名 > "), getpass.getpass("工作台密码 > "),
                    getpass.getpass("MFA 验证码，未开启请回车 > ") or None)
        cli(cloud, args)
    finally:
        cloud.close()


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError,
            requests.RequestException, EOFError) as error:
        sys.exit("执行器停止 " + display(error))
    except KeyboardInterrupt:
        sys.exit("已停止领取任务。")
