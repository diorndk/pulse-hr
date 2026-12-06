# PulseHR — Panduan Belajar Mandiri 3 Minggu & Senior/Staff SE Playbook

Dokumen ini dirancang khusus untuk kamu (9 tahun pengalaman) agar menguasai **hands-on concurrency, multithreading, caching, messaging, JPA tuning, multi-tenant security, chaos engineering, dan SRE production readiness** langsung dengan membaca, membedah, menjalankan, dan memodifikasi kode di repository ini.

> **Cara Terbaik Memakai Project Ini:**
> Setiap hari fokus pada 1 modul (2–3 jam). Baca **Teaching Notes** di setiap class & method, jalankan test hari tersebut, coba sengaja "rusak" 1 baris kode (mis. hapus `JOIN FETCH` atau ganti `ReentrantLock`) untuk melihat test-nya gagal, lalu latih menjawab pertanyaan interview di akhir tiap hari dengan suara keras!

---

## HARI 1 — Clean Architecture, Design Patterns & Unit Testing Mastery

### File yang Wajib Dibaca (Berurutan)
1. `src/main/resources/application.yml` — OSIV (`open-in-view: false`), HikariCP sizing, graceful shutdown, `ddl-auto: validate`.
2. `src/main/resources/db/migration/V1__init_schema.sql` — `TIMESTAMPTZ`, `UNIQUE (employee_id, work_date)`, composite index, `@Version`.
3. `src/main/java/com/pulsehr/common/config/ClockConfig.java` — Kenapa `java.time.Clock` wajib di-inject.
4. `src/main/java/com/pulsehr/attendance/domain/AttendanceRecord.java` — Rich Aggregate Root, Static Factory Method, Zero public setters, Referensi antar-aggregate via ID (`employeeId`).
5. `src/main/java/com/pulsehr/attendance/domain/policy/*` — **Strategy Pattern** (`@Order` fail-fast) + pure math Haversine + boundary-safe `PunctualityEvaluator`.
6. `src/main/java/com/pulsehr/common/exception/GlobalExceptionHandler.java` — RFC 7807 `ProblemDetail`.
7. **Unit Tests:**
   - `src/test/java/com/pulsehr/attendance/domain/AttendanceRecordTest.java`
   - `src/test/java/com/pulsehr/attendance/domain/policy/PunctualityEvaluatorTest.java` (`@ParameterizedTest` boundary analysis)
   - `src/test/java/com/pulsehr/attendance/service/AttendanceServiceTest.java` (Mockito, `Clock.fixed`, `ArgumentCaptor`)
   - `src/test/java/com/pulsehr/attendance/api/AttendanceControllerTest.java` (`@WebMvcTest` slice test)

### Perintah Uji Hari 1
```bash
mvn test -Dtest=AttendanceRecordTest,PunctualityEvaluatorTest,GeofenceValidationPolicyTest,AttendanceServiceTest,AttendanceControllerTest
```

### Pertanyaan Interview Hari 1 & Poin Kunci Jawaban
- **Q: Apa yang kamu mock dan apa yang TIDAK kamu mock di unit test?**
  - *A:* Mock hanya I/O boundaries (Repository, Redis, Kafka, HTTP client). Jangan mock pure domain objects/policies (`PunctualityEvaluator`, `GeofenceValidationPolicy`) agar test tetap memverifikasi kolaborasi aturan bisnis dan tidak rapuh saat refactor internal.
- **Q: Kenapa `open-in-view: false` sangat penting saat traffic spike?**
  - *A:* Dengan OSIV `true`, Hibernate menahan koneksi DB dari HikariCP sampai seluruh JSON selesai di-serialize ke client. Saat spike, koneksi pool (mis. 10 koneksi) langsung habis menunggu I/O jaringan client dan aplikasi hang.

---

## HARI 2 — JPA/Hibernate Performance & Real Database Concurrency

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/common/model/BaseAuditableEntity.java` — Mekanisme `@Version` Optimistic Locking.
2. `src/main/java/com/pulsehr/employee/repository/EmployeeRepository.java` — Perbandingan `findByStatus` (N+1) vs `findAllByStatusWithShift` (`JOIN FETCH`).
3. `src/main/java/com/pulsehr/attendance/repository/AttendanceRepository.java` — `@Lock(LockModeType.PESSIMISTIC_WRITE)` (`SELECT ... FOR UPDATE`) & bulk monthly query.
4. `src/test/java/com/pulsehr/attendance/AttendanceConcurrencyIntegrationTest.java` — **4 Eksperimen Nyata:**
   - Bukti N+1 (6 SQL queries) vs `JOIN FETCH` (1 SQL query) via Hibernate `Statistics`.
   - 10 thread menyerbu clock-in bersamaan memakai `CountDownLatch` → tepat 1 menang, 9 ditolak DB unique constraint.
   - Simulasi Lost Update → ditahan oleh `@Version` (`ObjectOptimisticLockingFailureException`).
   - Simulasi 2 clock-out serentak → diserialkan bersih oleh `SELECT ... FOR UPDATE`.

### Perintah Uji Hari 2
```bash
mvn test -Dtest=AttendanceConcurrencyIntegrationTest
```

### Pertanyaan Interview Hari 2 & Poin Kunci Jawaban
- **Q: Kapan kamu memilih Optimistic Locking vs Pessimistic Locking?**
  - *A:* **Optimistic (`@Version`)** saat kontensi rendah (read dominan, konflik jarang): throughput tinggi karena tidak menahan row lock di DB, konflik ditangani lewat retry/409. **Pessimistic (`SELECT ... FOR UPDATE`)** saat kontensi tinggi atau operasi kritikal seperti saldo/clock-out serentak yang tidak boleh gagal setengah jalan, dengan catatan transaksi harus sangat singkat untuk menghindari deadlock/lock wait timeout.
- **Q: Kenapa aplikasi butuh DB `UNIQUE` constraint kalau kode Java sudah mengecek `if (existsBy...)`?**
  - *A:* Karena `existsBy` lalu `save` adalah pola *check-then-act* yang tidak atomik. Dua thread bisa sama-sama melihat `false` di milidetik yang sama. DB constraint adalah *last line of defense* yang atomik di level storage engine.

---

## HARI 3 — Redis: Cache-Aside, Stampede, Idempotency, Rate Limiting & Distributed Lock

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/employee/service/CachedEmployeeProfile.java` — Kenapa simpan flat JSON DTO, bukan JPA Entity proxy!
2. `src/main/java/com/pulsehr/employee/service/EmployeeCacheService.java` — Cache-Aside + **Single-Flight `ReentrantLock` per key** (anti Cache Stampede) + **TTL Jitter** (anti Cache Avalanche) + **Resilience4j `@CircuitBreaker`** fallback ke PostgreSQL.
3. `src/main/java/com/pulsehr/common/redis/RedisIdempotencyService.java` — Atomic `SET key val NX EX ttl` + fail-open degradation.
4. `src/main/java/com/pulsehr/common/redis/RedisRateLimiter.java` — Atomic **Lua Script** (`INCR` + `PEXPIRE` dalam 1 round-trip).
5. `src/main/java/com/pulsehr/common/redis/RedisDistributedLock.java` — `SET NX PX` + **Owner-Verified Lua Unlock** + `AutoCloseable` (`try-with-resources`).
6. `src/test/java/com/pulsehr/common/redis/RedisPrimitivesTest.java` — Termasuk tes 10 thread konkuren pada cache kosong yang membuktikan DB hanya dipanggil **1 kali**!

