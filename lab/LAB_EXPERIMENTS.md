# PulseHR Mini-Production Lab — Playbook Eksperimen SRE, Security & JVM

Seluruh operasi siklus hidup lab (`up`, `rebuild`, `recreate`, `seed`, `reset`, `down`, `down-clean`, `status`) sudah dibungkus dalam skrip kontrol **`./lab/lab-ctl.sh`**.

---

## 1. Menyalakan / Mereset Lab & Seed Data Production (20k Karyawan + 200k Absensi)

```bash
# Opsi A (Direkomendasikan setelah update skema V5 / Keycloak realm baru):
# Menghapus volume lama, rebuild image non-root, re-import Keycloak, jalankan Flyway V1..V5,
# menunggu readiness probe (:8090), lalu otomatis seed 20k karyawan + evict cache Redis!
./lab/lab-ctl.sh reset

# Opsi B (Nyalakan normal + seed terpisah tanpa menghapus volume lama):
./lab/lab-ctl.sh up
./lab/lab-ctl.sh seed

# Opsi C (Setelah mengubah kode Java saja — rebuild app-1 & app-2 tanpa menyentuh DB/Kafka):
./lab/lab-ctl.sh rebuild
```

- **Load Balancer (Nginx):** `http://localhost:8088`
- **Keycloak (OAuth2 / JWT IdP):** `http://localhost:8180` (realm `pulsehr`, mapper `tenant_id` + `employee_id`)
- **Actuator / Readiness Internal (per container):** `:8090/actuator/health/readiness` & `:8090/actuator/prometheus` (terisolasi dari port publik `:8080`/`:8088`)
- **Grafana Dashboard (tanpa login):** `http://localhost:3000`
- **Prometheus + Alert Rules (`alerts.yml`):** `http://localhost:9090/alerts`
- **GC Logs & JFR lokal:** `lab/logs/app-1/` dan `lab/logs/app-2/`

---

## 2. Menjalankan Bot Trafik & Rekonsiliasi End-to-End (k6)

`loadtest/production-traffic-bot.js` mendukung **Open Model (`MODEL=open`, `constant-arrival-rate`)** agar hasil `p95` bebas *Coordinated Omission*, sekaligus memverifikasi anti-IDOR (`403`), redaksi gaji di `/api/v1/employees/me`, rekonsiliasi status event async (`GET /api/v2/attendance/events/{eventId}`), dan async payroll (`202 Accepted` + polling).

```bash
# 1. Open-Model SLO Benchmark (60 detik, constant-arrival-rate — direkomendasikan untuk uji SLO!)
k6 run -e PROFILE=quick -e MODEL=open loadtest/production-traffic-bot.js

# 2. Closed-Model Ramping VUs (perbandingan dengan benchmark lama)
k6 run -e PROFILE=quick -e MODEL=closed loadtest/production-traffic-bot.js

# 3. Simulasi trafik harian / Chaos test (5 menit)
k6 run -e PROFILE=daily -e MODEL=open loadtest/production-traffic-bot.js

# 4. Soak / Endurance test (60 menit non-stop, auto-refresh JWT tiap 3,5 menit)
k6 run -e PROFILE=soak -e MODEL=open loadtest/production-traffic-bot.js

# 5. Uji khusus Spike Absensi Pagi & Race Condition 10 HR Payroll
k6 run -e MODE=v2 loadtest/attendance-spike-test.js
k6 run -e YEAR=2026 -e MONTH=12 loadtest/payroll-concurrency-test.js
```

---

## 3. Eksperimen Deep-Dive JVM, GC & Multithreading

### A. Amati GC secara real-time di terminal saat bot jalan
```bash
docker exec pulsehr-app-1 jstat -gcutil 1 1000
```

### B. Bandingkan G1GC vs Generational ZGC (Otomatis `--force-recreate` + Verifikasi `VM.flags`)
```bash
# Pindah ke Generational ZGC (dan otomatis memverifikasi jcmd 1 VM.flags!)
./lab/lab-ctl.sh recreate zgc
k6 run -e PROFILE=quick -e MODEL=open loadtest/production-traffic-bot.js

# Kembalikan ke G1GC
./lab/lab-ctl.sh recreate g1
k6 run -e PROFILE=quick -e MODEL=open loadtest/production-traffic-bot.js
```

### C. Rekam JDK Flight Recorder (JFR) & Thread Dump
```bash
# Rekam JFR 30 detik saat beban puncak
docker exec pulsehr-app-1 jcmd 1 JFR.start name=load duration=30s settings=profile filename=/logs/load.jfr
docker exec pulsehr-app-1 jfr summary /logs/load.jfr

# Inspeksi Virtual Threads & Platform Carrier Threads
docker exec pulsehr-app-1 jcmd 1 Thread.print | head -n 80
```

---

## 4. Eksperimen Chaos Engineering Realistis

### A. Hard Crash (`SIGKILL`) vs Graceful Stop + Checkpoint Resume Payroll
1. Jalankan trafik: `k6 run -e PROFILE=daily -e MODEL=open loadtest/production-traffic-bot.js`
2. Saat `hr_payroll_batch` sedang berjalan (`status=PROCESSING`), bunuh paksa salah satu node dengan `SIGKILL` (bukan `docker stop` yang masih sempat graceful shutdown):
   ```bash
   docker kill -s KILL pulsehr-app-2
   ```
3. Amati failover Nginx (zero `5xx`) dan rebalance 6 partisi Kafka ke `app-1`.
4. Nyalakan kembali `app-2`: `docker start pulsehr-app-2`. Bila node yang terbunuh tadi sedang memproses payroll, setelah > 60 detik (stale heartbeat), trigger ulang periode yang sama akan **melanjutkan otomatis dari checkpoint `lastEmployeeId`** tanpa periode macet dan tanpa bayar ganda!

### B. Simulasi Proses Freeze / Hang (`docker pause`)
```bash
docker pause pulsehr-app-2
# Amati Nginx upstream timeout -> failover ke app-1
docker unpause pulsehr-app-2
```

### C. Simulasi Redis Mati Total (Verifikasi Circuit Breaker Penuh & Readiness Tetap Hijau)
```bash
docker stop pulsehr-lab-redis
```
Amati perbedaan setelah remediasi:
- Kedua pod `app-1` & `app-2` **tetap `healthy`** karena readiness probe (`:8090/actuator/health/readiness`) tidak bergantung pada Redis.
- Circuit Breaker `redisCache` berubah ke `OPEN` (alert `PulseHrRedisCircuitBreakerOpen` menyala di `http://localhost:9090/alerts`).
- Latency `punch_v2 p(95)` tetap rendah (**`< 50 ms`**, tidak lagi tertahan `2,05 s`) karena `RedisRateLimiter` dan `RedisIdempotencyService` kini ikut *fail-fast* lewat Circuit Breaker!
- Request payroll baru ditolak aman dengan HTTP `409` (`errorCode = COMMON_LOCK_BUSY`).

Nyalakan kembali Redis:
```bash
docker start pulsehr-lab-redis
```

---

## 5. Menghentikan / Membersihkan Lab

```bash
# Matikan semua container lab (volume database & histori tetap tersimpan)
./lab/lab-ctl.sh down

# ATAU matikan & bersihkan seluruh volume data hingga bersih (docker compose down -v)
./lab/lab-ctl.sh down-clean
```
