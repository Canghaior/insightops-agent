"""Index a committed tree and search bounded batches of source locally."""
from collections import Counter
from pathlib import PurePosixPath

from . import build, proposal

MARKERS = {"pom.xml", "package.json", "pyproject.toml", "requirements.txt", "CMakeLists.txt", "setup.py"}
SKIP = {"target", "dist", "node_modules", "vendor", "build", ".venv", "__pycache__"}


def analyze(repo, query="", visit=None):
    if len(query) > 160:
        raise ValueError("检索词过长")
    rev = build.head(repo)
    counts, markers, hits = Counter(), [], []
    query = query.strip().casefold()
    batch, size, scanned, omitted, total = [], 0, 0, 0, 0

    def flush():
        if not batch:
            return
        blobs, _ = build.read_blobs(repo, batch)
        for path, raw in blobs.items():
            if b"\0" in raw:
                continue
            source = raw.decode("utf-8", "replace")
            if visit is not None:
                visit(path, source)
            if not query:
                continue
            lines = source.casefold().splitlines()
            matches = [n for n, line in enumerate(lines, 1) if query in line]
            if matches or query in path.casefold():
                hits.append(dict(file=path, lines=matches[:6], count=len(matches)))
        batch.clear()

    for row in build.git(repo, "ls-tree", "-rlz", rev).split(b"\0"):
        if not row:
            continue
        meta, name = row.split(b"\t", 1)
        total += 1
        mode, _, oid, length = meta.split()
        try:
            path = build.safe_name(name.decode())
        except ValueError:
            continue
        parts = PurePosixPath(path).parts
        if mode not in (b"100644", b"100755") or SKIP.intersection(parts):
            continue
        counts[parts[0] if len(parts) > 1 else "."] += 1
        if parts[-1] in MARKERS:
            markers.append(path)
        if (not query and visit is None) or not proposal.SOURCE.fullmatch(path):
            continue
        n = int(length)
        if n > 512 * 1024 or size + n > 256 * 1024**2 or scanned >= 50000:
            omitted += 1
            continue
        batch.append((path, oid, n, mode))
        scanned += 1
        size += n
        if len(batch) >= 64:
            flush()
    flush()
    if build.head(repo) != rev:
        raise ValueError("检索时仓库提交发生变化，请重新分析")
    hits.sort(key=lambda h: (query not in h["file"].casefold(), -h["count"], h["file"]))
    return dict(revision=rev, files=total, modules=dict(counts.most_common(100)), manifests=markers[:100],
                scanned=scanned, omitted=omitted, matches=len(hits), hits=hits[:100])


def describe(result):
    lines = [result["revision"], f"共 {result['files']} 项 · 检索 {result['scanned']} 份源码 · "
             f"因上限跳过 {result['omitted']} · 命中 {result['matches']} 份（各列表最多显示 100 项）",
             "命中路径与行号（仅在本机检索）"]
    lines.extend(h["file"] + "    " + ", ".join(map(str, h["lines"])) for h in result["hits"])
    lines.extend(["工程清单", *result["manifests"], "顶层目录及文件数"])
    lines.extend(f"{k}    {v}" for k, v in result["modules"].items())
    return "\n".join(lines)
