from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from unittest.mock import patch

from remote_executor import checkpoint, proposal, sequence


class PlanTest(unittest.TestCase):
    def test_invalid_plan(self):
        ok = {"goal": "task", "write": ["a.py"]}
        for steps in ([], [ok, ok], [dict(ok, write=["outside.py"])], [dict(ok, shell="unsafe")]):
            self.assertRaises(ValueError, sequence.validate, {"steps": steps}, ["a.py"], [])
        self.assertRaises(ValueError, sequence.validate, {"steps": [ok]}, ["a.py"], ["b.py"])

    def test_replan_uses_current_copy_and_original_coverage(self):
        task = dict(fields=dict(question="increase"))
        files = {"a.py": b"n=0\n"}
        events = []
        baseline = dict(passed=True, cases=[["price", "total"]], skipped=0, executed=1, failed=0, exitCode=0)
        requests = []

        def model(system, data, path):
            checkpoint.write(path/"model.json", dict(requested=proposal.MODEL, returned=proposal.MODEL,
                                                      estimatedCny=0.0))
            requests.append(data)
            if "sources" in data:
                old = data["sources"]["a.py"]
                return {"edits": [dict(path="a.py", old=old, new="n=1\n" if old == "n=0\n" else "n=2\n")]}
            return dict(steps=[dict(goal="next", write=["a.py"])])

        class Builder:
            def run(self, current, executable, out):
                out.mkdir()
                if current["a.py"] == b"n=1\n":
                    return dict(baseline, passed=False, failed=1, exitCode=1)
                return baseline

        with tempfile.TemporaryDirectory() as tmp, patch.object(proposal, "request_json", side_effect=model):
            folder = Path(tmp)
            second, diff, _ = sequence.run(task, files, set(), Builder(), folder, {"a.py": "n=0\n"},
                                           ["a.py"], baseline, 2, events.append, None)
            self.assertTrue(second["passed"])
            self.assertIn("REPLAN", events)
            self.assertIn(b"+n=2", diff)
            self.assertIn(b"-n=0", diff)
            self.assertEqual(files["a.py"], b"n=0\n")
            self.assertEqual(requests[2]["diagnosis"]["failed"], 1)
            self.assertEqual(requests[3]["sources"]["a.py"], "n=1\n")
