"""Prepare public npm dependencies separately from offline source execution."""
import json
from pathlib import Path
import re
import subprocess
import tempfile

from .cloud import canonical, digest

NODE = "node:24-bookworm-slim"
BROWSER = "mcr.microsoft.com/playwright:v1.66.1-noble"
BROWSER_SCRIPT = Path(__file__).with_name("browser.cjs")
BROWSER_COMMAND = (
    'if [ -d /opt/io/node_modules ]; then cp -R /opt/io/node_modules . || exit 1; fi; '
    'if [ -x node_modules/.bin/vite ]; then '
    'node_modules/.bin/vite build --outDir /tmp/site && node /opt/check/browser.cjs /tmp/site; '
    'else node /opt/check/browser.cjs /tmp/project; fi'
)
COMMAND = (
    'if [ -d /opt/io/node_modules ]; then cp -R /opt/io/node_modules . || exit 1; fi; '
    'if [ -x node_modules/.bin/vitest ]; then '
    'node_modules/.bin/vitest run --maxWorkers=2 --reporter=junit --outputFile=tests.xml; '
    'else node --test --test-reporter=junit --test-reporter-destination=tests.xml; fi '
    '&& if [ -f index.html ] && [ -x node_modules/.bin/vite ]; then node_modules/.bin/vite build; fi'
)


KEYS = ("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")


def clean_manifest(package):
    for k in KEYS:
        for name, spec in package.get(k, {}).items():
            if (not re.fullmatch(r"(?:@[\w.-]+/)?[\w.-]+", name) or not isinstance(spec, str)
                    or not re.fullmatch(r"[\w\d.~^=<>+*| -]+", spec)):
                raise ValueError("仅支持公共包名称及版本范围")
    return {k: package[k] for k in KEYS if k in package}


def alternative(lock, data, clean):
    if len(data) > 4 * 1024**2:
        raise ValueError("锁文件超过 4 MiB")
    text = data.decode("utf8").replace("\r\n", "\n")
    scrubbed = text
    if lock == "yarn.lock":
        urls = re.findall(r'(?m)^\s+resolved "(https://registry\.(?:npmjs\.org|yarnpkg\.com)/[\w@./%+-]+\.tgz(?:#[a-f0-9]{40})?)"$', text)
        if ("# yarn lockfile v1" not in text or not urls
                or len(urls) != len(re.findall(r"(?m)^\s+integrity sha512-[A-Za-z\d+/]{86}==$", text))):
            raise ValueError("需要 Yarn Classic v1 公共包及 SHA512 锁文件")
        scrubbed = re.sub(r'(?m)^\s+resolved "https://registry\.(?:npmjs\.org|yarnpkg\.com)/[\w@./%+-]+\.tgz(?:#[a-f0-9]{40})?"$', "", text)
    elif (not re.search(r"""(?m)^lockfileVersion: ['"]?9\.0['"]?$""", text)
          or "integrity: sha512-" not in text or re.search(r"(?im)\b(tarball|repo|directory|patchedDependencies):", text)):
        raise ValueError("需要 pnpm v9 格式公共包锁文件")
    if re.search(r"(?i)://|\b(?:file|link|github|git|workspace|patch|portal):|git@|\\|\$\{|\.\./", scrubbed):
        raise ValueError("拒绝外部地址、脚本替换和本地依赖")
    manifests = {"package.json": clean, lock: text}
    return "insightops-npm:" + digest(canonical(manifests))[:32], manifests


def inputs(files):
    if "package.json" not in files or any("node_modules" in p.split("/") for p in files):
        raise ValueError("需要根目录 package.json，不能提交 node_modules")
    raw = files["package.json"]
    package = json.loads(raw)
    keys = KEYS
    spaces = package.get("workspaces", [])
    locks = [name for name in ("package-lock.json", "pnpm-lock.yaml", "yarn.lock") if name in files]
    if len(locks) > 1:
        raise ValueError("仅允许一种包管理器锁文件")
    if not spaces and not any(package.get(k) for k in keys):
        return NODE, {}
    clean = clean_manifest(package)
    clean.update(name="io-dependencies", version="1.0.0", private=True)
    if locks and locks[0] != "package-lock.json" and not spaces:
        return alternative(locks[0], files[locks[0]], clean)
    lock = files.get("package-lock.json")
    if not lock:
        raise ValueError("前端依赖需要已提交的 npm package-lock.json")
    data = json.loads(lock)
    packages = data.get("packages", {})
    if (data.get("lockfileVersion") not in (2, 3)
            or "" not in packages or len(packages) > 4000):
        raise ValueError("仅支持单项目 npm v2/v3 锁文件")
    children = {}
    if spaces:
        if (not isinstance(spaces, list) or not set(spaces) <= {"packages/*", "apps/*"}):
            raise ValueError("仅支持 packages/* 和 apps/* 的 npm 工作区")
        clean["workspaces"] = spaces
        for file in files:
            if re.fullmatch(r"(?:apps|packages)/[\w-]+/package\.json", file) and file.split("/")[0]+"/*" in spaces:
                child = json.loads(files[file])
                item = clean_manifest(child)
                if not re.fullmatch(r"(?:@[\w.-]+/)?[\w.-]+", child.get("name", "")):
                    raise ValueError("无效的工作区包名")
                item.update(name=child["name"], version=child.get("version", "0.0.0"), private=True)
                children[file[:-13]] = item
        if not children or len(children) > 32 or not children.keys() <= packages.keys():
            raise ValueError("工作区清单与锁文件不一致")
    for path, meta in packages.items():
        if not path:
            continue
        if path in children:
            continue
        if (meta.get("link") is True and meta.get("resolved") in children and
                path == "node_modules/" + children[meta["resolved"]]["name"]):
            continue
        if (not path.startswith("node_modules/") or meta.get("link") or ".." in path.split("/")
                or not re.fullmatch(r"https://registry\.npmjs\.org/[\w@./%+-]+\.tgz", meta.get("resolved", ""))
                or not re.fullmatch(r"sha512-[A-Za-z\d+/]{86}==", meta.get("integrity", ""))):
            raise ValueError("仅允许带 SHA512 完整性记录的公共 npm tarball，不接受私有依赖或链接")
    safe_lock = dict(lockfileVersion=3, packages={**packages, **children, "": clean})
    tag = "insightops-npm:" + digest(raw + b"\0" + lock + (canonical(children) if children else b""))[:32]
    return tag, {"package.json": clean, "package-lock.json": safe_lock,
                 **{k + "/package.json": v for k, v in children.items()}}


