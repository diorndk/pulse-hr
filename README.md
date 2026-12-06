# PulseHR — Production-Grade HR Attendance & Payroll Engine

Aplikasi referensi lengkap (**Java 21 + Spring Boot 3.4 + PostgreSQL + Redis + Apache Kafka + Hibernate/JPA + Resilience4j + Micrometer + K6**) yang dirancang sebagai lab pembelajaran intensif **7 Hari** untuk persiapan interview **Senior Software Engineer**.

> Mulai dari **[LEARNING_GUIDE.md](./LEARNING_GUIDE.md)** untuk urutan baca Hari 1 sampai Hari 7 lengkap dengan daftar file, perintah eksperimen, dan kunci jawaban interview Senior SE!

---

## Arsitektur Sistem

```
                           [ K6 Load Test / Mobile Client ]
                                         │
                   ┌─────────────────────┴─────────────────────┐
                   ▼                                           ▼
     POST /api/v1/attendance/clock-in            POST /api/v2/attendance/clock-in
       (Sync Path — Strong Consistency)           (High-Throughput Spike Path <30ms)
                   │                                           │
                   │                                 1. Redis Lua Rate Limiter
                   │                                 2. Redis Atomic Idempotency (SET NX EX)
                   │                                 3. Redis Cache-Aside + Single-Flight Lock
                   │                                    + Resilience4j Circuit Breaker
                   │                                 4. Strategy Validation Policies (in-memory)
                   ▼                                 5. Kafka Producer (key = employeeId) -> 202 Accepted
            [ PostgreSQL 17 ]                                  │
         • UNIQUE (emp, work_date)                             ▼
         • @Version Optimistic Lock              [ Kafka: attendance.clock-in.v1 (6 partitions) ]
         • SELECT FOR UPDATE (clock-out)                       │
         • Outbox Events table                                 ▼
                   ▲                            AttendanceEventConsumer (Idempotent via processed_events)
                   │                               + Exponential Backoff Retry -> .dlt (Dead Letter Topic)
                   │
     POST /api/v1/payroll/runs (End-of-Month Batch Engine)
       1. Redis Distributed Lock (SET NX PX + Owner-Verified Lua Unlock)
       2. TX 1: Bulk JOIN FETCH Employees + Monthly Attendance (Zero N+1)
       3. Parallel Engine: CompletableFuture (Platform ThreadPool vs Java 21 Virtual Threads)
          + Semaphore Backpressure + AtomicInteger + Partial Failure Isolation
       4. TX 2: Batch Save PayrollItems + Finalize Run + OutboxEvent (Atomic!)
       5. OutboxRelayScheduler -> Kafka: payroll.completed.v1
```

---

## Quick Start

### 1. Jalankan Seluruh Test Suite (Unit, Slice, JPA N+1, Real Multithreaded Concurrency, Redis, Kafka, Payroll)
Tidak butuh Docker! Semua test berjalan mandiri dalam beberapa detik:
```bash
mvn test
```

### 2. Jalankan Full Stack Lokal (PostgreSQL 17 + Redis 8 + Apache Kafka 3.8 KRaft)
```bash
docker compose up -d
mvn spring-boot:run
```

### 3. Uji Endpoint Utama
```bash
# V1 Sync Clock-In (PostgreSQL)
curl -X POST http://localhost:8080/api/v1/attendance/clock-in \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: sync-emp1-day1" \
  -d '{"employeeId": 1, "latitude": -6.200000, "longitude": 106.816666}'

# V2 High-Throughput Async Clock-In (Redis + Kafka -> 202 Accepted)
curl -X POST http://localhost:8080/api/v2/attendance/clock-in \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: async-emp2-day1" \
  -d '{"employeeId": 2, "latitude": -6.200000, "longitude": 106.816666}'

# V1 Clock-Out (Pessimistic Write Lock SELECT FOR UPDATE)
curl -X POST http://localhost:8080/api/v1/attendance/clock-out \
  -H "Content-Type: application/json" \
  -d '{"employeeId": 1, "latitude": -6.200000, "longitude": 106.816666}'

# Trigger Monthly Payroll (bandingkan VIRTUAL_THREADS vs PLATFORM_THREADS)
curl -X POST http://localhost:8080/api/v1/payroll/runs \
  -H "Content-Type: application/json" \
  -d '{"year": 2026, "month": 12, "executionMode": "VIRTUAL_THREADS"}'

# Cek Prometheus Metrics & Health
curl http://localhost:8080/actuator/health
curl http://localhost:8080/actuator/prometheus | grep pulsehr
```

### 4. Jalankan K6 Load Tests
```bash
k6 run -e MODE=v2 loadtest/attendance-spike-test.js
k6 run -e YEAR=2026 -e MONTH=11 -e EXECUTION_MODE=VIRTUAL_THREADS loadtest/payroll-concurrency-test.js
```
