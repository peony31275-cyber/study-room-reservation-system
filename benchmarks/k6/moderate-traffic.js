// Moderate concurrent traffic: each VU is a student going through a session with think time of
// 0.5 to 1.5 seconds between steps: list rooms, check availability, book a random seat among fifty
// for that hour (tomorrow or the day after), list their reservations, cancel the booking. Not a
// saturation test: it measures latency at a load the application should take in its stride.
import exec from 'k6/execution';
import { sleep } from 'k6';
import * as bench from './lib/bench.js';

export const options = bench.options();

export function setup() {
  return bench.ready(bench.login(bench.students(), bench.password()));
}

function think() {
  sleep(0.5 + Math.random());
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  bench.listRooms(token);
  think();
  const day = Math.floor(Math.random() * 2);
  const start = 8 + Math.floor(Math.random() * 13);
  const from = bench.at(day, bench.hour(start));
  const to = bench.at(day, bench.hour(start + 1));
  bench.availability(token, bench.fixture.room, from, to);
  think();
  const booking = bench.book(token, bench.fixture.seats[10 + Math.floor(Math.random() * 50)], from, to);
  think();
  bench.listMine(token);
  think();
  if (booking.id !== null) {
    bench.cancel(token, booking.id);
  }
  think();
}

export function handleSummary(data) {
  return bench.summary(data, 'moderate-traffic');
}
