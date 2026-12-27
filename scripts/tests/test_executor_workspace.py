from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import build, workspace, checkpoint, batch, runner
from unittest.mock import patch


class WorkspaceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.repo = self.root / "repo"
        self.repo.mkdir()
        build.git(self.repo, "init", "-q")
        build.materialize(self.repo, {"a/task.py": b"symbol=1\n", "b/job.py": b"from a.task import symbol\n",
                                      "b/pyproject.toml": b"", "ab/secret.key": b"excluded"}, set())
        build.git(self.repo, "add", ".")
        build.git(self.repo, "-c", "user.name=QA", "-c", "user.email=qa@example.invalid", "commit", "-qm", "init")
        self.rev = build.head(self.repo)
        self.task = dict(repo=str(self.repo), revision=self.rev, tool="pytest", question="test", scope=["a", "b"])

    def test_local_index_and_boundaries(self):
        result = workspace.analyze(self.repo, "symbol")
        self.assertEqual(result["matches"], 2)
        self.assertEqual(result["manifests"], ["b/pyproject.toml"])
        self.assertNotIn("symbol=1", workspace.describe(result))
        self.assertRaises(ValueError, build.snapshot, self.repo, self.rev)
        files, _ = build.snapshot(self.repo, self.rev, ["a/"])
        self.assertEqual(list(files), ["a/task.py"])
        for paths in ([".."], ["a", "c"], ["/"], ["a/../b"]):
            self.assertRaises(ValueError, build.snapshot, self.repo, self.rev, paths)

    def test_invalid_and_unauthorized(self):
        file = self.root / "plan.json"
        for changes in (dict(cmd="test"), dict(attempts=True), dict(scope="../"), dict(revision="HEAD")):
            checkpoint.write(file, dict(tasks=[dict(self.task, **changes)]))
            self.assertRaises(ValueError, batch.load, file)
        result = batch.run(dict(tasks=[dict(self.task, create=["ab/file.py"])]), self.root)
        self.assertIn("超出", result[0]["error"])

    @patch.object(runner, "Builder", side_effect=ValueError("test"))
    def test_independent_failures(self, builder):
        for more in (False, True):
            plan = dict(tasks=[self.task, self.task], continueOnFailure=more)
            rows = batch.run(plan, self.root)
            self.assertEqual(len(rows), 1 + int(more))
            self.assertEqual(rows, batch.run(plan, self.root))
            self.assertTrue(all(row["status"] == "ERROR" for row in rows))
        self.assertEqual(builder.call_count, 6)
