"""Work without a workbench account. This adapter has no network or publish methods."""
import uuid


class LocalTask:
    def __init__(self, question, version=None):
        if not question.strip() or len(question) > 4000:
            raise ValueError("请填写 1 到 4000 字的本机任务")
        version = str(uuid.UUID(version)) if version else str(uuid.uuid4())
        self.task = dict(reportId=version, id=version, fields=dict(question=question, readiness="READY"))

    def identity(self):
        return {"origin": "local"}

    def pending(self, report, version):
        if report != self.task["reportId"] or version != self.task["id"]:
            raise ValueError("本机任务不匹配")
        return self.task

    def check_baseline(self, task, tool, files):
        if task != self.task:
            raise ValueError("任务已变更")
