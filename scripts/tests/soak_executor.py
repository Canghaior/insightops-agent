"""Opt-in real-time soak. Only loopback, synthetic Git data and a local pytest image."""
import argparse
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from remote_executor import batch, build, checkpoint, monitor, proposal


class Endpoint(BaseHTTPRequestHandler):
    fail = False

    def log_message(self, *_):
        pass

    def do_GET(self):
        self.send_response(503 if self.fail else (401 if self.path.endswith("/me") else 200))
        self.end_headers()
        body = dict(data=dict(status="CONFIGURED", model=dict(ready=True, provider="deepseek", model=proposal.MODEL)))
        self.wfile.write(b'<div id="app"></div>' if self.path == "/login" else json.dumps(body).encode())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=7200)
    parser.add_argument("--crash-child", action="store_true")
    args = parser.parse_args()
    root = args.out.resolve()
    repo = root / "fixture"
    if not args.crash_child:
        root.mkdir(parents=True)
        repo.mkdir()
        build.git(repo, "init", "-q")
        (repo / "test_simple.py").write_bytes(b"def test_ok(): assert 3 * 4 == 12\n")
        build.git(repo, "add", "test_simple.py")
        build.git(repo, "-c", "user.name=QA", "-c", "user.email=test@example.invalid", "commit", "-qm", "test")
    task = dict(question="Soak", repo=str(repo), revision=build.head(repo), tool="pytest")
    plan = dict(name="0", tasks=[task, task])
    if args.crash_child:
        def crash(stage):
            if stage == "2/2 BASELINE":
                os._exit(43)
        batch.run(plan, root, crash)
        raise RuntimeError("fault injection missed")

    import psutil
    process = psutil.Process()
    alarm = monitor.Alarm()
    samples = failures = alerts = recovered = builds = 0
    start = time.monotonic()
    rss = []
    handles = []
    previous = start
    largest_gap = 0
    milestones = set()
    with HTTPServer(("127.0.0.1", 0), Endpoint) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            while True:
                if samples % 24 == 0:
                    plan["name"] = str(samples)
                    if not samples:
                        child = subprocess.run([sys.executable, __file__, "--out", str(root),
                                                "--crash-child"], timeout=180)
                        assert child.returncode == 43
                    events = []
                    rows = batch.run(plan, root, events.append)
                    assert [r["status"] for r in rows] == ["PASS", "PASS"], rows
                    assert events.count("1/2 BASELINE") == int(samples != 0)
                    assert events.count("2/2 BASELINE") == 1
                    builds += 2
                Endpoint.fail = samples % 24 in (1, 2)
                result = monitor.probe("http://127.0.0.1:" + str(server.server_port))
                state = alarm.update(result)
                assert bool(result["issues"]) == Endpoint.fail, result
                failures += int(Endpoint.fail)
                alerts += int(state == "ALERT")
                recovered += int(state == "RECOVERED")
                rss.append(process.memory_info().rss)
                handles.append(process.num_handles() if os.name == "nt" else process.num_fds())
                samples += 1
                now = time.monotonic()
                largest_gap = max(largest_gap, now - previous)
                elapsed = now - start
                previous = now
                done = elapsed >= args.seconds and not Endpoint.fail
                summary = dict(done=done, at=result["at"], elapsed=round(elapsed, 2), samples=samples,
                               injectedFailures=failures, alerts=alerts, recoveries=recovered, crashResumed=True,
                               builds=builds, maxGapSeconds=round(largest_gap, 2), rss=[rss[0], max(rss), rss[-1]],
                               handles=[handles[0], max(handles), handles[-1]])
                checkpoint.write(root / "stats.json", summary)
                for hours in [24, 72]:
                    if hours not in milestones and elapsed >= hours * 3600 and not Endpoint.fail:
                        checkpoint.write(root / f"{hours}h.json", summary)
                        milestones.add(hours)
                print(json.dumps(summary), flush=True)
                if done:
                    assert largest_gap < 120, "Long sampling gap; do not count as continuous operation"
                    assert alerts == recovered and handles[-1] <= handles[0] + 10 and rss[-1] <= rss[0] + 32*1024**2
                    break
                time.sleep(5)
        finally:
            server.shutdown()


if __name__ == "__main__":
    main()
