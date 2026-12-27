"""Prepare public npm dependencies separately from offline source execution."""
import json
import posixpath
from pathlib import Path
import re
import subprocess
import tempfile

from .cloud import canonical, digest

NODE = "node:24-bookworm-slim"
BROWSER = "mcr.microsoft.com/playwright:v1.66.1-noble"
MAVEN = "maven:3.9.11-eclipse-temurin-21"
SPRING_BUILD = ("mvn -B -ntp -o -Dmaven.repo.local=/offline-repo -f backend/pom.xml "
                "-DskipTests package || exit 1; ")
BROWSER_SCRIPT = Path(__file__).with_name("browser.cjs")
MODULES = (
    'for modules in /opt/io/node_modules /opt/io/apps/*/node_modules /opt/io/packages/*/node_modules; do '
    'if [ -d "$modules" ]; then cp -R "$modules" "${modules#/opt/io/}" || exit 1; fi; done; '
)
BROWSER_COMMAND = MODULES + (
    'if [ -x node_modules/.bin/vite ]; then '
    'node_modules/.bin/vite build --outDir /tmp/site && node /opt/check/browser.cjs /tmp/site; '
    'else node /opt/check/browser.cjs /tmp/project; fi'
)
COMMAND = MODULES + (
    'if [ -x node_modules/.bin/vitest ]; then '
    'node_modules/.bin/vitest run --maxWorkers=2 --reporter=junit --outputFile=tests.xml; '
    'else node --test --test-reporter=junit --test-reporter-destination=tests.xml; fi '
    '&& if [ -f index.html ] && [ -x node_modules/.bin/vite ]; then node_modules/.bin/vite build; fi'
)


KEYS = ("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")


def clean_manifest(package, local=()):
    for k in KEYS:
        for name, spec in package.get(k, {}).items():
            if name in local and spec in ("workspace:*", "workspace:^", "workspace:~"):
                continue
            if (not re.fullmatch(r"(?:@[\w.-]+/)?[\w.-]+", name) or not isinstance(spec, str)
                    or not re.fullmatch(r"[\w\d.~^=<>+*| -]+", spec)):
                raise ValueError("仅支持公共包名称及版本范围")
    return {k: package[k] for k in KEYS if k in package}


def workspace_inputs(files, package, lock):
    """Rebuild dependency-only workspace manifests. Never copy source or registry config."""
    berry = lock == "yarn.lock"
    spaces = package.get("workspaces", [])
    if not berry:
        lines = [s.strip() for s in files["pnpm-workspace.yaml"].decode().splitlines() if s.strip()]
        if not lines or lines[0] != "packages:" or not 2 <= len(lines) <= 3:
            raise ValueError("pnpm 工作区只能声明 packages 列表")
        spaces = []
        for line in lines[1:]:
            entry = re.fullmatch(r"""-\s+(['"]?)((?:apps|packages)/\*)\1""", line)
            if not entry:
                raise ValueError("请使用 apps/* 或 packages/* 工作区，不能指定安装脚本或源")
            spaces.append(entry[2])
    if (not isinstance(spaces, list) or len(spaces) > 2 or
            any(s not in ("packages/*", "apps/*") for s in spaces)):
        raise ValueError("工作区仅支持 apps/* 和 packages/*")
    members = {".": package}
    for name, raw in files.items():
        if (re.fullmatch(r"(?:packages|apps)/[\w-]+/package\.json", name) and
                name.split("/")[0]+"/*" in spaces):
            members[name[:-13]] = json.loads(raw)
    if len(members) > 33 or (spaces and len(members) == 1):
        raise ValueError("工作区需要 1 至 32 个子包")
    if not all(isinstance(m, dict) and isinstance(m.get("name"), str) for m in members.values()):
        raise ValueError("工作区需要明确包名")
    names = {m["name"]: p for p, m in members.items()}
    if len(names) != len(members) or any(not re.fullmatch(r"(?:@[\w-]+/)?[\w-][\w.-]*", n) for n in names):
        raise ValueError("工作区需要唯一的有效包名")
    manifests = {}
    for path, member in members.items():
        version = member.get("version", "0.0.0")
        if not isinstance(version, str) or not re.fullmatch(r"[\w.+-]{1,100}", version):
            raise ValueError("工作区版本无效")
        data = clean_manifest(member, names)
        data.update(name=member["name"], version=version, private=True)
        manifests["package.json" if path == "." else path + "/package.json"] = data
    raw = files[lock]
    if len(raw) > 4 * 1024**2:
        raise ValueError("锁文件超过 4 MiB")
    text = raw.decode().replace("\r\n", "\n")
    if berry:
        if spaces:
            manifests["package.json"]["workspaces"] = spaces
        if not re.search(r"(?m)^__metadata:\n  version: 8$", text):
            raise ValueError("仅支持 Yarn 4 v8 锁文件")
        entries = re.findall(r'(?m)^  resolution: "([^"]+)"$', text)
        local = {name+"@workspace:"+path for name, path in names.items()}
        public = [e for e in entries if e not in local]
        if (not local.issubset(entries) or len(entries) != text.count("resolution:") or
                any(not re.fullmatch(r"(?:@[\w.-]+/)?[\w.-]+@npm:[\w.+-]+", e) for e in public)
                or len(public) != len(re.findall(r"(?m)^  checksum: [a-z0-9]+/[a-f0-9]{128}$", text))):
            raise ValueError("Yarn 仅支持已声明工作区和带校验值的 npm 包")
        checked = text.replace("workspace:", "")
    else:
        manifests["pnpm-workspace.yaml"] = "packages:\n" + "".join(f"  - '{s}'\n" for s in spaces)
        _, _, importers = text.partition("importers:\n")
        entries = re.split(r"(?m)^  ([\w./-]+):(?: \{\})?$", importers.split("\n\npackages:")[0])
        if set(entries[1::2]) != members.keys() or len(entries[1::2]) != len(members):
            raise ValueError("pnpm 工作区与锁文件不一致")
        checked = text
        for path, body in zip(entries[1::2], entries[2::2]):
            for match in re.finditer(r"(?m)^      '?([\w@./-]+)'?:\n        specifier: (workspace:[*~^])"
                                     r"\n        version: link:([\w./-]+)$", body):
                name, spec, link = match.groups()
                if (name not in names or link != posixpath.relpath(names[name], path)
                        or not any(members[path].get(k, {}).get(name) == spec for k in KEYS)):
                    raise ValueError("pnpm 链接未指向声明的工作区包")
                checked = checked.replace(match[0], "", 1)
        alternative(lock, checked.encode(), {})
    if re.search(r"(?i)://|\b(?:file|link|github|git|workspace|patch|portal|exec):|git@|\\|\$\{|\.\./", checked):
        raise ValueError("工作区锁文件包含未授权来源")
    manifests[lock] = text
    return "insightops-npm:" + digest(canonical(manifests))[:32], manifests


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
    if "pnpm-workspace.yaml" in files:
        if locks != ["pnpm-lock.yaml"]:
            raise ValueError("pnpm 工作区缺少匹配的锁文件")
        return workspace_inputs(files, package, locks[0])
    if locks == ["yarn.lock"] and b"__metadata:" in files["yarn.lock"]:
        return workspace_inputs(files, package, locks[0])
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


