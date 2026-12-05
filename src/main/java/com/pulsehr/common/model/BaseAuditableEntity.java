package com.pulsehr.common.model;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Version;

import java.time.Instant;

/**
 * Base class untuk semua JPA Entity agar memiliki audit timestamp dan Optimistic Locking.
 *
 * <p><b>TEACHING NOTE (Concurrency Preparation — {@code @Version}):</b>
 * Kolom {@code version} dengan anotasi {@link Version} adalah fondasi <b>Optimistic Locking</b> di JPA/Hibernate.
 *
 * <p><b>Cara kerjanya di balik layar:</b>
 * Saat Hibernate menjalankan {@code UPDATE}, query SQL yang dihasilkan menjadi:
 * <pre>{@code
 * UPDATE attendance_records
 * SET clock_out_at = ?, version = version + 1
 * WHERE id = ? AND version = 0;
 * }</pre>
 * Jika dua thread membaca row yang sama (version=0) dan keduanya mencoba meng-update secara bersamaan:
 * <ul>
 *   <li>Thread A sukses (rows affected = 1, version menjadi 1).</li>
 *   <li>Thread B gagal (rows affected = 0) dan Hibernate melempar {@code OptimisticLockException},
 *       mencegah <b>Lost Update Problem</b>!</li>
 * </ul>
 * Kita akan menyimulasikan race condition ini secara langsung di Hari 2.
 */
@MappedSuperclass
public abstract class BaseAuditableEntity {

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * JPA lifecycle callback sebelum INSERT pertama kali.
     * Menjamin kolom audit tidak pernah null bahkan jika entity dibuat lewat constructor.
     */
    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        this.updatedAt = now;
    }

    /**
     * JPA lifecycle callback sebelum UPDATE.
     */
    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }

    public Long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
