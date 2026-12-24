// k6 load test for POST /api/v1/reservations.
//
// Two scenarios run one after the other:
//   contention  - VUS users race for the same slot, SLOTS times. Exactly one booking per slot may win
//                 (200); the rest must be refused (409 capacity exceeded or 429 lock busy).
//   throughput  - RATE bookings per second for DURATION, each on its own resource, so there is no
//                 contention: this measures the normal booking path (lock + transaction + outbox).
//
// Tokens are signed here with the same HS256 secret the app uses (JWT_SECRET), so no OAuth login is
// needed. Use a throwaway secret for local runs only.
//
//   k6 run -e BASE_URL=http://localhost:8080 -e JWT_SECRET=... loadtest/reservation.js
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const JWT_SECRET = __ENV.JWT_SECRET;
const VUS = Number(__ENV.VUS || 30);
const SLOTS = Number(__ENV.SLOTS || 20);
const RATE = Number(__ENV.RATE || 50);
const DURATION = __ENV.DURATION || '30s';

if (!JWT_SECRET) throw new Error('JWT_SECRET is required');

const won = new Counter('contention_won');
const refused = new Counter('contention_refused');
const unexpected = new Counter('unexpected_status');
const bookLatency = new Trend('booking_latency', true);

export const options = {
  scenarios: {
    contention: {
      executor: 'per-vu-iterations',
      exec: 'contention',
      vus: VUS,
      iterations: SLOTS,
      maxDuration: '2m',
    },
    throughput: {
      executor: 'constant-arrival-rate',
      exec: 'throughput',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 50,
      maxVUs: 200,
      // after contention, so the two phases don't share the machine
      startTime: __ENV.THROUGHPUT_START || '40s',
      tags: { phase: 'throughput' },
    },
  },
  thresholds: {
    // one winner per slot, never more
    contention_won: [`count==${SLOTS}`],
    unexpected_status: ['count==0'],
    // lock wait is capped at 3 s (tryLock), so a contended request never waits longer than that
    'booking_latency{phase:contention}': ['max<3500'],
    'booking_latency{phase:throughput}': ['p(95)<500'],
    'http_req_failed{phase:throughput}': ['rate<0.01'],
  },
};

// One id for the whole run. Init code runs once per VU, so it is made in setup() and passed to
// every iteration; otherwise each VU would book its own resource and never contend.
export function setup() {
  return { run: __ENV.RUN_ID || `${Date.now()}` };
}

function b64url(s) {
  return encoding.b64encode(s, 'rawurl');
}

function token(memberId) {
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const body = b64url(JSON.stringify({
    sub: `k6-${memberId}@example.com`, memberId, role: 'ROLE_USER', iat: now, exp: now + 3600,
  }));
  const sig = crypto.hmac('sha256', JWT_SECRET, `${header}.${body}`, 'base64rawurl');
  return `${header}.${body}.${sig}`;
}

// 2030-01-01 + n hours: aligned to :00, far from any real booking
function slot(n) {
  const start = new Date(Date.UTC(2030, 0, 1, 0, 0, 0) + n * 3600 * 1000);
  const end = new Date(start.getTime() + 3600 * 1000);
  const fmt = (d) => d.toISOString().slice(0, 19);
  return { startTime: fmt(start), endTime: fmt(end) };
}

function book(run, memberId, resourceItemId, n, tags) {
  const res = http.post(
    `${BASE_URL}/api/v1/reservations`,
    JSON.stringify({ resourceItemId, facilityId: `k6-fac-${run}`, ...slot(n) }),
    {
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token(memberId)}` },
      tags,
      responseCallback: http.expectedStatuses(200, 409, 429),
    },
  );
  bookLatency.add(res.timings.duration, tags);
  return res;
}

export function contention({ run }) {
  const vu = exec.vu.idInTest;
  const n = exec.vu.iterationInScenario; // every VU walks the same slots in order
  const res = book(run, 10000 + vu, `k6-contended-${run}`, n, { phase: 'contention' });
  if (res.status === 200) won.add(1);
  else if (res.status === 409 || res.status === 429) refused.add(1);
  else unexpected.add(1, { status: String(res.status) });
}

export function throughput({ run }) {
  const i = exec.scenario.iterationInTest;
  const res = book(run, 20000 + (i % 1000), `k6-free-${run}-${i}`, 0, { phase: 'throughput' });
  if (!check(res, { 'booked (200)': (r) => r.status === 200 })) {
    unexpected.add(1, { status: String(res.status) });
  }
}
