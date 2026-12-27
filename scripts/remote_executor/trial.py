"""Bounded repair attempts. No log text, local paths or unrelated files in feedback."""
import json
import re

from . import proposal
from .build import same_tests
from .cloud import canonical
from .diagnosis import analyze

TARGETS = {
    "gradle": ("src/test/java/InsightOpsRegressionTest.java", "使用项目自带的 JUnit，公开类 InsightOpsRegressionTest。"),
    "maven8": ("src/test/java/InsightOpsRegressionTest.java", "使用 Java 8 和 JUnit 4，公开类 InsightOpsRegressionTest。"),
    "frontend": ("insightops-regression.test.mjs", "使用项目已有测试框架，ES 模块格式，独立测试文件放在根目录。"),
    "pytest": ("test_insightops_regression.py", "使用 pytest，函数名 test_insightops_regression。"),
    "maven": ("src/test/java/InsightOpsRegressionTest.java", "使用 JUnit 5，类名 InsightOpsRegressionTest。"),
    "cmake": ("insightops_regression.cpp", "写出有 main 函数的独立 C++ 测试，声明被测函数，失败返回非零。"),
}


def add_test(files, tool, edit, source):
    path = TARGETS[tool][0]
    if path.casefold() in {p.casefold() for p in files}:
        raise ValueError("已有同名测试，拒绝覆盖")
    updated = {**files, path: source}
    if tool == "cmake":
        if (len(edit) != 1 or not re.fullmatch(r"[a-zA-Z0-9_./-]+\.(cpp|cc|cxx)", edit[0])
                or "CMakeLists.txt" not in files):
            raise ValueError("CMake 回归测试仅支持一个可独立编译的 C++ 实现文件")
        # Add only this fixed harness to disposable copies. No model-generated CMake.
        updated["CMakeLists.txt"] += (
            f"\nadd_executable(io_regression {path} {edit[0]})\n"
            "add_test(NAME io_regression COMMAND io_regression)\n").encode()
    return updated


def reproduced(base, red):
    original = set(map(tuple, base["cases"]))
    return (red["exitCode"] != 0 and red["failed"] > 0 and same_tests(base, red)
            and red["skipped"] == base["skipped"]
            and not original.intersection(map(tuple, red["failures"])))


def repair(task, files, executable, builder, folder, chosen, edit, first,
           attempts, regression, guard, initial=None):
    feedback = dict(reason="修复已存在的失败用例，不得修改测试", diagnosis=initial) if initial else None
    trial_result, regression_code = None, None
    summary = []
    red = None
    for n in range(1, attempts + 1):
        output = folder if n == 1 else folder / f"attempt-{n}"
        output.mkdir(exist_ok=True)
        guard("PROPOSE" if n == 1 else "RETRY")
        target = TARGETS[builder.tool][1] if regression and red is None else None
        changes = proposal.propose(task, chosen, edit, output, feedback=feedback, test_target=target)
        candidate = proposal.apply_edits(files, edit, changes)
        patch = proposal.make_patch(files, candidate, executable)
        (output / "trial.diff").write_bytes(patch)
        guard("TEST")
        problem = ""
        failure = None
        trial_result = builder.run(candidate, executable, output / "candidate")
        matched = same_tests(first, trial_result) if first["cases"] else (
            initial and trial_result["executed"] > 0 and
            trial_result["executed"] == len(set(map(tuple, trial_result["cases"]))))
        if (not trial_result["passed"] or not matched
                or trial_result["skipped"] > first["skipped"]):
            problem = "候选未通过原有测试、缺少原用例或增加跳过项"
            failure = analyze(output / "candidate", trial_result, chosen)
        elif regression:
            if red is None:
                source = (output / "regression.txt").read_bytes()
                before = builder.run(add_test(files, builder.tool, edit, source),
                                     executable, output / "regression-before")
                if reproduced(first, before):
                    red, regression_code = before, source
                else:
                    problem = "新增测试未能在原版单独复现问题"
                    failure = analyze(output / "regression-before", before, chosen)
            if red:
                guard("TEST")
                green = builder.run(add_test(candidate, builder.tool, edit, regression_code),
                                    executable, output / "regression-after")
                if (not green["passed"] or not same_tests(red, green)
                        or green["skipped"] > red["skipped"]):
                    problem = "候选未能通过固定的新增测试"
                    failure = analyze(output / "regression-after", green, chosen)
        metrics = json.loads((output / "model.json").read_bytes())
        summary.append(dict(attempt=n, problem=problem, regression=regression, diagnosis=failure,
                            requested=metrics["requested"], returned=metrics["returned"],
                            estimatedCny=metrics.get("estimatedCny")))
        (folder / "attempts.json").write_bytes(canonical(summary))
        if not problem:
            return trial_result, patch, ""
        if failure["kind"] == "dependency":
            return trial_result, b"", failure["hint"]
        # Include only previous proposed edits and aggregate numbers, never test output.
        feedback = dict(reason=problem, diagnosis=failure)
        if red and len(regression_code) <= 8000:
            feedback["fixedRegression"] = regression_code.decode()
        if len(canonical(changes)) <= 12000:
            feedback["edits"] = changes
    return trial_result, b"", problem + "，已到达尝试上限。"
