// F. Two application instances sharing PostgreSQL and Redis (BASE_URLS, two base URLs). Each VU, a
// different student with a seat of its own (L1 to L60), has a home instance (alternating by VU): it
// asks READS times on its home instance about the benchmark room tomorrow 10:00-12:00, books its seat
// there, checks on the OTHER instance at once that the seat shows as taken, asks READS times on the
// other instance, cancels there, and checks back home that the seat shows as free. Every answer the
// other instance gives right after a change is a cross-instance read-your-writes check: with caching
// on, an answer cached before the change and not invalidated would show up as stale. There must be none.
import exec from 'k6/execution';
import { fail } from 'k6';
import * as bench from './lib/bench.js';

export const options = bench.options();

const BASES = (__ENV.BASE_URLS || '').split(',').filter((url) => url !== '');
const READS = Number(__ENV.READS || 4);

export function setup() {
  if (BASES.length !== 2) {
    fail('BASE_URLS must name exactly two instances');
  }
  if (bench.VUS > 60) {
    fail('at most 60 VUs: one seat each, among L1 to L60');
  }
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const index = bench.vuIndex(exec.vu);
  const token = data.tokens[index];
  const home = BASES[index % 2];
  const other = BASES[(index + 1) % 2];
  const room = bench.fixture.room;
  const seat = bench.fixture.seats[index];
  const start = bench.at(0, '10:00');
  const end = bench.at(0, '12:00');
  for (let n = 0; n < READS; n++) {
    bench.availability(token, room, start, end, home);
  }
  const booking = bench.book(token, seat, start, end, home);
  if (booking.id === null) {
    return;
  }
  bench.checkSeat(token, room, start, end, seat, false, other);
  for (let n = 0; n < READS; n++) {
    bench.availability(token, room, start, end, other);
  }
  if (bench.cancel(token, booking.id, other) === 'ok') {
    bench.checkSeat(token, room, start, end, seat, true, home);
  }
}

export function handleSummary(data) {
  return bench.summary(data, 'multi-instance', { reads: READS, instances: BASES });
}
