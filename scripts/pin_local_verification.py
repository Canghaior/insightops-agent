"""Emit insert-only SQL for a reviewed local verification manifest, without connecting to a database."""
import argparse
import hashlib
import json
from pathlib import Path
from uuid import UUID


def statement(path: Path, expected: str) -> str:
    data = path.read_bytes()
    if len(data) > 524288 or hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("Unexpected evidence size or SHA-256")
    doc = json.loads(data.decode("utf-8"))
    stage = doc["required"]
    if stage not in ("STARTUP", "HTTP", "BUSINESS"):
        raise ValueError("A runtime requirement is mandatory")
    report, task = UUID(doc["reportId"]), UUID(doc["taskVersionId"])
    # Do not interpolate untrusted JSON as SQL text.
    return (
        "INSERT INTO local_task_verification "
        "(report_id,task_version_id,required_stage,evidence_sha256,evidence) VALUES "
        f"('{report}','{task}','{stage}','{expected}',"
        f"convert_from(decode('{data.hex()}','hex'),'UTF8'));"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("sha256")
    args = parser.parse_args()
    print(statement(args.manifest, args.sha256))
