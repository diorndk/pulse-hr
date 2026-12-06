-- =============================================================================
-- PulseHR Production-Scale Data Seeder (Idempotent)
-- =============================================================================
-- Mensimulasikan database yang sudah berjalan lama di production:
--   - 20.000 karyawan aktif (ID 1001..21000) pada Tenant 1
--   - 200.000 histori absensi (10 hari kerja terakhir x 20.000 karyawan)
--     Catatan: tanggal hari ini sengaja dikosongkan agar bot clock-in live bebas uji!
--   - Menaikkan rate_limit_per_minute Tenant 1 ke 15.000 (250 req/s) untuk enterprise lab.
--
-- Cara menjalankan:
--   docker exec -i pulsehr-lab-postgres psql -U pulsehr -d pulsehr < loadtest/seed-production-data.sql
-- =============================================================================

BEGIN;

-- 1. Sesuaikan kuota rate limit enterprise untuk Tenant 1 agar load test bisa menembus ratusan RPS
--    dan pastikan akun demo EMP-001 terikat ke subject Keycloak 'budi'
UPDATE tenants
SET rate_limit_per_minute = 15000,
    updated_at = NOW()
WHERE id = 1;

UPDATE employees
SET idp_subject = 'budi'
WHERE tenant_id = 1 AND employee_code = 'EMP-001' AND idp_subject IS NULL;

-- 2. Seed 20.000 karyawan (ID 1001..21000)
INSERT INTO employees (
    id,
    employee_code,
    full_name,
    email,
    status,
    shift_id,
    base_monthly_salary,
    tenant_id,
    custom_attributes
)
SELECT
    1000 + g AS id,
    'EMP-LAB-' || LPAD(g::text, 6, '0') AS employee_code,
    'Employee Lab #' || g AS full_name,
    'emp.lab.' || g || '@pulsehr.local' AS email,
    CASE WHEN g % 20 = 0 THEN 'ON_LEAVE' ELSE 'ACTIVE' END AS status,
    CASE WHEN g % 4 = 0 THEN 2 ELSE 1 END AS shift_id,
    (8000000 + ((g::bigint * 137500) % 25000000))::numeric(15, 2) AS base_monthly_salary,
    1 AS tenant_id,
    jsonb_build_object(
        'department', (ARRAY['Engineering', 'Product', 'Finance', 'Operations', 'Sales'])[1 + (g % 5)],
        'costCenter', 'CC-' || (100 + (g % 20))
    ) AS custom_attributes
FROM generate_series(1, 20000) AS g
ON CONFLICT (id) DO NOTHING;

-- 3. Seed 200.000 histori absensi (10 hari lalu s/d 2 hari lalu, agar hari ini kosong untuk live test)
INSERT INTO attendance_records (
    employee_id,
    work_date,
    clock_in_at,
    break_out_at,
    break_in_at,
    break_duration_minutes,
    clock_out_at,
    clock_in_latitude,
    clock_in_longitude,
    clock_out_latitude,
    clock_out_longitude,
    status,
    late_minutes,
    work_duration_minutes,
    idempotency_key,
    tenant_id
)
SELECT
    1000 + emp AS employee_id,
    (CURRENT_DATE - (day_offset || ' days')::interval)::date AS work_date,
    ((CURRENT_DATE - (day_offset || ' days')::interval)::date + TIME '08:50:00' + ((emp % 35) || ' minutes')::interval) AT TIME ZONE 'Asia/Jakarta' AS clock_in_at,
    ((CURRENT_DATE - (day_offset || ' days')::interval)::date + TIME '12:00:00') AT TIME ZONE 'Asia/Jakarta' AS break_out_at,
    ((CURRENT_DATE - (day_offset || ' days')::interval)::date + TIME '13:00:00') AT TIME ZONE 'Asia/Jakarta' AS break_in_at,
    60 AS break_duration_minutes,
    ((CURRENT_DATE - (day_offset || ' days')::interval)::date + TIME '18:05:00' + ((emp % 20) || ' minutes')::interval) AT TIME ZONE 'Asia/Jakarta' AS clock_out_at,
    -6.200000 + ((emp % 100) * 0.000005) AS clock_in_latitude,
    106.816666 + ((emp % 100) * 0.000005) AS clock_in_longitude,
    -6.200000 AS clock_out_latitude,
    106.816666 AS clock_out_longitude,
    CASE WHEN (emp % 35) > 25 THEN 'LATE' ELSE 'COMPLETED' END AS status,
    GREATEST(0, (emp % 35) - 25) AS late_minutes,
    540 + (emp % 30) AS work_duration_minutes,
    'seed-t1-emp-' || (1000 + emp) || '-d-' || day_offset AS idempotency_key,
    1 AS tenant_id
FROM generate_series(1, 20000) AS emp
CROSS JOIN generate_series(2, 11) AS day_offset
ON CONFLICT (tenant_id, employee_id, work_date) DO NOTHING;

-- 4. Sinkronkan sequences agar insert JPA berikutnya tidak tabrakan
SELECT setval('employee_seq', GREATEST((SELECT COALESCE(MAX(id), 100) FROM employees) + 100, 100));
SELECT setval('attendance_record_seq', GREATEST((SELECT COALESCE(MAX(id), 100) FROM attendance_records) + 100, 100));
SELECT setval('employees_id_seq', GREATEST((SELECT COALESCE(MAX(id), 1) FROM employees), 1));
SELECT setval('attendance_records_id_seq', GREATEST((SELECT COALESCE(MAX(id), 1) FROM attendance_records), 1));

COMMIT;

-- Refresh planner statistics (penting di production setelah bulk load!)
ANALYZE employees;
ANALYZE attendance_records;

SELECT
    (SELECT COUNT(*) FROM employees WHERE tenant_id = 1) AS total_employees,
    (SELECT COUNT(*) FROM attendance_records WHERE tenant_id = 1) AS total_attendance_records;
