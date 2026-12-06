package com.pulsehr.employee.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * Entity Shift kerja karyawan (mis. Regular Office 09:00-18:00 WIB).
 *
 * <p><b>TEACHING NOTE (Rich Domain Model vs Anemic Domain Model):</b>
 * Perhatikan bahwa perhitungan batas grace period ({@link #graceDeadlineOn(LocalDate)})
 * dan batas paling awal clock-in ({@link #earliestAllowedClockInOn(LocalDate, int)})
 * diletakkan DI DALAM class {@code Shift}, bukan tersebar di berbagai service!
 *
 * <p><b>Kenapa?</b>
 * <ul>
 *   <li>Data ({@code startTime}, {@code gracePeriodMinutes}, {@code timezone}) dan perilaku
 *       yang memproses data tersebut berada di satu tempat (Information Expert — GRASP).</li>
 *   <li>100% pure Java tanpa dependency Spring/DB, sehingga sangat mudah & super cepat di-unit test!</li>
 * </ul>
 */
@Entity
@Table(
        name = "shifts",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_shifts_tenant_code",
                columnNames = {"tenant_id", "code"}
        )
)
public class Shift extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "shift_seq_gen")
    @SequenceGenerator(name = "shift_seq_gen", sequenceName = "shift_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "code", nullable = false, length = 32)
    private String code;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "start_time", nullable = false)
    private LocalTime startTime;

    @Column(name = "end_time", nullable = false)
    private LocalTime endTime;

    @Column(name = "grace_period_minutes", nullable = false)
    private int gracePeriodMinutes;

    @Column(name = "timezone", nullable = false, length = 64)
    private String timezone;

    /**
     * Protected no-arg constructor wajib untuk Hibernate proxy generation,
     * tapi tidak public agar developer tidak sengaja membuat Shift dalam state kosong/invalid.
     */
    protected Shift() {
    }

    public Shift(Long id,
                 String code,
                 String name,
                 LocalTime startTime,
                 LocalTime endTime,
                 int gracePeriodMinutes,
                 String timezone) {
        this(id, TenantContext.currentTenantId(), code, name, startTime, endTime, gracePeriodMinutes, timezone);
    }

    public Shift(Long id,
                 Long tenantId,
                 String code,
                 String name,
                 LocalTime startTime,
                 LocalTime endTime,
                 int gracePeriodMinutes,
                 String timezone) {
        if (gracePeriodMinutes < 0) {
            throw new IllegalArgumentException("gracePeriodMinutes must not be negative");
        }
        this.id = id;
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        this.code = Objects.requireNonNull(code, "code must not be null");
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.startTime = Objects.requireNonNull(startTime, "startTime must not be null");
        this.endTime = Objects.requireNonNull(endTime, "endTime must not be null");
        this.gracePeriodMinutes = gracePeriodMinutes;
        // Validasi timezone langsung (fail-fast) dengan ZoneId.of()
        ZoneId.of(Objects.requireNonNull(timezone, "timezone must not be null"));
        this.timezone = timezone;
    }

    /**
     * Mengembalikan {@link ZoneId} shift ini untuk konversi UTC <-> waktu lokal shift.
     */
    public ZoneId getZoneId() {
        return ZoneId.of(timezone);
    }

    /**
     * Menghitung waktu mulai resmi shift dalam UTC {@link Instant} pada tanggal kerja tertentu.
     */
    public Instant shiftStartInstantOn(LocalDate workDate) {
        return ZonedDateTime.of(workDate, startTime, getZoneId()).toInstant();
    }

    /**
     * Menghitung batas akhir toleransi keterlambatan (start_time + grace_period_minutes).
     * Clock-in tepat di detik ini masih dianggap {@code ON_TIME}; 1 detik setelahnya {@code LATE}.
     */
    public Instant graceDeadlineOn(LocalDate workDate) {
        return shiftStartInstantOn(workDate).plusSeconds(gracePeriodMinutes * 60L);
    }

    /**
     * Menghitung batas paling awal karyawan boleh clock-in sebelum shift dimulai.
     * Mencegah karyawan iseng absen jam 01:00 dini hari untuk shift jam 09:00.
     */
    public Instant earliestAllowedClockInOn(LocalDate workDate, int maxEarlyMinutes) {
        return shiftStartInstantOn(workDate).minusSeconds(maxEarlyMinutes * 60L);
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public LocalTime getStartTime() {
        return startTime;
    }

    public LocalTime getEndTime() {
        return endTime;
    }

    public int getGracePeriodMinutes() {
        return gracePeriodMinutes;
    }

    public String getTimezone() {
        return timezone;
    }
}
