package com.pulsehr.payroll.repository;

import com.pulsehr.payroll.domain.PayrollItem;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface PayrollItemRepository extends JpaRepository<PayrollItem, Long> {

    List<PayrollItem> findAllByPayrollRunIdOrderByEmployeeIdAsc(Long payrollRunId);

    List<PayrollItem> findAllByTenantIdAndPayrollRunIdOrderByEmployeeIdAsc(Long tenantId, Long payrollRunId);

    List<PayrollItem> findByTenantIdAndPayrollRunIdOrderByEmployeeIdAsc(
            Long tenantId,
            Long payrollRunId,
            Pageable pageable
    );
}
