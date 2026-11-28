ALTER TABLE local_engineering_run
    ALTER COLUMN baseline_id DROP NOT NULL,
    ALTER COLUMN baseline_version DROP NOT NULL,
    ALTER COLUMN pom_sha256 DROP NOT NULL,
    ADD COLUMN toolchain_snapshot JSONB,
    ADD CONSTRAINT local_engineering_run_baseline_kind CHECK (
        (baseline_id IS NOT NULL AND baseline_version IS NOT NULL AND pom_sha256 IS NOT NULL AND toolchain_snapshot IS NULL)
        OR
        (baseline_id IS NULL AND baseline_version IS NULL AND pom_sha256 IS NULL
            AND toolchain_snapshot IS NOT NULL AND jsonb_typeof(toolchain_snapshot) = 'object')
    );

ALTER TABLE repository_project ADD COLUMN decision_system_id UUID REFERENCES business_system(id) ON DELETE SET NULL;
