// Cold and warm passes: a fixed list of questions, each asked exactly once per pass, by VUS VUs
// sharing the list: every room of PASS_ROOMS (ids, from the runner) on each of the next five days, at
// eight fixed intervals between 09:00 and 21:00. Run right after the cache was emptied, every answer
// is a miss (the cold path); run again within the TTL, every answer is a hit (the warm path); with
// caching off, every answer is PostgreSQL's. PASS names the pass in the result. DURATION_SECONDS is
// 0: the pass takes as long as it takes, and throughput is measured over that.
import exec from 'k6/execution';
import { fail } from 'k6';
import * as bench from './lib/bench.js';

const ROOMS = (__ENV.PASS_ROOMS || '').split(',').filter((id) => id !== '').map(Number);
const INTERVALS = [[540, 600], [600, 660], [660, 780], [780, 840], [840, 960], [960, 1020], [1020, 1140], [1140, 1260]];
const QUESTIONS = [];
for (const room of ROOMS) {
  for (let day = 0; day < 5; day++) {
    for (const [from, to] of INTERVALS) {
      QUESTIONS.push([room, day, from, to]);
    }
  }
}

export const options = {
  scenarios: {
    pass: { executor: 'shared-iterations', vus: bench.VUS, iterations: Math.max(QUESTIONS.length, 1), maxDuration: '120s' },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
  setupTimeout: '180s',
};

export function setup() {
  if (QUESTIONS.length === 0) {
    fail('PASS_ROOMS is empty');
  }
  return bench.ready(bench.login(bench.students(), bench.password()));
}

export default function (data) {
  const token = data.tokens[bench.vuIndex(exec.vu)];
  const [room, day, from, to] = QUESTIONS[exec.scenario.iterationInTest];
  bench.availability(token, room, bench.slot(day, from), bench.slot(day, to));
}

export function handleSummary(data) {
  return bench.summary(data, 'availability-passes', { pass: __ENV.PASS || '', questions: QUESTIONS.length });
}
