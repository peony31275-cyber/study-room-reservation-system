// Independent seats: each VU, a different student, books its own seat of the benchmark room for an
// hour tomorrow, then cancels it, over and over. No two bookings want the same seat or student; they
// share only the room's lock, which is shared. This measures the uncontended booking path: every
// booking should get 201 and every cancellation 200.
import exec from 'k6/execution';
import * as bench from './lib/bench.js';

export const options = bench.options();

export function setup() {
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const index = bench.vuIndex(exec.vu);
  const token = data.tokens[index];
  const booking = bench.book(token, bench.fixture.seats[index], bench.at(0, '14:00'), bench.at(0, '15:00'));
  if (booking.id !== null) {
    bench.cancel(token, booking.id);
  }
}

export function handleSummary(data) {
  return bench.summary(data, 'independent-seats');
}
