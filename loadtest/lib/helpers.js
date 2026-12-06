/**
 * =============================================================================
 * PulseHR K6 Load Testing Helpers (JavaScript ES6 Module)
 * =============================================================================
 *
 * TEACHING NOTE (Advanced JavaScript — Event Loop & Concurrency Model vs Java):
 * 1. Di Node.js (JavaScript):
 *    - JS berjalan pada 1 main thread dengan Event Loop (Call Stack -> Microtask Queue [Promises]
 *      -> Macrotask Queue [setTimeout, I/O callbacks]).
 *    - Concurrency dicapai lewat non-blocking async I/O (`async/await`, `Promise.all`, `Promise.allSettled`),
 *      BUKAN spawning OS threads. CPU-heavy loop akan memblokir seluruh Event Loop!
 * 2. Di K6 (Goja JS Engine):
 *    - Setiap Virtual User (VU) berjalan di goroutine terpisah dengan JS runtime independen.
 *    - Kode di luar `export default function()` disebut **Init Context** (dijalankan sekali per VU
 *      untuk memuat modul & mendefinisikan `options` — JANGAN taruh HTTP call di sini!).
 * 3. Perbandingan dengan Java 21 Virtual Threads:
 *    - Java 21 Virtual Threads memberi skalabilitas concurrency setara Event Loop JS / Go goroutines,
 *      TETAPI kamu tetap bisa menulis kode synchronous linear yang mudah dibaca & di-debug stack trace-nya!
 */

import http from 'k6/http';
import { Counter, Rate, Trend } from 'k6/metrics';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8088';
export const KEYCLOAK_TOKEN_URL =
  __ENV.KEYCLOAK_TOKEN_URL || 'http://localhost:8180/realms/pulsehr/protocol/openid-connect/token';
export const KEYCLOAK_CLIENT_ID = __ENV.KEYCLOAK_CLIENT_ID || 'pulsehr-postman';

// Custom business metrics untuk membedakan latensi & error bisnis vs error sistem (5xx)
export const clockInLatencyMs = new Trend('pulsehr_clockin_latency_ms', true);
export const clockInAcceptedRate = new Rate('pulsehr_clockin_accepted_rate');
export const rateLimitedCounter = new Counter('pulsehr_rate_limited_total');
export const conflictCounter = new Counter('pulsehr_conflict_total');

/**
 * Mengambil RS256 JWT access token dari Keycloak via Direct Access Grant.
 */
export function fetchKeycloakToken(username, password = 'password123') {
  const res = http.post(
    KEYCLOAK_TOKEN_URL,
    {
      grant_type: 'password',
      client_id: KEYCLOAK_CLIENT_ID,
      username,
      password,
    },
    { headers: { 'Content-Type': 'application/x-www-form-urlencoded' } }
  );

  if (res.status !== 200) {
    throw new Error(`Keycloak login failed for user=${username}: status=${res.status} body=${res.body}`);
  }
  return res.json('access_token');
}

/**
 * Menghasilkan header standar dengan Correlation ID (untuk tracing di log Spring Boot),
 * opsional Bearer JWT token, dan Idempotency-Key yang unik per percobaan.
 */
export function buildHeaders(idempotencyKey = null, correlationPrefix = 'k6', bearerToken = null) {
  const headers = {
    'Content-Type': 'application/json',
    'X-Correlation-Id': `${correlationPrefix}-${__VU}-${__ITER}-${Date.now()}`,
  };
  if (idempotencyKey) {
    headers['Idempotency-Key'] = idempotencyKey;
  }
  if (bearerToken) {
    headers.Authorization = `Bearer ${bearerToken}`;
  }
  return headers;
}

/**
 * Koordinat valid di sekitar kantor Jakarta Pusat (dalam radius < 100m dari -6.200000, 106.816666).
 * Menggunakan sedikit jitter acak untuk menyimulasikan GPS ponsel karyawan nyata.
 */
export function randomOfficeCoordinates() {
  const jitterLat = (Math.random() - 0.5) * 0.0008; // ~ +/- 44 meter
  const jitterLon = (Math.random() - 0.5) * 0.0008;
  return {
    latitude: Number((-6.2 + jitterLat).toFixed(6)),
    longitude: Number((106.816666 + jitterLon).toFixed(6)),
  };
}
