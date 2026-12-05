package com.pulsehr.attendance.service;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.api.dto.ClockOutRequest;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.policy.AttendanceValidationPolicy;
import com.pulsehr.attendance.domain.policy.ClockInContext;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator.PunctualityResult;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.repository.EmployeeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Application Service / Use Case Orchestrator untuk modul Attendance.
 *
 * <p><b>TEACHING NOTES (Clean Architecture & Spring Best Practices):</b>
 * <ol>
 *   <li><b>Constructor Injection Only (semua field {@code final}):</b>
 *       Hindari {@code @Autowired} pada field! Constructor injection menjamin dependency tidak pernah null,
 *       object immutable setelah konstruksi, dan kita bisa membuat {@code new AttendanceService(...)}
 *       langsung di unit test dalam <b>&lt; 5 milidetik</b> tanpa perlu menyalakan Spring Context!</li>
 *   <li><b>Thin Service, Rich Domain:</b>
 *       Service ini hanya mengoordinasikan alur (fetch -> validate policies -> domain transition -> persist).
 *       Aturan validasi hidup di {@link AttendanceValidationPolicy}, perhitungan telat hidup di
 *       {@link PunctualityEvaluator}, dan invariant transisi hidup di {@link AttendanceRecord}.</li>
 *   <li><b>Transaction Boundary ({@code @Transactional}):</b>
 *       Jaga transaksi DB sesingkat mungkin! Di Hari 3 & 4 kita akan melihat kenapa memanggil HTTP/Redis/Kafka
 *       di dalam {@code @Transactional} yang lama dapat menghabiskan HikariCP connection pool saat spike.</li>
 * </ol>
 */
@Service
public class AttendanceService {

    private static final Logger log = LoggerFactory.getLogger(AttendanceService.class);

    private final EmployeeRepository employeeRepository;
    private final AttendanceRepository attendanceRepository;
    private final List<AttendanceValidationPolicy> validationPolicies;
    private final PunctualityEvaluator punctualityEvaluator;
    private final Clock clock;

    public AttendanceService(EmployeeRepository employeeRepository,
                             AttendanceRepository attendanceRepository,
                             List<AttendanceValidationPolicy> validationPolicies,
                             PunctualityEvaluator punctualityEvaluator,
                             Clock clock) {
        this.employeeRepository = employeeRepository;
        this.attendanceRepository = attendanceRepository;
        this.validationPolicies = List.copyOf(validationPolicies);
        this.punctualityEvaluator = punctualityEvaluator;
        this.clock = clock;
    }

    /**
     * Memproses absensi masuk (Clock-In) karyawan.
     *
     * <p><b>TEACHING NOTE (Idempotency Mindset):</b>
     * Di jaringan seluler yang tidak stabil saat jam masuk (08:00 pagi), mobile app karyawan sering
     * melakukan auto-retry ketika response timeout padahal server sudah sempat menyimpan data.
     * Jika client mengirimkan header {@code Idempotency-Key}, kita mengembalikan hasil yang sudah ada
     * tanpa membuat duplikat atau melempar error palsu!
     * (Di Hari 3 kita akan memindahkan cek idempotency ini ke Redis agar tidak memukul PostgreSQL).
     *
     * @param request        payload koordinat & employeeId
     * @param idempotencyKey opsional — kunci unik per percobaan aksi dari client
     * @return data absensi yang tersimpan
     */
    @Transactional
    public AttendanceResponse clockIn(ClockInRequest request, String idempotencyKey) {
        // 1. Idempotency replay check (jika client retry request yang sama)
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<AttendanceRecord> existingByKey = attendanceRepository.findByIdempotencyKey(idempotencyKey);
            if (existingByKey.isPresent()) {
                log.info("Idempotent replay hit for key={} employeeId={}", idempotencyKey, request.employeeId());
                return AttendanceResponse.from(existingByKey.get());
            }
        }