### Perintah Uji Hari 3
```bash
mvn test -Dtest=RedisPrimitivesTest
```

### Pertanyaan Interview Hari 3 & Poin Kunci Jawaban
- **Q: Apa bahayanya melakukan `redis.delete(lockKey)` biasa saat unlock Distributed Lock?**
  - *A:* Jika Pod A mengalami GC pause melebihi TTL lock, lock expired dan diambil Pod B. Saat Pod A bangun dan menjalankan `DEL`, Pod A tanpa sengaja menghapus lock milik Pod B (*lock theft*). Solusinya: simpan UUID `ownerToken` sebagai value dan gunakan Lua script atomik `if GET == token then DEL`.
- **Q: Apa bedanya Cache Stampede vs Cache Avalanche, dan bagaimana kamu mencegahnya?**
  - *A:* **Stampede (Dogpile):** 1 hot key expired lalu ribuan request menyerbu DB bersamaan → cegah dengan *Single-Flight / per-key mutex lock* (`ConcurrentHashMap<Long, ReentrantLock>` + double-checked locking). **Avalanche:** ribuan key expired di detik yang sama → cegah dengan *TTL jitter* (random offset) dan Circuit Breaker.

---

## HARI 4 — Apache Kafka: Event-Driven Attendance, Idempotent Consumer & Transactional Outbox

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/attendance/service/AsyncAttendanceService.java` — Jalur V2 `POST /api/v2/attendance/clock-in` (**ZERO PostgreSQL hit di hot path** → balas `202 Accepted` <15ms!).
2. `src/main/java/com/pulsehr/attendance/messaging/KafkaConfig.java` — 6 partisi + `DefaultErrorHandler` dengan **Exponential Backoff + Dead Letter Topic (DLT)** untuk mencegah Poison Pill memblokir partisi.
3. `src/main/java/com/pulsehr/attendance/messaging/AttendanceEventProducer.java` — **Partition Key = `employeeId`** menjamin urutan FIFO per karyawan.
4. `src/main/java/com/pulsehr/attendance/messaging/AttendanceEventConsumer.java` — **Idempotent Consumer** (`processed_events` table dalam transaksi DB yang sama → *Effectively-Once Processing*).
5. `src/main/java/com/pulsehr/common/outbox/OutboxEvent.java` & `OutboxRelayScheduler.java` — **Transactional Outbox Pattern** untuk mengatasi *Dual-Write Problem* antara PostgreSQL dan Kafka.
6. `src/test/java/com/pulsehr/attendance/messaging/AttendanceKafkaPipelineTest.java`

### Perintah Uji Hari 4
```bash
mvn test -Dtest=AttendanceKafkaPipelineTest
```

### Pertanyaan Interview Hari 4 & Poin Kunci Jawaban
- **Q: Bagaimana kamu menjamin urutan event di Kafka sekaligus tetap scalable?**
  - *A:* Kafka hanya menjamin urutan **di dalam satu partisi**. Jadi kita set `partitionKey = employeeId` sehingga semua event karyawan yang sama masuk partisi yang sama (FIFO terjaga), sementara karyawan berbeda tersebar ke 6 partisi dan diproses paralel oleh consumer group!
- **Q: Apa itu Dual-Write Problem dan bagaimana Transactional Outbox menyelesaikannya?**
  - *A:* Menulis ke PostgreSQL lalu langsung memanggil `kafkaTemplate.send()` tidak atomik (DB commit tapi Kafka gagal = hilang; Kafka sukses tapi DB rollback = phantom event). Outbox menyimpannya ke tabel `outbox_events` dalam transaksi DB yang sama (ACID), lalu relay/Debezium CDC mengirimnya ke Kafka (*at-least-once*) + Idempotent Consumer di sisi penerima (*effectively-once*).

---

## HARI 5 — Advanced Java 21 Multithreading & Concurrency (Payroll Engine)

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/common/concurrency/AsyncExecutorConfig.java` — Bounded `ThreadPoolExecutor` (`ArrayBlockingQueue` + `CallerRunsPolicy` + named threads) vs Java 21 **Virtual Threads** (`Thread.ofVirtual()`).
2. `src/main/java/com/pulsehr/payroll/domain/PayrollCalculator.java` — Stateless lock-free thread safety + `BigDecimal` + `RoundingMode.HALF_UP`.
3. `src/main/java/com/pulsehr/payroll/service/PayrollBatchEngine.java` — **Wajib baca baris demi baris!**
   - Kenapa Distributed Lock berada DI LUAR `TransactionTemplate` (mencegah lock lepas sebelum DB commit!).
   - Kenapa Hibernate `EntityManager` tidak pernah dibagi lintas thread `CompletableFuture`.
   - `Semaphore` backpressure untuk melindungi HikariCP dari ledakan Virtual Threads.
   - `AtomicInteger` & `ConcurrentHashMap` tanpa `synchronized`.
   - Partial Failure Isolation (1 karyawan gagal ≠ seluruh batch payroll gagal).
4. `src/test/java/com/pulsehr/payroll/domain/PayrollCalculatorTest.java` & `PayrollBatchEngineTest.java`.

### Perintah Uji Hari 5
```bash
mvn test -Dtest=PayrollCalculatorTest,PayrollBatchEngineTest
```

