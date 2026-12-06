package com.pulsehr.employee.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Entity Karyawan (Employee).
 *
 * <p><b>TEACHING NOTES (3 Jebakan Klasik JPA/Hibernate yang Sering Ditanyakan di Interview):</b>
 * <ol>
 *   <li><b>Selalu gunakan {@code FetchType.LAZY} pada {@code @ManyToOne}!</b>
 *       Default JPA untuk {@code @ManyToOne} adalah {@code EAGER}. Jika dibiarkan EAGER,
 *       setiap query Employee akan otomatis menarik Shift (memicu N+1 query saat list 1000 karyawan).
 *       Dengan LAZY, kita memegang kendali penuh kapan harus melakukan {@code JOIN FETCH}.</li>
 *   <li><b>Selalu gunakan {@code EnumType.STRING}, JANGAN {@code EnumType.ORDINAL}!</b>
 *       Jika pakai ORDINAL (angka 0,1,2), menyisipkan enum baru di tengah akan merusak seluruh data
 *       di database production!</li>
 *   <li><b>Selalu gunakan {@link BigDecimal} untuk uang ({@code baseMonthlySalary}), JANGAN {@code double}/{@code float}!</b>
 *       Floating-point biner (IEEE 754) menyebabkan rounding error pada perhitungan gaji & pajak
 *       (contoh klasik: {@code 0.1 + 0.2 == 0.30000000000000004}).</li>
 * </ol>
 */
@Entity
@Table(
        name = "employees",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_employees_tenant_code", columnNames = {"tenant_id", "employee_code"}),
                @UniqueConstraint(name = "uq_employees_tenant_email", columnNames = {"tenant_id", "email"})
        }
)
public class Employee extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "employee_seq_gen")
    @SequenceGenerator(name = "employee_seq_gen", sequenceName = "employee_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "employee_code", nullable = false, length = 32)
    private String employeeCode;

    @Column(name = "full_name", nullable = false, length = 150)
    private String fullName;

    @Column(name = "email", nullable = false, length = 150)
    private String email;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private EmployeeStatus status;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "shift_id", nullable = false)
    private Shift shift;

    @Column(name = "base_monthly_salary", nullable = false, precision = 15, scale = 2)
    private BigDecimal baseMonthlySalary;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "custom_attributes", nullable = false)
    private String customAttributesJson = "{}";

    @Column(name = "idp_subject", length = 128)
    private String idpSubject;

    @Column(name = "wfh_eligible", nullable = false)
    private boolean wfhEligible;

    protected Employee() {
    }

    public Employee(Long id,
                    String employeeCode,
                    String fullName,
                    String email,
                    EmployeeStatus status,
                    Shift shift,
                    BigDecimal baseMonthlySalary) {
        this(id, TenantContext.currentTenantId(), employeeCode, fullName, email, status, shift, baseMonthlySalary, "{}", null, false);
    }

    public Employee(Long id,
                    Long tenantId,
                    String employeeCode,
                    String fullName,
                    String email,
                    EmployeeStatus status,
                    Shift shift,
                    BigDecimal baseMonthlySalary,
                    String customAttributesJson) {
        this(id, tenantId, employeeCode, fullName, email, status, shift, baseMonthlySalary, customAttributesJson, null, false);
    }

    public Employee(Long id,
                    Long tenantId,
                    String employeeCode,
                    String fullName,
                    String email,
                    EmployeeStatus status,
                    Shift shift,
                    BigDecimal baseMonthlySalary,
                    String customAttributesJson,
                    String idpSubject,
                    boolean wfhEligible) {
        this.id = id;
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        this.employeeCode = Objects.requireNonNull(employeeCode, "employeeCode must not be null");
        this.fullName = Objects.requireNonNull(fullName, "fullName must not be null");
        this.email = Objects.requireNonNull(email, "email must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.shift = Objects.requireNonNull(shift, "shift must not be null");
        this.baseMonthlySalary = Objects.requireNonNull(baseMonthlySalary, "baseMonthlySalary must not be null");
        this.customAttributesJson = (customAttributesJson == null || customAttributesJson.isBlank()) ? "{}" : customAttributesJson;
        this.idpSubject = normalizeNullable(idpSubject);
        this.wfhEligible = wfhEligible;
    }

    /**
     * Domain predicate yang ekspresif: daripada menyebar {@code employee.getStatus() == EmployeeStatus.ACTIVE}
     * di mana-mana, kita enkapsulasi di dalam entity.
     */
    public boolean isEligibleForAttendance() {
        return this.status == EmployeeStatus.ACTIVE;
    }

    /**
     * Server-side WFH authorization check: controlled exclusively by HR via {@code wfhEligible}
     * or HR-managed {@code remoteEligible} custom attribute — never by client request payload.
     */
    public boolean isWfhAuthorized() {
        if (this.wfhEligible) {
            return true;
        }
        return this.customAttributesJson != null
                && this.customAttributesJson.replace(" ", "").contains("\"remoteEligible\":true");
    }

    public void updateProfile(String fullName,
                              String email,
                              Shift shift,
                              BigDecimal baseMonthlySalary,
                              String customAttributesJson) {
        updateProfile(fullName, email, shift, baseMonthlySalary, customAttributesJson, this.idpSubject, this.wfhEligible);
    }

    public void updateProfile(String fullName,
                              String email,
                              Shift shift,
                              BigDecimal baseMonthlySalary,
                              String customAttributesJson,
                              String idpSubject,
                               boolean wfhEligible) {
        this.fullName = Objects.requireNonNull(fullName, "fullName must not be null");
        this.email = Objects.requireNonNull(email, "email must not be null");
        this.shift = Objects.requireNonNull(shift, "shift must not be null");
        this.baseMonthlySalary = Objects.requireNonNull(baseMonthlySalary, "baseMonthlySalary must not be null");
        updateCustomAttributesJson(customAttributesJson);
        this.idpSubject = normalizeNullable(idpSubject);
        this.wfhEligible = wfhEligible;
    }

    public void deactivate() {
        this.status = EmployeeStatus.TERMINATED;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public String getEmployeeCode() {
        return employeeCode;
    }

    public String getFullName() {
        return fullName;
    }

    public String getEmail() {
        return email;
    }

    public EmployeeStatus getStatus() {
        return status;
    }

    public Shift getShift() {
        return shift;
    }

    public BigDecimal getBaseMonthlySalary() {
        return baseMonthlySalary;
    }

    public String getCustomAttributesJson() {
        return customAttributesJson;
    }

    public String getIdpSubject() {
        return idpSubject;
    }

    public boolean isWfhEligible() {
        return wfhEligible;
    }

    public void updateCustomAttributesJson(String customAttributesJson) {
        this.customAttributesJson = (customAttributesJson == null || customAttributesJson.isBlank()) ? "{}" : customAttributesJson;
    }

    private static String normalizeNullable(String raw) {
        return (raw == null || raw.isBlank()) ? null : raw.trim();
    }
}
