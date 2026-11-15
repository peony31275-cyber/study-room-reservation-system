// Shared by every workload: settings from the environment, the fixture, the API calls, the metrics
// and the summary. run-benchmarks.ps1 sets the environment; see benchmarks/README.md.
//
// Every measured request is recorded twice: its latency in a Trend per endpoint, and its outcome in
// a Counter per endpoint and outcome. Business conflicts (409) are counted apart from system failures
// (5xx, network errors), and 503s apart from 500s, so a summary never mixes "the seat was taken"
// with "the server failed". Requests made by setup() (logins) aren't measured.
import http from 'k6/http';
import { fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const VUS = Number(__ENV.VUS || 10);
export const DURATION_SECONDS = Number(__ENV.DURATION_SECONDS || 30);

/** The fixture written by setup-fixture.js: ids and emails, never a password or a token. */
export const fixture = __ENV.FIXTURE ? JSON.parse(open(__ENV.FIXTURE)) : null;

/**
 * The next days in the library's time zone (America/Los_Angeles), computed by the runner, with
 * their UTC offset at noon: [{"date": "2026-11-13", "offset": "-08:00"}, ...]. Day 0 is tomorrow.
 */
const DAYS = JSON.parse(__ENV.BENCH_DAYS || '[]');

const ENDPOINTS = ['book', 'cancel', 'availability', 'list', 'rooms'];
const OUTCOMES = ['ok', 'conflict', 'busy', 'unavailable', 'server_error', 'client_error', 'network_error'];
const CONFLICT_CODES = ['SEAT_ALREADY_RESERVED', 'OVERLAPPING_RESERVATION', 'RESERVATION_LIMIT_REACHED', 'OTHER'];

// k6 creates metrics in the init context only, so every one is declared up front.
const latency = {};
const outcomes = {};
for (const endpoint of ENDPOINTS) {
  latency[endpoint] = new Trend(`latency_${endpoint}`, true);
  for (const outcome of OUTCOMES) {
    outcomes[`${endpoint}_${outcome}`] = new Counter(`requests_${endpoint}_${outcome}`);
  }
}
const latencyAll = new Trend('latency_all', true);
const conflicts = {};
for (const code of CONFLICT_CODES) {
  conflicts[code] = new Counter(`conflicts_${code}`);
}
// Read-your-writes checks (checkSeat): how many were made, and how many saw an answer older than a
// change the same VU had just made (a stale read).
const consistencyChecks = new Counter('consistency_checks');
const consistencyStale = new Counter('consistency_stale');

let unexpectedLogged = 0;

/** The k6 options of every workload: a constant number of VUs for a fixed duration. */
export function options() {
  return {
    scenarios: {
      workload: { executor: 'constant-vus', vus: VUS, duration: `${DURATION_SECONDS}s`, gracefulStop: '5s' },
    },
    summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
    setupTimeout: '180s',
  };
}

/** A local time on one of the next days: "2026-11-13T10:00:00-08:00". */
export function at(day, hhmm) {
  const entry = DAYS[day];
  if (!entry) {
    fail(`BENCH_DAYS has no day ${day}`);
  }
  return `${entry.date}T${hhmm}:00${entry.offset}`;
}

/** "09:00" for 9. */
export function hour(h) {
  return `${String(h).padStart(2, '0')}:00`;
}

/** A local time on one of the next days, given in minutes after midnight: slot(0, 570) is 09:30 tomorrow. */
export function slot(day, minutes) {
  return at(day, `${String(Math.floor(minutes / 60)).padStart(2, '0')}:${String(minutes % 60).padStart(2, '0')}`);
}

/** The workload's students: the first VUS benchmark accounts, one per VU. */
export function students() {
  return fixture.students.slice(0, VUS);
}

/** Which account and seat a VU uses: its own, so no two VUs share a student. */
export function vuIndex(vu) {
  return (vu.idInTest - 1) % VUS;
}

// ---- The API ----
// Every call goes to BASE_URL unless it's given another instance's base URL as its last argument.

export function book(token, seatId, start, end, base = BASE_URL) {
  const res = http.post(`${base}/api/v1/reservations`, JSON.stringify({ seatId, startTime: start, endTime: end }),
    params(token, 'book'));
  const outcome = record('book', res);
  return { outcome, id: res.status === 201 ? res.json('id') : null };
}

export function cancel(token, reservationId, base = BASE_URL) {
  return record('cancel', http.del(`${base}/api/v1/reservations/${reservationId}`, null, params(token, 'cancel')));
}

export function availability(token, roomId, start, end, base = BASE_URL) {
  return record('availability', availabilityRequest(token, roomId, start, end, base));
}

// The same, also returning how long the request took: k6's timings.duration, in milliseconds.
export function availabilityTimed(token, roomId, start, end, base = BASE_URL) {
  const res = availabilityRequest(token, roomId, start, end, base);
  return { outcome: record('availability', res), ms: res.timings.duration };
}

function availabilityRequest(token, roomId, start, end, base) {
  const query = `startTime=${encodeURIComponent(start)}&endTime=${encodeURIComponent(end)}`;
  return http.get(`${base}/api/v1/rooms/${roomId}/availability?${query}`, params(token, 'availability'));
}

/**
 * A read-your-writes check, right after the VU's own booking (expectFree false) or cancellation
 * (expectFree true) of seatId: asks for the room's availability, on any instance, and counts the
 * answer as stale if it shows the seat the other way. Each VU has a seat of its own, so nobody else
 * can have changed it in between. The read counts as an ordinary availability request too.
 */
export function checkSeat(token, roomId, start, end, seatId, expectFree, base = BASE_URL) {
  const res = availabilityRequest(token, roomId, start, end, base);
  const outcome = record('availability', res);
  if (outcome !== 'ok') {
    return outcome;
  }
  const free = (res.json('availableSeats') || []).some((seat) => seat.id === seatId);
  consistencyChecks.add(1);
  if (free !== expectFree) {
    consistencyStale.add(1);
    if (unexpectedLogged < 5) {
      unexpectedLogged++;
      console.warn(`stale availability on ${base}: seat ${seatId} shown ${free ? 'free' : 'taken'}`);
    }
  }
  return outcome;
}

/** The active rooms open at least from 09:00 to 21:00, the window the diverse workloads ask about. */
export function roomsOpenNineToNine(token) {
  const res = http.get(`${BASE_URL}/api/v1/rooms?page=0&size=50`, { headers: { Authorization: `Bearer ${token}` },
    tags: { name: 'setup' } });
  if (res.status !== 200) {
    fail(`listing the rooms answered ${res.status}`);
  }
  return res.json('content').filter((room) => room.openingHours.opensAt.slice(0, 5) <= '09:00'
    && room.openingHours.closesAt.slice(0, 5) >= '21:00').map((room) => room.id);
}

export function listMine(token) {
  return record('list', http.get(`${BASE_URL}/api/v1/reservations/my?page=0&size=10`, params(token, 'list')));
}

export function listRooms(token) {
  return record('rooms', http.get(`${BASE_URL}/api/v1/rooms?page=0&size=10`, params(token, 'rooms')));
}

/**
 * The tokens the runner issued for the fixture's students, in their order: BENCH_TOKENS_PARTS JSON
 * arrays in BENCH_TOKENS_0, BENCH_TOKENS_1 and so on (a Windows environment variable holds at most
 * 32,767 characters, fewer than 100 tokens), only ever in k6's environment. Empty if there are none.
 */
function issuedTokens() {
  const tokens = [];
  for (let part = 0; part < Number(__ENV.BENCH_TOKENS_PARTS || 0); part++) {
    const chunk = JSON.parse(__ENV[`BENCH_TOKENS_${part}`]);
    tokens.push(...(Array.isArray(chunk) ? chunk : [chunk]));
  }
  return tokens;
}

/**
 * Logs the accounts in, 25 at a time, and returns their tokens in the same order. Not measured. When
 * the runner has issued the students' tokens already (issuedTokens), they're used instead, and
 * setup() sends no request at all: no login's BCrypt work falls into the run.
 */
export function login(emails, password) {
  if (fixture && emails.length <= fixture.students.length && emails.every((email, n) => email === fixture.students[n])) {
    const issued = issuedTokens();
    if (issued.length >= emails.length) {
      return issued.slice(0, emails.length);
    }
  }
  const tokens = [];
  for (let first = 0; first < emails.length; first += 25) {
    const batch = emails.slice(first, first + 25).map((email) => ['POST', `${BASE_URL}/api/v1/auth/login`,
      JSON.stringify({ email, password }), { headers: { 'Content-Type': 'application/json' }, tags: { name: 'login' } }]);
    http.batch(batch).forEach((res, n) => {
      if (res.status !== 200) {
        fail(`login of ${emails[first + n]} answered ${res.status}`);
      }
      tokens.push(res.json('accessToken'));
    });
  }
  return tokens;
}

export function password() {
  if (!__ENV.BENCH_PASSWORD) {
    fail('BENCH_PASSWORD is not set');
  }
  return __ENV.BENCH_PASSWORD;
}

function params(token, name) {
  return { headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }, tags: { name } };
}

