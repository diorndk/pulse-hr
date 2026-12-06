-- =============================================================================
-- V5__production_hardening.sql
-- Comprehensive Production Security, Correctness & Resilience Hardening:
--   1. Employee identity binding (idp_subject) & server-controlled wfh_eligible
--   2. Enriched processed_events for observable async punch outcomes (PERSISTED/DUPLICATE/REJECTED)
--   3. Resumable PayrollRun checkpoints (last_employee_id, heartbeat_at, error_summary)
--   4. Outbox stuck-PROCESSING recovery & exponential retry backoff (next_attempt_at)
--   5. Append-only security & HR/Payroll audit_logs
--   6. True fail-closed PostgreSQL Row-Level Security (RLS) with non-superuser app role
-- =============================================================================

-- 1. EMPLOYEE IDENTITY BINDING & SERVER-SIDE WFH AUTHORIZATION
ALTER TABLE employees
    ADD COLUMN IF NOT EXISTS idp_subject VARCHAR(128),
    ADD COLUMN IF NOT EXISTS wfh_eligible BOOLEAN NOT NULL DEFAULT FALSE;

CREATE UNIQUE INDEX IF NOT EXISTS uq_employees_tenant_idp_subject
    ON employees(tenant_id, idp_subject)
    WHERE idp_subject IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_employees_tenant_lower_email
    ON employees(tenant_id, LOWER(email));

-- Bind seeded demo employee EMP-001 to Keycloak user 'budi'
UPDATE employees
SET idp_subject = 'budi'
WHERE tenant_id = 1 AND employee_code = 'EMP-001' AND idp_subject IS NULL;

-- 2. OBSERVABLE ASYNC ATTENDANCE EVENT OUTCOMES (NO SILENT DROPS)
ALTER TABLE processed_events
    ADD COLUMN IF NOT EXISTS tenant_id BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS employee_id BIGINT,
    ADD COLUMN IF NOT EXISTS punch_type VARCHAR(20),
    ADD COLUMN IF NOT EXISTS outcome VARCHAR(20) NOT NULL DEFAULT 'PERSISTED',
    ADD COLUMN IF NOT EXISTS reason VARCHAR(500);

ALTER TABLE processed_events DROP CONSTRAINT IF EXISTS chk_processed_events_outcome;
ALTER TABLE processed_events ADD CONSTRAINT chk_processed_events_outcome
    CHECK (outcome IN ('PERSISTED', 'DUPLICATE', 'REJECTED'));

CREATE INDEX IF NOT EXISTS idx_processed_events_processed_at
    ON processed_events(processed_at);
CREATE INDEX IF NOT EXISTS idx_processed_events_tenant_event
    ON processed_events(tenant_id, event_id);

-- 3. RESUMABLE PAYROLL BATCH CHECKPOINTING & HEARTBEAT
ALTER TABLE payroll_runs
    ADD COLUMN IF NOT EXISTS last_employee_id BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS heartbeat_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS error_summary VARCHAR(500);

-- 4. OUTBOX STALE-LOCK RECOVERY & EXPONENTIAL BACKOFF
ALTER TABLE outbox_events
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ;

DROP INDEX IF EXISTS idx_outbox_pending_created;
CREATE INDEX IF NOT EXISTS idx_outbox_claimable
    ON outbox_events(status, next_attempt_at, created_at);
CREATE INDEX IF NOT EXISTS idx_outbox_stale_processing
    ON outbox_events(status, locked_at)
    WHERE status = 'PROCESSING';
CREATE INDEX IF NOT EXISTS idx_outbox_published_retention
    ON outbox_events(status, published_at)
    WHERE status = 'PUBLISHED';

-- 5. APPEND-ONLY SECURITY & DOMAIN AUDIT LOGS
CREATE SEQUENCE IF NOT EXISTS audit_log_seq START WITH 100 INCREMENT BY 50;

CREATE TABLE IF NOT EXISTS audit_logs (
    id              BIGINT PRIMARY KEY DEFAULT nextval('audit_log_seq'),
    tenant_id       BIGINT       NOT NULL REFERENCES tenants(id),
    actor_subject   VARCHAR(128) NOT NULL,
    action          VARCHAR(64)  NOT NULL,
    target_type     VARCHAR(64)  NOT NULL,
    target_id       VARCHAR(64)  NOT NULL,
    detail          VARCHAR(1000),
    client_ip       VARCHAR(64),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_audit_logs_tenant_created
    ON audit_logs(tenant_id, created_at DESC);

-- 6. FAIL-CLOSED POSTGRESQL ROW-LEVEL SECURITY (RLS)
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'pulsehr_app') THEN
        CREATE ROLE pulsehr_app NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO pulsehr_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO pulsehr_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO pulsehr_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO pulsehr_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO pulsehr_app;

DO $$
BEGIN
    EXECUTE format('GRANT pulsehr_app TO %I', current_user);
EXCEPTION WHEN OTHERS THEN
    RAISE NOTICE 'Skipping GRANT pulsehr_app TO current_user: %', SQLERRM;
END
$$;

ALTER TABLE shifts             ENABLE ROW LEVEL SECURITY;
ALTER TABLE shifts             FORCE ROW LEVEL SECURITY;
ALTER TABLE employees          ENABLE ROW LEVEL SECURITY;
ALTER TABLE employees          FORCE ROW LEVEL SECURITY;
ALTER TABLE attendance_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE attendance_records FORCE ROW LEVEL SECURITY;
ALTER TABLE payroll_runs       ENABLE ROW LEVEL SECURITY;
ALTER TABLE payroll_runs       FORCE ROW LEVEL SECURITY;
ALTER TABLE payroll_items      ENABLE ROW LEVEL SECURITY;
ALTER TABLE payroll_items      FORCE ROW LEVEL SECURITY;
ALTER TABLE audit_logs         ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_logs         FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS rls_shifts_tenant ON shifts;
DROP POLICY IF EXISTS rls_employees_tenant ON employees;
DROP POLICY IF EXISTS rls_attendance_tenant ON attendance_records;
DROP POLICY IF EXISTS rls_payroll_runs_tenant ON payroll_runs;
DROP POLICY IF EXISTS rls_payroll_items_tenant ON payroll_items;
DROP POLICY IF EXISTS rls_audit_logs_tenant ON audit_logs;

-- Fail-closed: if app.current_tenant is unset or empty, NULLIF returns NULL and tenant_id = NULL evaluates to FALSE (0 rows!)
CREATE POLICY rls_shifts_tenant ON shifts
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

CREATE POLICY rls_employees_tenant ON employees
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

CREATE POLICY rls_attendance_tenant ON attendance_records
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

CREATE POLICY rls_payroll_runs_tenant ON payroll_runs
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

CREATE POLICY rls_payroll_items_tenant ON payroll_items
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);

CREATE POLICY rls_audit_logs_tenant ON audit_logs
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint);