### Pertanyaan Interview Hari 5 & Poin Kunci Jawaban
- **Q: Kenapa `Executors.newFixedThreadPool()` berbahaya di production?**
  - *A:* Ia memakai `LinkedBlockingQueue` unbounded (`Integer.MAX_VALUE`). Saat downstream melambat, antrean menumpuk tanpa batas hingga JVM terkena `OutOfMemoryError`. Gunakan `ThreadPoolExecutor` eksplisit dengan bounded `ArrayBlockingQueue` dan `CallerRunsPolicy` untuk backpressure.
- **Q: Kapan Java 21 Virtual Threads TIDAK cocok, dan apa jebakan utamanya?**
  - *A:* Tidak cocok untuk beban **CPU-bound** murni (tidak menambah core CPU). Dua jebakan utamanya: (1) **Pinning** saat melakukan blocking I/O di dalam blok `synchronized` (solusi: pakai `ReentrantLock`), dan (2) **Downstream Exhaustion** — 10.000 virtual threads langsung menghajar DB connection pool 10 koneksi (solusi: batasi dengan `Semaphore`!).

---

## HARI 6 — K6 Load Testing (JavaScript) & Performance Tuning

### File yang Wajib Dibaca
1. `loadtest/lib/helpers.js` — Catatan perbandingan **JavaScript Event Loop (single-threaded non-blocking)** vs **K6 Goja VUs** vs **Java 21 Virtual Threads**.
2. `loadtest/attendance-spike-test.js` — Simulasi lonjakan 100 VU mendadak jam 08:00 pagi (membandingkan `MODE=v1` sync PostgreSQL vs `MODE=v2` Redis + Kafka `202 Accepted`).
3. `loadtest/payroll-concurrency-test.js` — Simulasi 10 HR admin menembak payroll bulan yang sama di detik yang sama + perbandingan `PLATFORM_THREADS` vs `VIRTUAL_THREADS`.

### Eksperimen Nyata yang Harus Kamu Lakukan di Hari 6
```bash
# 1. Nyalakan PostgreSQL, Redis, Kafka
docker compose up -d

# 2. Jalankan PulseHR
mvn spring-boot:run

# 3. Bandingkan p95/p99 latency V1 (Sync DB) vs V2 (Redis + Kafka)!
k6 run -e MODE=v1 loadtest/attendance-spike-test.js
k6 run -e MODE=v2 loadtest/attendance-spike-test.js

# 4. Uji Distributed Lock Payroll (10 VU serentak -> tepat 1 menang 201, 9 dapat 409!)
k6 run -e YEAR=2026 -e MONTH=11 -e EXECUTION_MODE=VIRTUAL_THREADS loadtest/payroll-concurrency-test.js
k6 run -e YEAR=2026 -e MONTH=10 -e EXECUTION_MODE=PLATFORM_THREADS loadtest/payroll-concurrency-test.js
```

---

## HARI 7 — Observability, Resilience & Final Mock Interview

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/common/observability/CorrelationIdFilter.java` — MDC tracing & bahaya **ThreadLocal memory leak** di Tomcat pool (wajib `MDC.remove()` di `finally`).
2. `src/main/resources/application.yml` — Konfigurasi Resilience4j Circuit Breaker & Prometheus metrics (`/actuator/prometheus`).
3. Uji endpoint observability saat aplikasi berjalan:
   - `curl http://localhost:8080/actuator/health`
   - `curl http://localhost:8080/actuator/prometheus | grep pulsehr`

### Latihan Cerita Arsitektur 3 Menit (Elevator Pitch di Interview Senior SE)
Latih dirimu menjelaskan sistem ini dalam 3 menit:
> *"Di PulseHR, kami memisahkan dua beban trafik ekstrem. Untuk lonjakan absensi jam 08:00 pagi (high-throughput write), hot path V2 menghindari PostgreSQL sepenuhnya: request melewati atomic Lua rate limiter di Redis, atomic `SET NX EX` idempotency guard, membaca profil shift dari Redis Cache-Aside dengan per-key single-flight lock + Circuit Breaker, lalu dipublikasikan ke Kafka dengan `employeeId` sebagai partition key agar urutannya terjaga dan API membalas `202 Accepted` di bawah 30ms. Consumer menulis ke PostgreSQL dengan tabel `processed_events` agar idempotent, dan poison pill diarahkan ke Dead Letter Topic. Untuk payroll akhir bulan (batch berat), eksekusi dilindungi Redis Distributed Lock ber-owner-token Lua di luar boundary transaksi, memuat data tanpa N+1 via `JOIN FETCH`, menghitung secara paralel dengan Java 21 Virtual Threads yang dibatasi `Semaphore` agar HikariCP tidak kolaps, mengisolasi kegagalan parsial per karyawan, dan mempublikasikan event selesai secara atomik lewat Transactional Outbox."*


---

# MINGGU 2 (HARI 8–14) — Production Hardening, Multi-Tenant SaaS & Zero-Breaking Custom Feature Engine

Minggu ke-2 mengubah PulseHR dari aplikasi single-tenant menjadi **Production-Grade Multi-Tenant HR SaaS Platform** yang bisa dipakai ribuan perusahaan dengan **custom feature per company tanpa memecah core system**.

Bagian ini juga berfungsi sebagai **Architecture Decision Record (ADR)** — referensi *kenapa pakai X instead of Y* setiap kali kamu membangun sistem dari scratch.

---

## HARI 8–9 — Production Hardening ("Silent Traps" di Production)

### File yang Wajib Dibaca
1. `pom.xml` — Konfigurasi `-javaagent:${net.bytebuddy:byte-buddy-agent:jar}` pada `maven-surefire-plugin` (bukan `-XX:+EnableDynamicAgentLoading` yang deprecated di JDK 21+).
2. `src/main/resources/db/migration/V3__multi_tenant_and_extensions.sql` — Migrasi `SEQUENCE` (`INCREMENT BY 50`), `tenant_id`, composite unique constraints, GIN index JSONB, dan PostgreSQL **Row-Level Security (RLS)**.
3. `src/main/java/com/pulsehr/employee/service/EmployeeCacheService.java` — **Striped Locks** (`ReentrantLock[1024]`) + **L1 `BoundedTtlCache`** + **L2 Redis**.
4. `src/main/java/com/pulsehr/common/outbox/OutboxRelayScheduler.java` — **3-Phase Non-Blocking Outbox** (`SKIP LOCKED` TX 1 -> Network I/O di luar TX -> Finalize TX 2).
5. `src/main/java/com/pulsehr/attendance/messaging/AttendanceEventConsumer.java` — Programmatic `TransactionTemplate` agar `DataIntegrityViolationException` tidak meracuni sesi PostgreSQL (`UnexpectedRollbackException`).
6. `src/main/java/com/pulsehr/common/exception/GlobalExceptionHandler.java` — Handler khusus `ObjectOptimisticLockingFailureException` (409 `CONCURRENT_MODIFICATION`) dan `DATA_CONFLICT`.

