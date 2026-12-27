from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import base64
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from remote_executor import updates, checkpoint
from remote_executor.cloud import canonical, digest


class UpdatesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.home = self.root / "updates"
        self.data = b"sample installer"
        (self.root / updates.INSTALLER).write_bytes(self.data)
        self.key = Ed25519PrivateKey.generate()
        pub = patch.object(updates, "PUBLIC", self.key.public_key().public_bytes_raw().hex())
        pub.start()
        self.addCleanup(pub.stop)

    def sign(self, version="2.0.0", name=updates.INSTALLER):
        release = dict(version=version, file=name, sha256=digest(self.data), size=len(self.data))
        sig = base64.b64encode(self.key.sign(canonical(release))).decode()
        packet = dict(signature=sig, release=release)
        checkpoint.write(self.root / updates.MANIFEST, packet)
        return packet

    def stage(self):
        return updates.stage(str(self.root), self.home)

    @patch.object(updates.subprocess, "Popen")
    def test_recheck_before_launch(self, start):
        packet = self.sign()
        self.assertEqual(self.stage(), packet)
        updates.launch(packet, self.home)
        path = self.home / "2.0.0" / updates.INSTALLER
        start.assert_called_once_with([str(path)], cwd=path.parent)
        path.write_bytes(b"X" * len(self.data))
        self.assertRaises(ValueError, updates.launch, packet, self.home)
        self.stage()
        self.assertEqual(path.read_bytes(), self.data)
        start.assert_called_once()

    def test_ignore_equal_and_old(self):
        for version in ("0.9.12", updates.VERSION):
            self.sign(version)
            self.assertIsNone(self.stage())
            self.assertFalse(self.home.exists())

    def test_signature_bounds_and_channels(self):
        packet = self.sign()
        packet["release"]["version"] = "10.0.0"
        self.assertRaises(ValueError, updates.verify, packet)
        self.sign(name="../app.exe")
        self.assertRaises(ValueError, self.stage)
        self.sign()
        (self.root / updates.INSTALLER).write_bytes(self.data + b"X")
        self.assertRaises(ValueError, self.stage)
        self.assertFalse((self.home / "2.0.0" / updates.INSTALLER).exists())
        for name in ("http://example.org", "https://user@example.org", "//share/updates", "relative"):
            self.assertRaises(ValueError, updates.channel, name)

    def test_automatic_check_schedules_next(self):
        from unittest.mock import Mock
        check = updates.UpdateCheck(Mock())
        check.source = str(self.root)
        with patch.object(check, "check") as run:
            check.tick()
            run.assert_called_once_with(False)
        check.app.root.after.assert_called_with(21600000, check.tick)
