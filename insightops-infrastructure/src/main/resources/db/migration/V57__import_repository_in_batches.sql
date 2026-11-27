CREATE TABLE repository_import (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL REFERENCES workspace(id) ON DELETE CASCADE,
    owner_user_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    root_name VARCHAR(160) NOT NULL,
    next_batch INTEGER NOT NULL DEFAULT 0 CHECK (next_batch >= 0),
    pending_path VARCHAR(400),
    next_part INTEGER NOT NULL DEFAULT 0 CHECK (next_part >= 0),
    file_count BIGINT NOT NULL DEFAULT 0 CHECK (file_count >= 0),
    run_id UUID UNIQUE REFERENCES agent_run(id) ON DELETE CASCADE,
    launch_hash CHAR(64),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((pending_path IS NULL) = (next_part = 0)),
    CHECK ((run_id IS NULL) = (launch_hash IS NULL))
);

CREATE INDEX idx_repository_import_unfinished ON repository_import(updated_at) WHERE run_id IS NULL;

CREATE TABLE repository_import_batch (
    import_id UUID NOT NULL REFERENCES repository_import(id) ON DELETE CASCADE,
    batch_number INTEGER NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    PRIMARY KEY (import_id, batch_number)
);

CREATE TABLE repository_import_piece (
    import_id UUID NOT NULL REFERENCES repository_import(id) ON DELETE CASCADE,
    path VARCHAR(400) NOT NULL,
    part_index INTEGER NOT NULL CHECK (part_index >= 0),
    content TEXT NOT NULL,
    PRIMARY KEY (import_id, path, part_index)
);

CREATE TABLE repository_import_file (
    import_id UUID NOT NULL REFERENCES repository_import(id) ON DELETE CASCADE,
    path VARCHAR(400) NOT NULL,
    content TEXT NOT NULL,
    PRIMARY KEY (import_id, path)
);
