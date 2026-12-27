"""Read-only, anonymous availability monitor. No model requests or credentials."""
import argparse
from datetime import datetime, timezone
import json
import sys
import time

from .cloud import Cloud
from .proposal import MODEL


def probe(site):
    client = Cloud(site)
    issues, timings = [], {}
    try:
        for path, expected in (("/login", 200), ("/api/v1/system/status", 200), ("/api/v1/auth/me", 401)):
            start = time.monotonic()
            try:
                with client.http.get(client.origin + path, timeout=(5, 10), allow_redirects=False,
                                     stream=True) as response:
                    if response.status_code != expected:
                        issues.append(f"{path} HTTP {response.status_code}")
                    elif expected == 200:
                        payload = response.raw.read(262145, decode_content=True)
                        if len(payload) > 262144:
                            issues.append(f"{path} 响应过大")
                        elif path == "/login":
                            if b'id="app"' not in payload:
                                issues.append("登录页内容异常")
                        else:
                            data = json.loads(payload)["data"]
                            model = data["model"]
                            if (data["status"] != "CONFIGURED" or not model["ready"]
                                    or model["model"] != MODEL or model["provider"] != "deepseek"):
                                issues.append("模型配置异常")
            except Exception as exc:
                issues.append(f"{path} {type(exc).__name__}")
            timings[path] = round(1000 * (time.monotonic() - start))
    finally:
        client.close()
    return dict(at=datetime.now(timezone.utc).isoformat(), issues=issues, latencyMs=timings)


class Alarm:
    def __init__(self):
        self.failures = 0
        self.alert = False

    def update(self, sample):
        self.failures = self.failures + 1 if sample["issues"] else 0
        if self.failures >= 2 and not self.alert:
            self.alert = True
            return "ALERT"
        if self.alert and not self.failures:
            self.alert = False
            return "RECOVERED"
        return "FAILED" if self.failures else "OK"


def main():
    parser = argparse.ArgumentParser(description="匿名检查登录页、模型配置和未登录访问限制")
    parser.add_argument("--site", default="https://insightops.canghaior.com")
    parser.add_argument("--watch", action="store_true", help="每分钟检查，连续两次失败在本机告警")
    args = parser.parse_args()
    alarm = Alarm()
    while True:
        sample = probe(args.site)
        state = alarm.update(sample)
        print(json.dumps(dict(state=state, **sample), ensure_ascii=False), flush=True)
        if not args.watch:
            return int(bool(sample["issues"]))
        if state in ("ALERT", "RECOVERED"):
            print("\a" + ("站点连续两次检查异常" if state == "ALERT" else "站点检查已恢复"),
                  file=sys.stderr, flush=True)
        time.sleep(60)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        pass