### Kenapa Pakai Ini Instead of Itu? (ADR)
| Keputusan | Pilihan Kita | Kenapa BUKAN Alternatif Lain? |
| :--- | :--- | :--- |
| **Primary Key Strategy** | `GenerationType.SEQUENCE` (`allocationSize = 50`) + `reWriteBatchedInserts=true` | `GenerationType.IDENTITY` diam-diam **mematikan Hibernate JDBC batching**! 1.000 `PayrollItem` jadi 1.000 round-trip SQL alih-alih 20 batch. |
| **Stampede Lock** | **Striped Locks** (`ReentrantLock[1024]`) | `ConcurrentHashMap<Long, ReentrantLock>` tumbuh tanpa batas (memory leak di SaaS jutaan user); `synchronized` menyebabkan **Virtual Thread Pinning** di Java 21. |
| **Multi-Pod Outbox** | `SELECT ... FOR UPDATE SKIP LOCKED` + Network I/O **di luar** `@Transactional` | Query biasa menyebabkan 3 pod Kubernetes kirim event ganda 3x; kirim Kafka di dalam `@Transactional` menahan koneksi HikariCP saat broker lambat. |

---

## HARI 10–11 — Multi-Tenant Isolation & L1/L2 Caching + Token Bucket Rate Limiter

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/tenant/context/TenantContext.java` — `AutoCloseable` `TenantScope` + `TenantContext.wrap(Runnable)` untuk propagasi eksplisit ke Virtual/Platform threads & SLF4J MDC.
2. `src/main/java/com/pulsehr/common/security/JwtTenantContextFilter.java` — Resolusi tenant **murni dari signed JWT** (`tenant_id`) + blokir aktif percobaan spoofing header `X-Tenant-Id` (`403 AUTH_TENANT_SPOOFING`).
3. `src/main/java/com/pulsehr/tenant/context/RlsTenantTransactionConfig.java` — Mengikat `set_config('app.current_tenant', ?, true)` dan role non-superuser `pulsehr_app` di awal setiap transaksi PostgreSQL.
4. `src/main/java/com/pulsehr/common/cache/BoundedTtlCache.java` — L1 in-memory cache lock-free dengan TTL & batas kapasitas.
5. `src/main/java/com/pulsehr/tenant/service/TenantConfigCacheService.java` & `RedisCacheInvalidationConfig.java` — 2-Level Cache (L1 + L2 Redis + subscriber Redis Pub/Sub lintas pod, zero DB hit di hot path!).
6. `src/main/java/com/pulsehr/common/redis/RedisRateLimiter.java` — **Single-RTT Dual Token Bucket Lua Script** (evaluasi kuota tenant + kuota karyawan sekaligus dalam 1 network hop, dilindungi Resilience4j Circuit Breaker).
7. `src/test/java/com/pulsehr/tenant/MultiTenantIsolationTest.java`, `src/test/java/com/pulsehr/tenant/PostgresRlsTestcontainersTest.java`, & `src/test/java/com/pulsehr/common/cache/BoundedTtlCacheTest.java`.

### Perintah Uji Hari 10–11
```bash
mvn test -Dtest=MultiTenantIsolationTest,PostgresRlsTestcontainersTest,BoundedTtlCacheTest,RedisPrimitivesTest
```

### Kenapa Pakai Ini Instead of Itu? (ADR)
| Keputusan | Pilihan Kita | Kenapa BUKAN Alternatif Lain? |
| :--- | :--- | :--- |
| **Multi-Tenancy DB** | Shared DB + `tenant_id` + **PostgreSQL RLS** | Database-per-tenant boros HikariCP pool & biaya infra untuk ribuan UMKM/company. Shared DB + RLS memberi efisiensi tinggi + proteksi 2 lapis (App + Storage Engine). |
| **Context Holder (Java 21)** | `ThreadLocal` + `AutoCloseable` + explicit `TenantContext.wrap()` | `ScopedValue` masih `--enable-preview` di Java 21 LTS (jangan pakai preview flag di production!). Pattern `TenantScope` + `wrap()` siap dimigrasi 1:1 saat JDK 25 LTS. |
| **Rate Limiter** | **Token Bucket Lua Script** (2-tier: per-tenant + per-employee) | Fixed Window rentan *2x boundary burst* (100 req di detik 59 + 100 req di detik 00). Token Bucket jauh lebih halus dan mencegah **Noisy Neighbor** antar perusahaan. |

---

## HARI 12–13 — Zero-Breaking Custom Feature Engine, Safe Formulas & Chunked Payroll

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/tenant/feature/FeatureKey.java` & `TenantFeatureContext.java` — Katalog fitur & snapshot konfigurasi per perusahaan.
2. `src/main/java/com/pulsehr/attendance/domain/policy/AttendancePolicyPipeline.java` — Dynamic Chain of Responsibility (hanya menjalankan plugin yang aktif untuk tenant tersebut!).
3. `src/main/java/com/pulsehr/attendance/domain/policy/IpWhitelistValidationPolicy.java` & `GeofenceValidationPolicy.java` — Contoh nyata Company A (Geofence 200m) vs Company B (Geofence OFF + IP Whitelist + WFH Exemption) berjalan di engine yang sama.
4. `src/main/java/com/pulsehr/payroll/domain/SafeFormulaEvaluator.java` — Sandboxed SpEL (`SimpleEvaluationContext.forReadOnlyDataBinding()`) agar tenant bisa menulis formula tunjangan sendiri (`workedDays * 50000`) dengan **ZERO risiko RCE**!
5. `src/main/java/com/pulsehr/tenant/feature/CustomAttributeValidator.java` — Validasi field custom (`JSONB`) per tenant tanpa perlu `ALTER TABLE`.
6. `src/main/java/com/pulsehr/payroll/service/PayrollBatchEngine.java` — **Keyset Pagination Chunking** (`O(chunkSize)` heap), **Per-Tenant Concurrency Bulkhead**, dan **Distributed Lock Lease Renewal (Watchdog)** antar chunk.
7. `src/test/java/com/pulsehr/tenant/CustomFeatureEngineTest.java` & `src/test/java/com/pulsehr/payroll/service/PayrollBatchEngineTest.java`.

