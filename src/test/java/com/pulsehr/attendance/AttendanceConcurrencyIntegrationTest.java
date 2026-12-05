package com.pulsehr.attendance;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.employee.repository.ShiftRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * =============================================================================
 * DAY 2 LAB: JPA/Hibernate Performance (N+1 Query) &amp; Real Database Concurrency!
 * =============================================================================
 *
 * <p><b>TEACHING NOTE:</b>
 * Class test ini menjalankan SQL &amp; transaksi nyata (via H2 mode PostgreSQL) untuk membuktikan
 * secara empiris 4 topik paling sering ditanyakan di interview Senior SE:
 * <ol>
 *   <li><b>N+1 Query Problem vs {@code JOIN FETCH}</b> — diukur langsung dari {@link Statistics#getPrepareStatementCount()}.</li>
 *   <li><b>Simulasi Race Condition Nyata</b> — 10 thread menembak clock-in bersamaan memakai {@link CountDownLatch}.</li>
 *   <li><b>Optimistic Locking ({@code @Version})</b> — membuktikan {@link ObjectOptimisticLockingFailureException}
 *       mencegah <i>Lost Update</i>.</li>
 *   <li><b>Pessimistic Locking ({@code SELECT ... FOR UPDATE})</b> — menyerialkan 2 clock-out konkuren.</li>
 * </ol>
 *
 * <p>Perhatikan {@code @Transactional(propagation = Propagation.NOT_SUPPORTED)}:
 * Kita mematikan auto-rollback transaction milik {@code @DataJpaTest} agar setiap thread di
 * {@link ExecutorService} bisa membuka dan meng-commit transaksinya masing-masing secara nyata!
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("Day 2: JPA N+1 Performance & Real Multithreaded DB Concurrency")
class AttendanceConcurrencyIntegrationTest {

    @Autowired
    private ShiftRepository shiftRepository;

    @Autowired
    private EmployeeRepository employeeRepository;

    @Autowired
    private AttendanceRepository attendanceRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private Shift regularShift;
    private Employee employee1;

    @BeforeEach
    void setUp() {
        transactionTemplate.executeWithoutResult(status -> {
            attendanceRepository.deleteAll();
            employeeRepository.deleteAll();
            shiftRepository.deleteAll();
        });

        regularShift = shiftRepository.save(new Shift(
                null, "REG_WIB", "Regular Shift",
                LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta"
        ));

        employee1 = employeeRepository.save(new Employee(
                null, "EMP-100", "Budi Santoso", "budi100@pulsehr.local",
                EmployeeStatus.ACTIVE, regularShift, new BigDecimal("15000000.00")
        ));
    }

    @Test
    @DisplayName("N+1 Proof: naive findByStatus triggers 1+N queries, while JOIN FETCH triggers EXACTLY 1 query")
    void shouldProveNPlusOneVsJoinFetchUsingHibernateStatistics() {
        // Arrange: buat 4 shift & 4 karyawan tambahan agar N+1 terlihat jelas di angka statistik SQL!
        for (int i = 1; i <= 4; i++) {
            Shift shift = shiftRepository.save(new Shift(
                    null, "SHIFT_" + i, "Shift " + i,
                    LocalTime.of(8, 0), LocalTime.of(17, 0), 10, "Asia/Jakarta"
            ));
            employeeRepository.save(new Employee(
                    null, "EMP-20" + i, "Karyawan " + i, "emp20" + i + "@pulsehr.local",
                    EmployeeStatus.ACTIVE, shift, new BigDecimal("12000000.00")
            ));
        }

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();

        // Act 1 (NAIVE): 1 query load employees + 5 lazy queries load shifts = 6 SQL queries!
        stats.clear();
        transactionTemplate.executeWithoutResult(status -> {
            List<Employee> employees = employeeRepository.findByStatus(EmployeeStatus.ACTIVE);
            employees.forEach(e -> assertThat(e.getShift().getCode()).isNotBlank());
        });
        long naiveSqlCount = stats.getPrepareStatementCount();

        // Act 2 (PRODUCTION-GRADE JOIN FETCH): HANYA 1 SQL query!
        stats.clear();
        transactionTemplate.executeWithoutResult(status -> {
            List<Employee> employees = employeeRepository.findAllByStatusWithShift(EmployeeStatus.ACTIVE);
            employees.forEach(e -> assertThat(e.getShift().getCode()).isNotBlank());
        });
        long optimizedSqlCount = stats.getPrepareStatementCount();

        // Assert
        assertThat(naiveSqlCount).isGreaterThan(1L);       // Terbukti N+1! (6 queries untuk 5 karyawan)
        assertThat(optimizedSqlCount).isEqualTo(1L);       // Terbukti 1 single SQL query!
    }

    @Test
    @DisplayName("Race Condition Proof: 10 concurrent threads clock-in -> EXACTLY 1 succeeds, 9 hit DB constraint")
    void shouldAllowOnlyOneClockInUnder10ConcurrentThreads() throws Exception {
        // Arrange
        int threadCount = 10;
        LocalDate workDate = LocalDate.of(2026, 12, 3);
        Instant clockInAt = Instant.parse("2026-12-03T02:00:00Z");

        // CountDownLatch sebagai "pistol start" agar 10 thread benar-benar menyerbu di milidetik yang sama!
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startGun = new CountDownLatch(1);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger conflictCount = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threadCount; i++) {
                final String uniqueIdemKey = "race-key-" + i;
                futures.add(pool.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startGun.await();
                        transactionTemplate.executeWithoutResult(status -> {
                            AttendanceRecord record = AttendanceRecord.clockIn(
                                    employee1.getId(), workDate, clockInAt,
                                    -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, uniqueIdemKey
                            );
                            attendanceRepository.saveAndFlush(record);
                        });
                        successCount.incrementAndGet();
                    } catch (DataIntegrityViolationException expectedRaceConflict) {
                        conflictCount.incrementAndGet();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }

            readyLatch.await(); // Tunggu semua 10 thread siap di garis start
            startGun.countDown(); // DOR! Lepaskan 10 thread bersamaan!

            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdown();
        }

        // Assert: Meski tidak ada lock di aplikasi, unique constraint (employee_id, work_date) menjamin tepat 1!
        // Catatan: H2 JPA create-drop tidak punya constraint unik jika tidak dideklarasikan di @Table;
        // Mari kita verifikasi di bawah bahwa kita menambahkan @UniqueConstraint pada AttendanceRecord!
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(conflictCount.get()).isEqualTo(threadCount - 1);
    }

    @Test
    @DisplayName("Optimistic Locking (@Version) Proof: stale concurrent update throws ObjectOptimisticLockingFailureException")
    void shouldPreventLostUpdateWithOptimisticLocking() {
        // Arrange: simpan record awal (version = 0)
        LocalDate workDate = LocalDate.of(2026, 12, 4);
        Instant clockInAt = Instant.parse("2026-12-04T02:00:00Z");
        AttendanceRecord initial = attendanceRepository.save(AttendanceRecord.clockIn(
                employee1.getId(), workDate, clockInAt, -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, "opt-key"
        ));

        // Dua caller membaca snapshot record yang SAMA (keduanya melihat version = 0)
        AttendanceRecord callerAView = attendanceRepository.findById(initial.getId()).orElseThrow();
        AttendanceRecord callerBView = attendanceRepository.findById(initial.getId()).orElseThrow();

        // Caller A update lebih dulu -> SUKSES (version naik menjadi 1 di DB)
        callerAView.clockOut(clockInAt.plusSeconds(28800), -6.2, 106.8166);
        attendanceRepository.saveAndFlush(callerAView);

        // Caller B mencoba update memakai snapshot lama (version = 0) -> HARUS GAGAL!
        callerBView.clockOut(clockInAt.plusSeconds(32400), -6.2, 106.8166);
        assertThatThrownBy(() -> attendanceRepository.saveAndFlush(callerBView))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
    }

    @Test
    @DisplayName("Pessimistic Locking (SELECT FOR UPDATE) Proof: serializes two concurrent clock-out attempts cleanly")
    void shouldSerializeConcurrentClockOutWithPessimisticWriteLock() throws Exception {
        // Arrange
        LocalDate workDate = LocalDate.of(2026, 12, 5);
        Instant clockInAt = Instant.parse("2026-12-05T02:00:00Z");
        attendanceRepository.save(AttendanceRecord.clockIn(
                employee1.getId(), workDate, clockInAt, -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, "pess-key"
        ));

        CountDownLatch startGun = new CountDownLatch(1);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger alreadyClockedOutCount = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Runnable clockOutTask = () -> {
                try {
                    startGun.await();
                    transactionTemplate.executeWithoutResult(status -> {
                        AttendanceRecord locked = attendanceRepository
                                .findByEmployeeIdAndWorkDateForUpdate(employee1.getId(), workDate)
                                .orElseThrow();
                        locked.clockOut(clockInAt.plusSeconds(28800), -6.2, 106.8166);
                        attendanceRepository.saveAndFlush(locked);
                    });
                    successCount.incrementAndGet();
                } catch (BusinessRuleViolationException ex) {
                    if (ex.getErrorCode() == ErrorCode.ALREADY_CLOCKED_OUT) {
                        alreadyClockedOutCount.incrementAndGet();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            };

            Future<?> f1 = pool.submit(clockOutTask);
            Future<?> f2 = pool.submit(clockOutTask);
            startGun.countDown();
            f1.get();
            f2.get();
        } finally {
            pool.shutdown();
        }

        // Assert: 1 sukses clock-out, 1 menunggu lock lalu melihat sudah clock-out & ditolak bersih!
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(alreadyClockedOutCount.get()).isEqualTo(1);
    }
}
