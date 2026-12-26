"""Prepare public npm dependencies separately from offline source execution."""
import json
from pathlib import Path
import re
import subprocess
import tempfile

from .cloud import digest

NODE = "node:24-bookworm-slim"
COMMAND = (
    'if [ -d /opt/io/node_modules ]; then cp -R /opt/io/node_modules . || exit 1; fi; '
    'if [ -x node_modules/.bin/vitest ]; then '
    'node_modules/.bin/vitest run --maxWorkers=2 --reporter=junit --outputFile=tests.xml; '
    'else node --test --test-reporter=junit --test-reporter-destination=tests.xml; fi '
    '&& if [ -f index.html ] && [ -x node_modules/.bin/vite ]; then node_modules/.bin/vite build; fi'
)


def inputs(files):
    if "package.json" not in files or any("node_modules" in p.split("/") for p in files):
        raise ValueError("需要根目录 package.json，不能提交 node_modules")
    raw = files["package.json"]
    package = json.loads(raw)
    keys = ("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")
    if not any(package.get(k) for k in keys):
        return NODE, {}
    lock = files.get("package-lock.json")
    if not lock:
        raise ValueError("前端依赖需要已提交的 npm package-lock.json")
    data = json.loads(lock)
    packages = data.get("packages", {})
    if (package.get("workspaces") or data.get("lockfileVersion") not in (2, 3)
            or "" not in packages or len(packages) > 4000):
        raise ValueError("仅支持单项目 npm v2/v3 锁文件")
    for path, meta in packages.items():
        if not path:
            continue
        if (not path.startswith("node_modules/") or meta.get("link") or ".." in path.split("/")
                or not re.fullmatch(r"https://registry\.npmjs\.org/[\w@./%+-]+\.tgz", meta.get("resolved", ""))
                or not re.fullmatch(r"sha512-[A-Za-z\d+/]{86}==", meta.get("integrity", ""))):
            raise ValueError("仅允许带 SHA512 完整性记录的公共 npm tarball，不接受私有依赖或链接")
    for k in keys:
        for spec in package.get(k, {}).values():
            if not re.fullmatch(r"[\w\d.~^=<>+*| -]+", spec):
                raise ValueError("仅支持公共包版本范围")
    # Only dependency manifests, never repository scripts, .npmrc or source files.
    clean = {k: package[k] for k in keys if k in package}
    clean.update(name="io-dependencies", version="1.0.0", private=True)
    safe_lock = dict(lockfileVersion=3, packages={**packages, "": clean})
    tag = "insightops-npm:" + digest(raw + b"\0" + lock)[:32]
    return tag, {"package.json": clean, "package-lock.json": safe_lock}


def prepare(files, docker):
    tag, manifests = inputs(files)
    if not manifests:
        subprocess.run([*docker, "image", "inspect", NODE], stdout=subprocess.DEVNULL, check=True)
        return NODE
    with tempfile.TemporaryDirectory() as tmp:
        for name, data in manifests.items():
            (Path(tmp) / name).write_text(json.dumps(data), encoding="utf8")
        (Path(tmp) / "Dockerfile").write_text(
            f"FROM {NODE}\nWORKDIR /opt/io\nCOPY package*.json ./\n"
            "RUN npm ci --ignore-scripts --no-fund --no-audit --fetch-retries=1"
            " --registry=https://registry.npmjs.org && npm cache clean --force\n",
            encoding="ascii")
        subprocess.run([*docker, "build", "--pull=false", "-t", tag, "."], cwd=tmp, check=True, timeout=600)
    return tag
