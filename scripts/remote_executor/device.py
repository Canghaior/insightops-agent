"""Separate HTTPS session for heartbeats during blocking builds."""
from threading import Event, Lock, Thread

from .cloud import Cloud, uid


class Device:
    def __init__(self, cloud, label, notify):
        self.notify = notify
        self.stop = Event()
        self.lock = Lock()
        self.http = Cloud(cloud.origin)
        self.http.http.cookies.update(cloud.http.cookies)
        self.id = uid(cloud.call("desktop-executors", json={"label": label}))
        self.base = "desktop-executors/" + self.id
        self.version = None
        self.stage = "IDLE"
        self.lost = False
        self.thread = Thread(target=self._beat, daemon=True)
        self.thread.start()

    def _send(self, version, stage):
        self.http.call(self.base + "/pulse", json=dict(version=version, stage=stage))

    def _beat(self):
        while not self.stop.wait(20):
            with self.lock:
                try:
                    self._send(self.version, self.stage)
                except Exception:
                    self.lost = True
                    self.notify("连接中断，请重新登录。已保存的记录可稍后复核。")
                    return

    def progress(self, stage, version=None):
        with self.lock:
            if self.lost or self.stop.is_set():
                raise RuntimeError("设备已断开，请重新登录")
            target = uid(version) if version else self.version
            self._send(target, stage)
            self.version, self.stage = (None, "IDLE") if stage == "RELEASE" else (target, stage)
            self.notify(stage)

    def close(self):
        self.stop.set()
        self.thread.join()
        try:
            self.http.call(self.base + "/disconnect", json={})
        finally:
            self.http.close()