/** The problem's code, for a problem response. */
function problemCode(res) {
  if (res.status < 400 || typeof res.body !== 'string') {
    return null;
  }
  try {
    return JSON.parse(res.body).code || null;
  } catch (notJson) {
    return null;
  }
}

/**
 * ok: 2xx. conflict: 409, a business answer. busy: 503 SERVER_BUSY, no database connection free in
 * time. unavailable: any other 503, such as TEMPORARILY_UNAVAILABLE. server_error: 500 and other 5xx.
 * client_error: any other 4xx, which no workload expects. network_error: no response at all.
 */
function outcomeOf(res) {
  if (res.status === 0) {
    return 'network_error';
  }
  if (res.status >= 200 && res.status < 300) {
    return 'ok';
  }
  if (res.status === 409) {
    return 'conflict';
  }
  if (res.status === 503) {
    return problemCode(res) === 'SERVER_BUSY' ? 'busy' : 'unavailable';
  }
  return res.status >= 500 ? 'server_error' : 'client_error';
}

function record(endpoint, res) {
  const outcome = outcomeOf(res);
  latency[endpoint].add(res.timings.duration);
  latencyAll.add(res.timings.duration);
  outcomes[`${endpoint}_${outcome}`].add(1);
  if (outcome === 'conflict') {
    (conflicts[problemCode(res)] || conflicts.OTHER).add(1);
  } else if (outcome !== 'ok' && unexpectedLogged < 5) {
    unexpectedLogged++;
    console.warn(`${endpoint} answered ${res.status} ${problemCode(res) || res.error || ''}`);
  }
  return outcome;
}

