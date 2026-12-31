-- Database-level guard for the invariant "a workspace has at most one InProgress sprint".
-- startSprint already serializes on the workspace row (SELECT ... FOR UPDATE); this index also
-- protects writers that skip that lock (manual SQL, future code paths).
-- spr_active_wsp_id holds wsp_id only while the sprint is InProgress and NULL otherwise;
-- a UNIQUE index allows any number of NULLs, so only active sprints compete for the key.
-- Fails with "Duplicate entry" if a workspace already has several InProgress sprints:
-- complete the extra sprints first, then rerun the migration.
ALTER TABLE sprint
    ADD COLUMN spr_active_wsp_id VARCHAR(255)
        GENERATED ALWAYS AS (CASE WHEN spr_status = 'InProgress' THEN wsp_id END) VIRTUAL,
    ADD UNIQUE KEY uk_sprint_one_active_per_wsp (spr_active_wsp_id);
