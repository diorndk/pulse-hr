/**
 * =============================================================================
 * K6 CONCURRENCY TEST: End-of-Month Async Payroll Burst + Distributed Lock!
 * =============================================================================
 * 10 HR admins trigger `POST /api/v1/payroll/runs` concurrently:
 *   - AT MOST 1 request wins the Distributed Lock -> HTTP 202 Accepted (or 201 if async=false).
 *   - Remaining 9 requests fail-closed cleanly -> HTTP 409 (`COMMON_LOCK_BUSY` / `PAY_ALREADY_PROCESSED`).
 *   - ZERO 5xx errors and ZERO duplicate payouts!
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE_URL, buildHeaders, fetchKeycloakToken } from './lib/helpers.js';

const YEAR = Number(__ENV.YEAR || 2026);
const MONTH = Number(__ENV.MONTH || 12);
const EXECUTION_MODE = __ENV.EXECUTION_MODE || 'VIRTUAL_THREADS';

const payrollAcceptedCounter = new Counter('pulsehr_payroll_accepted_total');
const payrollConflictCounter = new Counter('pulsehr_payroll_conflict_total');

export const options = {
  scenarios: {
    concurrent_payroll_trigger: {
      executor: 'per-vu-iterations',
      vus: 10,
      iterations: 1,
      maxDuration: '60s',
    },
  },
  thresholds: {
    pulsehr_payroll_accepted_total: ['count<=1'],
  },
};

export function setup() {
  return { token: fetchKeycloakToken('hr-pulse') };
}

export default function (data) {
  const url = `${BASE_URL}/api/v1/payroll/runs`;
  const payload = JSON.stringify({
    year: YEAR,
    month: MONTH,
    executionMode: EXECUTION_MODE,
  });

  const response = http.post(url, payload, {
    headers: buildHeaders(null, 'payroll-race', data.token),
  });

  if (response.status === 202 || response.status === 201) {
    payrollAcceptedCounter.add(1);
    let body = response.json();
    const runId = body.id;
    const deadline = Date.now() + 45_000;
    while (body.status === 'PROCESSING' && Date.now() < deadline) {
      sleep(0.3);
      const poll = http.get(`${BASE_URL}/api/v1/payroll/runs/${runId}`, {
        headers: buildHeaders(null, 'payroll-poll', data.token),
      });
      if (poll.status === 200) {
        body = poll.json();
      }
    }
    console.log(
      `[WINNER VU=${__VU}] Payroll runId=${runId} status=${body.status} ` +
      `processed=${body.processedCount} durationMs=${body.durationMillis} payout=${body.totalNetPayout}`
    );
  } else if (response.status === 409) {
    payrollConflictCounter.add(1);
  }

  check(response, {
    'response is either 202/201 (winner) or 409 Conflict (blocked by lock/unique constraint)': (r) =>
      [201, 202, 409].includes(r.status),
    'never 500 internal error': (r) => r.status >= 200 && r.status < 500,
  });
}
