# What the booking's lock-wait bound costs

Step 14 bounds every lock wait of a booking (`studyroom.booking.lock-timeout`, 2 s; see
docs/architecture.md, section 7.11). The first implementation set it with a statement of its own,
`SELECT set_config('lock_timeout', ?, true)`, before the booking's first lock. These runs measured
what that statement cost, and whether setting the bound inside the first lock's statement instead
(`... WHERE id = ? AND set_config('lock_timeout', ?, true) IS NOT NULL FOR NO KEY UPDATE`) removes
the cost. `--studyroom.booking.lock-timeout=0` (no bound, no statement) is the reference.

Each session ran its two variants back to back, with `run-benchmarks.ps1 -Plan pool -PoolSizes 10`:
three workloads, each warmed up, then three runs of 30 s. The directories hold each session's report,
environment and raw output:

| Directory | Code | Variant |
|---|---|---|
| [`1-separate-statement/`](1-separate-statement/results.md) | the bound set by a statement of its own (before the optimization; its raw files say `default`) | `default` |
| [`1-off/`](1-off/results.md) | the same build | `lock-timeout-off` |
| [`2-in-account-lock/`](2-in-account-lock/results.md) | the bound set by the account lock's statement (the committed code) | `bound-in-account-lock` |
| [`2-off/`](2-off/results.md) | the same build | `lock-timeout-off` |

## Results

Medians of three runs, the range in brackets. Pool 10, the development database, one laptop
(environment in each directory).

| Workload | Session 1: separate statement | Session 1: no bound | Session 2: bound in the account lock | Session 2: no bound |
|---|---|---|---|---|
| Independent seats, 100 VUs: throughput (req/s) | 651.3 [649.3-660.5] | 684.5 [680.3-698.9] | **676.3 [664.4-676.9]** | 678.7 [677.7-692.9] |
| the same: mean connection hold (ms) | 7.16 [7.06-7.19] | 6.78 [6.64-6.83] | **6.88 [6.87-7.01]** | 6.85 [6.70-6.87] |
| the same: p50 / p95 latency (ms) | 151.6 / 190.0 | 144.3 / 177.4 | **147.0 / 177.1** | 146.0 / 178.4 |
| Single seat, 100 VUs: throughput (req/s) | 338.6 [320.5-353.5] | 354.1 [345.7-355.2] | 359.9 [357.1-363.1] | 332.8 [327.4-345.1] |
| Mixed booking and cancellation, 50 VUs: throughput (req/s) | 669.5 [666.7-680.9] | 654.8 [622.6-679.0] | 659.0 [650.7-706.1] | 656.0 [622.3-659.0] |

No run had a 503, a 500, a network error, a pool timeout or a transient database failure.

## Reading them

- **The separate statement cost about 5% on the uncontended path.** Independent seats is the
  workload whose runs vary least (both sessions' runs without a bound agree within 1%). With the
  statement, every booking held its connection 0.38 ms longer, one more round trip from Windows into
  Docker Desktop's VM; with the pool saturated (requests waited about 65 ms for a connection), the
  throughput fell by the same proportion: 651 instead of 685 requests per second, ranges apart.
- **In the account lock's statement, the bound costs nothing measurable:** 676 against 679 requests
  per second, overlapping ranges, and a connection hold 0.03 ms longer. That's the committed code; it
  keeps the bound on every lock wait, the account lock's included (`ConstrainedResourcesIT`).
- **The contended and mixed workloads can't show it.** Their sessions differ by 5 to 8% between runs
  of the *same* build (single seat without a bound: 354 in session 1, 333 in session 2), more than the
  effect, and in session 2 the bounded build even came out ahead. Nothing is attributed to them.
