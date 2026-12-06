package com.pulsehr.employee.repository;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface EmployeeRepository extends JpaRepository<Employee, Long> {

    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.id = :id")
    Optional<Employee> findByIdWithShift(@Param("id") Long id);

    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.tenantId = :tenantId AND e.id = :id")
    Optional<Employee> findByTenantIdAndIdWithShift(@Param("tenantId") Long tenantId, @Param("id") Long id);

    @Query("SELECT e.id FROM Employee e WHERE e.tenantId = :tenantId AND e.idpSubject = :idpSubject")
    Optional<Long> findIdByTenantIdAndIdpSubject(@Param("tenantId") Long tenantId, @Param("idpSubject") String idpSubject);

    @Query("SELECT e.id FROM Employee e WHERE e.tenantId = :tenantId AND LOWER(e.email) = LOWER(:email)")
    Optional<Long> findIdByTenantIdAndEmailIgnoreCase(@Param("tenantId") Long tenantId, @Param("email") String email);

    List<Employee> findByStatus(EmployeeStatus status);

    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.status = :status ORDER BY e.id ASC")
    List<Employee> findAllByStatusWithShift(@Param("status") EmployeeStatus status);

    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.tenantId = :tenantId AND e.status = :status ORDER BY e.id ASC")
    List<Employee> findAllByTenantIdAndStatusWithShift(@Param("tenantId") Long tenantId, @Param("status") EmployeeStatus status);

    /**
     * Keyset pagination for bounded-memory payroll chunking (O(1) seek via idx_employees_tenant_status_id).
     */
    @Query("SELECT e FROM Employee e JOIN FETCH e.shift WHERE e.tenantId = :tenantId AND e.status = :status AND e.id > :lastId ORDER BY e.id ASC")
    List<Employee> findChunkByTenantIdAndStatusAfterId(
            @Param("tenantId") Long tenantId,
            @Param("status") EmployeeStatus status,
            @Param("lastId") Long lastId,
            Pageable pageable
    );

    long countByTenantIdAndStatus(Long tenantId, EmployeeStatus status);
}
