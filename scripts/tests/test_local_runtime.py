import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import Mock, patch


SCRIPTS = Path(__file__).resolve().parents[1]


class LocalStartTest(unittest.TestCase):
    def setUp(self):
        self.process = Mock()
        self.process.Error = OSError
        with patch.dict("sys.modules", psutil=self.process):
            self.stack = runpy.run_path(str(SCRIPTS / "local-stack.py"))

    def test_execution_needs_configured_model_but_reports_do_not(self):
        check = self.stack["check_model"]
        env = dict(INSIGHTOPS_LOCAL_EXECUTION_ENABLED="false")
        check(env)
        env["INSIGHTOPS_LOCAL_EXECUTION_ENABLED"] = "true"
        with self.assertRaisesRegex(ValueError, "INSIGHTOPS_LOCAL_EXECUTION_ENABLED=false"):
            check(env)
        env.update(DEEPSEEK_ENABLED="true", DEEPSEEK_API_KEY="test-only", SPRING_AI_MODEL_CHAT="openai")
        check(env)

    def test_preview_conflict_is_checkout_specific(self):
        with tempfile.TemporaryDirectory() as tmp:
            frontend = Path(tmp)
            lock = frontend / "node_modules/.vite/lock/a.json"
            lock.parent.mkdir(parents=True)
            lock.write_text(json.dumps(dict(command="preview", root=str(frontend), pid=123)))
            self.process.Process.return_value.cmdline.return_value = ["node", "vite.js", "preview"]
            with self.assertRaisesRegex(RuntimeError, "separate node_modules"):
                self.stack["check_preview"](frontend)
            self.stack["check_preview"](frontend / "independent")
            self.process.Process.side_effect = OSError("gone")
            self.stack["check_preview"](frontend)
            self.assertTrue(lock.exists())