// ---- The summary ----

/**
 * Writes the run's results as JSON to RESULT_FILE, and a short report to stdout. Throughput is
 * measured requests divided by the scenario's duration; latencies are k6's http_req_duration of the
 * measured requests (sending, waiting and receiving, without connection setup), in milliseconds.
 */
export function summary(data, workload, extra = {}) {
  const metrics = data.metrics;
  const value = (name, stat) => (metrics[name] && metrics[name].values[stat] !== undefined ? metrics[name].values[stat] : 0);
  const latencyOf = (name) => ({
    avg: value(name, 'avg'), p50: value(name, 'med'), p90: value(name, 'p(90)'), p95: value(name, 'p(95)'),
    p99: value(name, 'p(99)'), max: value(name, 'max'),
  });
  const totals = {};
  for (const outcome of OUTCOMES) {
    totals[outcome] = 0;
  }
  // A fixed-duration run's own duration; for a run of fixed iterations (DURATION_SECONDS 0), the time it took.
  const seconds = DURATION_SECONDS > 0 ? DURATION_SECONDS : data.state.testRunDurationMs / 1000;
  const endpoints = {};
  let requests = 0;
  for (const endpoint of ENDPOINTS) {
    const count = value(`latency_${endpoint}`, 'count');
    if (!count) {
      continue;
    }
    const counted = {};
    for (const outcome of OUTCOMES) {
      counted[outcome] = value(`requests_${endpoint}_${outcome}`, 'count');
      totals[outcome] += counted[outcome];
    }
    endpoints[endpoint] = {
      requests: count, throughputPerSecond: count / seconds, outcomes: counted, latencyMs: latencyOf(`latency_${endpoint}`),
    };
    requests += count;
  }
  const conflictsByCode = {};
  for (const code of CONFLICT_CODES) {
    conflictsByCode[code] = value(`conflicts_${code}`, 'count');
  }
  const systemFailures = totals.busy + totals.unavailable + totals.server_error + totals.network_error;
  const result = Object.assign({
    workload,
    variant: __ENV.VARIANT || 'default',
    label: __ENV.LABEL || '',
    vus: VUS,
    durationSeconds: DURATION_SECONDS,
    poolSize: Number(__ENV.POOL_SIZE || 0),
    measuredFrom: data.setup_data && data.setup_data.measuredFrom ? data.setup_data.measuredFrom : null,
    testRunDurationMs: data.state.testRunDurationMs,
    requests,
    throughputPerSecond: requests / seconds,
    outcomes: totals,
    conflictsByCode,
    businessConflictRate: requests ? totals.conflict / requests : 0,
    systemFailureRate: requests ? systemFailures / requests : 0,
    unexpectedClientErrorRate: requests ? totals.client_error / requests : 0,
    latencyMs: latencyOf('latency_all'),
    endpoints,
    consistency: { checks: value('consistency_checks', 'count'), stale: value('consistency_stale', 'count') },
  }, extra);
  const report = `${workload} (${result.variant}, ${VUS} VUs, ${DURATION_SECONDS} s, pool ${result.poolSize}): ${requests} requests, `
    + `${result.throughputPerSecond.toFixed(1)}/s, ok ${totals.ok}, 409 ${totals.conflict}, `
    + `503 ${totals.busy + totals.unavailable}, 500 ${totals.server_error}, network ${totals.network_error}, `
    + `p50 ${result.latencyMs.p50.toFixed(1)} ms, p95 ${result.latencyMs.p95.toFixed(1)} ms, p99 ${result.latencyMs.p99.toFixed(1)} ms\n`;
  const files = { stdout: report };
  if (__ENV.RESULT_FILE) {
    files[__ENV.RESULT_FILE] = JSON.stringify(result, null, 2);
  }
  return files;
}

/** What every workload's setup() returns: its tokens, and when measuring began. */
export function ready(tokens) {
  return { tokens, measuredFrom: new Date().toISOString() };
}
