"""Read only tracked blobs. A remote task never supplies a path, image or command."""
import collections
import io
import os
import re
import subprocess
import tarfile
import tempfile
import threading
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

from .cloud import canonical, digest
from . import frontend

IMAGES = {"pytest": "insightops-local-toolchains:20261129",
          "gradle": "gradle:8.11.1-jdk21",
          "maven8": "maven:3.9.11-eclipse-temurin-8",
          "frontend": frontend.NODE,
          "browser": frontend.BROWSER,
          "cmake": "insightops-local-toolchains:20261129",
          "maven": frontend.MAVEN}
COMMANDS = {
    "gradle": ("gradle --offline --no-daemon --max-workers=2 --gradle-user-home /tmp/gradle "
               "-Dorg.gradle.jvmargs=-Xmx512m test"),
    "maven8": "mvn -B -ntp -o -Dmaven.repo.local=/offline-repo test",
    "browser": frontend.BROWSER_COMMAND,
    "frontend": frontend.COMMAND,
    "pytest": ("PYTHONPATH=/tmp/project:/tmp/project/src python3 -m pytest "
               "-p no:cacheprovider --junitxml=tests.xml"),
    "cmake": ("cmake -S . -B /tmp/build -DBUILD_TESTING=ON && cmake --build /tmp/build -j2 "
              "&& ctest --test-dir /tmp/build --no-tests=error --output-on-failure "
              "--output-junit /tmp/project/tests.xml"),
    "maven": "mvn -B -ntp -o -Dmaven.repo.local=/offline-repo test",
}
DOCKER = ["docker", "--host", "npipe:////./pipe/dockerDesktopLinuxEngine" if os.name == "nt"
          else "unix:///var/run/docker.sock"]
GIT_ENV = dict(GIT_NO_REPLACE_OBJECTS="1",
               GIT_TERMINAL_PROMPT="0", GIT_OPTIONAL_LOCKS="0", GIT_NO_LAZY_FETCH="1")


def git(root, *args, index=None, **kw):
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("GIT_")}
    if index is not None:
        env["GIT_INDEX_FILE"] = str(index)
    return subprocess.check_output(["git", "--no-pager", "-c", "core.fsmonitor=false",
                                    "-c", "core.hooksPath=" + os.devnull,
                                    *args], cwd=root, env={**env, **GIT_ENV}, timeout=90, **kw)


def head(root):
    if Path(git(root, "rev-parse", "--show-toplevel").decode().strip()).resolve() != root.resolve():
        raise ValueError("请选择 Git 仓库根目录")
    rev = git(root, "rev-parse", "--verify", "HEAD^{commit}").decode().strip()
    if not re.fullmatch("[a-f0-9]{40}", rev):
        raise ValueError("需要完整的 40 位 Git 提交")
    return rev


def safe_name(path):
    parts = path.split("/")
    if (len(path) > 320 or re.search(r'[\x00-\x1f\\:*?"<>|]', path)
            or any(not p or p.endswith((".", " ")) or p.lower() == ".git"
                   or re.fullmatch(r"(?i)(con|prn|aux|nul|com\d|lpt\d)(\..*)?", p)
                   for p in parts)):
        raise ValueError("提交包含不安全的路径")
    return path


def scopes(paths):
    if len(paths) > 32:
        raise ValueError("最多选择 32 个目录或文件")
    return tuple(safe_name(p.rstrip("/")) for p in paths)


def included(name, paths):
    return not paths or any(name == p or name.startswith(p + "/") for p in paths)


def snapshot(root, rev, scope=()):
    if head(root) != rev:
        raise ValueError("本机 HEAD 不再匹配已授权提交")
    return at_revision(root, rev, scope)


def at_revision(root, rev, scope=()):
    if not re.fullmatch("[a-f0-9]{40}", rev):
        raise ValueError("必须使用完整提交标识")
    scope = scopes(scope)
    entries, names, total = [], set(), 0
    for row in git(root, "ls-tree", "-rlz", rev).split(b"\0"):
        if not row:
            continue
        meta, path = row.split(b"\t", 1)
        mode, kind, oid, size = meta.split()
        if scope and not included(path.decode(), scope):
            continue
        name = safe_name(path.decode())
        if kind != b"blob" or mode not in (b"100644", b"100755") or name.casefold() in names:
            raise ValueError("不允许符号链接、子模块或大小写冲突")
        if re.search(r"(?i)(^|/)(\.env($|\.)|id_rsa$|id_ed25519$|[^/]+\.(pem|p12|key|pfx)$)", name):
            if not name.endswith(".example"):
                raise ValueError("提交包含敏感配置文件，请使用已清理的工程")
        total += int(size)
        if total > 96 * 1024**2 or len(entries) >= 6000:
            raise ValueError("工程超过 6000 文件或 96 MiB，请指定构建范围")
        entries.append((name, oid, int(size), mode))
        names.add(name.casefold())
    if scope and any(not any(included(entry[0], [p]) for entry in entries) for p in scope):
        raise ValueError("部分构建范围未命中任何已提交文件")
    return read_blobs(root, entries)


