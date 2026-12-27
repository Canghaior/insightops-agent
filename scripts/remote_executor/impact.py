"""Resolve static source references locally. Never execute repository code or authorize a model."""
import ast
from collections import defaultdict, deque
import posixpath
import re

from . import workspace
from .cloud import canonical

EXT = (".js", ".ts", ".jsx", ".tsx", ".vue", ".mjs", ".cjs", ".css", ".scss", ".py")
TEST = re.compile(r"(^|/)(test[s]?/|test_|__tests__/)|(?:Test|IT)\.java$|\.(spec|test)\.", re.I)


def references(path, source):
    base = posixpath.dirname(path)
    if path.endswith(".py"):
        try:
            nodes = ast.walk(ast.parse(source))
        except (SyntaxError, RecursionError, ValueError):
            for module in re.findall(r"(?m)^\s*(?:from|import)\s+([\w.]+)", source):
                yield module.replace(".", "/")
            return
        for node in nodes:
            if (isinstance(node, ast.Call) and node.args and isinstance(node.args[0], ast.Constant)
                    and isinstance(node.args[0].value, str)
                    and ((isinstance(node.func, ast.Name) and node.func.id == "__import__")
                         or (isinstance(node.func, ast.Attribute) and node.func.attr == "import_module"
                             and isinstance(node.func.value, ast.Name) and node.func.value.id == "importlib"))):
                name = node.args[0].value
                if re.fullmatch(r"[\w.]+", name) and not name.startswith("."):
                    yield name.replace(".", "/")
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    yield alias.name.replace(".", "/")
            elif isinstance(node, ast.ImportFrom):
                parent = posixpath.join(base, *([".."] * (node.level - 1))) if node.level else ""
                mod = posixpath.normpath(posixpath.join(parent, (node.module or "").replace(".", "/")))
                yield mod
                for name in node.names:
                    yield posixpath.normpath(posixpath.join(mod, name.name))
    elif path.endswith(".java"):
        yield from re.findall(r'\b(?:Class\.forName|loadClass)\s*\(\s*"([\w.]+)"\s*[,)]', source)
        package = re.search(r"\bpackage\s+([\w.]+)\s*;", source)
        if package:
            for symbol in set(re.findall(r"\b[A-Z][A-Za-z0-9_]*\b", source)):
                yield package[1] + "." + symbol
        for name in re.findall(r"\bimport\s+(?:static\s+)?([\w.]+)(?:\*)?\s*;", source):
            yield name
    else:
        for name in re.findall(r"""(?:\bfrom\s*|\b(?:import|require)\s*\(?\s*|#\s*include\s*|@import\s*)['"<]([^'">\s]{1,240})""", source):
            if name.startswith("@/"):
                yield "src/" + name[2:]
            elif name.startswith(".") or "#include" in source:
                yield posixpath.normpath(posixpath.join(base, name))
                yield name


def graph(repo, query=""):
    deps, aliases, sizes, rejected = {}, defaultdict(set), {}, set()

    def visit(path, text):
        sizes[path] = len(text.encode())
        if any(p.startswith(".") for p in path.split("/")) or re.search(
                r"(?i)-----BEGIN .*PRIVATE KEY|sk-[a-z0-9_-]{20,}", text):
            rejected.add(path)
        deps[path] = set(references(path, text))
        aliases[path].add(path)
        stem, ext = posixpath.splitext(path)
        if ext in EXT:
            aliases[stem].add(path)
            if stem.endswith(("/__init__", "/index")):
                aliases[posixpath.dirname(path)].add(path)
            if path.startswith("src/"):
                aliases[stem[4:]].add(path)
        if ext == ".java":
            package = re.search(r"\bpackage\s+([\w.]+)\s*;", text)
            if package:
                aliases[package[1] + "." + posixpath.basename(stem)].add(path)
                aliases[package[1] + "."].add(path)

    summary = workspace.analyze(repo, query, visit)
    forward = {k: set() for k in deps}
    backward = defaultdict(set)
    for path, refs in deps.items():
        for ref in refs:
            if path.endswith(".java") and ref not in aliases and "." in ref and not ref.endswith("."):
                ref = ref.rsplit(".", 1)[0]
            targets = aliases.get(ref, ())
            if len(targets) == 1 or ref.endswith("."):
                forward[path].update(targets)
        forward[path].discard(path)
        for target in forward[path]:
            backward[target].add(path)
    return summary, forward, backward, sizes, rejected


