/**
 * =============================================================================
 * K6 SPIKE TEST: Morning 08:00 Attendance Burst (Lab Nginx :8088 Ready)
 * =============================================================================
 * Cara menjalankan di Mini-Production Lab (:8088):
 *   k6 run -e MODE=v2 loadtest/attendance-spike-test.js
 *
 * Jika menjalankan single app lokal tanpa Nginx (`mvn spring-boot:run` di :8080):
 *   k6 run -e BASE_URL=http://localhost:8080 -e EMP_MIN_ID=1 -e EMP_MAX_ID=2 -e MODE=v2 loadtest/attendance-spike-test.js
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import {
  BASE_URL,
  buildHeaders,
  clockInAcceptedRate,
  clockInLatencyMs,
  conflictCounter,
  fetchKeycloakToken,
  randomOfficeCoordinates,
  rateLimitedCounter,
} from './lib/helpers.js';

const MODE = __ENV.MODE || 'v2';
const EMP_MIN_ID = Number(__ENV.EMP_MIN_ID || 1001);
const EMP_MAX_ID = Number(__ENV.EMP_MAX_ID || 21000);

// Mark valid business responses (201, 202, 409 duplicate, 429 rate-limit) as expected HTTP statuses
// so `http_req_failed` genuinely measures network errors (status 0) and 5xx crashes!
http.setResponseCallback(http.expectedStatuses(200, 201, 202, 409, 429));

export const options = {
  scenarios: {
    morning_clock_in_spike: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '5s', target: 10 },
        { duration: '10s', target: 100 },
        { duration: '15s', target: 100 },
        { duration: '5s', target: 0 },
      ],
      gracefulRampDown: '5s',
    },
  },
  thresholds: {
    // Anti-Vacuous-Truth Guard: connection refused (status=0) MUST fail CI immediately!
    checks: ['rate>0.99'],
    http_req_failed: ['rate<0.01'],
    http_req_duration: MODE === 'v2' ? ['p(95)<250', 'p(99)<500'] : ['p(95)<500', 'p(99)<1200'],
    pulsehr_clockin_latency_ms: ['p(95)<250'],
  },
};

export function setup() {
  return { token: fetchKeycloakToken('hr-pulse') };
}

export default function (data) {
  const poolSize = Math.max(1, EMP_MAX_ID - EMP_MIN_ID + 1);
  const employeeId = EMP_MIN_ID + (((__VU * 997) + __ITER) % poolSize);
  const { latitude, longitude } = randomOfficeCoordinates();
  const idempotencyKey = `k6-${MODE}-emp-${employeeId}-vu-${__VU}-iter-${__ITER}`;

  const url = `${BASE_URL}/api/${MODE}/attendance/clock-in`;
  const payload = JSON.stringify({ employeeId, latitude, longitude });

  const response = http.post(url, payload, {
    headers: buildHeaders(idempotencyKey, `spike-${MODE}`, data.token),
    tags: { endpoint: `clock-in-${MODE}` },
  });

  if (response.status > 0) {
    clockInLatencyMs.add(response.timings.duration);
  }

  if (response.status === 429) {
    rateLimitedCounter.add(1);
  } else if (response.status === 409) {
    conflictCounter.add(1);
  }

  const isHealthyResponse = [201, 202, 409, 429].includes(response.status);
  clockInAcceptedRate.add(response.status === 201 || response.status === 202);

  check(response, {
    'connected & no 5xx server crash (status 200..499)': (r) => r.status >= 200 && r.status < 500,
    'expected business status (201/202/409/429)': () => isHealthyResponse,
    'has X-Correlation-Id response header': (r) => Boolean(r.headers['X-Correlation-Id']),
  });

  sleep(0.1);
}
