# PulseHR Mini-Production Lab — Experiment Log

Catatan hasil eksperimen nyata Performance Testing, JVM/GC Tuning, Observability, dan Distributed System pada **PulseHR**.

---

## Lingkungan Uji (Baseline Lab Spec)
- **Arsitektur:** Nginx LB (`:8088`) → `pulsehr-app-1` & `pulsehr-app-2` → PostgreSQL 17 + Redis 8 + Kafka 3.8 (KRaft, 6 partisi) + Keycloak 26 + Prometheus + Grafana
- **Resource per App Node (Constrained Production):** `1.0 vCPU`, `512 MB RAM`, JVM `-Xms256m -Xmx384m`, Java 21 (Virtual Threads enabled), HikariCP `max-pool-size: 10`, Payroll Semaphore `max-db-concurrency: 8`, Keyset Pagination `chunk-size: 200`
- **Dataset (Production-Scale):** `20.003` karyawan (`19.002` aktif + `~1.000` on leave) dan `200.000` histori absensi (10 hari kerja)
- **Workload Bot (`loadtest/production-traffic-bot.js`, `PROFILE=quick`):** 4 persona paralel (hingga 78 VUs): `employee_punch_v2`, `employee_history` (+ `employee_profile`), `tenant_config_reader`, dan `hr_payroll_batch` (3 HR berebut Distributed Lock pada `t=20s`)

---

## Ringkasan Hasil Benchmark (Batch 1 — G1GC vs Generational ZGC)

| Metrik | Run 1: G1GC (Cold JVM) | Run 2: G1GC (Warm JVM) | Run 3: Generational ZGC (Warm, Constrained) |
| :--- | :---: | :---: | :---: |
| **JVM GC Flag** | `-XX:+UseG1GC` | `-XX:+UseG1GC` | `-XX:+UseZGC -XX:+ZGenerational` |
| **Checks Succeeded** | `100%` (8.720/8.720) | `100%` (10.099/10.099) | `100%` (6.475/6.475) |
| **HTTP 5xx / Auth 401** | `0` / `0` | `0` / `0` | `0` / `0` |
| **Throughput Total** | `81,69 req/s` | **`94,18 req/s`** | `48,12 req/s` |
| **Payroll 19.002 Karyawan** | `15,72 s` | **`8,89 s`** | `59,27 s` |
| **`history` Latency p(95)** | `284,74 ms` (PASS) | **`94,46 ms`** (PASS) | `1.000 ms` (FAIL) |
| **`punch_v2` Latency p(95)** | `696,12 ms` (FAIL) | **`260,13 ms`** (FAIL tipis) | `2.110 ms` (FAIL) |
| **Max GC Pause (Grafana)** | `~820 ms` | `~90–150 ms` | **`< 10 ms` (~1–2 ms)** |
| **HikariCP Pending Max** | `0` | `0` | **`25` (bottleneck!)** |
| **Live OS Threads** | `~48–52` (stabil) | `~50–54` (stabil) | `~50–54` (stabil) |

---

## Temuan & Pelajaran Kunci (Evidence-Based)

1. **Real SRE Incident #1 — Disk Space Healthcheck (`503 DOWN`):**
   Virtual disk Docker Desktop sempat tersisa `10,09 MB` (di bawah threshold default Spring Boot `DiskSpaceHealthIndicator` `10 MB`), menyebabkan `app-2` gagal healthy dan memblokir startup Nginx. Diselesaikan dengan `docker builder prune` + `docker image prune` (~14 GB kembali lega).
2. **Always Verify, Never Assume (`jcmd 1 VM.flags`):**
   Saat eksperimen ZGC pertama, pengecekan legenda Grafana (`G1 Evacuation Pause`) dan `jcmd 1 VM.flags` membuktikan container masih memakai `-XX:+UseG1GC` sampai dilakukan `--force-recreate` dengan env inline.
3. **Efek Nyata JVM JIT Warm-up & Cache Warm-up (Run 1 vs Run 2):**
   Pada konfigurasi G1GC yang identik, performa melonjak drastis setelah JVM & cache *warm*: Payroll **1,8x lebih cepat** (`15,7s → 8,9s`), `history p95` **3x lebih cepat** (`284ms → 94ms`), dan `punch_v2 p95` turun **2,7x** (`696ms → 260ms`). *Takeaway:* benchmark valid wajib memiliki fase warm-up.
4. **Bukti Visual Virtual Threads & Keyset Pagination:**
   - Jumlah OS thread tetap datar di **~50 threads** meski melayani ~94 RPS + batch 19.002 karyawan.
   - Grafik JVM Heap membentuk pola *sawtooth* sehat (`90–200 MiB`, baseline datar) tanpa memory leak meskipun memproses puluhan ribu slip gaji.
5. **Noisy Neighbor (Batch vs Real-Time API di 1 JVM):**
   Meskipun Semaphore Bulkhead (`max-db-concurrency: 8 < HikariCP 10`) menjaga `HikariCP pending = 0` di G1GC, batch Payroll tetap mengonsumsi 100% CPU container (`1.0 vCPU`) dan memicu GC pause pada node yang sama, sehingga tail latency `punch_v2 p95` tetap melanggar SLO `< 250ms`.
