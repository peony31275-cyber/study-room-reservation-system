// Single-seat contention: every VU, each a different student, books the same seat for the same hour
// tomorrow, over and over; whoever gets it cancels it at once, so the seat keeps changing hands.
// Every booking queues on the one seat's row lock: this measures how fast the database decides a
// contended seat, nearly always with 409 SEAT_ALREADY_RESERVED.
import exec from 'k6/execution';
import * as bench from './lib/bench.js';

export const options = bench.options();

export function setup() {
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  const booking = bench.book(token, bench.fixture.seats[0], bench.at(0, '10:00'), bench.at(0, '11:00'));
  if (booking.id !== null) {
    bench.cancel(token, booking.id);
  }
}

export function handleSummary(data) {
  return bench.summary(data, 'single-seat');
}