def browser_inputs(files):
    if "index.html" not in files:
        raise ValueError("浏览器验收需要根目录 index.html")
    raw = files.get("insightops.browser.json")
    if raw is not None:
        if len(raw) > 16000:
            raise ValueError("浏览器步骤超过 16 KB")
        plan = json.loads(raw)
        if not isinstance(plan, dict) or set(plan) - {"steps", "path", "backend", "requests"}:
            raise ValueError("浏览器计划仅支持 path、steps、backend、requests")
        if "backend" in plan or "requests" in plan:
            rules = plan.get("requests")
            if (plan.get("backend") != "node" or "server.cjs" not in files
                    or not isinstance(rules, list) or not 1 <= len(rules) <= 16):
                raise ValueError("联合验收需要 node、根目录 server.cjs 和 1 至 16 条请求断言")
            for rule in rules:
                if (not isinstance(rule, dict) or set(rule) != {"method", "path", "status"}
                        or rule["method"] not in ("GET", "POST", "PUT", "PATCH", "DELETE")
                        or not isinstance(rule["path"], str)
                        or not re.fullmatch(r"/api/[\w/-]{1,160}", rule["path"])
                        or type(rule["status"]) is not int or not 200 <= rule["status"] <= 599):
                    raise ValueError("不支持的接口断言")
        steps = plan.get("steps")
        if (not isinstance(steps, list) or not 1 <= len(steps) <= 24 or
                not re.fullmatch(r"/(?!/)[a-zA-Z0-9_./#?=&%-]*", str(plan.get("path", "/")))):
            raise ValueError("需要 1 到 24 个本地页面步骤")
        for step in steps:
            if (not isinstance(step, dict) or set(step) - {"action", "selector", "value"}
                    or step.get("action") not in ("click", "fill", "select", "press", "check", "visible",
                                                 "hidden", "uncheck", "text", "value", "enabled")
                    or not isinstance(step.get("selector"), str) or not 1 <= len(step["selector"]) <= 240
                    or (step["action"] in ("fill", "select", "press", "text", "value")
                        and not isinstance(step.get("value"), str))):
                raise ValueError("无效的浏览器步骤")
        if not any(s["action"] in ("visible", "text") for s in steps):
            raise ValueError("至少需要一个可见性或文本断言")
    tag, manifests = inputs(files) if "package.json" in files else (NODE, {})
    version = digest(BROWSER.encode() + BROWSER_SCRIPT.read_bytes() + tag.encode())
    return "insightops-browser:" + version[:32], manifests


def prepare(files, docker, browser=False):
    tag, manifests = browser_inputs(files) if browser else inputs(files)
    if not manifests and not browser:
        subprocess.run([*docker, "image", "inspect", NODE], stdout=subprocess.DEVNULL, check=True)
        return NODE
    with tempfile.TemporaryDirectory() as tmp:
        for name, data in manifests.items():
            target = Path(tmp) / "manifests" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((data if isinstance(data, str) else json.dumps(data)).encode())
        recipe = f"FROM {BROWSER if browser else NODE}\n"
        if browser:
            (Path(tmp) / "browser.cjs").write_bytes(BROWSER_SCRIPT.read_bytes())
            recipe += ("WORKDIR /opt/check\n"
                       "RUN npm install --ignore-scripts --no-audit --no-fund playwright-core@1.66.1\n"
                       "COPY browser.cjs ./\n")
        if manifests:
            recipe += "WORKDIR /opt/io\nCOPY manifests/ ./\n"
            if "pnpm-lock.yaml" in manifests:
                recipe += ("RUN npm install -g pnpm@10.34.10 --ignore-scripts --no-fund --no-audit"
                           " && pnpm install --frozen-lockfile --ignore-scripts --registry=https://registry.npmjs.org\n")
            elif "yarn.lock" in manifests:
                recipe += ("RUN npm install -g --force yarn@1.22.22 --ignore-scripts --no-fund --no-audit"
                           " && yarn install --frozen-lockfile --ignore-scripts --non-interactive\n")
            else:
                recipe += ("RUN npm ci --ignore-scripts --no-fund --no-audit --fetch-retries=1"
                           " --registry=https://registry.npmjs.org && npm cache clean --force\n")
        (Path(tmp) / "Dockerfile").write_text(recipe, encoding="ascii")
        subprocess.run([*docker, "build", "--pull=false", "-t", tag, "."], cwd=tmp, check=True, timeout=600)
    return tag
