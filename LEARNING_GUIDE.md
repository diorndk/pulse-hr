# PulseHR — Panduan Belajar Mandiri 7 Hari & Senior SE Interview Playbook

Dokumen ini dirancang khusus untuk kamu (9 tahun pengalaman) agar dalam **7 hari** kamu menguasai **hands-on concurrency, multithreading, caching, messaging, JPA tuning, unit testing, dan load testing** hanya dengan membaca, membedah, menjalankan, dan memodifikasi kode di repository ini.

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