### Perintah Uji Hari 12–13
```bash
mvn test -Dtest=CustomFeatureEngineTest,PayrollBatchEngineTest
```

### Kenapa Pakai Ini Instead of Itu? (ADR)
| Keputusan | Pilihan Kita | Kenapa BUKAN Alternatif Lain? |
| :--- | :--- | :--- |
| **Custom Feature per Company** | **3-Tier Extensibility:** (L1) Feature Flags + Config JSON, (L2) Plugin Pipeline + Sandboxed Formula, (L3) JSONB Custom Attributes + Outbound Webhooks | Menulis `if (tenantCode.equals("ACME"))` di core service membuat codebase rapuh, susah dites, dan setiap onboarding company baru butuh deploy ulang & berisiko merusak tenant lain. |
| **Payroll Scalability** | **Keyset Pagination (`WHERE id > :lastId`)** + Lock Watchdog | `findAll()` menyebabkan OOM saat tenant punya 50k+ karyawan; `OFFSET` pagination melambat drastis ($O(N)$ scan) di halaman besar, sedangkan Keyset selalu $O(1)$ lewat index. |

---

## HARI 14 — OAuth2/JWT Zero-Trust Security, 4-Punch Daily Spikes, Webhooks & Free-Tier Deployment

### A. Spring Security OAuth2 Resource Server + JWT Anti-Spoofing + Keycloak (Postman/Bruno)
1. `src/main/java/com/pulsehr/common/security/SecurityConfig.java` — Stateless OAuth2 Resource Server (RS256 via JWKS, zero DB hit per request) + RBAC (`EMPLOYEE`, `HR_ADMIN`, `TENANT_ADMIN`).
2. `src/main/java/com/pulsehr/common/security/JwtTenantContextFilter.java` — Mengambil `tenant_id` **eksklusif dari signed JWT claim** (mengalahkan header `X-Tenant-Id` yang dipalsukan client!).
3. `docker/keycloak/pulsehr-realm.json` & `docker-compose.yml` — Keycloak lokal (`localhost:8180`) dengan realm `pulsehr` & 3 akun demo (`budi`, `hr-pulse`, `admin-acme`, password: `password123`).

**Generate JWT Access Token di Postman / Bruno (setelah `docker compose up -d`):**
```bash
curl -X POST http://localhost:8180/realms/pulsehr/protocol/openid-connect/token \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "client_id=pulsehr-postman" \
  -d "grant_type=password" \
  -d "username=admin-acme" \
  -d "password=password123"
```
Pasang `access_token` di header `Authorization: Bearer <access_token>`.

### B. 4-Punch Daily Spike Flow (`CLOCK_IN`, `BREAK_OUT`, `BREAK_IN`, `CLOCK_OUT`)
1. `src/main/resources/db/migration/V4__break_punches.sql` & `src/main/java/com/pulsehr/attendance/domain/AttendanceRecord.java` — State machine harian (`ON_TIME/LATE` → `ON_BREAK` → `ON_TIME/LATE` → `COMPLETED`) dengan pengurangan `breakDurationMinutes` otomatis.
2. **V1 Sync:** `POST /api/v1/attendance/break-out` & `POST /api/v1/attendance/break-in`.
3. **V2 Async Kafka (Reuse Pipeline):** `POST /api/v2/attendance/punch?type=CLOCK_IN|BREAK_OUT|BREAK_IN|CLOCK_OUT` — partition key `tenantId:employeeId` menjamin urutan FIFO keempat punch!

### C. Event-Driven Tenant Extensions (Webhooks)
1. `src/main/java/com/pulsehr/tenant/webhook/WebhookUrlValidator.java` & `TenantWebhookDispatcher.java` — Validasi anti-SSRF (blokir IP privat/metadata cloud `169.254.169.254` + `Redirect.NEVER`), replay-safe timestamped HMAC-SHA256 (`t=<epoch>,v1=<hex>`), dan **per-tenant** Circuit Breaker (`tenantWebhook:{tenantId}`).
2. `src/main/java/com/pulsehr/tenant/api/TenantAdminController.java` — Runtime toggle fitur per tenant (`GET/PUT /api/v1/tenants/current/features`).

### Kenapa Pakai Ini Instead of Itu? (ADR Hari 14)
| Keputusan | Pilihan Kita | Kenapa BUKAN Alternatif Lain? |
| :--- | :--- | :--- |
| **AuthN / Login** | **OAuth2 Resource Server (JWKS RS256)** + IdP terpisah (Keycloak / Auth0) | Membuat tabel `users` + `POST /login` sendiri rentan bug keamanan, tidak mendukung SSO perusahaan klien (SAML/Google/Entra), dan membuat backend stateful/coupled. |
| **Tenant Resolution** | Signed JWT claim `tenant_id` di `JwtTenantContextFilter` | Mempercayai header `X-Tenant-Id` mentah membuka celah *Tenant Spoofing / IDOR* lintas perusahaan. |
| **PgBouncer vs Kafka (4 Spike)** | V1 Sync (cocok + **PgBouncer** untuk < 3k RPS / strong consistency) **&** V2 Async **Kafka** (load leveling untuk spike 50k+ RPS & fan-out event) | PgBouncer menyelesaikan *connection explosion* (ringan, strong consistency) tapi tidak menambah kapasitas write disk DB; Kafka meratakan spike ekstrim dengan trade-off *eventual consistency*. |
| **Free-Tier Cloud Stack** | **Render Free** (Spring Boot `-Xmx300m`) + **Neon/Supabase** (Postgres 16 RLS) + **Upstash** (Redis Lua) + **Auth0 Free** (ganti `OAUTH2_JWKS_URI` saja!) + `PULSEHR_KAFKA_ENABLED=false` (atau Confluent Free) | Menaruh 5 container sekaligus di 1 hosting free 512MB RAM pasti OOM. Memecah ke managed serverless free tier membuat seluruh fitur jalan gratis! |

### Perintah Uji Full Suite (Seluruh 102 Test — Termasuk Testcontainers PostgreSQL 17 RLS)
```bash
mvn test
```

---

# MINGGU 3 (HARI 15–18) — Audit Kesiapan Production, Zero-Trust Security, Crash Recovery & Metodologi SRE

