-- Null on pre-V64 runs. Re-evaluate their original question at recovery.
ALTER TABLE agent_run
    ADD COLUMN requested_scope varchar(12),
    ADD COLUMN effective_scope varchar(12),
    ADD CONSTRAINT agent_run_source_scope_check CHECK (
        (requested_scope IS NULL AND effective_scope IS NULL) OR
        (requested_scope IS NOT NULL AND effective_scope IS NOT NULL
         AND requested_scope IN ('AUTO','PROVIDED','LOCAL','OPEN')
         AND effective_scope IN ('PROVIDED','LOCAL','OPEN')
         AND (requested_scope <> 'PROVIDED' OR effective_scope = 'PROVIDED')
         AND (requested_scope <> 'LOCAL' OR effective_scope <> 'OPEN')));
