ALTER TABLE retrieval_trace DROP CONSTRAINT retrieval_trace_retrieval_mode_check;

ALTER TABLE retrieval_trace ADD CONSTRAINT retrieval_trace_retrieval_mode_check
    CHECK (retrieval_mode IN ('KEYWORD', 'VECTOR', 'HYBRID', 'VERSION_INDEX'));
