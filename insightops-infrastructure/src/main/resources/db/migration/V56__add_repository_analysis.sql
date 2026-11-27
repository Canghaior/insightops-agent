CREATE TABLE repository_analysis (
    run_id UUID PRIMARY KEY REFERENCES agent_run(id) ON DELETE CASCADE,
    workspace_id UUID NOT NULL,
    owner_user_id UUID NOT NULL,
    request_id UUID NOT NULL,
    request_hash CHAR(64) NOT NULL,
    root_name VARCHAR(160) NOT NULL,
    compressed_files BYTEA NOT NULL CHECK (octet_length(compressed_files) BETWEEN 1 AND 6291456),
    UNIQUE (workspace_id, owner_user_id, request_id)
);
