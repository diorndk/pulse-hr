-- =============================================================================
-- V1__init_schema.sql
-- PulseHR Core Schema: Shifts, Employees, Attendance Records
--
-- TEACHING NOTES (Database Engineering untuk Senior SE):
-- 1. Gunakan TIMESTAMPTZ (timestamp with time zone) bukan TIMESTAMP biasa,
--    sehingga sistem kebal terhadap bug timezone / multi-region (WIB, WITA, WIT, UTC).
-- 2. Setiap tabel agregat punya kolom `version BIGINT` untuk Optimistic Locking
--    (akan kita uji langsung dengan simulasi race condition di Hari 2).
-- 3. `uq_attendance_employee_work_date` adalah PERTAHANAN TERAKHIR di level database!
--    Meskipun nanti kita pakai Redis Idempotency & Distributed Lock, database constraint
--    tetap WAJIB ada untuk menjamin integritas data jika cache gagal / network partition.
-- =============================================================================

CREATE TABLE shifts (
    id                      BIGSERIAL PRIMARY KEY,
    code                    VARCHAR(32)  NOT NULL UNIQUE,
    name                    VARCHAR(100) NOT NULL,
    start_time              TIME         NOT NULL,
    end_time                TIME         NOT NULL,
    grace_period_minutes    INTEGER      NOT NULL DEFAULT 15,
    timezone                VARCHAR(64)  NOT NULL DEFAULT 'Asia/Jakarta',
    version                 BIGINT       NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_shifts_grace_non_negative CHECK (grace_period_minutes >= 0)
);

CREATE TABLE employees (
    id                      BIGSERIAL PRIMARY KEY,
    employee_code           VARCHAR(32)    NOT NULL UNIQUE,
    full_name               VARCHAR(150)   NOT NULL,
    email                   VARCHAR(150)   NOT NULL UNIQUE,
    status                  VARCHAR(20)    NOT NULL DEFAULT 'ACTIVE',
    shift_id                BIGINT         NOT NULL REFERENCES shifts(id),
    base_monthly_salary     NUMERIC(15, 2) NOT NULL,
    version                 BIGINT         NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ    NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_employees_status CHECK (status IN ('ACTIVE', 'ON_LEAVE', 'SUSPENDED', 'TERMINATED')),
    CONSTRAINT chk_employees_salary_positive CHECK (base_monthly_salary >= 0)
);

-- Index untuk foreign key (PostgreSQL TIDAK otomatis membuat index pada FK!)
-- Penting saat join/delete atau query semua karyawan pada shift tertentu.
CREATE INDEX idx_employees_shift_id ON employees(shift_id);
CREATE INDEX idx_employees_status ON employees(status);

CREATE TABLE attendance_records (
    id                      BIGSERIAL PRIMARY KEY,
    employee_id             BIGINT       NOT NULL REFERENCES employees(id),
    work_date               DATE         NOT NULL,
    clock_in_at             TIMESTAMPTZ  NOT NULL,
    clock_out_at            TIMESTAMPTZ,
    clock_in_latitude       DOUBLE PRECISION NOT NULL,
    clock_in_longitude      DOUBLE PRECISION NOT NULL,
    clock_out_latitude      DOUBLE PRECISION,
    clock_out_longitude     DOUBLE PRECISION,
    status                  VARCHAR(20)  NOT NULL,
    late_minutes            INTEGER      NOT NULL DEFAULT 0,
    work_duration_minutes   INTEGER,
    idempotency_key         VARCHAR(100),
    version                 BIGINT       NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    -- Pertahanan terakhir anti double clock-in di hari yang sama
    CONSTRAINT uq_attendance_employee_work_date UNIQUE (employee_id, work_date),
    -- Mencegah request retry yang sama membuat record duplikat
    CONSTRAINT uq_attendance_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT chk_attendance_status CHECK (status IN ('ON_TIME', 'LATE', 'EARLY_LEAVE', 'COMPLETED')),
    CONSTRAINT chk_attendance_late_non_negative CHECK (late_minutes >= 0),
    CONSTRAINT chk_attendance_clock_out_after_in CHECK (clock_out_at IS NULL OR clock_out_at >= clock_in_at)
);

-- Composite index untuk query Payroll akhir bulan:
-- "Ambil semua absensi di rentang tanggal X..Y untuk karyawan tertentu / seluruh perusahaan"
CREATE INDEX idx_attendance_work_date_employee ON attendance_records(work_date, employee_id);

-- Seed data awal agar langsung bisa dicoba secara lokal
INSERT INTO shifts (code, name, start_time, end_time, grace_period_minutes, timezone)
VALUES
    ('REGULAR_WIB', 'Regular Office Shift (09:00 - 18:00)', '09:00:00', '18:00:00', 15, 'Asia/Jakarta'),
    ('EARLY_WIB',   'Early Shift (07:00 - 16:00)',          '07:00:00', '16:00:00', 10, 'Asia/Jakarta');

INSERT INTO employees (employee_code, full_name, email, status, shift_id, base_monthly_salary)
VALUES
    ('EMP-001', 'Budi Santoso', 'budi.santoso@pulsehr.local', 'ACTIVE', 1, 15000000.00),
    ('EMP-002', 'Siti Rahma',   'siti.rahma@pulsehr.local',   'ACTIVE', 1, 18500000.00),
    ('EMP-003', 'Andi Wijaya',  'andi.wijaya@pulsehr.local',  'SUSPENDED', 2, 12000000.00);
