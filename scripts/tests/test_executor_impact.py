from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import impact
from unittest.mock import patch


class ImpactTest(unittest.TestCase):
    def test_literal_dynamic_imports_only(self):
        source = 'importlib.import_module("billing.rates")\n__import__(user_input)'
        self.assertEqual(list(impact.references("a.py", source)), ["billing/rates"])
        java = 'Class.forName("shop.Order"); loader.loadClass("shop.Price"); Class.forName(name);'
        self.assertEqual(list(impact.references("a.java", java)), ["shop.Order", "shop.Price"])

    def test_dynamic_window_only_reads_authorized_paths(self):
        data = {f"foo/{i}.py": "x = 3" for i in range(24)}
        data.update({"a.py": "from z import price", "z.py": "price = 3", "tests/test_price.py": "import a"})
        view = impact.window(data, ["a.py"], "price")
        self.assertEqual(len(view), 12)
        self.assertIn("z.py", view)
        self.assertIn("tests/test_price.py", view)
        self.assertRaises(ValueError, impact.window, {"a.py": "x"*65000}, ["a.py"], "")

    def test_static_imports_and_cycles(self):
        samples = {"ui/a.ts": 'import C from "./C.vue"', "ui/C.vue": 'import {a} from "./a"',
                   "ui/a.test.ts": 'import "./a"', "pkg/__init__.py": "", "pkg/b.py": "from .a import f",
                   "pkg/a.py": "def f(): pass", "src/X.java": "package t; class X {}",
                   "src/XTest.java": "package t; class XTest { X value; }",
                   "other/Use.java": "package t2; import t.X; class Use {}",
                   "cpp/c.cpp": '#include "c.hpp"', "cpp/c.hpp": "int f();"}
        def visit_all(repo, query, visit):
            for key, data in samples.items():
                visit(key, data)
            return dict(revision="f"*40, scanned=len(samples), omitted=0, manifests=[])
        with patch.object(impact.workspace, "analyze", side_effect=visit_all):
            self.assertEqual(impact.trace(".", ["ui/a.ts"])["affected"], 3)
            self.assertIn("pkg/a.py", impact.trace(".", ["pkg/b.py"])["context"])
            row = impact.trace(".", ["src/X.java"])
            self.assertEqual(row["tests"], ["src/XTest.java"])
            self.assertIn("other/Use.java", row["consumers"]["src/X.java"])
            self.assertEqual(impact.trace(".", ["cpp/c.hpp"])["context"], ["cpp/c.cpp"])
            self.assertRaises(ValueError, impact.trace, ".", ["../bad"])
