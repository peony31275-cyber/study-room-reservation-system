// Creates the benchmark's temporary data through the API, once per benchmark session, and writes
// what it created to FIXTURE_OUT as JSON: ids and emails, never a password or a token. run-benchmarks.ps1
// deletes all of it afterwards, by these ids and prefixes. Demo rooms, seats and accounts are never
// touched: the administrator account is used only to create the new room and its seats.
//
//   - a room, ROOM_CODE (default TMP-S14-BENCH), open 08:00 to 22:00, with 100 seats L1 to L100;
//   - STUDENTS accounts (default 100) for the workloads: <EMAIL_PREFIX>-bench-001@example.test, ...;
//   - HOLDERS accounts (default 40), <EMAIL_PREFIX>-hold-01@example.test, ..., each holding three
//     background reservations on seats L61 to L100, on days 1 to 3, so that the room isn't empty.
//
// Environment: BASE_URL, FIXTURE_OUT, BENCH_DAYS, BENCH_PASSWORD (for the new accounts), ADMIN_EMAIL and
// ADMIN_PASSWORD (an administrator's login), EMAIL_PREFIX, ROOM_CODE.
import http from 'k6/http';
import { fail } from 'k6';
import * as bench from './lib/bench.js';

export const options = { vus: 1, iterations: 1, setupTimeout: '300s' };

const ROOM_CODE = __ENV.ROOM_CODE || 'TMP-S14-BENCH';
const PREFIX = __ENV.EMAIL_PREFIX || 'tmp-s14';
const STUDENTS = Number(__ENV.STUDENTS || 100);
const HOLDERS = Number(__ENV.HOLDERS || 40);
const SEATS = 100;

function json(token) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  return { headers, tags: { name: 'fixture' } };
}

function expect(res, status, what) {
  if (res.status !== status) {
    fail(`${what} answered ${res.status}: ${res.body}`);
  }
  return res;
}

function register(emails, name) {
  for (let first = 0; first < emails.length; first += 20) {
    const batch = emails.slice(first, first + 20).map((email, n) => ['POST', `${bench.BASE_URL}/api/v1/auth/register`,
      JSON.stringify({ email, password: bench.password(), fullName: `${name} ${first + n + 1}` }), json(null)]);
    http.batch(batch).forEach((res, n) => expect(res, 201, `registering ${emails[first + n]}`));
  }
}

export function setup() {
  const [admin] = bench.login([__ENV.ADMIN_EMAIL], __ENV.ADMIN_PASSWORD);
  const room = expect(http.post(`${bench.BASE_URL}/api/v1/admin/rooms`, JSON.stringify({
    code: ROOM_CODE, name: 'Benchmark Room (temporary)', floor: 1, roomType: 'QUIET',
    description: 'Created by benchmarks/run-benchmarks.ps1 and deleted when its run ends.',
    openingHours: { opensAt: '08:00', closesAt: '22:00' },
  }), json(admin)), 201, 'creating the room').json('id');
  const labels = [];
  for (let n = 1; n <= SEATS; n++) {
    labels.push({ label: `L${n}` });
  }
  const seats = expect(http.post(`${bench.BASE_URL}/api/v1/admin/rooms/${room}/seats`, JSON.stringify({ seats: labels }),
    json(admin)), 201, 'adding seats').json('#.id');

  const students = [];
  for (let n = 1; n <= STUDENTS; n++) {
    students.push(`${PREFIX}-bench-${String(n).padStart(3, '0')}@example.test`);
  }
  const holders = [];
  for (let n = 1; n <= HOLDERS; n++) {
    holders.push(`${PREFIX}-hold-${String(n).padStart(2, '0')}@example.test`);
  }
  register(students, 'Benchmark Student');
  register(holders, 'Benchmark Holder');

  // Background reservations: each holder holds its quota, on its own seat among L61 to L100.
  const tokens = bench.login(holders, bench.password());
  const backgroundSlots = [[1, '10:00', '12:00'], [2, '13:00', '15:00'], [3, '16:00', '18:00']];
  let background = 0;
  tokens.forEach((token, n) => {
    for (const [day, start, end] of backgroundSlots) {
      const res = http.post(`${bench.BASE_URL}/api/v1/reservations`, JSON.stringify({
        seatId: seats[60 + (n % 40)], startTime: bench.at(day, start), endTime: bench.at(day, end),
      }), json(token));
      expect(res, 201, `a background reservation of ${holders[n]}`);
      background++;
    }
  });
  return { room, roomCode: ROOM_CODE, seats, students, holders, backgroundReservations: background,
    createdAt: new Date().toISOString() };
}

export default function () {
  // Everything happens in setup(), whose result handleSummary writes out.
}

export function handleSummary(data) {
  const created = data.setup_data;
  if (!created || !__ENV.FIXTURE_OUT) {
    return { stdout: 'No fixture was created.\n' };
  }
  return {
    [__ENV.FIXTURE_OUT]: JSON.stringify(created, null, 2),
    stdout: `Fixture: room ${created.roomCode} (${created.room}), ${created.seats.length} seats, `
      + `${created.students.length} students, ${created.holders.length} holders, `
      + `${created.backgroundReservations} background reservations\n`,
  };
}
