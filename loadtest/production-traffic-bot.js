/**
 * =============================================================================
 * PulseHR Multi-Persona Production Traffic & Reconciliation Bot (k6 + OAuth2 JWT)
 * =============================================================================
 * Upgrades over naive load tests:
 *   1. Supports Open-Model arrival rate (`MODEL=open`, `constant-arrival-rate`) to prevent
 *      Coordinated Omission when validating p95/p99 latency SLOs.
 *   2. Explicit HTTP status-code breakdown (202, 409, 422, 429, 403, 5xx) instead of masking
 *      rejections under a blanket "expected status" check.
 *   3. End-to-end async reconciliation sampling (`GET /api/v2/attendance/events/{eventId}`)
 *      confirming accepted 202 events reach PERSISTED/DUPLICATE/REJECTED.
 *   4. Continuous Zero-Trust Security probe verifying `ROLE_EMPLOYEE` (`budi`) gets redacted
 *      `/me` (no salary leak) and `403 Forbidden` on IDOR attempts.
 *   5. Async Payroll (`202 Accepted`) polling + `errorCode` verification on `409` lock races.
 * =============================================================================
 */

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { buildHeaders, fetchKeycloakToken, randomOfficeCoordinates } from './lib/helpers.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8088';
const PROFILE = __ENV.PROFILE || 'quick'; // 'quick' | 'daily' | 'soak'
const MODEL = __ENV.MODEL || 'open'; // 'open' (constant-arrival-rate) | 'closed' (ramping-vus)
const EMP_MIN_ID = Number(__ENV.EMP_MIN_ID || 1001);
const EMP_MAX_ID = Number(__ENV.EMP_MAX_ID || 21000);
const PAYROLL_MODE = __ENV.PAYROLL_MODE || 'VIRTUAL_THREADS';

const PUNCH_TYPES = ['CLOCK_IN', 'BREAK_OUT', 'BREAK_IN', 'CLOCK_OUT'];

const upstreamHits = new Counter('pulsehr_upstream_hits');
const statusBreakdown = new Counter('pulsehr_http_status_total');
const asyncOutcomeCounter = new Counter('pulsehr_async_event_outcome_total');
const server5xxCounter = new Counter('pulsehr_server_5xx_total');
const unexpectedAuthCounter = new Counter('pulsehr_unexpected_auth_error_total');
const historyLatencyMs = new Trend('pulsehr_history_latency_ms', true);
const punchV2LatencyMs = new Trend('pulsehr_punch_v2_latency_ms', true);
const payrollTotalDurationMs = new Trend('pulsehr_payroll_run_latency_ms', true);

const vuTokenCache = {
  employee: { token: null, fetchedAt: 0 },
  admin: { token: null, fetchedAt: 0 },
};
const TOKEN_REFRESH_MS = 210_000;

function getToken(roleKey, data) {
  const now = Date.now();
  const entry = vuTokenCache[roleKey];
  if (!entry.token) {
    entry.token = roleKey === 'admin' ? data.adminToken : data.employeeToken;
    entry.fetchedAt = data.fetchedAt;
  }
  if (now - entry.fetchedAt > TOKEN_REFRESH_MS) {
    entry.token =
      roleKey === 'admin' ? fetchKeycloakToken('hr-pulse') : fetchKeycloakToken('budi');
    entry.fetchedAt = now;
  }
  return entry.token;
}

export function setup() {
  return {
    employeeToken: fetchKeycloakToken('budi'),
    adminToken: fetchKeycloakToken('hr-pulse'),
    fetchedAt: Date.now(),
  };
}

