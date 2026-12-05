package com.pulsehr.payroll.repository;

import com.pulsehr.payroll.domain.PayrollRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PayrollRunRepository extends JpaRepository<PayrollRun, Long> {

    boolean existsByPeriodYearAndPeriodMonth(int periodYear, int periodMonth);

    Optional<PayrollRun> findByPeriodYearAndPeriodMonth(int periodYear, int periodMonth);
}
