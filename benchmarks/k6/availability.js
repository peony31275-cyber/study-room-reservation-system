// Seat availability reads: each VU asks which seats of the 100-seat benchmark room are free for a
// random interval (one or two hours, between 08:00 and 21:00, in the next four days), with no think
// time. The fixture's 120 background reservations sit in that room on days 1 to 3, so the answers
// differ. Read-only: every request should get 200.
import exec from 'k6/execution';
import * as bench from './lib/bench.js';

export const options = bench.options();

export function setup() {
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  const day = Math.floor(Math.random() * 4);
  const start = 8 + Math.floor(Math.random() * 12);
  const hours = 1 + Math.floor(Math.random() * 2);
  bench.availability(token, bench.fixture.room, bench.at(day, bench.hour(start)), bench.at(day, bench.hour(start + hours)));
}

export function handleSummary(data) {
  return bench.summary(data, 'availability');
}
