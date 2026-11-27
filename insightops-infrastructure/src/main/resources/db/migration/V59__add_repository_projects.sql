CREATE TABLE repository_project (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL REFERENCES workspace(id) ON DELETE CASCADE,
    owner_user_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    name VARCHAR(160) NOT NULL,
    UNIQUE (id, workspace_id, owner_user_id)
);

CREATE INDEX idx_repository_project_owner ON repository_project(workspace_id, owner_user_id, name, id);

ALTER TABLE repository_import
    ADD COLUMN project_id UUID,
    ADD COLUMN project_version INTEGER,
    ADD CONSTRAINT repository_import_project_version CHECK (
        (project_id IS NULL AND project_version IS NULL)
        OR (project_id IS NOT NULL AND project_version IS NOT NULL AND project_version > 0)
    ),
    ADD FOREIGN KEY (project_id, workspace_id, owner_user_id)
        REFERENCES repository_project(id, workspace_id, owner_user_id) ON DELETE CASCADE,
    ADD UNIQUE (project_id, project_version),
    ADD UNIQUE (project_id, id);

CREATE TABLE repository_project_run (
    run_id UUID PRIMARY KEY REFERENCES agent_run(id) ON DELETE CASCADE,
    project_id UUID NOT NULL,
    import_id UUID NOT NULL,
    request_id UUID,
    request_hash CHAR(64),
    FOREIGN KEY (project_id, import_id) REFERENCES repository_import(project_id, id) ON DELETE CASCADE,
    UNIQUE (project_id, request_id),
    CHECK ((request_id IS NULL) = (request_hash IS NULL))
);

CREATE INDEX idx_repository_project_run_history ON repository_project_run(project_id, run_id);
