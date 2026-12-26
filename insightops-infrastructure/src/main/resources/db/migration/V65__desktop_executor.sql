CREATE TABLE desktop_executor (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace(id) ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    label varchar(48) NOT NULL,
    seen_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, user_id, id)
);
CREATE TABLE desktop_execution (
    version_id uuid PRIMARY KEY REFERENCES report_engineering_task_version(id) ON DELETE CASCADE,
    workspace_id uuid NOT NULL,
    user_id uuid NOT NULL,
    device_id uuid NOT NULL,
    stage varchar(24) NOT NULL,
    lease_until timestamptz NOT NULL,
    FOREIGN KEY (workspace_id, user_id, device_id)
        REFERENCES desktop_executor(workspace_id, user_id, id) ON DELETE CASCADE
);
CREATE INDEX desktop_execution_device ON desktop_execution(device_id);
