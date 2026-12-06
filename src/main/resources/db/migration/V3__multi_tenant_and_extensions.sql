-- =============================================================================
-- V3__multi_tenant_and_extensions.sql
-- Production Hardening + Multi-Tenant SaaS Isolation + Custom Feature Engine
--
-- WHY THIS MIGRATION MATTERS:
-- 1. Dedicated sequences (INCREMENT BY 50) unlock true Hibernate JDBC batching.
--    GenerationType.IDENTITY silently disables JDBC batch inserts in Hibernate!
-- 2. Shared DB + tenant_id discriminator + PostgreSQL Row-Level Security (RLS)
--    provides defense-in-depth data isolation across thousands of companies.
-- 3. tenant_feature_flags + employees.custom_attributes (JSONB + GIN index)
--    enable per-company custom features and custom fields without ALTER TABLE.
-- =============================================================================

-- 1. SEQUENCES (allocationSize = 50 in JPA -> INCREMENT BY 50 in PostgreSQL)
CREATE SEQUENCE IF NOT EXISTS tenant_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS tenant_feature_flag_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS shift_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS employee_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS attendance_record_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS payroll_run_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS payroll_item_seq START WITH 100 INCREMENT BY 50;
CREATE SEQUENCE IF NOT EXISTS outbox_event_seq START WITH 100 INCREMENT BY 50;

-- 2. TENANTS & FEATURE FLAGS
CREATE TABLE tenants (
    id                              BIGINT PRIMARY KEY DEFAULT nextval('tenant_seq'),
    code                            VARCHAR(64)  NOT NULL UNIQUE,
    name                            VARCHAR(150) NOT NULL,
    plan_tier                       VARCHAR(20)  NOT NULL DEFAULT 'STARTER',
    status                          VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',
    rate_limit_per_minute           INTEGER      NOT NULL DEFAULT 120,
    max_payroll_concurrency         INTEGER      NOT NULL DEFAULT 8,
    webhook_url                     VARCHAR(500),
    webhook_secret                  VARCHAR(128),
    custom_attribute_schema_json    TEXT,
    version                         BIGINT       NOT NULL DEFAULT 0,
    created_at                      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at                      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_tenants_plan_tier CHECK (plan_tier IN ('STARTER', 'GROWTH', 'ENTERPRISE')),
    CONSTRAINT chk_tenants_status CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    CONSTRAINT chk_tenants_rate_limit_positive CHECK (rate_limit_per_minute > 0),
    CONSTRAINT chk_tenants_concurrency_positive CHECK (max_payroll_concurrency > 0)
);

CREATE TABLE tenant_feature_flags (
    id              BIGINT PRIMARY KEY DEFAULT nextval('tenant_feature_flag_seq'),
    tenant_id       BIGINT       NOT NULL REFERENCES tenants(id),
    feature_key     VARCHAR(64)  NOT NULL,
    enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    config_json     TEXT,
    version         BIGINT       NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_tenant_feature_key UNIQUE (tenant_id, feature_key)
);

CREATE INDEX idx_tenant_feature_flags_tenant ON tenant_feature_flags(tenant_id);

-- Seed 2 demo tenants with distinct custom features
INSERT INTO tenants (id, code, name, plan_tier, status, rate_limit_per_minute, max_payroll_concurrency, custom_attribute_schema_json)
VALUES
    (1, 'PULSE_DEFAULT', 'PulseHR Default Corp', 'ENTERPRISE', 'ACTIVE', 300, 8, '{"department":"STRING","costCenter":"STRING"}'),
    (2, 'ACME_CORP',     'Acme Innovation Ltd',  'GROWTH',     'ACTIVE', 120, 4, '{"badgeNumber":"STRING","remoteEligible":"BOOLEAN"}');

INSERT INTO tenant_feature_flags (id, tenant_id, feature_key, enabled, config_json)
VALUES
    (1, 1, 'GEOFENCE_CHECK',        TRUE,  '{"officeLatitude":-6.200000,"officeLongitude":106.816666,"allowedRadiusMeters":200.0}'),
    (2, 2, 'GEOFENCE_CHECK',        FALSE, NULL),
    (3, 2, 'IP_WHITELIST_CHECK',    TRUE,  '{"allowedIps":["10.20.30.40","192.168.100.1"]}'),
    (4, 2, 'WFH_EXEMPTION',         TRUE,  NULL),
    (5, 2, 'CUSTOM_PAYROLL_FORMULA',TRUE,  '{"formula":"workedDays * 50000","label":"Meal Allowance"}'),
    (6, 2, 'PAYROLL_FLAT_TAX',      TRUE,  '{"rate":0.10}');

