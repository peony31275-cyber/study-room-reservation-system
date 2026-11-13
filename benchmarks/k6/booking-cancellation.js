// Mixed booking and cancellation: each VU, a different student, books a random seat among ten for a
// random two-hour slot among six tomorrow, holds it for up to 100 ms, and cancels it. Sixty cells for
// the VUs to compete for, so bookings collide often (409 SEAT_ALREADY_RESERVED), and bookings keep
// meeting cancellations still in flight at the exclusion constraint.
import exec from 'k6/execution';
import { sleep } from 'k6';
import * as bench from './lib/bench.js';

export const options = bench.options();

const SEATS = 10;
const STARTS = [8, 10, 12, 14, 16, 18];

export function setup() {
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  const seat = bench.fixture.seats[Math.floor(Math.random() * SEATS)];
  const start = STARTS[Math.floor(Math.random() * STARTS.length)];
  const booking = bench.book(token, seat, bench.at(0, bench.hour(start)), bench.at(0, bench.hour(start + 2)));
  if (booking.id !== null) {
    sleep(Math.random() * 0.1);
    bench.cancel(token, booking.id);
  }
}

export function handleSummary(data) {
  return bench.summary(data, 'booking-cancellation');
}
