import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import build, checkpoint, cloud, history, monitor, proposal, runner, trial
from remote_executor.local import LocalTask


def task():
    return dict(reportId=str(uuid.uuid4()), id=str(uuid.uuid4()), previousVersionId=None,
                fields=dict(readiness="READY", question="test"))


def archive(xml):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        info = tarfile.TarInfo("tests.xml")
        info.size = len(xml)
        tar.addfile(info, io.BytesIO(xml))
    return buf.getvalue()


class ExecutorTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.job = task()
        self.report = self.job["reportId"]
        self.version = self.job["id"]
        self.client = cloud.Cloud("https://example.invalid")
        self.client.account = dict(userId=str(uuid.uuid4()), workspaceId=str(uuid.uuid4()))
        self.client.history = MagicMock(return_value=dict(versions=[self.job], results=[]))

    def test_untrusted_site(self):
        for url in ("http://remote.com", "https://u:p@host", "https://host/path", "file:///tmp"):
            with self.assertRaises(ValueError):
                cloud.Cloud(url)

    def test_monitor_debounces_and_recovers(self):
        alarm = monitor.Alarm()
        sequence = [alarm.update(dict(issues=["error"] if x else [])) for x in (1, 0, 1, 1, 1, 0, 0)]
        self.assertEqual(["FAILED", "OK", "FAILED", "ALERT", "FAILED", "RECOVERED", "OK"], sequence)

    def test_monitor_checks_anonymous_access_and_model_configuration(self):
        with patch.object(monitor, "Cloud") as client:
            response = MagicMock(status_code=200)
            response.raw.read.side_effect = [b'<div id="app">', b'{"data":{"status":"OFF","model":{}}}', b"{}"]
            client.return_value.http.get.return_value.__enter__.return_value = response
            result = monitor.probe("https://example.invalid")
            self.assertEqual(["模型配置异常", "/api/v1/auth/me HTTP 200"], result["issues"])
            client.return_value.login.assert_not_called()
            client.return_value.close.assert_called_once()

    def test_regression_requires_extra_failure_without_original_failures(self):
        old = ["a", "old"]
        new = ["a", "new"]
        first = dict(cases=[old], skipped=0)
        red = dict(cases=[old, new], skipped=0, failed=1, failures=[new], exitCode=1)
        self.assertTrue(trial.reproduced(first, red))
        for updates in (dict(failures=[old]), dict(cases=[new]), dict(exitCode=0), dict(skipped=1)):
            self.assertFalse(trial.reproduced(first, {**red, **updates}))
        with self.assertRaises(ValueError):
            trial.add_test({"Test_InsightOps_regression.py": b""}, "pytest", [], b"")

    def test_retry_uses_original_files_and_freezes_regression(self):
        old, new = ["a", "old"], ["a", "new"]
        first = dict(cases=[old], skipped=0, passed=True, failed=0, exitCode=0)
        red = dict(cases=[old, new], skipped=0, passed=False, failed=1, failures=[new], exitCode=1)
        green = {**first, "cases": [old, new]}
        builder = MagicMock(tool="pytest")
        builder.run.side_effect = [first, red, red, first, green]
        def generate(task, chosen, edit, output, feedback, test_target):
            if feedback:
                self.assertIsNone(test_target)
                self.assertIn("固定", feedback["reason"])
            else:
                (output / "regression.txt").write_bytes(b"fixed")
            (output / "model.json").write_bytes(cloud.canonical(
                dict(requested=proposal.MODEL, returned=proposal.MODEL)))
            return [dict(path="x.py", old="0", new="2" if feedback else "1")]
        stages = []
        with patch.object(proposal, "propose", side_effect=generate):
            _, diff, problem = trial.repair(self.job, {"x.py": b"x=0\n"}, set(), builder, self.root,
                                            {}, ["x.py"], first, 2, True, stages.append)
        self.assertFalse(problem)
        self.assertIn(b"+x=2", diff)
        self.assertEqual(1, stages.count("RETRY"))
        self.assertEqual(builder.run.call_args.args[0]["test_insightops_regression.py"], b"fixed")

    def test_retry_stops_at_configured_limit(self):
        first = dict(cases=[["a", "old"]], skipped=0, passed=True, failed=0, exitCode=0)
        builder = MagicMock(tool="pytest")
        builder.run.return_value = {**first, "passed": False, "exitCode": 1, "failed": 1}
        def generate(task, chosen, edit, output, **kw):
            (output / "model.json").write_bytes(cloud.canonical(
                dict(requested=proposal.MODEL, returned=proposal.MODEL)))
            return [dict(path="x.py", old="0", new="1")]
        with patch.object(proposal, "propose", side_effect=generate) as mocked:
            _, diff, problem = trial.repair(self.job, {"x.py": b"x=0\n"}, set(), builder,
                                            self.root, {}, ["x.py"], first, 3, False, lambda _: None)
        self.assertEqual(3, mocked.call_count)
        self.assertFalse(diff)
        self.assertIn("上限", problem)

    def test_redirect_does_not_send_secret(self):
        response = MagicMock(status_code=307)
        self.client.http.request = MagicMock(return_value=response)
        with self.assertRaises(RuntimeError):
            self.client.login("name", "dummy")
        self.assertIs(self.client.http.request.call_args.kwargs["allow_redirects"], False)

    def test_only_latest_pending(self):
        old = task()
        self.job["previousVersionId"] = old["id"]
        history = dict(versions=[self.job, old], results=[])
        self.assertEqual(cloud.eligible(history), [self.job])
        self.job["fields"]["readiness"] = "NEEDS_MATERIALS"
        self.assertEqual(cloud.eligible(history), [])
        self.job["fields"]["readiness"] = "READY"
        history["results"].append(dict(taskVersionId=self.version))
        self.assertEqual(cloud.eligible(history), [])

    def test_frozen_baseline(self):
        baseline, system = str(uuid.uuid4()), str(uuid.uuid4())
        self.job.update(engineeringBaselineId=baseline, engineeringBaselineVersion=1, systemId=system)
        pom = b"<project/>"
        self.client.call = MagicMock(return_value=dict(baseline=dict(id=baseline, systemId=system, version=1),
            content=dict(evidence=dict(files=[dict(path="sources/pom.xml", size=len(pom), sha256=cloud.digest(pom))]))))
        self.client.check_baseline(self.job, "maven", {"pom.xml":pom})
        for tool in ("pytest", "maven"):
            with self.assertRaises(ValueError):
                self.client.check_baseline(self.job, tool, {"pom.xml":b"another version"})

    def test_no_path_escape(self):
        for p in ("../secrets", "C:\\bin", "a/CON.txt", "x/./a", "/abs", ".GiT/config", "a:stream"):
            with self.assertRaises(ValueError):
                build.safe_name(p)

    def test_model_writable_scope(self):
        files = {"main.py": b"a+a", "test_main.py": b"b"}
        with self.assertRaises(ValueError):
            proposal.selection(files, ["test_main.py"], [])
        for path, old in (("test_main.py","b"), ("main.py","a"), ("../other","c"), ("main.py","")):
            with self.assertRaises(ValueError):
                proposal.apply_edits(files, ["main.py"], [dict(path=path, old=old, new="x")])
        self.assertEqual(files["main.py"], b"a+a")

    def test_multi_module_new_files_and_exact_paths(self):
        files = {"cart/a.py": b"n=1\n", "api/b.py": b"v=2\n"}
        create = ["rates/c.py"]
        self.assertIsNone(proposal.selection(files, list(files), [], create)["rates/c.py"])
        changes = [dict(path="cart/a.py", old="1", new="2"),
                   dict(path="api/b.py", old="2", new="3"),
                   dict(path=create[0], old="", new="fee=1\n")]
        new = proposal.apply_edits(files, list(files) + create, changes)
        self.assertIn(b"new file", proposal.make_patch(files, new, set()))
        self.assertIn(b"new file", proposal.make_patch({}, {"a.py": b"x=0\n"}, set()))
        for path in ("CART/A.py", "../foo.py", ".git/a.py", "tests/x.py", "cart/a.py/new.py"):
            with self.assertRaises(ValueError):
                proposal.selection(files, [], [], [path])
        for bad in (changes[:-1], changes + changes[-1:], changes + [dict(path="x.py", old="", new="bad")]):
            with self.assertRaises(ValueError):
                proposal.apply_edits(files, list(files) + create, bad)

    def test_diagnosis_never_copies_raw_log(self):
        (self.root / "build.log").write_text(
            "secret=do-not-disclose\nModuleNotFoundError in src/code.py:33\n", encoding="utf8")
        result = dict(failed=1, exitCode=2, failures=[["x", "private_case"]])
        hint = runner.diagnosis.analyze(self.root, result, {"src/code.py": "print(1)"})
        self.assertEqual(hint["kind"], "import")
        self.assertEqual(hint["locations"], [dict(file="src/code.py", line=33)])
        self.assertNotIn("do-not-disclose", str(hint))
        self.assertNotIn("private_case", str(hint))

    def test_frontend_locked_dependencies(self):
        project = {"package.json": b'{"name":"ui","scripts":{"preinstall":"not-run"},"dependencies":{"vue":"^3.5.0"}}'}
        with self.assertRaises(ValueError):
            build.frontend.inputs(project)
        info = dict(resolved="https://registry.npmjs.org/vue/-/vue-3.5.0.tgz", integrity="sha512-" + "a"*86 + "==")
        lock = dict(lockfileVersion=3, packages={"": {}, "node_modules/vue": info})
        project["package-lock.json"] = cloud.canonical(lock)
        tag, data = build.frontend.inputs(project)
        self.assertTrue(tag.startswith("insightops-npm:"))
        self.assertNotIn("preinstall", str(data))
        info["resolved"] = "file:/private/x"
        project["package-lock.json"] = cloud.canonical(lock)
        with self.assertRaises(ValueError):
            build.frontend.inputs(project)
        for name in ("vite.config.ts", "app.test.tsx", "src/__tests__/foo.vue"):
            with self.assertRaises(ValueError):
                proposal.selection({name: b"x"}, [name], [])

    def test_resume_checks_scope_and_excludes_concurrent_workers(self):
        import threading
        local = LocalTask("fix")
        folder = self.root / "runs" / local.task["id"]
        stop = threading.Event()
        spec = dict(identity=local.identity(), taskHash=cloud.digest(cloud.canonical(local.task)),
                    modelChoice=proposal.MODEL)
        with self.assertRaises(checkpoint.Paused):
            with checkpoint.session(folder, spec, local.task, False, lambda _: None, stop) as advance:
                with self.assertRaises(RuntimeError):
                    with checkpoint.exclusive(folder):
                        self.fail("concurrent lock accepted")
                stop.set()
                advance("TEST")
        self.assertEqual("PAUSED", checkpoint.read(folder / "state.json")["stage"])
        self.assertFalse(history.records(folder.parent, {"origin": "https://example.invalid"}))
        self.assertEqual(history.records(folder.parent, local.identity())[0][-1], folder)
        self.assertEqual(history.load(folder)[2], local.task)
        with self.assertRaises(ValueError):
            with checkpoint.session(folder, {**spec, "create": ["new.py"]}, local.task, True, print, None):
                pass

    def test_cached_build_reuses_matching_results_and_rejects_changed_inputs(self):
        builder = MagicMock(image="sha256:original", tool="pytest")
        def build_once(files, executable, out):
            out.mkdir()
            (out / "build.log").write_bytes(b"log")
            (out / "junit.tar").write_bytes(b"tests")
            result = {"image": builder.image, "exitCode": 0, "xmlArchiveSha256": cloud.digest(b"tests")}
            checkpoint.write(out / "result.json", result)
            return result
        builder.run.side_effect = build_once
        cached = checkpoint.CachedBuild(builder, self.root)
        target = self.root / "baseline"
        cached.run({"a": b"sample"}, set(), target)
        cached.run({"a": b"sample"}, set(), target)
        builder.run.assert_called_once()
        with self.assertRaises(ValueError):
            cached.run({"a": b"changed"}, set(), target)
        (target / "junit.tar").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            cached.run({"a": b"sample"}, set(), target)

    @patch("remote_executor.proposal.configured_key", return_value="dummy-fixture")
    @patch("requests.Session.post")
    def test_model_cache_does_not_repeat_request_or_save_secret(self, post, key):
        post.return_value.status_code = 200
        post.return_value.json.return_value = dict(model=proposal.MODEL, usage={},
            choices=[dict(finish_reason="stop", message={"content": '{"edits":[]}'})])
        for _ in range(2):
            self.assertEqual([], proposal.propose(self.job, {"a.py":"x"}, ["a.py"], self.root))
        post.assert_called_once()
        with self.assertRaises(ValueError):
            proposal.propose(self.job, {"a.py":"y"}, ["a.py"], self.root)
        self.assertNotIn("dummy-fixture", (self.root / "proposal.json").read_text())

    def test_no_zero_test_or_missing_test_success(self):
        before = build.reports(archive(b'<testsuite><testcase name="one"/><testcase name="two"/></testsuite>'))
        after = build.reports(archive(b'<testsuite><testcase name="one"><skipped/></testcase></testsuite>'))
        self.assertEqual(after["executed"], 0)
        self.assertFalse(build.same_tests(before, after))
        after["cases"] = [["","one"], ["","other"]]
        self.assertFalse(build.same_tests(before, after))
        self.assertFalse(build.same_tests(before, dict(cases=before["cases"]*2)))

    def test_bad_xml(self):
        with self.assertRaises(ValueError):
            build.reports(archive(b'<!DOCTYPE test><testsuite/>'))

    def test_failing_build_counted(self):
        results = build.reports(archive(b'<testsuite><testcase name="a"><failure/></testcase></testsuite>'))
        self.assertEqual((results["failed"],results["executed"]), (1,1))

    def test_stale_and_cross_account_refused(self):
        packet = runner.save(self.root, self.client.identity(), self.job, "a"*40, "pytest",
                             None, None, "no Docker", b"")
        self.assertEqual(packet["command"]["status"], "BLOCKED")
        self.assertIsNone(packet["command"]["executedAt"])
        self.client.call = MagicMock()
        with self.assertRaises(ValueError):
            self.client.submit(packet, b"tampered")
        self.client.history.return_value["versions"].append(dict(task(), previousVersionId=self.version))
        with self.assertRaises(ValueError):
            self.client.submit(packet, b"")
        self.client.history.return_value["versions"].pop()
        self.client.account["workspaceId"] = str(uuid.uuid4())
        with self.assertRaises(ValueError):
            self.client.submit(packet, b"")
        self.client.call.assert_not_called()

    def test_retry_does_not_change_submission(self):
        packet = runner.save(self.root, self.client.identity(), self.job, "a"*40, "pytest",
                             None, None, "blocked", b"")
        result = dict(taskVersionId=self.version, verificationVersionId=str(uuid.uuid4()), patch=None)
        self.client.call = MagicMock(side_effect=[TimeoutError(),result])
        with self.assertRaises(TimeoutError):
            runner.publish(self.client,self.root)
        self.client.history.return_value["results"].append(result)
        self.assertEqual(runner.publish(self.client, self.root),result)
        self.assertEqual(self.client.call.call_args_list[0],self.client.call.call_args_list[1])
        self.assertEqual(packet,json.loads((self.root/"packet.json").read_bytes()))

    def test_trial_does_not_touch_worktree_or_overwrite_branch(self):
        repo = self.root/"repo"
        repo.mkdir()
        build.git(repo,"init","-q")
        source = repo/"lib.py"
        source.write_bytes(b"fee = 3\n")
        build.git(repo,"add","lib.py")
        build.git(repo,"-c","user.name=Test","-c","user.email=test@example.invalid","commit","-qm","baseline")
        rev = build.head(repo)
        source.write_bytes(b"local changes")
        files, modes = build.snapshot(repo,rev)
        self.assertEqual(files["lib.py"],b"fee = 3\n")
        modified = proposal.apply_edits(files,["lib.py"],[dict(path="lib.py",old="3",new="4")])
        diff = proposal.make_patch(files,modified,modes)
        passed = dict(image="sha256:test",executed=1,failed=0,skipped=0,exitCode=0,xmlArchiveSha256="0"*64)
        runner.save(self.root,self.client.identity(),self.job,rev,"pytest",passed,passed,"",diff)
        with self.assertRaises(ValueError):
            runner.create_branch(repo,self.root,"0"*64)
        name, commit=runner.create_branch(repo,self.root,cloud.digest(diff))
        self.assertEqual(build.git(repo,"show",name+":lib.py"),b"fee = 4\n")
        self.assertEqual(build.head(repo),rev)
        self.assertEqual(source.read_bytes(),b"local changes")
        with self.assertRaises(ValueError):
            runner.create_branch(repo,self.root,cloud.digest(diff))
        self.assertEqual(build.git(repo,"rev-parse",name).decode().strip(),commit)

    @patch("remote_executor.runner.Builder")
    @patch("remote_executor.runner.snapshot",return_value=({"x.py":b"x=0\n"},set()))
    @patch("remote_executor.proposal.propose")
    def test_no_model_after_failed_baseline(self, propose, _, builder):
        builder.return_value.run.return_value=dict(image="sha256:i", passed=False, executed=0,
                                                  exitCode=1, failed=0, skipped=0, xmlArchiveSha256="a"*64)
        folder = self.root/"failed"
        data=runner.execute(self.client,self.job,self.root,"a"*40,"pytest",folder,["x.py"])
        self.assertEqual(data["command"]["status"],"BLOCKED")
        propose.assert_not_called()
        self.assertFalse((folder/"candidate.patch").exists())


if __name__ == "__main__":
    unittest.main()
