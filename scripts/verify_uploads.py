"""Verify a restored upload directory against the successful rows of a local PG snapshot."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess


def snapshot(container):
    sql = """SELECT row_to_json(u) FROM (
        SELECT id, storage_key, byte_size, sha256 FROM knowledge_upload
        WHERE status='SUCCEEDED' ORDER BY id) u"""
    output = subprocess.check_output(["docker", "exec", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                                      "-U", "insightops", "-d", "insightops", "-c", sql])
    return [json.loads(line) for line in output.splitlines()]


def verify(directory, rows):
    if not directory.is_dir():
        raise ValueError("Missing uploads directory")
    errors = []
    for row in rows:
        key = row["storage_key"]
        path = directory / key
        if key != row["id"] + ".bin" or path.is_symlink() or not path.is_file():
            errors.append((row["id"], "missing or unsafe path"))
            continue
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if path.stat().st_size != row["byte_size"] or digest != row["sha256"]:
            errors.append((row["id"], "size or SHA-256 mismatch"))
    if errors:
        raise ValueError(f"{len(errors)}/{len(rows)} uploads failed verification: {errors}")
    return len(rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("container")
    parser.add_argument("uploads", type=Path)
    parser.add_argument("--expect", type=int, help="Require this many successful uploads in the snapshot")
    args = parser.parse_args()
    records = snapshot(args.container)
    if args.expect is not None and len(records) != args.expect:
        parser.error(f"Expected {args.expect} successful uploads, got {len(records)}")
    print("Verified uploads:", verify(args.uploads, records))
