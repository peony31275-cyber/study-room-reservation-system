# Benchmarks

Load tests of the booking API with [k6](https://k6.io/) (open source), run against the application
on one machine and the development PostgreSQL from `docker-compose.yml`. They measure how the
booking engine behaves under concurrency on that machine: throughput, latency, how often bookings
conflict, whether anything fails, and where the database connections spend their time. They are
**not** part of the Maven build or CI: a load test on a shared CI runner measures the runner.
Correctness under concurrency is proven by the integration tests instead (`HighConcurrencyBookingIT`,
`ConstrainedResourcesIT` and the others; see the main README), which assert outcomes, never timings.

Recorded results, each with its environment and raw output:

- [`results/2026-11-12-full-pool20`](results/2026-11-12-full-pool20/results.md): every workload at its concurrency levels, with the pool of 20 connections the application ships with.
- [`results/2026-11-12-full-pool10`](results/2026-11-12-full-pool10/results.md): the same with the earlier pool of 10.
- [`results/2026-11-12-pools`](results/2026-11-12-pools/results.md): pool sizes 5, 10, 20 and 40 compared in one session, which made 20 the default.
- [`results/2026-11-12-lock-timeout`](results/2026-11-12-lock-timeout/results.md): the cost of the booking's lock-wait bound, which moved it into the first lock's statement.

The interpretation is in [docs/architecture.md, section 7.12](../docs/architecture.md#712-measured-behavior-step-14).

## The workloads

Each is a k6 script in `k6/`, a constant number of virtual users (VUs) for a fixed duration, every
VU a different student account. "Tomorrow" and the following days are in the library's time zone.

| Script | What every VU does, over and over | What it measures |
|---|---|---|
| `single-seat.js` | Books the same seat for the same hour tomorrow; whoever gets it cancels at once | The contended path: every booking queues on one seat's row lock, and nearly all are refused with 409 `SEAT_ALREADY_RESERVED` |
| `independent-seats.js` | Books its own seat for an hour tomorrow, then cancels it | The uncontended path: no two bookings want the same seat or student; all 201 and 200 |
| `booking-cancellation.js` | Books a random seat among 10 for a random 2-hour slot among 6, holds it up to 100 ms, cancels it | A mix where bookings collide (409) and meet cancellations still in flight |
| `availability.js` | Asks which of the 100 seats are free for a random interval in the next four days | Read-only availability over a room with background reservations |
| `moderate-traffic.js` | A session with 0.5 to 1.5 s of think time between steps: list rooms, check availability, book, list own reservations, cancel | Latency at a load the application should take in its stride, not saturation |

`setup-fixture.js` creates the data once per run, through the API: a temporary room
`TMP-S14-BENCH` (open 08:00 to 22:00) with 100 seats, 100 benchmark students
(`tmp-s14-bench-001@example.test` and on), and 40 "holders" (`tmp-s14-hold-01@example.test` and on),
each holding three background reservations on seats L61 to L100 in the next days, so that the room
isn't empty. The workloads never touch those seats on those days.

## The method

`run-benchmarks.ps1` does everything, in this order:

1. **Checks** that the development database is healthy, that the application is packaged, and that
   no temporary rows of an earlier run are left. It records a fingerprint (an MD5 over every row of
   rooms, seats, amenities and accounts that aren't the benchmark's) and the reservation count.
2. **Records the environment**: CPU, memory, OS, power plan, Java, Docker and its VM, PostgreSQL's
   version and settings, k6, the pool and timeout settings (`environment.json`).
3. **Per pool size**: starts the packaged application with the `dev` profile and that pool size,
   exposing `/actuator/metrics` for the run only (to administrators, like every actuator endpoint
   but health). Creates the fixture through the API on the first one, then warms up the JVM (20 s of
   independent bookings).
4. **Per workload and concurrency level**: one warm-up run (15 s, discarded), then three measured
   runs of 30 s, each followed by 11 s of quiet (PostgreSQL flushes idle connections' statistics
   within 10 s). Around each measured run it reads:
   - from k6: every measured request's outcome and latency, per endpoint;
   - from the application's metrics: connection acquisitions and their wait
     (`hikaricp.connections.acquire`), how long connections were held (`hikaricp.connections.usage`),
     pool timeouts, and the transient database failures the booking retry counted
     (`studyroom.transient.failures`);
   - from `pg_stat_database`: commits, rollbacks, deadlocks, rows inserted and updated;
   - from `pg_stat_activity`, every 100 ms during the run: how many of the application's connections
     are idle, waiting for the application inside a transaction, running, waiting for a lock, or
     waiting for the commit to reach the disk.

   After each run it checks that no benchmark student is left holding an active reservation.
5. **Cleans up** in one transaction, exactly what the run created: the fixture's reservations, its
   100 seats, its room and its 140 accounts, found by the ids and emails it recorded, and only after
   checking that the temporary rows are exactly those. Then it checks that the fingerprint and the
   reservation count are back to what they were.
6. **Writes `results.md`**: per configuration, the median of the three runs and their range.

**What's counted as what.** "ok" is a 2xx. A 409 is a *business conflict*: the request was decided,
and the answer is no. System failures are counted apart: 503 `SERVER_BUSY` (no free database
connection), other 503s (`TEMPORARILY_UNAVAILABLE`: a deadlock the retries didn't settle, or a lock
wait over the bound), 500s, and network errors. Any other 4xx means a script bug, and is reported as
such. Latency is k6's `http_req_duration` of the measured requests: sending, waiting and receiving,
without connection setup (k6 keeps connections alive). Throughput is measured requests divided by
the scenario's duration. Logins happen in `setup()`, before measuring, and aren't counted.

**What these numbers are.** One laptop runs k6, the application and Docker Desktop (whose Linux VM
runs PostgreSQL) at once, so they compete for its CPU, and every database round trip crosses from
Windows into the VM. The numbers compare configurations on this machine, measured the same way, and
show where the time goes. They say nothing about production capacity, where the database would
have its own machine, its own disks, and a network of its own between it and several application
instances.

## Running them

Prerequisites: Docker with the development database (`docker compose up -d --wait`), the demo data
seeded once (the administrator account `admin@example.test` must exist, with the password from
`.env`), the application packaged, and k6 (any recent release; these results used v1.8.2). Port 8080
must be free: the script starts the application itself.

```powershell
# From the repository root
.\mvnw.cmd -f backend\pom.xml package -DskipTests
# k6: winget install k6 --source winget, or the release archive from https://github.com/grafana/k6/releases
.\benchmarks\run-benchmarks.ps1 -K6 k6
# Pool sizes compared, on the workloads that load the database most
.\benchmarks\run-benchmarks.ps1 -K6 k6 -Plan pool -PoolSizes 5,10,20,40
# An application setting compared, here the booking's lock-wait bound switched off
.\benchmarks\run-benchmarks.ps1 -K6 k6 -Plan pool -Variant lock-timeout-off -AppArguments '--studyroom.booking.lock-timeout=0'
# A quick check of the scripts: every workload once, 5 VUs, 5 seconds
.\benchmarks\run-benchmarks.ps1 -K6 k6 -Plan smoke -Repeats 1 -MeasureSeconds 5 -WarmupSeconds 3
```

A full run takes about 30 minutes. Results go to `benchmarks/results/<date-time>/`: `results.md`,
`environment.json`, `after.json` and `raw/` (one JSON file per measured run) are meant to be
committed; `work/` (the application's log, the fixture, k6's own output, the samples) is
git-ignored. `-ReportOnly -OutDir <dir>` writes `results.md` again from those files.

**Safety.** Nothing but the temporary rows is ever written: the administrator account only creates
the temporary room and its seats, and every demo room, seat and account stays exactly as it was,
which the script verifies. The demo password is read from `.env`, the temporary accounts get a
random password for the run, and both reach k6 only through its environment, never its command
line, a file or the output. If a run is interrupted, the cleanup still runs; if it can't, the next
run refuses to start until `-CleanupLeftovers` has deleted the leftovers (room codes `TMP-S14-*`,
accounts `tmp-s14-*@example.test`).
