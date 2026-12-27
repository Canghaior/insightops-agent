from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import diagnosis


class CompileTest(unittest.TestCase):
    def test_only_local_targeted_compile(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            log = folder / "build.log"
            log.write_text("[ERROR] /project/src/Main.java:[16,7] cannot find symbol")
            result = dict(failed=0, executed=0, exitCode=1)
            diagnosis_result = diagnosis.analyze(folder, result, {"src/Main.java": ""})
            for local, paths, expected in [(True, ["src/Main.java"], True), (False, ["src/Main.java"], False),
                                           (True, ["other"], False)]:
                self.assertEqual(diagnosis.can_repair(result, diagnosis_result, paths, local), expected)
            log.write_text("Caused by: NullPointerException\nat CronTriggerFactoryBean.afterPropertiesSet"
                           "\nat pkg.Main.afterPropertiesSet(Main.java:28)")
            issue = diagnosis.analyze(folder, result, {"src/Main.java": ""})
            self.assertEqual(issue["kind"], "quartz")
            self.assertEqual(issue["locations"], [{"file": "src/Main.java", "line": 28}])
            log.write_text("NoSuchMethodError at Main.java:28")
            self.assertFalse(diagnosis.can_repair(result, diagnosis.analyze(folder, result, {"src/Main.java": ""}),
                                                   ["src/Main.java"], True))