6. **ZGC Allocation Stall & Cascading HikariCP Backpressure (Run 3):**
   Generational ZGC memangkas GC pause dari `90–820 ms` menjadi **`< 10 ms`**, **namun hancur di container sempit (`1 vCPU / 384MB Heap`)** dengan allocation rate `45–60 MB/s`. Karena ZGC butuh *CPU & Heap headroom* untuk concurrent GC, thread aplikasi terkena **Allocation Stall** (dibekukan saat masih memegang koneksi DB), menyebabkan `HikariCP PENDING` meledak ke **25**, throughput turun separuh, dan Payroll melar ke **59 detik**.
   *Takeaway:* G1GC unggul di container kecil/padat (`1–2 vCPU`, heap `< 4 GB`); Generational ZGC bersinar hanya jika diberi CPU & Heap headroom yang lega.

---

## Ringkasan Hasil Chaos Engineering (Batch 2 — `PROFILE=daily`, 5 Menit, hingga 113 VUs, G1GC)

| Metrik | Chaos 1: Kill `app-2` (Single-Node Failover) | Chaos 2: Stop `redis` (Circuit Breaker Test) |
| :--- | :---: | :---: |
| **Total Requests / RPS** | `43.697` req (`145,0 req/s`) | `36.995` req (`122,6 req/s`) |
| **Checks Succeeded** | **`100%`** (`81.272 / 81.272`) | **`100%`** (`58.318 / 58.318`) |
| **HTTP 5xx / Auth 401** | **`0` / `0`** | **`0` / `0`** |
| **Payroll Batch** | `15,71 s` (`19.002` karyawan sukses di `app-1`) | `114 ms` (ditolak aman `409` — *fail-closed* anti double-pay!) |
| **`history` Latency p(95)** | **`105,03 ms`** (PASS) | **`16,05 ms`** (PASS — Circuit Breaker `OPEN` langsung fail-fast!) |
| **`punch_v2` Latency p(95)** | `342,07 ms` (FAIL — 1 node menanggung 2x beban) | `2,05 s` (FAIL — timeout Redis di rate limiter & idempotency) |
| **Peak CPU `app-1`** | `98–100%` | `~38–55%` (stabil) |
| **Resilience4j State** | `CLOSED (0)` | **`OPEN (1)` → `HALF_OPEN (1)` → `OPEN (1)`** |

### Temuan Kunci dari Chaos Engineering
7. **Zero-Downtime Failover (`docker stop pulsehr-app-2`):** Nginx otomatis mengalihkan 100% trafik ke `app-1` dengan **0 error 5xx** dari 43.697 request. Meskipun sempat terjadi 1 spike `HikariCP PENDING = 48` saat puncak 100+ VU menimpa 1 node sendirian, sistem pulih otomatis tanpa crash.
8. **Resilience4j Circuit Breaker Bekerja Nyata (`docker stop pulsehr-lab-redis`):**
   - `CLOSED → OPEN` saat ≥ 50% dari 10 call Redis gagal -> aplikasi berhenti memanggil Redis selama 15 detik (*fail-fast*).
   - `OPEN → HALF_OPEN` setelah 15 detik -> meloloskan 3 call uji coba; karena Redis masih mati, langsung kembali ke `OPEN`.
   - `RedisDistributedLock` bersifat **fail-closed** untuk Payroll (mencegah gaji terbayar ganda saat lock tidak tersedia), sedangkan `EmployeeCacheService` & `TenantConfigCacheService` bersifat **fail-open** dengan Circuit Breaker (`history p95` tetap `16 ms`!).
9. **Temuan Arsitektur Baru (Blind Spot Chaos Test):** `punch_v2 p(95)` melonjak tepat ke **`2,05 s`** saat Redis mati karena `RedisRateLimiter` dan `RedisIdempotencyService` belum dibungkus Circuit Breaker, sehingga setiap request menunggu Redis timeout `500ms × 3–4 call` sebelum *fail-open*.

---

## Roadmap Eksperimen Berikutnya
- [ ] **Eksperimen 2 — Workload Isolation (Nginx Routing):** Pisahkan `/api/v1/payroll/**` ke `app-2` dan `/api/v2/attendance/**` ke `app-1` untuk membawa `punch_v2 p95` lolos SLO `< 250ms` walau Payroll 20k berjalan bersamaan.
- [x] **Eksperimen 3 — Chaos Failover & Kafka Rebalance:** Jalankan `PROFILE=daily`, matikan `pulsehr-app-2`, amati Nginx auto-failover (zero 5xx) dan Kafka consumer group rebalance 6 partisi ke `app-1`.
- [x] **Eksperimen 4 — Chaos Redis Down (Resilience4j):** Matikan `pulsehr-lab-redis` di tengah trafik, amati Panel 8 Circuit Breaker berubah `OPEN` → `HALF_OPEN` → `OPEN` dan aplikasi tetap zero 5xx.
- [ ] **Eksperimen 5 — JVM Profiling dengan JFR:** Rekam `jcmd 1 JFR.start` 30 detik saat beban puncak untuk mencari *method* dengan alokasi objek tertinggi.
- [ ] **Eksperimen 6 — Soak / Endurance Test (`PROFILE=soak`):** Jalankan 60 menit non-stop untuk memverifikasi nol memory/thread/connection leak jangka panjang.
