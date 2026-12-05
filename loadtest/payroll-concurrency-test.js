/**
 * =============================================================================
 * K6 CONCURRENCY TEST: Simulasi End-of-Month Payroll Burst + Distributed Lock!
 * =============================================================================
 *
 * Cara menjalankan:
 *   # Uji dengan Java 21 Virtual Threads:
 *   k6 run -e YEAR=2026 -e MONTH=11 -e EXECUTION_MODE=VIRTUAL_THREADS loadtest/payroll-concurrency-test.js
 *
 *   # Uji perbandingan dengan Bounded Platform ThreadPoolExecutor:
 *   k6 run -e YEAR=2026 -e MONTH=10 -e EXECUTION_MODE=PLATFORM_THREADS loadtest/payroll-concurrency-test.js
 *
 * SKENARIO YANG DIUJI:
 * 10 HR admin / cron job menembak `POST /api/v1/payroll/runs` untuk bulan yang SAMA pada detik yang SAMA!
 * Yang HARUS terjadi di sistem production-grade:
 *   - TEPAT 1 request menang Distributed Lock -> HTTP 201 Created.
 *   - 9 request lain langsung ditolak bersih -> HTTP 409 Conflict (LOCK_ACQUISITION_FAILED / PAYROLL_ALREADY_PROCESSED).
 *   - ZERO 500 Internal Server Error, ZERO gaji terbayar ganda!
 */

import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, buildHeaders } from './lib/helpers.js';

const YEAR = Number(__ENV.YEAR || 2026);
const MONTH = Number(__ENV.MONTH || 12);
const EXECUTION_MODE = __ENV.EXECUTION_MODE || 'VIRTUAL_THREADS';

const payrollCreatedCounter = new Counter('pulsehr_payroll_created_total');
const payrollConflictCounter = new Counter('pulsehr_payroll_conflict_total');

export const options = {
  scenarios: {
    concurrent_payroll_trigger: {
      // 10 VU menjalankan tepat 1 iterasi secara BERSAMAAN (barrier race condition test!)
      executor: 'per-vu-iterations',
      vus: 10,
      iterations: 1,
      maxDuration: '30s',
    },
  },
  thresholds: {
    // TEPAT 1 run boleh berhasil dibuat untuk 1 periode bulan!
    pulsehr_payroll_created_total: ['count<=1'],
  },
};

export default function () {
  const url = `${BASE_URL}/api/v1/payroll/runs`;
  const payload = JSON.stringify({
    year: YEAR,
    month: MONTH,
    executionMode: EXECUTION_MODE,
  });

  const response = http.post(url, payload, {
    headers: buildHeaders(null, 'payroll-race'),
  });

  if (response.status === 201) {
    payrollCreatedCounter.add(1);
    const body = response.json();
    console.log(
      `[WINNER VU=${__VU}] Payroll runId=${body.id} mode=${body.executionMode} ` +
      `processed=${body.processedCount} durationMs=${body.durationMillis} payout=${body.totalNetPayout}`
    );
  } else if (response.status === 409) {
    payrollConflictCounter.add(1);
  }

  check(response, {
    'response is either 201 Created (winner) or 409 Conflict (blocked by lock/unique constraint)': (r) =>
      r.status === 201 || r.status === 409,
    'never 500 internal error': (r) => r.status < 500,
  });
}