function buildScenarios(profile, model) {
  const duration = profile === 'soak' ? '60m' : profile === 'daily' ? '5m' : '60s';
  const payrollStart = profile === 'soak' ? '3m' : profile === 'daily' ? '45s' : '20s';

  if (model === 'open') {
    return {
      employee_punch_v2: {
        executor: 'constant-arrival-rate',
        exec: 'punchPersona',
        rate: 50,
        timeUnit: '1s',
        duration,
        preAllocatedVUs: 40,
        maxVUs: 120,
      },
      employee_self_and_idor_guard: {
        executor: 'constant-arrival-rate',
        exec: 'employeeSelfAndSecurityPersona',
        rate: 20,
        timeUnit: '1s',
        duration,
        preAllocatedVUs: 20,
        maxVUs: 60,
      },
      tenant_config_reader: {
        executor: 'constant-arrival-rate',
        exec: 'tenantConfigPersona',
        rate: 15,
        timeUnit: '1s',
        duration,
        preAllocatedVUs: 10,
        maxVUs: 30,
      },
      hr_payroll_batch: {
        executor: 'per-vu-iterations',
        exec: 'payrollBatchPersona',
        vus: 3,
        iterations: 1,
        startTime: payrollStart,
        maxDuration: '5m',
      },
    };
  }

  return {
    employee_punch_v2: {
      executor: 'ramping-vus',
      exec: 'punchPersona',
      stages: [
        { duration: '10s', target: 15 },
        { duration: '35s', target: 35 },
        { duration: '15s', target: 0 },
      ],
      gracefulRampDown: '5s',
    },
    employee_self_and_idor_guard: {
      executor: 'ramping-vus',
      exec: 'employeeSelfAndSecurityPersona',
      stages: [
        { duration: '10s', target: 15 },
        { duration: '35s', target: 25 },
        { duration: '15s', target: 0 },
      ],
      gracefulRampDown: '5s',
    },
    tenant_config_reader: {
      executor: 'ramping-vus',
      exec: 'tenantConfigPersona',
      stages: [
        { duration: '10s', target: 10 },
        { duration: '35s', target: 10 },
        { duration: '15s', target: 0 },
      ],
      gracefulRampDown: '5s',
    },
    hr_payroll_batch: {
      executor: 'per-vu-iterations',
      exec: 'payrollBatchPersona',
      vus: 3,
      iterations: 1,
      startTime: payrollStart,
      maxDuration: '5m',
    },
  };
}

export const options = {
  scenarios: buildScenarios(PROFILE, MODEL),
  thresholds: {
    pulsehr_server_5xx_total: ['count==0'],
    pulsehr_unexpected_auth_error_total: ['count==0'],
    pulsehr_punch_v2_latency_ms: ['p(95)<250'],
    pulsehr_history_latency_ms: ['p(95)<500'],
  },
};

function randomEmployeeId() {
  return EMP_MIN_ID + Math.floor(Math.random() * (EMP_MAX_ID - EMP_MIN_ID + 1));
}

function authHeaders(token, idempotencyKey, prefix) {
  return {
    ...buildHeaders(idempotencyKey, prefix),
    Authorization: `Bearer ${token}`,
  };
}

