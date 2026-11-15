// G. A constant load through a Redis outage the runner stages (it stops or pauses Redis partway
// through the run, and starts it again later, recording when). Each VU, a different student with a
// seat of its own (L1 to L60), asks about the benchmark room (one of four intervals tomorrow), and every
// fifth iteration books its seat and cancels it, so invalidations fall due during the outage too.
// Every availability request is also counted in the 5-second bucket of the run it was sent in, so the
// result shows each phase: Redis healthy, gone (or hanging), back.
import exec from 'k6/execution';
import { fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import * as bench from './lib/bench.js';

export const options = bench.options();

const BUCKET_SECONDS = 5;
const BUCKETS = Math.ceil(bench.DURATION_SECONDS / BUCKET_SECONDS) + 2;
const INTERVALS = [['08:00', '10:00'], ['10:00', '12:00'], ['13:00', '15:00'], ['16:00', '18:00']];

// Declared in the init context, as k6 requires: one latency trend and two counters per bucket.
const bucketLatency = [];
const bucketOk = [];
const bucketFailed = [];
for (let b = 0; b < BUCKETS; b++) {
  bucketLatency.push(new Trend(`bucket_${b}_latency`, true));
  bucketOk.push(new Counter(`bucket_${b}_ok`));
  bucketFailed.push(new Counter(`bucket_${b}_failed`));
}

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
  const [from, to] = INTERVALS[Math.floor(Math.random() * INTERVALS.length)];
  const sent = Date.now();
  const { outcome, ms } = bench.availabilityTimed(token, room, bench.at(0, from), bench.at(0, to));
  const bucket = Math.min(BUCKETS - 1, Math.floor((sent - Date.parse(data.measuredFrom)) / (BUCKET_SECONDS * 1000)));
  bucketLatency[bucket].add(ms);
  (outcome === 'ok' ? bucketOk : bucketFailed)[bucket].add(1);
  if (exec.vu.iterationInScenario % 5 === 4) {
    const booking = bench.book(token, bench.fixture.seats[index], bench.at(0, '19:00'), bench.at(0, '20:00'));
    if (booking.id !== null) {
      bench.cancel(token, booking.id);
    }
  }
}

export function handleSummary(data) {
  const value = (name, stat) => (data.metrics[name] && data.metrics[name].values[stat] !== undefined
    ? data.metrics[name].values[stat] : 0);
  const buckets = [];
  for (let b = 0; b < BUCKETS; b++) {
    buckets.push({
      bucket: b, fromSecond: b * BUCKET_SECONDS, ok: value(`bucket_${b}_ok`, 'count'), failed: value(`bucket_${b}_failed`, 'count'),
      p50: value(`bucket_${b}_latency`, 'med'), p95: value(`bucket_${b}_latency`, 'p(95)'), p99: value(`bucket_${b}_latency`, 'p(99)'),
      max: value(`bucket_${b}_latency`, 'max'),
    });
  }
  return bench.summary(data, 'outage-timeline', { bucketSeconds: BUCKET_SECONDS, buckets });
}