def spring_backend(files):
    raw = files.get("insightops.browser.json")
    return bool(raw and json.loads(raw).get("backend") == "spring")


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
            entry = {"node": "server.cjs", "spring": "backend/pom.xml"}.get(str(plan.get("backend")))
            if (entry not in files
                    or not isinstance(rules, list) or not 1 <= len(rules) <= 16):
                raise ValueError("联合验收需要 node + server.cjs 或 spring + backend/pom.xml，以及 1 至 16 条请求断言")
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
    runtime = (MAVEN + SPRING_BUILD) if spring_backend(files) else ""
    version = digest(BROWSER.encode() + BROWSER_SCRIPT.read_bytes() + tag.encode() + runtime.encode())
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
        if browser and spring_backend(files):
            recipe = (f"FROM {MAVEN} AS jdk\n" + recipe +
                      "COPY --from=jdk /opt/java/openjdk /opt/java/openjdk\n"
                      "COPY --from=jdk /usr/share/maven /usr/share/maven\n"
                      "ENV JAVA_HOME=/opt/java/openjdk PATH=/opt/java/openjdk/bin:/usr/share/maven/bin:$PATH\n")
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
            elif "__metadata:" in manifests.get("yarn.lock", ""):
                recipe += ("RUN npm install -g --force @yarnpkg/cli-dist@4.9.2 --ignore-scripts --no-fund --no-audit"
                           " && YARN_ENABLE_SCRIPTS=false YARN_NODE_LINKER=node-modules"
                           " YARN_NPM_REGISTRY_SERVER=https://registry.npmjs.org YARN_ENABLE_TELEMETRY=0"
                           " yarn install --immutable --mode=skip-build\n")
            elif "yarn.lock" in manifests:
                recipe += ("RUN npm install -g --force yarn@1.22.22 --ignore-scripts --no-fund --no-audit"
                           " && yarn install --frozen-lockfile --ignore-scripts --non-interactive\n")
            else:
                recipe += ("RUN npm ci --ignore-scripts --no-fund --no-audit --fetch-retries=1"
                           " --registry=https://registry.npmjs.org && npm cache clean --force\n")
        (Path(tmp) / "Dockerfile").write_text(recipe, encoding="ascii")
        subprocess.run([*docker, "build", "--pull=false", "-t", tag, "."], cwd=tmp, check=True, timeout=600)
    return tag