def trace(repo, targets=(), query="", depth=4):
    if not 1 <= depth <= 12 or not (targets or query.strip()):
        raise ValueError("请指定源码路径或关键词，深度限 1 到 12")
    info, forward, back, sizes, rejected = graph(repo, query)
    roots = list(dict.fromkeys(targets)) or [h["file"] for h in info["hits"][:5] if h["file"] in forward]
    if not roots or not set(roots) <= forward.keys():
        raise ValueError("目标不在源码索引中，请检查路径或检索范围")
    order, seen = [], set(roots)
    queue = deque((p, 0) for p in roots)
    while queue:
        node, distance = queue.popleft()
        order.append(node)
        if distance >= depth:
            continue
        for path in sorted(forward[node] | back[node]):
            if path not in seen:
                seen.add(path)
                queue.append((path, distance + 1))
    related = sorted(order[len(roots):], key=lambda p: not TEST.search(p))
    context, budget = [], sum(sizes[p] for p in roots)
    for p in related:
        if p not in rejected and len(context) + len(roots) < 12 and budget + sizes[p] < 57000:
            context.append(p)
            budget += sizes[p]
    paths = {p.split("/")[0] for p in order}
    paths.update(m for m in info["manifests"] if "/" not in m)
    scope = sorted(paths) if len(paths) <= 32 else []
    return dict(revision=info["revision"], indexed=info["scanned"], omitted=info["omitted"], targets=roots,
                dependencies={p: sorted(forward[p]) for p in roots}, consumers={p: sorted(back[p]) for p in roots},
                affected=len(order), tests=[p for p in order if TEST.search(p)][:100],
                context=context, suggestedScope=scope, related=order[:100])


def display(result):
    lines = [result["revision"], f"已索引 {result['indexed']} 份 · 跳过 {result['omitted']} 份 · "
             f"静态关联 {result['affected']} 份（动态引用需复核）"]
    for name in result["targets"]:
        lines += [name, "  引用 " + ", ".join(result["dependencies"][name]),
                  "  被引用 " + ", ".join(result["consumers"][name])]
    lines += ["关联测试", *result["tests"], "建议只读文件", ";".join(result["context"]),
              "建议构建范围（需补充项目配置与资源）", ";".join(result["suggestedScope"])]
    return "\n".join(lines)


def window(approved, writable, question):
    """Choose a bounded, deterministic read window from explicitly approved sources."""
    chosen = {p: approved[p] for p in writable}
    if len(chosen) > 12 or len(canonical(chosen)) > 64000:
        raise ValueError("单步授权的实现过大，请按文件拆分")
    imports = {p: set(references(p, body or "")) for p, body in approved.items()}
    stems = {p: posixpath.splitext(posixpath.basename(p))[0] for p in approved}
    def points(path):
        score = 8 if path in question else 0
        for target in writable:
            for src, dst in ((target, path), (path, target)):
                if any(r.replace(".", "/").endswith("/" + stems[dst]) or r == stems[dst]
                       for r in imports[src]):
                    score += 6
            if posixpath.dirname(path) == posixpath.dirname(target):
                score += 1
        return score + 2 * bool(TEST.search(path))
    for path in sorted(set(approved) - chosen.keys(), key=lambda p: (-points(p), p)):
        if len(chosen) == 12:
            break
        if approved[path] is not None and len(canonical({**chosen, path: approved[path]})) <= 64000:
            chosen[path] = approved[path]
    return chosen