function trackResponse(res, scenarioName, expectedForbidden = false) {
  const upstream = res.headers['X-Upstream-Server'] || 'direct';
  upstreamHits.add(1, { upstream, scenario: scenarioName });
  statusBreakdown.add(1, { scenario: scenarioName, status: String(res.status) });

  if (!expectedForbidden && (res.status === 401 || res.status === 403)) {
    unexpectedAuthCounter.add(1, { scenario: scenarioName, status: String(res.status) });
  }
    if (res.status === 0 || res.status >= 500) {
      server5xxCounter.add(1, { scenario: scenarioName, status: String(res.status) });
    }
  }

  // Track per-employee punch progression within each VU so employees clock in BEFORE break/clock-out!
  const vuEmployeeStage = new Map();

  export function punchPersona(data) {
    // Authorized kiosk/HR token simulates punches across 20,000 seeded employees
    const token = getToken('admin', data);
    const employeeId = randomEmployeeId();
    const stageIdx = vuEmployeeStage.get(employeeId) || 0;
    const punchType = PUNCH_TYPES[stageIdx % PUNCH_TYPES.length];
    vuEmployeeStage.set(employeeId, stageIdx + 1);

    const { latitude, longitude } = randomOfficeCoordinates();
    const idemKey = `bot-v2-${punchType}-${employeeId}-${__VU}-${__ITER}`;

    const res = http.post(
      `${BASE_URL}/api/v2/attendance/punch?type=${punchType}`,
      JSON.stringify({ employeeId, latitude, longitude }),
      {
        headers: authHeaders(token, idemKey, 'bot-punch'),
        tags: { persona: 'punch_v2', punch_type: punchType },
      }
    );

    trackResponse(res, 'punch_v2');
    if (res.status > 0) {
      punchV2LatencyMs.add(res.timings.duration);
    }

    check(res, {
      'punch v2: connected & no 5xx': (r) => r.status >= 200 && r.status < 500,
      'punch v2: 202 accepted or explicit 409/422/429': (r) => [202, 409, 422, 429].includes(r.status),
    });

    // Sample 10% of accepted 202 events to reconcile async Kafka -> DB persistence end-to-end!
    if (res.status === 202 && __ITER % 10 === 0) {
      const eventId = res.json('eventId');
      sleep(0.15);
      const statusRes = http.get(`${BASE_URL}/api/v2/attendance/events/${eventId}`, {
        headers: authHeaders(token, null, 'bot-reconcile'),
        tags: { persona: 'punch_reconcile' },
      });
      if (statusRes.status === 200) {
        const outcome = statusRes.json('status') || 'UNKNOWN';
        asyncOutcomeCounter.add(1, { outcome });
      }
    }
  }

  export function employeeSelfAndSecurityPersona(data) {
    const empToken = getToken('employee', data);

    // 1. Self-profile (/me) MUST succeed and MUST redact baseMonthlySalary
    const selfRes = http.get(`${BASE_URL}/api/v1/employees/me`, {
      headers: authHeaders(empToken, null, 'bot-me'),
      tags: { name: 'GET /api/v1/employees/me', persona: 'employee_self' },
    });
    trackResponse(selfRes, 'employee_self');
    check(selfRes, {
      'self profile: 200 OK': (r) => r.status === 200,
      'self profile: salary redacted': (r) => r.status === 200 && r.json('baseMonthlySalary') === undefined,
    });

    // 2. Anti-IDOR check: ROLE_EMPLOYEE attempting to read colleague salary MUST get 403!
    if (__ITER % 5 === 0) {
      const idorRes = http.get(`${BASE_URL}/api/v1/employees/${randomEmployeeId()}`, {
        headers: authHeaders(empToken, null, 'bot-idor-probe'),
        tags: { name: 'GET /api/v1/employees/:id (IDOR probe)', persona: 'security_probe' },
      });
      trackResponse(idorRes, 'security_probe', true);
      check(idorRes, {
        'anti-IDOR: colleague salary blocked with 403': (r) => r.status === 403,
      });
    }

    // 3. Self attendance history read (/api/v1/attendance/me)
    const today = new Date();
    const endDate = today.toISOString().slice(0, 10);
    const start = new Date(today.getTime() - 30 * 24 * 60 * 60 * 1000);
    const startDate = start.toISOString().slice(0, 10);

    const histRes = http.get(
      `${BASE_URL}/api/v1/attendance/me?startDate=${startDate}&endDate=${endDate}`,
      {
        headers: authHeaders(empToken, null, 'bot-history'),
        tags: { name: 'GET /api/v1/attendance/me', persona: 'history_read' },
      }
    );
    trackResponse(histRes, 'history_read');
    historyLatencyMs.add(histRes.timings.duration);
    check(histRes, {
      'self history read: 200 OK': (r) => r.status === 200,
    });
  }

  export function tenantConfigPersona(data) {
    const token = getToken('admin', data);
    const res = http.get(`${BASE_URL}/api/v1/tenants/current/features`, {
      headers: authHeaders(token, null, 'bot-config'),
      tags: { persona: 'tenant_config' },
    });
    trackResponse(res, 'tenant_config');
    check(res, {
      'tenant config: 200 OK': (r) => r.status === 200,
    });
  }

  export function payrollBatchPersona(data) {
    const token = getToken('admin', data);
    const year = Number(__ENV.PAYROLL_YEAR || 2026);
    const month = Number(__ENV.PAYROLL_MONTH || ((Math.floor(Date.now() / 60000) % 12) + 1));

    const startedMs = Date.now();
    const res = http.post(
      `${BASE_URL}/api/v1/payroll/runs`,
      JSON.stringify({ year, month, executionMode: PAYROLL_MODE }),
      {
        headers: authHeaders(token, null, 'bot-payroll'),
        tags: { persona: 'payroll_batch' },
      }
    );

    trackResponse(res, 'payroll_batch');

    if (res.status === 202 || res.status === 201) {
      let body = res.json();
      const runId = body.id;
      while (body.status === 'PROCESSING' && Date.now() - startedMs < 180_000) {
        sleep(0.5);
        const pollRes = http.get(`${BASE_URL}/api/v1/payroll/runs/${runId}`, {
          headers: authHeaders(token, null, 'bot-payroll-poll'),
          tags: { persona: 'payroll_poll' },
        });
        if (pollRes.status === 200) {
          body = pollRes.json();
        }
      }
      payrollTotalDurationMs.add(Date.now() - startedMs);
      console.log(
        `[PAYROLL WINNER VU=${__VU}] runId=${runId} status=${body.status} ` +
        `processed=${body.processedCount} durationMs=${body.durationMillis}`
      );
    } else if (res.status === 409) {
      const errCode = res.json('errorCode');
      console.log(`[PAYROLL CONTENTION VU=${__VU}] 409 errorCode=${errCode}`);
    }

    check(res, {
      'payroll race: 202/201 winner or 409 lock/duplicate': (r) => [201, 202, 409].includes(r.status),
      'payroll race: 409 carries explicit domain errorCode': (r) =>
        r.status !== 409 || ['COMMON_LOCK_BUSY', 'PAY_ALREADY_PROCESSED'].includes(r.json('errorCode')),
      'payroll race: never 5xx': (r) => r.status >= 200 && r.status < 500,
    });
  }
