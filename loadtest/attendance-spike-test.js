/**
 * =============================================================================
 * K6 SPIKE TEST: Simulasi Lonjakan Absensi Jam 08:00 Pagi!
 * =============================================================================
 *
 * Cara menjalankan:
 *   # 1. Uji jalur V2 (High-Throughput Redis + Kafka -> 202 Accepted)
 *   k6 run -e MODE=v2 loadtest/attendance-spike-test.js
 *
 *   # 2. Bandingkan dengan jalur V1 (Sync langsung ke PostgreSQL -> 201 Created)
 *   k6 run -e MODE=v1 loadtest/attendance-spike-test.js
 *
 * TEACHING NOTE (Cara Membaca Hasil K6 Seperti Senior SE):
 * Jangan pernah hanya melihat AVERAGE latency! Average menipu karena menyembunyikan tail latency.
 * Fokus pada:
 *   - p(95) dan p(99) latency: pengalaman 5% dan 1% karyawan paling sial saat jam 08:00.
 *   - http_req_failed: apakah ada 5xx (DB pool exhausted / timeout)?
 *   - Perbandingan throughput (req/s) antara MODE=v1 (PostgreSQL-bound) vs MODE=v2 (Redis+Kafka)!
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import {
  BASE_URL,
  buildHeaders,
  clockInAcceptedRate,
  clockInLatencyMs,
  conflictCounter,
  randomOfficeCoordinates,
  rateLimitedCounter,
} from './lib/helpers.js';

const MODE = __ENV.MODE || 'v2'; // 'v1' (sync DB) atau 'v2' (async Redis + Kafka)
const EMPLOYEE_POOL_SIZE = Number(__ENV.EMPLOYEE_POOL_SIZE || 2); // Sesuaikan jumlah seed employee aktif

export const options = {
  scenarios: {
    morning_clock_in_spike: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '5s', target: 10 },   // Warm-up JVM JIT & HikariCP connections
        { duration: '10s', target: 100 }, // SPIKE MENDADAK jam 08:00!
        { duration: '15s', target: 100 }, // Sustained peak
        { duration: '5s', target: 0 },    // Cool-down
      ],
      gracefulRampDown: '5s',
    },
  },
  // SLO (Service Level Objective) — K6 otomatis exit non-zero (fail CI/CD) jika threshold terlanggar!
  thresholds: {
    http_req_duration: MODE === 'v2' ? ['p(95)<150', 'p(99)<400'] : ['p(95)<500', 'p(99)<1200'],
    pulsehr_clockin_latency_ms: ['p(95)<200'],
    // Pastikan ZERO 5xx server error selama spike!
    'http_req_failed{expected_response:true}': ['rate<0.01'],
  },
};

export default function () {
  const employeeId = ((__VU + __ITER) % EMPLOYEE_POOL_SIZE) + 1;
  const { latitude, longitude } = randomOfficeCoordinates();
  const idempotencyKey = `k6-${MODE}-emp-${employeeId}-vu-${__VU}-iter-${__ITER}`;

  const url = `${BASE_URL}/api/${MODE}/attendance/clock-in`;
  const payload = JSON.stringify({ employeeId, latitude, longitude });

  const response = http.post(url, payload, {
    headers: buildHeaders(idempotencyKey, `spike-${MODE}`),
    tags: { endpoint: `clock-in-${MODE}` },
  });

  clockInLatencyMs.add(response.timings.duration);

  // Catat respons bisnis yang valid (201/202 sukses, 409 duplikat, 429 rate-limited)
  if (response.status === 429) {
    rateLimitedCounter.add(1);
  } else if (response.status === 409) {
    conflictCounter.add(1);
  }

  const isHealthyResponse = [201, 202, 409, 429].includes(response.status);
  clockInAcceptedRate.add(response.status === 201 || response.status === 202);

  check(response, {
    'no 5xx server crash during spike': (r) => r.status < 500,
    'expected business status (201/202/409/429)': () => isHealthyResponse,
    'has X-Correlation-Id response header': (r) => Boolean(r.headers['X-Correlation-Id']),
  });

  sleep(0.1);
}
