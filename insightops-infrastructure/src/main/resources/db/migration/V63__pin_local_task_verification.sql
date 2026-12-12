-- Only the local operator provisions a policy. No agent tool or HTTP write path.
CREATE TABLE local_task_verification (
    report_id UUID NOT NULL,
    task_version_id UUID NOT NULL,
    required_stage TEXT NOT NULL CHECK (required_stage IN ('STARTUP', 'HTTP', 'BUSINESS')),
    evidence_sha256 TEXT NOT NULL CHECK (evidence_sha256 ~ '^[0-9a-f]{64}$'),
    evidence TEXT NOT NULL CHECK (octet_length(evidence) BETWEEN 2 AND 524288),
    PRIMARY KEY (report_id, task_version_id),
    FOREIGN KEY (report_id, task_version_id)
        REFERENCES report_engineering_task_version(report_id, id) ON DELETE CASCADE
);
