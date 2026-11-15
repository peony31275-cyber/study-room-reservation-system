// C. Mixed reads, bookings and cancellations: each VU, a different student with a seat of its own
// (L1 to L60 of the benchmark room), asks READS times (default 4) which seats are free tomorrow from
// 10:00 to 12:00, books its seat for that interval, checks that the seat now shows as taken, asks READS
// times more, cancels, and checks that the seat shows as free again: about 83 % reads. Every booking
// and cancellation changes the answer everyone is reading, so with caching on each one invalidates
// it: this measures what invalidation costs a cache under writes. A stale answer right after the VU's
// own change is counted (consistency.stale); there must be none. No two VUs want the same seat.
import exec from 'k6/execution';
import { fail } from 'k6';
import * as bench from './lib/bench.js';

export const options = bench.options();

const READS = Number(__ENV.READS || 4);

export function setup() {
  if (bench.VUS > 60) {
    fail('at most 60 VUs: one seat each, among L1 to L60');
  }
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const index = bench.vuIndex(exec.vu);
  const token = data.tokens[index];
  const room = bench.fixture.room;
  const seat = bench.fixture.seats[index];
  const start = bench.at(0, '10:00');
  const end = bench.at(0, '12:00');
  for (let n = 0; n < READS; n++) {
    bench.availability(token, room, start, end);
  }
  const booking = bench.book(token, seat, start, end);
  if (booking.id === null) {
    return;
  }
  bench.checkSeat(token, room, start, end, seat, false);
  for (let n = 0; n < READS; n++) {
    bench.availability(token, room, start, end);
  }
  if (bench.cancel(token, booking.id) === 'ok') {
    bench.checkSeat(token, room, start, end, seat, true);
  }
}

export function handleSummary(data) {
  return bench.summary(data, 'mixed-reads-bookings', { reads: READS });
}