Bagian ini merangkum **pelajaran paling mahal di dunia nyata** dari proses audit arsitektur dan chaos testing pada PulseHR—perbedaan antara *"kode yang jalan saat demo"* vs *"sistem yang tahan serangan, crash mendadak, dan trafik produksi"*.

---

## HARI 15 — "Security Theater" vs Zero-Trust yang Benar-Benar Bekerja

### File yang Wajib Dibaca
1. `src/main/resources/db/migration/V5__production_hardening.sql` — Role `pulsehr_app` (`NOSUPERUSER NOBYPASSRLS`), `FORCE ROW LEVEL SECURITY`, dan policy fail-closed `NULLIF(current_setting('app.current_tenant', true), '')::bigint`.
2. `src/main/java/com/pulsehr/tenant/context/RlsTenantTransactionConfig.java` — Eksekusi `set_config(..., true)` + `SET LOCAL ROLE pulsehr_app` di awal setiap transaksi PostgreSQL.
3. `src/main/java/com/pulsehr/common/security/SecurityPrincipalResolver.java` — Anti-IDOR / Object-Level Authorization (memastikan `ROLE_EMPLOYEE` hanya bisa mengakses `employeeId` miliknya sendiri).
4. `src/main/java/com/pulsehr/employee/api/dto/EmployeeSelfResponse.java` & `SecurityConfig.java` — Pemisahan DTO `/api/v1/employees/me` agar data gaji (`baseMonthlySalary`) tidak pernah bocor ke sesama karyawan.
5. `src/main/java/com/pulsehr/common/security/ClientIpResolver.java` & `WebhookUrlValidator.java` — Menghentikan kepercayaan pada input client (`clientIp`, `wfh`) dan memblokir SSRF ke jaringan internal/cloud metadata.
6. `src/test/java/com/pulsehr/common/security/SecurityHardeningTest.java` & `src/test/java/com/pulsehr/tenant/PostgresRlsTestcontainersTest.java`.

### 4 Pelajaran Kunci Hari 15
1. **PostgreSQL RLS Tanpa Test Nyata = Dekorasi:** Menulis `ENABLE ROW LEVEL SECURITY` di SQL tidak akan berefek jika: (a) kode Java lupa menyetel `app.current_tenant`, (b) policy memakai `IS NULL OR ...` (*fail-open*), atau (c) aplikasi konek memakai *table owner / superuser* tanpa `FORCE ROW LEVEL SECURITY` + role khusus `NOBYPASSRLS`. Ditambah lagi, `current_setting('x', true)` yang kosong bisa mengembalikan `''` sehingga wajib dibungkus `NULLIF(..., '')::bigint` agar tidak meledak saat casting.
2. **RBAC ≠ Object-Level Authorization (OWASP API1 — BOLA/IDOR):** Mengecek `hasRole("EMPLOYEE")` hanya membuktikan *siapa yang login*, bukan *data siapa yang sedang diakses*. Untuk pengguna biasa, identitas target (`employeeId`, `tenantId`) **wajib diturunkan dari token JWT di server**, bukan dipercaya dari JSON body/URL.
3. **Jangan Percaya Flag Keamanan dari Client:** Mengambil `clientIp` atau `"wfh": true` dari body JSON sama saja menyerahkan kunci pintu ke pengguna. IP harus dibaca dari socket/trusted reverse proxy (`X-Real-IP` hanya jika peer berasal dari subnet proxy internal), dan status WFH harus dibaca dari data otorisasi HR di server.
4. **H2 Tidak Bisa Menguji Fitur Engine PostgreSQL:** H2 bagus untuk unit test cepat, tetapi buta terhadap PostgreSQL RLS, `SKIP LOCKED`, dan JSONB GIN. Gunakan **Testcontainers** (`PostgresRlsTestcontainersTest`) untuk membuktikan isolasi data pada engine PostgreSQL 17 sesungguhnya.

```bash
mvn test -Dtest=SecurityHardeningTest,PostgresRlsTestcontainersTest,TenantAndEmployeeControllerTest
```

---

## HARI 16 — Jebakan Sistem Async (`202 Accepted`) & Batch Crash Recovery

### File yang Wajib Dibaca
1. `src/main/java/com/pulsehr/attendance/messaging/ProcessedEvent.java` & `AttendanceEventConsumer.java` — Ledger status akhir (`PERSISTED`, `DUPLICATE`, `REJECTED` + alasan) dan pembedaan `SQLState 23505` vs error DB fatal.
2. `src/main/java/com/pulsehr/attendance/api/AttendanceV2Controller.java` — Endpoint rekonsiliasi `GET /api/v2/attendance/events/{eventId}`.
3. `src/main/java/com/pulsehr/attendance/messaging/KafkaConfig.java` & `application.yml` — `ErrorHandlingDeserializer` + `dltKafkaListenerContainerFactory` (`ByteArrayDeserializer`).
4. `src/main/java/com/pulsehr/payroll/domain/PayrollRun.java` & `PayrollBatchEngine.java` — Async trigger (`202` + `Location`), checkpoint atomik (`last_employee_id` + `heartbeat_at`), dan verifikasi perpanjangan lock lease.
5. `src/main/java/com/pulsehr/common/outbox/OutboxRelayScheduler.java` — Pemisahan lane Kafka vs Webhook + klaim ulang status `PROCESSING` yang menggantung > 60 detik.

### 4 Pelajaran Kunci Hari 16
1. **`202 Accepted` Bukan Izin untuk *Silent Data Loss*:** Saat memindahkan proses ke Kafka async, client sudah telanjur menerima `202`. Jika consumer menolak event (mis. `CLOCK_OUT` tanpa `CLOCK_IN`) hanya dengan `log.warn`, user mengira absennya tercatat padahal hilang! Setiap operasi async kritikal wajib menyimpan *terminal outcome* (`PERSISTED` / `REJECTED`) yang bisa dipantau client dan metrik (`pulsehr.attendance.kafka.rejected`).
2. **Jangan Tangkap Semua `DataIntegrityViolationException` Sebagai Duplikat:** Pelanggaran `NOT NULL`, `FOREIGN KEY`, atau `CHECK` constraint juga melempar `DataIntegrityViolationException`. Hanya `SQLState 23505` (unique constraint) yang boleh dianggap duplikat; sisanya **wajib di-rethrow** agar melalui exponential backoff retry dan masuk ke Dead Letter Topic (DLT).
3. **Dua Lapis Poison Pill di Kafka:** `DefaultErrorHandler` tidak akan terpanggil jika pesan gagal di tahap `poll()` saat deserialisasi JSON! Wajib membungkus consumer dengan `ErrorHandlingDeserializer`, dan listener DLT wajib memakai `ByteArrayDeserializer` agar payload rusak tidak memicu loop error kedua di DLT.
4. **Desain Batch untuk Mati Kapan Saja (`Crash-Only Software`):** Pod di Kubernetes bisa kena `SIGKILL` (OOMKill / Spot Preemption) di tengah perhitungan karyawan ke-12.000. Dengan menyimpan `last_employee_id` dan `heartbeat_at` **dalam transaksi DB yang sama** dengan `payrollItemRepository.saveAll(chunk)`, percobaan ulang cukup melanjutkan keyset query `WHERE id > :lastEmployeeId`—**bebas periode nyangkut `PROCESSING` selamanya dan bebas bayar gaji dua kali!**