def read_blobs(root, entries):
    stream = io.BytesIO(git(root, "cat-file", "--batch", input=b"".join(x[1]+b"\n" for x in entries)))
    blobs, executable = {}, set()
    for name, oid, size, mode in entries:
        if stream.readline().split() != [oid, b"blob", str(size).encode()]:
            raise ValueError("Git 对象不匹配")
        blobs[name] = stream.read(size)
        if stream.read(1) != b"\n":
            raise ValueError("Git 对象读取不完整")
        if mode == b"100755":
            executable.add(name)
    return blobs, executable


def materialize(root, files, executable):
    for name, data in files.items():
        target = root / safe_name(name)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("xb") as f:
            f.write(data)
        target.chmod(0o755 if name in executable else 0o644)


def reports(raw, screenshots=None):
    """Do not extract container archives into the host filesystem."""
    cases, skipped, failures = [], 0, []
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:") as archive:
        for member in archive:
            if screenshots is not None and member.name in ("desktop.png", "mobile.png"):
                if not member.isfile() or member.size > 5 * 1024**2:
                    raise ValueError("截图格式或大小异常")
                data = archive.extractfile(member).read()
                if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise ValueError("截图不是 PNG")
                (screenshots / member.name).write_bytes(data)
                continue
            if not member.isfile() or member.size > 2 * 1024**2:
                raise ValueError("测试记录格式或大小不合规")
            xml = archive.extractfile(member).read().decode("utf-8-sig")
            if "<!DOCTYPE" in xml or "<!ENTITY" in xml:
                raise ValueError("拒绝带外部声明的 XML")
            tree = ET.fromstring(xml)
            if tree.tag not in ("testsuite", "testsuites"):
                raise ValueError("无法识别测试报告")
            for case in tree.iter("testcase"):
                if case.find("skipped") is not None or case.get("status") in ("notrun", "disabled"):
                    skipped += 1
                    continue
                if not case.get("name"):
                    raise ValueError("用例无标识")
                cases.append([case.get("classname", ""), case.get("name")])
                if any(case.find(k) is not None for k in ("error", "failure")):
                    failures.append(cases[-1])
    return dict(cases=cases, executed=len(cases), skipped=skipped, failed=len(failures), failures=failures)


def same_tests(base, trial):
    before, after = (collections.Counter(map(tuple, t["cases"])) for t in (base, trial))
    return bool(before) and not (before - after) and max(after.values()) == 1


