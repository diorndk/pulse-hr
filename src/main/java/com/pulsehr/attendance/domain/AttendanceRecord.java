package com.pulsehr.attendance.domain;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.model.BaseAuditableEntity;
import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * Aggregate Root untuk catatan absensi harian karyawan.
 *
 * <p><b>TEACHING NOTES (DDD Aggregate Root & Encapsulation):</b>
 * <ol>
 *   <li><b>Tidak ada public setter sembarangan!</b>
 *       Perhatikan kita TIDAK menyediakan {@code setClockOutAt()} atau {@code setStatus()}.
 *       Semua perubahan state HARUS melewati method bisnis eksplisit seperti {@link #clockIn}
 *       dan {@link #clockOut}. Ini mencegah object pernah masuk ke <i>illegal state</i>
 *       (misalnya {@code clockOutAt < clockInAt} atau {@code workDurationMinutes == null}
 *       padahal sudah clock-out).</li>
 *   <li><b>Referensi antar-Aggregate cukup pakai ID ({@code employeeId}), bukan {@code @ManyToOne Employee}!</b>
 *       Kenapa ini krusial untuk skalabilitas?
 *       <ul>
 *         <li>Menghindari <i>eager/accidental object graph traversal</i>.</li>
 *         <li>Ketika di Hari 4 kita memproses ribuan attendance event dari Kafka secara batch insert,
 *             kita TIDAK perlu meload entity {@code Employee} dari DB hanya untuk mengisi foreign key!</li>
 *         <li>Mempermudah ekstraksi modul Attendance menjadi microservice terpisah di masa depan.</li>
 *       </ul>
 *   </li>
 * </ol>
 */
@Entity
@Table(
        name = "attendance_records",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_attendance_tenant_emp_date", columnNames = {"tenant_id", "employee_id", "work_date"}),
                @UniqueConstraint(name = "uq_attendance_tenant_idem", columnNames = {"tenant_id", "idempotency_key"})
        }
)
public class AttendanceRecord extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "attendance_record_seq_gen")
    @SequenceGenerator(name = "attendance_record_seq_gen", sequenceName = "attendance_record_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "employee_id", nullable = false)
    private Long employeeId;

    @Column(name = "work_date", nullable = false)
    private LocalDate workDate;

    @Column(name = "clock_in_at", nullable = false)
    private Instant clockInAt;

    @Column(name = "clock_out_at")
    private Instant clockOutAt;

    @Column(name = "break_out_at")
    private Instant breakOutAt;

    @Column(name = "break_in_at")
    private Instant breakInAt;

    @Column(name = "break_duration_minutes", nullable = false)
    private int breakDurationMinutes;

    @Column(name = "clock_in_latitude", nullable = false)
    private double clockInLatitude;

    @Column(name = "clock_in_longitude", nullable = false)
    private double clockInLongitude;

    @Column(name = "clock_out_latitude")
    private Double clockOutLatitude;

    @Column(name = "clock_out_longitude")
    private Double clockOutLongitude;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private AttendanceStatus status;

    @Column(name = "late_minutes", nullable = false)
    private int lateMinutes;

    @Column(name = "work_duration_minutes")
    private Integer workDurationMinutes;

    @Column(name = "idempotency_key", length = 100)
    private String idempotencyKey;

    protected AttendanceRecord() {
    }

    private AttendanceRecord(Long tenantId,
                             Long employeeId,
                             LocalDate workDate,
                             Instant clockInAt,
                             double clockInLatitude,
                             double clockInLongitude,
                             AttendanceStatus status,
                             int lateMinutes,
                             String idempotencyKey) {
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        this.employeeId = Objects.requireNonNull(employeeId, "employeeId must not be null");
        this.workDate = Objects.requireNonNull(workDate, "workDate must not be null");
        this.clockInAt = Objects.requireNonNull(clockInAt, "clockInAt must not be null");
        this.clockInLatitude = clockInLatitude;
        this.clockInLongitude = clockInLongitude;
        this.status = Objects.requireNonNull(status, "status must not be null");
        if (lateMinutes < 0) {
            throw new IllegalArgumentException("lateMinutes must not be negative");
        }
        this.lateMinutes = lateMinutes;
        this.idempotencyKey = idempotencyKey;
    }

    /**
     * Static Factory Method untuk membuat catatan clock-in baru.
     *
     * <p><b>TEACHING NOTE (Static Factory Method Pattern — Effective Java Item 1):</b>
     * Dibandingkan constructor {@code new AttendanceRecord(...)}, method bernama {@code clockIn(...)}
     * langsung menjelaskan <i>domain intent</i>-nya dan memvalidasi invariant sejak objek lahir.
     */
    public static AttendanceRecord clockIn(Long employeeId,
                                           LocalDate workDate,
                                           Instant clockInAt,
                                           double latitude,
                                           double longitude,
                                           AttendanceStatus initialStatus,
                                           int lateMinutes,
                                           String idempotencyKey) {
        return clockIn(
                TenantContext.currentTenantId(),
                employeeId,
                workDate,
                clockInAt,
                latitude,
                longitude,
                initialStatus,
                lateMinutes,
                idempotencyKey
        );
    }

    public static AttendanceRecord clockIn(Long tenantId,
                                           Long employeeId,
                                           LocalDate workDate,
                                           Instant clockInAt,
                                           double latitude,
                                           double longitude,
                                           AttendanceStatus initialStatus,
                                           int lateMinutes,
                                           String idempotencyKey) {
        return new AttendanceRecord(
                tenantId,
                employeeId,
                workDate,
                clockInAt,
                latitude,
                longitude,
                initialStatus,
                lateMinutes,
                idempotencyKey
        );
    }

    /**
     * Melakukan transisi state menuju clock-out sambil menegakkan seluruh domain invariant:
     * <ol>
     *   <li>Tidak boleh clock-out dua kali (idempotency & state guard).</li>
     *   <li>Waktu clock-out tidak boleh lebih awal dari clock-in.</li>
     *   <li>Menghitung {@code workDurationMinutes} secara konsisten di dalam aggregate.</li>
     * </ol>
     */
    public void breakOut(Instant breakOutAt) {
        Objects.requireNonNull(breakOutAt, "breakOutAt must not be null");
        if (this.clockOutAt != null) {
            throw new BusinessRuleViolationException(
                    ErrorCode.ALREADY_CLOCKED_OUT,
                    "Employee " + employeeId + " has already clocked out on " + workDate
            );
        }
        if (this.breakOutAt != null) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_PUNCH_TRANSITION,
                    "Employee " + employeeId + " has already started break on " + workDate
            );
        }
        if (breakOutAt.isBefore(this.clockInAt)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_PUNCH_TRANSITION,
                    "Break-out time cannot be before clock-in time"
            );
        }
        this.breakOutAt = breakOutAt;
        this.status = AttendanceStatus.ON_BREAK;
    }

    public void breakIn(Instant breakInAt) {
        Objects.requireNonNull(breakInAt, "breakInAt must not be null");
        if (this.breakOutAt == null) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_PUNCH_TRANSITION,
                    "Employee " + employeeId + " must break-out before break-in on " + workDate
            );
        }
        if (this.breakInAt != null) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_PUNCH_TRANSITION,
                    "Employee " + employeeId + " has already returned from break on " + workDate
            );
        }
        if (breakInAt.isBefore(this.breakOutAt)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_PUNCH_TRANSITION,
                    "Break-in time cannot be before break-out time"
            );
        }
        this.breakInAt = breakInAt;
        this.breakDurationMinutes = (int) Duration.between(this.breakOutAt, breakInAt).toMinutes();
        this.status = this.lateMinutes > 0 ? AttendanceStatus.LATE : AttendanceStatus.ON_TIME;
    }

    public void clockOut(Instant clockOutAt, double latitude, double longitude) {
        Objects.requireNonNull(clockOutAt, "clockOutAt must not be null");

        if (this.clockOutAt != null) {
            throw new BusinessRuleViolationException(
                    ErrorCode.ALREADY_CLOCKED_OUT,
                    "Employee " + employeeId + " has already clocked out on " + workDate
            );
        }

        if (this.breakOutAt != null && this.breakInAt == null) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_PUNCH_TRANSITION,
                    "Employee " + employeeId + " must break-in before clocking out on " + workDate
            );
        }

        if (clockOutAt.isBefore(this.clockInAt)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_CLOCK_OUT_TIME,
                    "Clock-out time (" + clockOutAt + ") cannot be before clock-in time (" + this.clockInAt + ")"
            );
        }

        this.clockOutAt = clockOutAt;
        this.clockOutLatitude = latitude;
        this.clockOutLongitude = longitude;
        int totalMinutes = (int) Duration.between(this.clockInAt, clockOutAt).toMinutes();
        this.workDurationMinutes = Math.max(0, totalMinutes - this.breakDurationMinutes);

        if (this.status == AttendanceStatus.ON_TIME) {
            this.status = AttendanceStatus.COMPLETED;
        }
    }

    public boolean isClockedOut() {
        return this.clockOutAt != null;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public Long getEmployeeId() {
        return employeeId;
    }

    public LocalDate getWorkDate() {
        return workDate;
    }

    public Instant getClockInAt() {
        return clockInAt;
    }

    public Instant getClockOutAt() {
        return clockOutAt;
    }

    public Instant getBreakOutAt() {
        return breakOutAt;
    }

    public Instant getBreakInAt() {
        return breakInAt;
    }

    public int getBreakDurationMinutes() {
        return breakDurationMinutes;
    }

    public double getClockInLatitude() {
        return clockInLatitude;
    }

    public double getClockInLongitude() {
        return clockInLongitude;
    }

    public Double getClockOutLatitude() {
        return clockOutLatitude;
    }

    public Double getClockOutLongitude() {
        return clockOutLongitude;
    }

    public AttendanceStatus getStatus() {
        return status;
    }

    public int getLateMinutes() {
        return lateMinutes;
    }

    public Integer getWorkDurationMinutes() {
        return workDurationMinutes;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }
}