```bash
mvn test -Dtest=AttendanceKafkaPipelineTest,OutboxAndWebhookDispatcherTest,PayrollBatchEngineTest
```

---

## HARI 17–18 — Resilience Blind Spots, Health Probes & Metodologi Eksperimen SRE

### File yang Wajib Dibaca
1. `lab/EXPERIMENT_LOG.md` — Studi kasus nyata temuan benchmark GC & chaos engineering.
2. `src/main/resources/application.yml` — Pemisahan `liveness` (`livenessState`) vs `readiness` (`readinessState,db`) dan port internal `MANAGEMENT_PORT: 8090`.
3. `src/main/java/com/pulsehr/common/redis/RedisRateLimiter.java`, `RedisIdempotencyService.java`, & `RedisDistributedLock.java` — Proteksi Circuit Breaker merata di seluruh titik panggil Redis (*fail-open* untuk cache/limiter, *fail-closed* `409` untuk lock payroll).
4. `lab/prometheus/alerts.yml` & `loadtest/production-traffic-bot.js` — Alert rules berbasis gejala/SLO dan load testing *open-model* (`constant-arrival-rate`).

### 5 Pelajaran Emas SRE dari Eksperimen Lab PulseHR
1. **Satu Dependency yang Terlewat Circuit Breaker Menghancurkan Tail Latency:** Di Chaos Test Redis mati, cache karyawan tetap ngebut (`16 ms`) karena punya Circuit Breaker, tetapi `punch_v2 p95` meledak ke **`2,05 detik`** karena rate limiter & idempotency di depannya belum memakai Circuit Breaker (`4 call × 500ms timeout`). Audit ketahanan harus menelusuri **seluruh call graph** per endpoint, bukan per class secara terpisah!
2. **Jangan Masukkan Cache ke dalam Kubernetes Readiness Probe:** Secara default, `/actuator/health` memeriksa Redis. Saat Redis mati, status pod berubah `503 DOWN` sehingga Load Balancer membuang **semua** pod sekaligus (*cascading total outage*)—membuat desain *fail-open* Circuit Breaker di kode menjadi sia-sia! **Aturan SRE:** `liveness` hanya cek apakah JVM hidup; `readiness` hanya cek dependency keras (DB utama).
3. **Isolasi Blast Radius Antar-Tenant:** Satu Circuit Breaker global untuk semua webhook berarti 1 server milik Tenant A yang mati akan memutus pengiriman webhook bagi Tenant B..Z. Gunakan Circuit Breaker per tenant (`tenantWebhook:{tenantId}`) dan pisahkan lane antrean Outbox Kafka dari Outbox Webhook agar webhook lambat tidak menyebabkan *Head-of-Line Blocking*.
4. **Waspadai *Coordinated Omission* & "100% Checks" Palsu saat Load Test:**
   - Meloloskan status `[202, 400, 409, 422, 429]` sebagai satu check hijau menyembunyikan badai rate-limit atau konflik. Selalu catat distribusi per kode HTTP dan rekonsiliasi data akhir di DB.
   - Executor berbasis VU tetap (`ramping-vus` / *closed model*) otomatis ikut melambat saat server melambat, sehingga angka `p95` terlihat lebih manis dari kenyataan. Gunakan `constant-arrival-rate` (*open model*, `MODEL=open`) saat menguji kepatuhan SLO latency!
5. **Correlation ≠ Causation (Audit Kode + Profiling Dulu Sebelum Menyimpulkan):**
   - `HikariCP pending = 0` saat Payroll berjalan terjadi karena tiap chunk memang hanya memakai 1 koneksi secara berurutan, **bukan** karena `Semaphore` di fase komputasi memori.
   - Audit kode menemukan `TenantConfigCacheService` tadinya memanggil `tenantRepository.findById()` **sebelum** mengecek cache di setiap request—membuktikan bahwa membaca kode secara kritis + JFR profiling sama pentingnya dengan membaca grafik Grafana.

---

## BONUS — Senior/Staff Java Interview Playbook (Pertanyaan Jebakan & Jawaban Jujur)

### 1. Kenapa `@Transactional` di Level Method, Bukan Level Class?
- **Read vs Write Optimization:** `@Transactional` di level class memaksa method `GET` membuka transaksi read-write (Hibernate menyalakan *dirty checking* yang boros RAM/CPU, dan query tidak bisa diarahkan ke PostgreSQL Read Replica).
- **Anti HikariCP Pool Exhaustion:** Method yang melakukan Network I/O (Redis, Kafka, HTTP Webhook) seperti di `PayrollBatchEngine` atau `OutboxRelayScheduler` tidak boleh terbungkus `@Transactional` — jika tidak, 10 koneksi HikariCP langsung habis menunggu I/O jaringan saat traffic spike!
- **Jebakan AOP Self-Invocation:** `@Transactional` bekerja via Spring AOP Proxy. Memanggil `this.methodB()` dari `methodA()` di dalam class yang sama **tidak melewati proxy**, sehingga anotasi `@Transactional` di `methodB()` diabaikan!

### 2. Kenapa Tidak Memakai Lombok di Java 21?
- Java 21 `record` sudah menggantikan ~80% kebutuhan DTO/Event tanpa annotation processor magic.
- `@Data` / `@Setter` di JPA `@Entity` adalah sumber bug klasik production (`LazyInitializationException`, N+1 diam-diam dari `toString`/`equals`, dan merusak DDD encapsulation).
- Bebas blocker saat upgrade JDK (Lombok memanipulasi internal `javac` AST).