def capture(cmd, name, timeout):
    proc = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    data, log = bytearray(), bytearray()

    def drain(pipe, sink, limit):
        with pipe:
            while block := pipe.read(65536):
                if len(sink) < limit:
                    sink.extend(block[:limit-len(sink)])

    threads = [threading.Thread(target=drain, args=(pipe, buf, limit), daemon=True)
               for pipe, buf, limit in ((proc.stdout, data, 12*1024**2+1), (proc.stderr, log, 1024**2))]
    for t in threads:
        t.start()
    try:
        code = proc.wait(timeout=timeout)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()
            subprocess.run([*DOCKER, "rm", "-f", name], timeout=20, check=False,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for t in threads:
            t.join()
    return code, bytes(data), bytes(log)


class Builder:
    def __init__(self, tool, cache=None, files=None):
        self.tool = tool
        self.cache = cache
        self.command = COMMANDS[tool]
        tag = frontend.inputs(files)[0] if tool == "frontend" else IMAGES[tool]
        if tool == "browser":
            tag = frontend.browser_inputs(files)[0]
        spring = tool == "browser" and frontend.spring_backend(files)
        if spring:
            if cache and cache.resolve() == (Path.home() / ".m2/repository").resolve():
                raise ValueError("Spring 联合验收请单独指定工程专用离线缓存，不能挂载个人 Maven 仓库")
            self.command = frontend.SPRING_BUILD + self.command
        self.maven = tool in ("maven", "maven8") or spring
        if self.maven and (not cache or not (cache / "org/apache/maven").is_dir()
                                or (cache / "settings.xml").exists() or (cache / ".git").exists()):
            raise ValueError("Maven 需要专用的离线依赖缓存")
        try:
            self.image = subprocess.check_output(
                [*DOCKER, "image", "inspect", tag, "--format", "{{.Id}}"], timeout=20
            ).decode().strip()
        except subprocess.CalledProcessError as exc:
            if tool in ("frontend", "browser"):
                raise ValueError("请先使用「准备前端依赖」创建当前锁文件对应的本机镜像") from exc
            raise
        if not re.fullmatch("sha256:[a-f0-9]{64}", self.image):
            raise ValueError("无法冻结镜像")

    def run(self, files, executable, output):
        output.mkdir()
        name = "insightops-check-" + uuid.uuid4().hex
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            materialize(root, files, executable)
            root.chmod(0o755)
            mounts = [(root, "/source")]
            if self.maven:
                mounts.append((self.cache.resolve(), "/offline-repo"))
            if self.tool == "gradle" and self.cache and (self.cache / "modules-2").is_dir():
                modules = self.cache / "modules-2"
                if modules.is_symlink() or not modules.resolve().is_relative_to(self.cache.resolve()):
                    raise ValueError("请使用非链接的 Gradle 缓存")
                mounts.append((modules.resolve(), "/gradle-cache/modules-2"))
            args = [*DOCKER, "run", "--rm", "--pull=never", "--name", name, "--network=none",
                    "--cap-drop=ALL", "--security-opt=no-new-privileges", "--read-only",
                    "--pids-limit=256", "--memory=2g", "--cpus=2", "--user=65534:65534",
                    "--tmpfs=/tmp:rw,nosuid,nodev,exec,size=1024m,mode=1777", "-e", "HOME=/tmp",
                    "-e", "MAVEN_OPTS=-Duser.home=/tmp", "--log-driver=none"]
            if self.tool == "gradle" and len(mounts) > 1:
                args.extend(["-e", "GRADLE_RO_DEP_CACHE=/gradle-cache"])
            for path, dest in mounts:
                if "," in str(path):
                    raise ValueError("挂载路径不能含逗号")
                args.extend(["--mount", f"type=bind,source={path},target={dest},readonly"])
            # All shell text is fixed here. Neither task/model text nor paths are interpolated.
            pattern = ("-path '*/target/surefire-reports/TEST-*.xml'" if self.tool in ("maven", "maven8")
                       else "-path './tests.xml'")
            if self.tool == "gradle":
                pattern = "-path '*/build/test-results/test/TEST-*.xml'"
            setup = ("set -e; mkdir /tmp/project; cd /tmp/project; cp -R /source/. .; "
                     "chmod -R u+w .; rm -f ./tests.xml; ")
            script = (setup +
                      "find . -type f -path '*/target/surefire-reports/TEST-*.xml' -delete; "
                      "find . -type f -path '*/build/test-results/test/TEST-*.xml' -delete; "
                      "code=0; ( " + COMMANDS[self.tool] + " ) >&2 || code=$?; "
                      "find . -type f " + pattern + " -print0 | tar --null -T - -cf -; exit $code")
            if self.tool == "browser":
                script = (setup
                          + "code=0; ( " + self.command + " ) >&2 || code=$?; "
                          + "cd /tmp; tar -cf - browser.xml desktop.png mobile.png; exit $code")
            args.extend(["--entrypoint", "/bin/sh", self.image, "-c", script])
            code, raw, log = capture(args, name, 300)
        (output / "build.log").write_bytes(log)
        (output / "junit.tar").write_bytes(raw)
        result = dict(tool=self.tool, image=self.image, exitCode=code, xmlArchiveSha256=digest(raw),
                      command=self.command, cases=[], executed=0, failed=0, skipped=0)
        try:
            if len(raw) > 12 * 1024**2:
                raise ValueError("测试报告超过上限")
            result.update(reports(raw, output if self.tool == "browser" else None))
            if (self.tool == "pytest" and code == 2 and b"during collection" in log
                    and result["cases"] == result["failures"] and all(not c[0] for c in result["cases"])):
                result.update(collectionErrors=result["failures"], executed=0, cases=[])
            if self.tool == "browser":
                if sorted(result["cases"]) != [["browser", "desktop"], ["browser", "mobile"]]:
                    raise ValueError("缺少双视口浏览器结果")
                result["screenshots"] = {p: digest((output / p).read_bytes()) for p in ("desktop.png", "mobile.png")}
        except (ValueError, FileNotFoundError, ET.ParseError, tarfile.TarError):
            result["invalidEvidence"] = True
        result["passed"] = (code == 0 and result["executed"] > 0 and result["failed"] == 0
                            and not result.get("invalidEvidence", False))
        (output / "result.json").write_bytes(canonical(result))
        return result
