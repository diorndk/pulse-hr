package com.pulsehr.employee.repository;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * Repository untuk akses data {@link Employee}.
 *
 * <p><b>TEACHING NOTE (N+1 Query Problem vs JOIN FETCH):</b>
 * Bandingkan dua method di bawah ini:
 * <ul>
 *   <li>{@link #findByStatus(EmployeeStatus)} -> Jika kamu iterasi 100 karyawan lalu memanggil
 *       {@code e.getShift().getStartTime()}, Hibernate akan menembak <b>1 + 100 = 101 SQL queries</b>!</li>
 *   <li>{@link #findAllByStatusWithShift(EmployeeStatus)} -> Menggunakan {@code JOIN FETCH},
 *       Hibernate hanya menembak <b>1 single SQL query</b>!</li>
 * </ul>
 * Kita buktikan perbedaan ini dengan angka SQL asli menggunakan Hibernate Statistics di
 * {@code AttendanceConcurrencyIntegrationTest}!
 */
public interface EmployeeRepository extends JpaRepository<Employee, Long> {

    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.id = :id")
    Optional<Employee> findByIdWithShift(@Param("id") Long id);

    /**
     * Method naive (tanpa JOIN FETCH) — sengaja disediakan agar di test Hari 2 kamu bisa
     * melihat sendiri terjadinya N+1 query di log SQL & Hibernate Statistics!
     */
    List<Employee> findByStatus(EmployeeStatus status);

    /**
     * Method production-grade untuk Payroll Batch Engine:
     * Mengambil semua karyawan ACTIVE beserta Shift mereka dalam 1 single query!
     */
    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.status = :status ORDER BY e.id ASC")
    List<Employee> findAllByStatusWithShift(@Param("status") EmployeeStatus status);
}
