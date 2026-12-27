from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import environment


class DoctorTests(unittest.TestCase):
    @patch.object(environment, "invoke")
    def test_fixed_repairs_only(self, invoke):
        with self.assertRaises(ValueError):
            environment.repair(["untrusted"])
        invoke.assert_not_called()

    @patch.object(environment, "docker_ready", return_value=(True, "linux"))
    @patch.object(environment, "image_exists", return_value=True)
    @patch.object(environment, "invoke", return_value=(True, "git version"))
    def test_existing_images_not_downloaded(self, invoke, images, engine):
        environment.repair(["pytest", "maven", "frontend"])
        invoke.assert_called_once_with(["git", "--version"])

    def test_cache_rejects_credentials(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(environment, "docker_ready", return_value=(False, "")):
            path = Path(folder)
            (path / "org/apache/maven").mkdir(parents=True)
            (path / "settings.xml").touch()
            result = {item.key: item for item in environment.check(path)}
            self.assertFalse(result["cache"].ok)
            self.assertFalse(result["pytest"].fixable)
