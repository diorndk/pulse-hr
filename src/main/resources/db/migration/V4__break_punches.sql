-- =============================================================================
-- V4__break_punches.sql
-- Supports 4 daily attendance spikes: CLOCK_IN, BREAK_OUT, BREAK_IN, CLOCK_OUT
-- =============================================================================

ALTER TABLE attendance_records
    ADD COLUMN break_out_at TIMESTAMPTZ,
    ADD COLUMN break_in_at TIMESTAMPTZ,
    ADD COLUMN break_duration_minutes INTEGER NOT NULL DEFAULT 0;

ALTER TABLE attendance_records DROP CONSTRAINT IF EXISTS chk_attendance_status;
ALTER TABLE attendance_records
    ADD CONSTRAINT chk_attendance_status
        CHECK (status IN ('ON_TIME', 'LATE', 'ON_BREAK', 'EARLY_LEAVE', 'COMPLETED'));

ALTER TABLE attendance_records
    ADD CONSTRAINT chk_attendance_break_out_after_in
        CHECK (break_out_at IS NULL OR break_out_at >= clock_in_at),
    ADD CONSTRAINT chk_attendance_break_in_after_out
        CHECK (break_in_at IS NULL OR (break_out_at IS NOT NULL AND break_in_at >= break_out_at)),
    ADD CONSTRAINT chk_attendance_break_non_negative
        CHECK (break_duration_minutes >= 0);