-- 3. ADD tenant_id + CUSTOM ATTRIBUTES TO EXISTING TABLES
ALTER TABLE shifts             ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 1 REFERENCES tenants(id);
ALTER TABLE employees          ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 1 REFERENCES tenants(id);
ALTER TABLE employees          ADD COLUMN custom_attributes JSONB NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE attendance_records ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 1 REFERENCES tenants(id);
ALTER TABLE payroll_runs       ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 1 REFERENCES tenants(id);
ALTER TABLE payroll_items      ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 1 REFERENCES tenants(id);
ALTER TABLE outbox_events      ADD COLUMN tenant_id BIGINT NOT NULL DEFAULT 1 REFERENCES tenants(id);
ALTER TABLE outbox_events      ADD COLUMN locked_at TIMESTAMPTZ;

-- Expand outbox status check to allow PROCESSING (for SKIP LOCKED multi-pod claim)
ALTER TABLE outbox_events DROP CONSTRAINT IF EXISTS chk_outbox_status;
ALTER TABLE outbox_events ADD CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'PROCESSING', 'PUBLISHED', 'FAILED'));

-- 4. REPLACE SINGLE-TENANT UNIQUE CONSTRAINTS WITH TENANT-SCOPED COMPOSITE CONSTRAINTS
ALTER TABLE shifts DROP CONSTRAINT IF EXISTS shifts_code_key;
ALTER TABLE shifts ADD CONSTRAINT uq_shifts_tenant_code UNIQUE (tenant_id, code);

ALTER TABLE employees DROP CONSTRAINT IF EXISTS employees_employee_code_key;
ALTER TABLE employees DROP CONSTRAINT IF EXISTS employees_email_key;
ALTER TABLE employees ADD CONSTRAINT uq_employees_tenant_code UNIQUE (tenant_id, employee_code);
ALTER TABLE employees ADD CONSTRAINT uq_employees_tenant_email UNIQUE (tenant_id, email);

ALTER TABLE attendance_records DROP CONSTRAINT IF EXISTS uq_attendance_employee_work_date;
ALTER TABLE attendance_records DROP CONSTRAINT IF EXISTS uq_attendance_idempotency_key;
ALTER TABLE attendance_records ADD CONSTRAINT uq_attendance_tenant_emp_date UNIQUE (tenant_id, employee_id, work_date);
ALTER TABLE attendance_records ADD CONSTRAINT uq_attendance_tenant_idem UNIQUE (tenant_id, idempotency_key);

ALTER TABLE payroll_runs DROP CONSTRAINT IF EXISTS uq_payroll_runs_period;
ALTER TABLE payroll_runs ADD CONSTRAINT uq_payroll_runs_tenant_period UNIQUE (tenant_id, period_year, period_month);

-- 5. TENANT-FIRST COMPOSITE INDEXES + JSONB GIN INDEX
CREATE INDEX idx_shifts_tenant_id ON shifts(tenant_id);
CREATE INDEX idx_employees_tenant_status_id ON employees(tenant_id, status, id);
CREATE INDEX idx_employees_custom_attrs_gin ON employees USING GIN (custom_attributes);
CREATE INDEX idx_attendance_tenant_date_emp ON attendance_records(tenant_id, work_date, employee_id);
CREATE INDEX idx_payroll_runs_tenant_period ON payroll_runs(tenant_id, period_year, period_month);
CREATE INDEX idx_payroll_items_tenant_run ON payroll_items(tenant_id, payroll_run_id);

-- 6. POSTGRESQL ROW-LEVEL SECURITY (RLS) — DEFENSE-IN-DEPTH ISOLATION
-- When app sets `SET LOCAL app.current_tenant = '<id>'`, PostgreSQL enforces tenant isolation
-- at the storage engine level even if an application query forgets WHERE tenant_id = ?.
ALTER TABLE shifts ENABLE ROW LEVEL SECURITY;
ALTER TABLE employees ENABLE ROW LEVEL SECURITY;
ALTER TABLE attendance_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE payroll_runs ENABLE ROW LEVEL SECURITY;
ALTER TABLE payroll_items ENABLE ROW LEVEL SECURITY;

CREATE POLICY rls_shifts_tenant ON shifts
    USING (current_setting('app.current_tenant', true) IS NULL OR tenant_id = current_setting('app.current_tenant', true)::bigint);
CREATE POLICY rls_employees_tenant ON employees
    USING (current_setting('app.current_tenant', true) IS NULL OR tenant_id = current_setting('app.current_tenant', true)::bigint);
CREATE POLICY rls_attendance_tenant ON attendance_records
    USING (current_setting('app.current_tenant', true) IS NULL OR tenant_id = current_setting('app.current_tenant', true)::bigint);
CREATE POLICY rls_payroll_runs_tenant ON payroll_runs
    USING (current_setting('app.current_tenant', true) IS NULL OR tenant_id = current_setting('app.current_tenant', true)::bigint);
CREATE POLICY rls_payroll_items_tenant ON payroll_items
    USING (current_setting('app.current_tenant', true) IS NULL OR tenant_id = current_setting('app.current_tenant', true)::bigint);
