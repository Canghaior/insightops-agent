"""Windows local runtime for a built checkout and a separately managed local database."""
import argparse
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time
from urllib.request import ProxyHandler, build_opener

import psutil

ROOT = Path(__file__).resolve().parents[1]
HTTP = build_opener(ProxyHandler({}))


def stop(state):
    if not state.exists():
        return
    for item in reversed(json.loads(state.read_text())):
        try:
            process = psutil.Process(item["pid"])
            if process.create_time() != item["created"] or process.cmdline()[1:] != item["args"]:
                raise RuntimeError("Process identity changed. Check the private PID file.")
            process.terminate()
            process.wait(timeout=20)
        except psutil.NoSuchProcess:
            pass
    state.unlink()


def check_model(env):
    if env.get("INSIGHTOPS_LOCAL_EXECUTION_ENABLED", "false").lower() != "true":
        return
    if env.get("DEEPSEEK_ENABLED", "false").lower() == "true":
        if env.get("DEEPSEEK_API_KEY", "").strip() and env.get("SPRING_AI_MODEL_CHAT") == "openai":
            return
    elif env.get("OPENAI_API_KEY", "").strip():
        return
    raise ValueError("Local execution needs a model gateway. Configure DEEPSEEK_ENABLED=true, "
                     "DEEPSEEK_API_KEY and SPRING_AI_MODEL_CHAT=openai (compatible adapter), "
                     "or use INSIGHTOPS_LOCAL_EXECUTION_ENABLED=false to browse reports.")


def check_preview(frontend):
    # Read live Vite locks only. Vite retains responsibility for stale locks and concurrent starts.
    for lock in (frontend / "node_modules/.vite/lock").glob("*.json"):
        try:
            info = json.loads(lock.read_text(encoding="utf-8"))
            if not isinstance(info, dict) or info.get("command") != "preview":
                continue
            if Path(info["root"]).resolve() != frontend.resolve():
                continue
            process = psutil.Process(int(info["pid"]))
            arguments = process.cmdline()
            if "preview" in arguments and any(Path(arg).name in ("vite", "vite.js") for arg in arguments):
                raise RuntimeError(f"Vite preview already running (PID {process.pid}) in {frontend}. "
                                   "Stop that instance using its private directory or use another checkout "
                                   "with a separate node_modules directory.")
        except (FileNotFoundError, KeyError, ValueError, TypeError, psutil.Error):
            continue


def start(directory, state):
    if state.exists():
        raise RuntimeError("Run stop with the same state directory first.")
    cfg = json.loads((directory / "local.json").read_text(encoding="utf-8-sig"))
    env = dict(os.environ, **cfg["env"])
    if not env.get("DB_PASSWORD"):
        raise ValueError("Set DB_PASSWORD in private local.json.")
    if not env["DB_URL"].startswith("jdbc:postgresql://127.0.0.1:"):
        raise ValueError("Use a local PostgreSQL endpoint.")
    server, worker, web = (int(cfg[key]) for key in ("server", "worker", "web"))
    if len({server, worker, web}) != 3 or not all(1 <= p <= 65535 for p in (server, worker, web)):
        raise ValueError("Use three distinct valid ports.")
    for port in (server, worker, web):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", port))
    env.update(SERVER_ADDRESS="127.0.0.1", SERVER_PORT=str(server), WORKER_PORT=str(worker),
               APP_PUBLIC_URL=f"http://127.0.0.1:{web}", AUTH_SECURE_COOKIE="false",
               RELEASE_COLLECTION_ENABLED="false", REPORT_DELIVERY_ENABLED="false",
               DOCUMENT_COLLECTION_ENABLED="false", INTELLIGENCE_ANALYSIS_ENABLED="false",
               IDENTITY_MAIL_ENABLED="false", MANAGEMENT_HEALTH_MAIL_ENABLED="false")
    # The browser build never needs backend credentials.
    frontend = ROOT / "insightops-web"
    check_model(env)
    check_preview(frontend)
    processes = []

    def launch(name, command, cwd, variables, port, check):
        with (directory / (name + ".log")).open("ab") as log:
            child = subprocess.Popen(command, cwd=cwd, env=variables, stdin=subprocess.DEVNULL,
                                     stdout=log, stderr=subprocess.STDOUT,
                                     creationflags=subprocess.CREATE_NO_WINDOW)
        processes.append(dict(pid=child.pid, created=psutil.Process(child.pid).create_time(),
                              args=command[1:]))
        tmp = state.with_suffix(".writing")
        tmp.write_text(json.dumps(processes))
        tmp.replace(state)
        for _ in range(120):
            if child.poll() is not None:
                break
            try:
                with HTTP.open(f"http://127.0.0.1:{port}{check}", timeout=2) as response:
                    if response.status == 200:
                        print(name, port, "ready", flush=True)
                        return
            except OSError:
                pass
            time.sleep(1)
        raise RuntimeError(f"Check {name}.log in the private directory.")

    try:
        for role, port in (("server", server), ("worker", worker)):
            module = "insightops-" + role
            jar = ROOT / module / "target" / (module + "-0.1.0-SNAPSHOT.jar")
            launch(role, [shutil.which("java"), "-Dfile.encoding=UTF-8", "-jar", str(jar)],
                   directory, dict(env, SERVER_PORT=str(port)), port, "/actuator/health/readiness")
        launch("web", [shutil.which("node"), str(frontend / "node_modules/vite/bin/vite.js"),
                       "preview", "--host", "127.0.0.1", "--strictPort", "--port", str(web)],
               frontend, dict(os.environ, INSIGHTOPS_DEV_SERVER_URL=f"http://127.0.0.1:{server}"),
               web, "/login")
    except BaseException:
        stop(state)
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("start", "stop"))
    parser.add_argument("directory", type=Path, help="Private directory containing local.json")
    options = parser.parse_args()
    folder = options.directory.resolve(strict=True)
    state_file = folder / "local-processes.json"
    if options.action == "start":
        start(folder, state_file)
    else:
        stop(state_file)
