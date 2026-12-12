import hashlib
from pathlib import Path
import runpy
import tempfile
import unittest
import uuid


SCRIPTS = Path(__file__).resolve().parents[1]
uploads = runpy.run_path(str(SCRIPTS / "verify_uploads.py"))


class RestoreCheckTest(unittest.TestCase):
    def test_hash_not_just_size_and_missing_file(self):
        key = str(uuid.uuid4())
        row = dict(id=key, storage_key=key + ".bin", byte_size=2, sha256=hashlib.sha256(b"ok").hexdigest())
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            path = directory / row["storage_key"]
            with self.assertRaisesRegex(ValueError, "missing"):
                uploads["verify"](directory, [row])
            path.write_bytes(b"x")
            with self.assertRaisesRegex(ValueError, "size"):
                uploads["verify"](directory, [row])
            path.write_bytes(b"no")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                uploads["verify"](directory, [row])
            path.write_bytes(b"ok")
            self.assertEqual(uploads["verify"](directory, [row]), 1)