### 3. `record` / DTO: Wajib di Package `dto/` Terpisah atau Nested di Controller/Service? (Realita Industri)
- **Fakta di ~80% perusahaan (Enterprise / Tim > 5 orang):** Public API DTO (`*Request`, `*Response`) ditempatkan di **package terpisah (`api/dto/`)** demi konsistensi tim, kebersihan Git diff saat PR review, dan ruang untuk anotasi Swagger/OpenAPI (`@Schema`).
- **Kapan Nested `record` adalah 100% Best Practice:** Untuk **internal helper data carrier** (`private record ChunkInput(...)` di dalam `PayrollBatchEngine`) yang tidak diekspos keluar class.
- **Aturan Emas:** **Konsistensi satu repo lebih penting daripada preferensi pribadi.** Jika satu repo sudah memilih `api/dto/`, ikuti di seluruh modul; jika tim menganut *Vertical Slice* ringkas dengan nested `record` di controller, terapkan secara seragam.

### 4. Soft Delete & Pemisahan Rekening Bank pada Payroll
- **Soft Delete (`SUSPENDED` / `TERMINATED`) wajib** di sistem HR/Payroll demi audit hukum/pajak (5–10 tahun) & integritas FK, disertai **immediate cache eviction** di L1/L2 agar user yang dinonaktifkan langsung terblokir di hot path V2.
- **Rekening bank & transfer gaji (Disbursement)** dipisahkan ke microservice **Disbursement / Payment Service** (consume `payroll.completed.v1` dari Kafka) karena nomor rekening adalah data **PII** (butuh enkripsi KMS/audit ketat) dan transfer bank punya state machine rekonsiliasi sendiri.

### 5. `custom_attributes` (`JSONB` + GIN Index) = Hybrid NoSQL-in-SQL
- Memungkinkan tiap perusahaan menambah field karyawan custom tanpa `ALTER TABLE` (bebas ratusan kolom `NULL`), sambil tetap menjaga **ACID, Foreign Key, JOIN, dan PostgreSQL RLS** di 1 database yang sama.

### 6. Integrasi Polyrepo Front-End (`pulse-hr-web`) & Jebakan CORS di Spring Security
Saat memisahkan repository front-end (`/Users/araputriwardani/Documents/Dio/Learning/Javascript/pulse-hr-web`) dari backend ini, kita menambahkan konfigurasi CORS resmi pada `SecurityConfig.java`, `application.yml`, dan `AttendanceControllerTest.java`. Lima pelajaran krusial di baliknya:

1. **Kenapa `@CrossOrigin` di Controller Gagal Total saat Memakai Spring Security (Filter Order Trap):**
   - Sesuai standar W3C Fetch, browser mengirim request preflight `OPTIONS` **tanpa menyertakan header `Authorization: Bearer <jwt>`** untuk menanyakan apakah origin front-end diizinkan mengirim header `Authorization` dan `Idempotency-Key`.
   - Jika kita hanya memasang `@CrossOrigin` di level Spring MVC Controller tanpa `.cors(Customizer.withDefaults())` di `SecurityFilterChain`, request `OPTIONS` akan dicegat lebih dulu oleh `BearerTokenAuthenticationFilter` dan langsung ditolak `401 Unauthorized` sebelum pernah menyentuh DispatcherServlet! Mendaftarkan `CorsConfigurationSource` di `SecurityConfig` menempatkan `CorsFilter` **di depan** filter autentikasi.
2. **Jebakan `ExposedHeaders` pada Respons Async (`Location` & `X-Correlation-Id`):**
   - Pada panggilan lintas domain (CORS), kode JavaScript `response.headers.get('Location')` di browser akan mengembalikan `null` meskipun header tersebut tampak ada di tab Network DevTools! Browser menyembunyikan seluruh header respons non-standar dari kode JS kecuali server secara eksplisit mendaftarkannya lewat `config.setExposedHeaders(List.of("Location", "X-Correlation-Id"))` (`Access-Control-Expose-Headers`). Ini wajib ada agar klien dapat membaca URL polling `202 Accepted` pada `PayrollController` dan melacak `X-Correlation-Id` saat terjadi insiden.
3. **Bahaya Wildcard `*` vs Whitelist Berbasis Environment (`CORS_ALLOWED_ORIGINS`):**
   - Jangan pernah menaruh `allowedOrigins("*")` di sistem produksi. Di `application.yml`, daftar domain diikat ke `${CORS_ALLOWED_ORIGINS:http://localhost:5173,...}` sehingga artifact Docker image yang sama bisa membatasi akses secara ketat ke domain CDN resmi (`https://app.pulsehr.id`) di production tanpa mengubah kode Java.
4. **Ilusi Aman karena Dev Proxy Lokal + Jebakan Dual-Stack IPv6 (`localhost` vs `127.0.0.1`):**
   - Saat developer menjalankan `vite` dengan reverse proxy lokal, browser menganggap semua request `/api/*` sebagai *same-origin*, sehingga kesalahan konfigurasi CORS di backend sering tidak terdeteksi sampai hari rilis ke staging CDN! Karena itu kita mengunci perilaku preflight `OPTIONS` langsung di unit test slice `AttendanceControllerTest.shouldEnforceCorsOriginWhitelistOnPreflight()`.
   - Selain itu, sejak Node.js >= 17, resolusi DNS `localhost` tidak lagi memprioritaskan IPv4, melainkan mencoba IPv6 `[::1]` lebih dulu (`internalConnectMultiple`). Ketika Docker mengikat port khusus ke IPv4 (`127.0.0.1:8088:80`), koneksi ke `localhost:8088` akan gagal `ECONNREFUSED` pada soket IPv6. Biasakan memakai alamat eksplisit `127.0.0.1` untuk komunikasi antar-proses loopback IPv4.
5. **Desain Klaim JWT untuk Akun Fungsional Admin (`employee_id` Nullable):**
   - Akun administratif seperti `hr-pulse` dan `admin-acme` di `pulsehr-realm.json` memiliki peran `HR_ADMIN`/`TENANT_ADMIN` serta `tenant_id`, tetapi sengaja tidak memiliki atribut `employee_id` karena akun fungsional tidak ikut digaji. Front-end tidak boleh memanggil `/api/v1/employees/me` secara membabi buta setelah login tanpa memeriksa keberadaan klaim `employee_id`, agar log dan metrik error server tidak tercemar ribuan `403 FORBIDDEN_ACCESS` palsu.
