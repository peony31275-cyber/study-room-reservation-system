// B. Diverse availability reads: each request asks about a random room among those open from 09:00
// to 21:00 (the ten demo rooms and the benchmark room), a random day of the next five, and a random
// interval of 30 minutes to 2 hours on the slot grid within those hours: 450 intervals a room, so
// about 5,000 different questions. A key is a hit only if someone asked the same question within the
// TTL, so the hit rate depends on the request rate; this is the lower-hit-rate case. Read-only: every
// request should get 200. Demo rooms are only read, never changed.
import exec from 'k6/execution';
import * as bench from './lib/bench.js';

export const options = bench.options();

const FIRST = 9 * 60;   // 09:00
const SLOTS = 24;       // half-hour slots from 09:00 to 21:00

export function setup() {
  const tokens = bench.login(bench.students(), bench.password());
  return Object.assign(bench.ready(tokens), { rooms: bench.roomsOpenNineToNine(tokens[0]) });
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  const room = data.rooms[Math.floor(Math.random() * data.rooms.length)];
  const day = Math.floor(Math.random() * 5);
  const length = 1 + Math.floor(Math.random() * 4);
  const first = Math.floor(Math.random() * (SLOTS - length + 1));
  bench.availability(token, room, bench.slot(day, FIRST + 30 * first), bench.slot(day, FIRST + 30 * (first + length)));
}

export function handleSummary(data) {
  return bench.summary(data, 'availability-diverse');
}
