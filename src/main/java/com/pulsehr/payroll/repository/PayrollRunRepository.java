package com.pulsehr.payroll.repository;

import com.pulsehr.payroll.domain.PayrollRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PayrollRunRepository extends JpaRepository<PayrollRun, Long> {

    boolean existsByTenantIdAndPeriodYearAndPeriodMonth(Long tenantId, int periodYear, int periodMonth);

    Optional<PayrollRun> findByTenantIdAndPeriodYearAndPeriodMonth(Long tenantId, int periodYear, int periodMonth);

    Optional<PayrollRun> findByTenantIdAndId(Long tenantId, Long id);

    boolean existsByTenantIdAndId(Long tenantId, Long id);

    boolean existsByPeriodYearAndPeriodMonth(int periodYear, int periodMonth);

    Optional<PayrollRun> findByPeriodYearAndPeriodMonth(int periodYear, int periodMonth);
}
