-- =============================================================================
-- V2__payroll_and_outbox.sql
-- PulseHR Phase 2 Schema:
--   1. Payroll Runs & Payroll Items (Day 5 — Parallel Batch Engine)
--   2. Transactional Outbox Events (Day 4 — Anti Dual-Write Problem)
--   3. Processed Events (Day 4 — Idempotent Kafka Consumer)
-- =============================================================================

-- 1. PAYROLL RUNS (Header batch penggajian bulanan)
CREATE TABLE payroll_runs (
    id                      BIGSERIAL PRIMARY KEY,
    period_year             INTEGER        NOT NULL,
    period_month            INTEGER        NOT NULL,
    execution_mode          VARCHAR(32)    NOT NULL,
    status                  VARCHAR(20)    NOT NULL,
    total_employees         INTEGER        NOT NULL DEFAULT 0,
    processed_count         INTEGER        NOT NULL DEFAULT 0,
    failed_count            INTEGER        NOT NULL DEFAULT 0,
    total_net_payout        NUMERIC(18, 2) NOT NULL DEFAULT 0.00,
    duration_millis         BIGINT,
    started_at              TIMESTAMPTZ    NOT NULL,
    completed_at            TIMESTAMPTZ,
    version                 BIGINT         NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ    NOT NULL DEFAULT NOW(),

    -- Pertahanan terakhir di DB agar 1 periode bulan TIDAK PERNAH digaji dua kali!
    CONSTRAINT uq_payroll_runs_period UNIQUE (period_year, period_month),
    CONSTRAINT chk_payroll_month CHECK (period_month BETWEEN 1 AND 12),
    CONSTRAINT chk_payroll_status CHECK (status IN ('PROCESSING', 'COMPLETED', 'COMPLETED_WITH_ERRORS', 'FAILED'))
);

-- 2. PAYROLL ITEMS (Slip gaji individual per karyawan per periode)
CREATE TABLE payroll_items (
    id                      BIGSERIAL PRIMARY KEY,
    payroll_run_id          BIGINT         NOT NULL REFERENCES payroll_runs(id),
    employee_id             BIGINT         NOT NULL REFERENCES employees(id),
    base_salary             NUMERIC(15, 2) NOT NULL,
    worked_days             INTEGER        NOT NULL DEFAULT 0,
    total_late_minutes      INTEGER        NOT NULL DEFAULT 0,
    late_deduction          NUMERIC(15, 2) NOT NULL DEFAULT 0.00,
    overtime_pay            NUMERIC(15, 2) NOT NULL DEFAULT 0.00,
    tax_deduction           NUMERIC(15, 2) NOT NULL DEFAULT 0.00,
    net_salary              NUMERIC(15, 2) NOT NULL DEFAULT 0.00,
    status                  VARCHAR(20)    NOT NULL,
    error_message           VARCHAR(500),
    version                 BIGINT         NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ    NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_payroll_item_run_employee UNIQUE (payroll_run_id, employee_id),
    CONSTRAINT chk_payroll_item_status CHECK (status IN ('CALCULATED', 'FAILED'))
);

CREATE INDEX idx_payroll_items_run_id ON payroll_items(payroll_run_id);
CREATE INDEX idx_payroll_items_employee_id ON payroll_items(employee_id);

-- 3. TRANSACTIONAL OUTBOX EVENTS
-- TEACHING NOTE (Dual-Write Problem):
-- Menulis ke PostgreSQL DAN mengirim ke Kafka dalam 1 method tanpa Outbox itu TIDAK ATOMIK!
-- Jika DB commit sukses lalu Kafka down/timeout -> event hilang selamanya!
-- Jika Kafka sukses lalu DB rollback -> event hantu (phantom event) terkirim!
-- Solusi: Simpan event ke tabel `outbox_events` DALAM TRANSAKSI DB YANG SAMA,
-- lalu background relay mempublish ke Kafka secara reliable (at-least-once).
CREATE TABLE outbox_events (
    id                      BIGSERIAL PRIMARY KEY,
    event_id                VARCHAR(64)  NOT NULL UNIQUE,
    aggregate_type          VARCHAR(64)  NOT NULL,
    aggregate_id            VARCHAR(64)  NOT NULL,
    event_type              VARCHAR(100) NOT NULL,
    topic                   VARCHAR(128) NOT NULL,
    partition_key           VARCHAR(64)  NOT NULL,
    payload                 TEXT         NOT NULL,
    status                  VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    retry_count             INTEGER      NOT NULL DEFAULT 0,
    last_error              VARCHAR(500),
    published_at            TIMESTAMPTZ,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED'))
);

CREATE INDEX idx_outbox_pending_created ON outbox_events(status, created_at);

-- 4. PROCESSED EVENTS (Idempotent Consumer Deduplication Store)
-- Menjamin jika Kafka mengirim ulang message yang sama (karena rebalance / retry),
-- consumer tidak memprosesnya dua kali -> Effectively-Once Processing!
CREATE TABLE processed_events (
    event_id                VARCHAR(64)  PRIMARY KEY,
    consumer_group          VARCHAR(100) NOT NULL,
    processed_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
