from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import frontend, build
import io
import tarfile
import json


class BrowserTest(unittest.TestCase):
    def test_spring_requires_an_explicit_entry_and_separate_cache(self):
        root = Path(__file__).parent / "fixtures/spring-vue"
        files = {name: (root / name).read_bytes() for name in
                 ("index.html", "insightops.browser.json", "backend/pom.xml")}
        tag, _ = frontend.browser_inputs(files)
        self.assertNotEqual(tag, frontend.browser_inputs({"index.html": b""})[0])
        for cache in (None, Path.home() / ".m2/repository"):
            self.assertRaises(ValueError, build.Builder, "browser", cache, files)
        del files["backend/pom.xml"]
        files["server.cjs"] = b""
        self.assertRaises(ValueError, frontend.browser_inputs, files)

    def test_backend_requires_explicit_local_contract(self):
        rule = dict(path="/api/orders", method="POST", status=201)
        def validate(api, **extra):
            script = dict(backend="node", requests=[api], steps=[dict(action="visible", selector="#done")], **extra)
            return frontend.browser_inputs({"index.html": b"", "server.cjs": b"",
                                            "insightops.browser.json": json.dumps(script).encode()})
        self.assertTrue(validate(rule))
        for invalid in [dict(rule, path="//host/api"), dict(rule, method="TRACE"), dict(rule, path="/api/../secret")]:
            self.assertRaises(ValueError, validate, invalid)
        self.assertRaises(ValueError, validate, rule, command="custom")

    def test_local_only(self):
        steps = [{"action": "text", "selector": "#total", "value": "60"}]

        def validate(path, actions):
            data = json.dumps(dict(path=path, steps=actions)).encode()
            return frontend.browser_inputs({"index.html": b"", "insightops.browser.json": data})

        self.assertTrue(validate("/calculator", steps)[0].startswith("insightops-browser:"))
        for path in ("//site", "https://example.org", "/\\host"):
            self.assertRaises(ValueError, validate, path, steps)
        for actions in ([], steps * 25, [{"action": "click", "selector": "button"}],
                        [*steps, dict(action="eval", selector="body")]):
            self.assertRaises(ValueError, validate, "/", actions)

    def test_only_exact_png_names(self):
        for name, data in (("desktop.png", b"junk"), ("../mobile.png", b"\x89PNG\r\n\x1a\n")):
            buf = io.BytesIO()
            with tarfile.open(fileobj=buf, mode="w") as tar:
                entry = tarfile.TarInfo(name)
                entry.size = len(data)
                tar.addfile(entry, io.BytesIO(data))
            with tempfile.TemporaryDirectory() as directory, self.assertRaises(ValueError):
                build.reports(buf.getvalue(), Path(directory))
