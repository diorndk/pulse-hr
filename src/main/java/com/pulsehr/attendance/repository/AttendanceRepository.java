package com.pulsehr.attendance.repository;

import com.pulsehr.attendance.domain.AttendanceRecord;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Repository untuk akses data {@link AttendanceRecord}.
 *
 * <p><b>TEACHING NOTE (Optimistic vs Pessimistic Locking — Hari 2):</b>
 * <ul>
 *   <li><b>Optimistic Lock ({@code @Version})</b>: Cocok ketika konflik jarang terjadi (read banyak,
 *       write jarang bentrok). Tidak menahan row lock di DB, tetapi melempar exception saat commit jika bentrok.</li>
 *   <li><b>Pessimistic Lock ({@code LockModeType.PESSIMISTIC_WRITE} -> {@code SELECT ... FOR UPDATE})</b>:
 *       Cocok ketika konflik sering terjadi atau operasi kritikal tidak boleh gagal di tengah jalan.
 *       PostgreSQL mengunci baris tersebut hingga transaksi selesai (commit/rollback), sehingga transaksi
 *       kedua otomatis menunggu secara serial!</li>
 * </ul>
 */
public interface AttendanceRepository extends JpaRepository<AttendanceRecord, Long> {

    Optional<AttendanceRecord> findByEmployeeIdAndWorkDate(Long employeeId, LocalDate workDate);

    /**
     * Mengambil record absensi dengan <b>Pessimistic Write Lock ({@code SELECT ... FOR UPDATE})</b>.
     * Menjamin jika 2 request clock-out masuk bersamaan di milidetik yang sama, thread kedua akan
     * menunggu thread pertama commit lalu membaca state terbaru ({@code clockOutAt != null}) dan
     * menolak secara bersih dengan {@code ALREADY_CLOCKED_OUT}!
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AttendanceRecord a WHERE a.employeeId = :employeeId AND a.workDate = :workDate")
    Optional<AttendanceRecord> findByEmployeeIdAndWorkDateForUpdate(
            @Param("employeeId") Long employeeId,
            @Param("workDate") LocalDate workDate
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AttendanceRecord a WHERE a.tenantId = :tenantId AND a.employeeId = :employeeId AND a.workDate = :workDate")
    Optional<AttendanceRecord> findByTenantIdAndEmployeeIdAndWorkDateForUpdate(
            @Param("tenantId") Long tenantId,
            @Param("employeeId") Long employeeId,
            @Param("workDate") LocalDate workDate
    );

    boolean existsByEmployeeIdAndWorkDate(Long employeeId, LocalDate workDate);

    boolean existsByTenantIdAndEmployeeIdAndWorkDate(Long tenantId, Long employeeId, LocalDate workDate);

    Optional<AttendanceRecord> findByIdempotencyKey(String idempotencyKey);

    Optional<AttendanceRecord> findByTenantIdAndIdempotencyKey(Long tenantId, String idempotencyKey);

    List<AttendanceRecord> findAllByEmployeeIdAndWorkDateBetweenOrderByWorkDateAsc(
            Long employeeId,
            LocalDate startDate,
            LocalDate endDate
    );

    List<AttendanceRecord> findAllByTenantIdAndEmployeeIdAndWorkDateBetweenOrderByWorkDateAsc(
            Long tenantId,
            Long employeeId,
            LocalDate startDate,
            LocalDate endDate
    );

    List<AttendanceRecord> findAllByWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
            LocalDate startDate,
            LocalDate endDate
    );

    List<AttendanceRecord> findAllByTenantIdAndEmployeeIdInAndWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
            Long tenantId,
            List<Long> employeeIds,
            LocalDate startDate,
            LocalDate endDate
    );
}
