// A. Repeated availability reads: every VU asks the same question over and over, with no think time:
// which seats of the 100-seat benchmark room are free the day after tomorrow from 10:00 to 12:00, the
// interval 40 of the fixture's background reservations fall in. With caching on, nearly every answer
// is a hit; the entry expires every TTL (15 s) and is computed again once. Read-only: every request
// should get 200.
import exec from 'k6/execution';
import * as bench from './lib/bench.js';

export const options = bench.options();

export function setup() {
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  bench.availability(token, bench.fixture.room, bench.at(1, '10:00'), bench.at(1, '12:00'));
}

export function handleSummary(data) {
  return bench.summary(data, 'availability-hot');
}
