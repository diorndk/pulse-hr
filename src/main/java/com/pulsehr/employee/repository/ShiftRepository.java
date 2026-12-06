package com.pulsehr.employee.repository;

import com.pulsehr.employee.domain.Shift;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ShiftRepository extends JpaRepository<Shift, Long> {

    Optional<Shift> findByCode(String code);

    Optional<Shift> findByTenantIdAndId(Long tenantId, Long id);
}
