ALTER TABLE knowledge_source ADD COLUMN archive_only BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE repository_project_baseline (
    project_id UUID NOT NULL,
    import_id UUID PRIMARY KEY,
    system_id UUID NOT NULL REFERENCES business_system(id) ON DELETE CASCADE,
    baseline_id UUID NOT NULL REFERENCES engineering_baseline(id) ON DELETE CASCADE,
    captured_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (project_id, import_id) REFERENCES repository_import(project_id, id) ON DELETE CASCADE
);

CREATE INDEX idx_repository_project_baseline_project ON repository_project_baseline(project_id, captured_at DESC);