        // 2. Load Employee + Shift dalam 1 query (JOIN FETCH)
        Employee employee = employeeRepository.findByIdWithShift(request.employeeId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.EMPLOYEE_NOT_FOUND,
                        "Employee not found with id: " + request.employeeId()
                ));

        // 3. Tentukan waktu saat ini dari injected Clock (100% deterministic untuk testing!)
        Instant now = Instant.now(clock);
        LocalDate workDate = LocalDate.ofInstant(now, employee.getShift().getZoneId());

        // 4. Jalankan seluruh Strategy validation policies secara berurutan (@Order)
        ClockInContext context = new ClockInContext(
                employee,
                workDate,
                now,
                request.latitude(),
                request.longitude()
        );
        for (AttendanceValidationPolicy policy : validationPolicies) {
            policy.validate(context);
        }

        // 5. Cek duplikasi absen hari ini
        //    CATATAN CONCURRENCY (Hari 2): Pengecekan check-then-act ini masih punya race window!
        //    Di Hari 2 kita akan menyimulasikan 2 thread masuk bersamaan dan melihat bagaimana
        //    DB Unique Constraint + Locking menyelamatkan konsistensi data.
        if (attendanceRepository.existsByEmployeeIdAndWorkDate(employee.getId(), workDate)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.ALREADY_CLOCKED_IN,
                    "Employee " + employee.getEmployeeCode() + " has already clocked in on " + workDate
            );
        }

        // 6. Evaluasi ketepatan waktu (ON_TIME vs LATE)
        PunctualityResult punctuality = punctualityEvaluator.evaluate(employee.getShift(), workDate, now);

        // 7. Buat aggregate via static factory & simpan
        AttendanceRecord record = AttendanceRecord.clockIn(
                employee.getId(),
                workDate,
                now,
                request.latitude(),
                request.longitude(),
                punctuality.status(),
                punctuality.lateMinutes(),
                normalizeBlank(idempotencyKey)
        );

        AttendanceRecord saved = attendanceRepository.save(record);
        log.info("Clock-in recorded: employeeId={} workDate={} status={} lateMinutes={}",
                employee.getId(), workDate, saved.getStatus(), saved.getLateMinutes());
        return AttendanceResponse.from(saved);
    }

    /**
     * Memproses absensi pulang (Clock-Out) karyawan untuk hari kerja saat ini.
     *
     * <p><b>TEACHING NOTE (JPA Dirty Checking):</b>
     * Karena method ini berada di dalam {@code @Transactional}, perubahan yang dilakukan oleh
     * {@code record.clockOut(...)} pada managed entity akan otomatis dideteksi Hibernate saat flush/commit
     * (beserta pengecekan {@code @Version} untuk Optimistic Locking). Kita tetap memanggil {@code save()}
     * agar intent-nya eksplisit dan konsisten saat diuji dengan Mockito.
     */
    @Transactional
    public AttendanceResponse clockOut(ClockOutRequest request) {
        Employee employee = employeeRepository.findByIdWithShift(request.employeeId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.EMPLOYEE_NOT_FOUND,
                        "Employee not found with id: " + request.employeeId()
                ));

        Instant now = Instant.now(clock);
        LocalDate workDate = LocalDate.ofInstant(now, employee.getShift().getZoneId());

        // Pessimistic Write Lock (SELECT ... FOR UPDATE):
        // Jika 2 request clock-out masuk di milidetik yang sama, transaksi kedua menunggu
        // sampai transaksi pertama commit, lalu melihat clockOutAt != null -> tolak bersih!
        AttendanceRecord record = attendanceRepository.findByEmployeeIdAndWorkDateForUpdate(employee.getId(), workDate)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.ATTENDANCE_NOT_FOUND,
                        "No clock-in record found for employee " + employee.getEmployeeCode() + " on " + workDate
                ));

        // Seluruh invariant (tidak double clock-out, waktu valid, hitung durasi) ditegakkan oleh entity!
        record.clockOut(now, request.latitude(), request.longitude());

        AttendanceRecord saved = attendanceRepository.save(record);
        log.info("Clock-out recorded: employeeId={} workDate={} workDurationMinutes={}",
                employee.getId(), workDate, saved.getWorkDurationMinutes());
        return AttendanceResponse.from(saved);
    }

    /**
     * Mengambil riwayat absensi karyawan pada rentang tanggal tertentu.
     *
     * <p><b>TEACHING NOTE ({@code @Transactional(readOnly = true)}):</b>
     * Menandai transaksi read-only memberikan 2 optimasi nyata di production:
     * <ol>
     *   <li>Hibernate <b>mematikan dirty checking</b> (tidak menyimpan snapshot copy entity di memory,
     *       menghemat RAM & CPU saat membaca ribuan baris!).</li>
     *   <li>PostgreSQL / JDBC driver dapat mengarahkan query ini ke <b>Read Replica</b> di arsitektur
     *       primary-replica.</li>
     * </ol>
     */
    @Transactional(readOnly = true)
    public List<AttendanceResponse> getHistory(Long employeeId, LocalDate startDate, LocalDate endDate) {
        return attendanceRepository
                .findAllByEmployeeIdAndWorkDateBetweenOrderByWorkDateAsc(employeeId, startDate, endDate)
                .stream()
                .map(AttendanceResponse::from)
                .toList();
    }

    private String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
