from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import json
import base64
from remote_executor import frontend, handoff, build, checkpoint
from remote_executor.cloud import canonical, digest
from unittest.mock import patch


class DistributionTest(unittest.TestCase):
    def test_required_workflows_are_commit_bound(self):
        run = dict(name="CI", head_sha="abc", status="completed", conclusion="success")
        ci = dict(status="OBSERVED", commit="abc", runs=[run])
        handoff.verify_ci(ci, ["CI"])
        for invalid in (dict(ci, truncated=True), dict(ci, commit="def"), dict(ci, runs=[]),
                        dict(ci, runs=[run, dict(run, conclusion="failure")]),
                        dict(ci, runs=[dict(run, status="in_progress")])):
            self.assertRaises(ValueError, handoff.verify_ci, invalid, ["CI"])
        self.assertRaises(ValueError, handoff.verify_ci, ci, ["CI", "Missing"])

    def test_workspace_lock_paths(self):
        files = {"package.json": canonical(dict(name="demo", dependencies={"rates": "workspace:*"})),
                 "packages/rates/package.json": canonical(dict(name="rates")),
                 "pnpm-workspace.yaml": b"packages:\n  - 'packages/*'\n"}
        lock = (b"lockfileVersion: '9.0'\nimporters:\n  .:\n    dependencies:\n      rates:\n"
                b"        specifier: workspace:*\n        version: link:packages/rates\n  packages/rates:\n"
                b"\npackages:\n  is-number@7.0.0:\n    resolution: {integrity: sha512-example}\n")
        files["pnpm-lock.yaml"] = lock
        self.assertIn("packages/rates/package.json", frontend.inputs(files)[1])
        for path in (b"../outside", b"packages/missing", b"../../packages/rates", b"../../../../packages/rates"):
            files["pnpm-lock.yaml"] = lock.replace(b"link:packages/rates", b"link:" + path)
            self.assertRaises(ValueError, frontend.inputs, files)

    def test_yarn_berry_workspace_only(self):
        lock = b'__metadata:\n  version: 8\n  resolution: "demo@workspace:."\n'
        files = {"package.json": canonical(dict(name="demo", scripts={"install": "untrusted"})),
                 "yarn.lock": lock}
        self.assertNotIn("scripts", frontend.inputs(files)[1]["package.json"])
        for extra in (b'  resolution: "lib@workspace:secret"\n', b'  resolution: "lib@npm:1"\n',
                      b"  url: https://invalid.example\n"):
            self.assertRaises(ValueError, frontend.inputs, {**files, "yarn.lock": lock + extra})

    def test_yarn_pnpm_and_untrusted_addresses(self):
        integrity = "sha512-" + base64.b64encode(bytes(64)).decode()
        root = {"package.json": b'{"dependencies":{"demo":"1.0.0"}}'}
        for name, text in [
            ("yarn.lock", '# yarn lockfile v1\r\n  resolved "https://registry.npmjs.org/demo/-/demo.tgz"\r\n'
                          f'  integrity {integrity}\r\n'),
            ("pnpm-lock.yaml", f"lockfileVersion: '9.0'\nexcludeLinksFromLockfile: false\nintegrity: {integrity}\n")]:
            self.assertIn(name, frontend.inputs({**root, name:text.encode()})[1])
            for extra in ("file:../../secret", "https://untrusted.invalid/a", "git@host:repo"):
                self.assertRaises(ValueError, frontend.inputs, {**root, name:(text + extra).encode()})

    def test_workspace_accepts_only_declared_links(self):
        pkg = dict(workspaces=["packages/*"], scripts={"preinstall": "not preserved"})
        child = dict(name="rate", version="1.0.0")
        link = dict(link=True, resolved="packages/rate")
        manifest = {"package.json": canonical(pkg), "packages/rate/package.json": canonical(child)}
        lock = dict(lockfileVersion=3, packages={"":pkg, "packages/rate":child, "node_modules/rate":link})
        _, prepared = frontend.inputs({**manifest, "package-lock.json": canonical(lock)})
        self.assertNotIn("scripts", prepared["package.json"])
        self.assertIn("packages/rate/package.json", prepared)
        link["resolved"] = "../rate"
        self.assertRaises(ValueError, frontend.inputs, {**manifest, "package-lock.json": canonical(lock)})

    @patch.object(build, "at_revision", return_value=({"a.py":b"price"},set()))
    def test_handoff_requires_tested_snapshot(self, tree):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)/"candidate"
            output.mkdir()
            (output/"build.log").write_bytes(b"sample")
            (output/"junit.tar").write_bytes(b"report")
            result = dict(passed=True, tool="pytest", executed=1, failed=0, skipped=0,
                          image="test", xmlArchiveSha256=digest(b"report"))
            checkpoint.write(output/"result.json",result)
            checkpoint.write(output/"checkpoint.json",dict(
                source=digest(canonical([["a.py",False,digest(b"price")]])),
                log=digest(b"sample"),result=digest(canonical(result))))
            self.assertEqual(handoff.evidence(Path(tmp),".","rev",[])["executed"],1)
            (output/"build.log").write_bytes(b"changed")
            self.assertRaises(ValueError,handoff.evidence,Path(tmp),".","rev",[])
