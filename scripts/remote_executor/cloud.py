"""Use the existing user session and task receipt protocol. No listening port."""
import hashlib
import json
import uuid
from urllib.parse import urlsplit

import requests


def uid(value):
    return str(uuid.UUID(str(value)))


def digest(content):
    return hashlib.sha256(content).hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def eligible(history):
    superseded = {t.get("previousVersionId") for t in history["versions"]}
    answered = {r["taskVersionId"] for r in history["results"]}
    return [t for t in history["versions"] if t["id"] not in superseded | answered
            and t["fields"]["readiness"] == "READY"]


class Cloud:
    def __init__(self, origin):
        url = urlsplit(origin)
        if (not url.hostname or url.username is not None or url.query or url.fragment
                or url.path not in ("", "/") or "\\" in origin
                or not (url.scheme == "https" or
                        (url.scheme == "http" and url.hostname in ("127.0.0.1", "::1")))):
            raise ValueError("仅接受 HTTPS 站点根地址或本机回环地址")
        self.origin = origin.rstrip("/")
        self.http = requests.Session()
        self.http.trust_env = False
        self.http.headers.update({"X-InsightOps-CSRF": "1", "Origin": self.origin})
        self.account = None

    def call(self, path, **kwargs):
        method = "POST" if kwargs else "GET"
        response = self.http.request(method, self.origin + "/api/v1/" + path,
                                     allow_redirects=False, timeout=(10, 60), **kwargs)
        if not 200 <= response.status_code < 300:
            raise RuntimeError(f"工作台 {method} {path} 返回 HTTP {response.status_code}")
        return response.json()["data"] if response.content else None

    def login(self, username, password, mfa=None):
        self.call("auth/login", json=dict(username=username, password=password, mfaCode=mfa))
        self.account = self.call("auth/me")
        if self.account["mustChangePassword"]:
            raise RuntimeError("请先在工作台修改临时密码")
        if self.account["role"] != "OWNER" and self.account["systemRole"] != "SYSTEM_ADMIN":
            raise RuntimeError("仅工作区所有者或系统管理员可以操作工程执行器")

    def close(self):
        try:
            if self.account:
                self.call("auth/logout", json={})
        finally:
            self.http.close()

    def identity(self):
        return dict(origin=self.origin, user=uid(self.account["userId"]),
                    workspace=uid(self.account["workspaceId"]))

    def history(self, report):
        return self.call(f"reports/{uid(report)}/tasks")

    def pending(self, report, version):
        for t in eligible(self.history(report)):
            if t["id"] == uid(version) and t["reportId"] == uid(report):
                return t
        raise ValueError("任务不存在、尚未就绪、已被更正或已有结果")

    def check_baseline(self, task, tool, files):
        if tool == "maven8":
            raise ValueError("旧版 JDK 仅允许在本机隔离构建")
        baseline = task.get("engineeringBaselineId")
        if bool(baseline) != (tool == "maven"):
            raise ValueError("Maven 任务必须绑定冻结基线，其他工具链不可使用 Maven 基线")
        if not baseline:
            return
        system = uid(task["systemId"])
        data = self.call(f"business-systems/{system}/engineering-baselines/{uid(baseline)}")
        meta = data["baseline"]
        if (meta["id"], meta["systemId"], meta["version"]) != (
                baseline, system, task["engineeringBaselineVersion"]):
            raise ValueError("冻结基线与任务不匹配")
        entries = data["content"]["evidence"]["files"]
        if not any(f["path"] == "sources/pom.xml" for f in entries):
            raise ValueError("基线缺少 POM")
        for f in entries:
            if f["path"].startswith("sources/"):
                blob = files.get(f["path"][8:])
                if blob is None or len(blob) != f["size"] or digest(blob) != f["sha256"]:
                    raise ValueError("冻结基线与本机提交不匹配")

    def submit(self, packet, patch):
        if self.identity() != packet["identity"] or digest(patch) != packet["patchSha256"]:
            raise ValueError("站点、账号、工作区或补丁摘要发生变化")
        report, version = uid(packet["report"]), uid(packet["version"])
        h = self.history(report)
        if not any(t["id"] == version and digest(canonical(t)) == packet["taskSha256"]
                   for t in h["versions"]):
            raise ValueError("任务内容已变化")
        if any(t.get("previousVersionId") == version for t in h["versions"]):
            raise ValueError("任务已有更新版本，拒绝提交旧结果")
        files = {"command": (None, canonical(packet["command"]), "application/json; charset=utf-8")}
        if patch:
            files["patch"] = ("candidate.patch", patch, "text/x-patch")
        # The server enforces requestId uniqueness and compares the entire payload on replay.
        result = self.call(f"reports/{report}/tasks/versions/{version}/results", files=files)
        if (result["taskVersionId"] != version
                or (result.get("patch") or {}).get("sha256") != (digest(patch) if patch else None)):
            raise RuntimeError("任务回执不匹配")
        return result
