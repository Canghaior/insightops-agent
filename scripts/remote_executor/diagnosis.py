"""Derive bounded, structured repair hints without disclosing build output."""
from pathlib import Path
import re

from .cloud import canonical

RULES = [
    ("dependency", r"PluginResolutionException|DependencyResolutionException|Could not resolve .*classpath|"
     r"ERESOLVE|NoSuchMethodError|IncompatibleClassChangeError|UnsupportedClassVersionError",
     "依赖解析、二进制版本或工具链冲突。请核对锁文件、JDK 和离线缓存，不自动修改依赖。"),
    ("quartz", r"CronTriggerFactoryBean\.afterPropertiesSet",
     "Quartz 触发器初始化异常。核对 JobDetail 绑定、无绑定定义、触发器键与数据库计划。"),
    ("binding", r"UnsatisfiedDependencyException|BeanCreationException|Failed to load ApplicationContext",
     "容器初始化失败，检查依赖注入、构造参数和启动顺序。"),
    ("type", r"unreported exception|cannot be applied to given types|does not override|cannot be converted to",
     "接口签名与编译环境不兼容，请核对参数、返回值和受检异常。"),
    ("browser", r"Browser assertion failed",
     "页面操作或断言未通过，请核对事件处理、渲染结果和对应步骤的截图。"),
    ("import", r"ModuleNotFoundError|ImportError|Cannot find module|Cannot resolve module|ERR_MODULE_NOT_FOUND|Failed to resolve import",
     "模块或导入失败。检查原版已有接口、模块路径和导出名。独立测试禁止引用新模块。"),
    ("dependency", r"Cannot access .*offline|has not been downloaded|npm error code ENOTCACHED|Could not resolve dependencies",
     "离线依赖缺失，请在本机准备缓存，停止自动试改。"),
    ("syntax", r"SyntaxError|IndentationError|error TS1\d\d\d|expected .* before|illegal start of|';' expected",
     "存在语法或缩进错误，请检查报错位置附近的语句与括号。"),
    ("type", r"TypeError|ClassCastException|incompatible types|error TS[23]\d\d\d|no matching function",
     "类型或参数不匹配，请对照被调用函数的签名与返回类型。"),
    ("symbol", r"cannot find symbol|undefined reference|not declared in this scope|NameError|ReferenceError",
     "标识符或链接失败，请核对符号声明、导入和调用位置。"),
    ("assertion", r"AssertionError|assertion failed|AssertionFailedError|assert .* ==|expected:.*but was:",
     "断言失败，检查边界、单位、预期值与实际值。"),
    ("runtime", r"IndexError|KeyError|NullPointerException|ValueError|RangeError|ZeroDivisionError",
     "运行期异常，检查输入边界、缺失值与空对象。"),
]


def analyze(folder, result, chosen):
    path = folder / "build.log"
    log = path.read_bytes()[:1024*1024].decode("utf-8", errors="replace") if path.exists() else ""
    log = re.sub(r"\x1b\[[0-9;]*m", "", log)
    code, hint = next(((k, msg) for k, rx, msg in RULES if re.search(rx, log, re.I)),
                      ("tests", "核对用例覆盖、执行状态和验收条件。"))
    locations = []
    for name in chosen:
        short = Path(name).name
        names = [name]
        if short != name and sum(Path(p).name == short for p in chosen) == 1:
            names.append(short)
        pattern = r"(?<![\w.-])(?:" + "|".join(map(re.escape, names)) + r')(?::\[?|", line |\()(\d{1,6})'
        for found in re.finditer(pattern, log):
            ref = dict(file=name, line=int(found[1]))
            if ref not in locations:
                locations.append(ref)
            if len(locations) >= 6:
                break
        if len(locations) >= 6:
            break
    # Do not send test names unless they occur literally in already-authorized input.
    cases = []
    for case in result.get("failures", [])[:8]:
        name = case[-1]
        if re.fullmatch(r"[\w.-]{1,100}", name) and any(name in (v or "") for v in chosen.values()):
            cases.append(name)
    report = dict(kind=code, hint=hint, locations=locations, cases=cases,
                  failed=result["failed"], exitCode=result["exitCode"])
    if folder.is_dir():
        (folder / "diagnosis.json").write_bytes(canonical(report))
    return report


def can_repair(result, diagnosis, writable, local):
    if result.get("invalidEvidence") or diagnosis["kind"] in ("dependency", "import"):
        return False
    if result["executed"]:
        return result["failed"] > 0 and result["exitCode"] in (1, 8)
    # Never use a compiler-only baseline for a workbench receipt.
    return (local and result["exitCode"] in (1, 2) and diagnosis["kind"] in ("syntax", "type", "symbol")
            and any(p["file"] in writable for p in diagnosis["locations"]))
