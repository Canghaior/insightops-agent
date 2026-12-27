"""Release maintainer only. Never included in the client. Windows DPAPI, per user."""
import argparse
import base64
import os
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import win32crypt

from remote_executor import checkpoint
from remote_executor.cloud import canonical, digest


def main():
    parser = argparse.ArgumentParser()
    choice = parser.add_mutually_exclusive_group(required=True)
    choice.add_argument("--init", action="store_true")
    choice.add_argument("--release", type=Path)
    args = parser.parse_args()
    path = Path(os.environ["LOCALAPPDATA"]) / "InsightOps" / "Signing" / "desktop-v1.dpapi"
    if args.init:
        path.parent.mkdir(parents=True, exist_ok=True)
        key = Ed25519PrivateKey.generate()
        sealed = win32crypt.CryptProtectData(key.private_bytes_raw(), "InsightOps Desktop", None, None, None, 1)
        with path.open("xb") as f:
            f.write(sealed)
        print(key.public_key().public_bytes_raw().hex())
        return
    from remote_executor import updates
    secret = win32crypt.CryptUnprotectData(path.read_bytes(), None, None, None, 1)[1]
    key = Ed25519PrivateKey.from_private_bytes(secret)
    if key.public_key().public_bytes_raw().hex() != updates.PUBLIC:
        raise ValueError("当前 Windows 用户的签名密钥与客户端不匹配")
    data = (args.release / updates.INSTALLER).read_bytes()
    release = dict(version=updates.VERSION, sha256=digest(data), size=len(data), file=updates.INSTALLER)
    sig = base64.b64encode(key.sign(canonical(release))).decode("ascii")
    packet = dict(release=release, signature=sig)
    updates.verify(packet)
    checkpoint.write(args.release / updates.MANIFEST, packet)


if __name__ == "__main__":
    main()
