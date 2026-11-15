# Redis availability cache: benchmarks and analysis

Phase 3, Step 17. What the optional Redis cache of seat availability (Step 16,
[architecture §9.2](../architecture.md#92-the-redis-cache-implemented-in-step-16)) does to
throughput, latency and PostgreSQL's load, and how it behaves when Redis is slow, hung or gone:
measured with caching off and on, on one machine, the same way. Then what was changed because of it.

Every figure here comes from a recorded run, committed with its environment and raw output:

| Results | What | Build |
|---|---|---|
| [`2026-11-13-cache`](../../benchmarks/results/2026-11-13-cache/results.md) | Every experiment, 103 measured runs, 3.75 million requests | Step 16's invalidation (jar `14515b84…`) |
| [`2026-11-13-cache-overhead-before`](../../benchmarks/results/2026-11-13-cache-overhead-before/results.md) | The invalidation's cost again, right before ↓ | Step 16's invalidation (the same jar) |
| [`2026-11-13-cache-overhead-after`](../../benchmarks/results/2026-11-13-cache-overhead-after/results.md) | The same, with the invalidation after the connection's release | Step 17 (jar `41cf0899…`) |
| [`2026-11-13-cache-step17`](../../benchmarks/results/2026-11-13-cache-step17/results.md) | Contention, the outage and two instances, again | Step 17, with Redis's new entrypoint |

Each figure below is the **median of three measured rounds, with their range in brackets**. A
difference whose ranges overlap isn't claimed.

## Summary

- **Repeated reads get much faster.** One question asked over and over (workload A): 84 % more
  throughput at 1 VU, 141 % to 146 % more at 50 and 100 VUs, p99 latency 45 % to 59 % lower, and the
  availability query reaches PostgreSQL only once per TTL.
- **Diverse reads too, once traffic is high enough.** About 4,950 different questions (B): 39 % more
  throughput at 10 VUs with a 77 % hit rate, 77 % more at 50 VUs with 86 %. The misses are slower
  than without a cache, so at 10 VUs p95 and p99 are 9 % and 14 % *higher*; at 50 VUs every
  percentile is lower.
- **Reads among frequent writes:** 47 % more throughput (C, 83 % reads), although every booking and
  cancellation invalidates the room and the hit rate is only 2.7 %: concurrent misses share one query,
  and that is what cuts PostgreSQL's availability queries by 86 %.
- **PostgreSQL's load per request falls**: availability queries by 77 % to 100 %, rows read by 74 % to
  99.8 %, PostgreSQL CPU by 45 % to 72 %. Its transactions only halve at best, because every
  authenticated request still reads its account (§10.6 of the architecture).
- **Writes pay for the invalidation.** A seat everyone wants (D): no measurable difference. Every
  request a booking or cancellation (E): 6.8 % less throughput with Step 16's code, and 40 % less with
  Redis 20 ms slower than normal, because each invalidation's Redis round trip held a database
  connection the saturated pool needed. **Step 17 moves the invalidation after the connection's
  release** (still before the response). Measured back to back with Step 16's build: with Redis
  slow, a write-only load's throughput rises 64 % (it then keeps 87 % to 91 % of caching off's instead
  of 52 % to 55 %), and with Redis normal the cost falls from 10 % to 21 % to 5 % to 9 % (the
  comparable rounds, section 13.3).
- **Redis failing costs little and breaks nothing.** Stopped or hung, every request was still
  answered (0 failures in 711,215 requests through six outages), at the throughput of caching off;
  caching resumed 1.4 to 1.5 s after Redis came back from a pause, and 2.7 to 3.0 s after a restart.
- **No stale answer in any check**: 142,402 read-your-writes checks (a VU reading its own
  booking or cancellation at once, on the same instance or the other one): 0 stale. No 500, no 503,
  no unexpected status in 3.75 million requests.

## 1. Test environment

One laptop runs everything at once: k6, the application, and Docker Desktop's Linux VM with
PostgreSQL and Redis from `docker-compose.yml`. They compete for its CPU, so the numbers compare
caching off and on **on this machine, measured the same way**; they aren't a capacity figure.

- **Two application instances, side by side**, from the same jar, identical but for one setting:
  caching off on port 8080, caching on on port 8081. Both: the `dev` profile, a HikariCP pool of 20
  (connection timeout 5 s), the lifecycle job off (no background writes), a fixed 256 MB heap
  (`-Xms256m -Xmx256m`), the metrics endpoint exposed to administrators for the run. With caching on:
  TTL 15 s, Redis command timeout 250 ms, connect timeout 500 ms, circuit-breaker backoff 1 s. Only one
  instance is under load at a time. The multi-instance experiment starts two of one mode instead
  (8081 and 8082, or 8080 and 8083), never four JVMs at once.
- **Every round trip crosses into Docker's VM.** The JVM runs on Windows, PostgreSQL and Redis in the
  VM, behind Docker Desktop's port forwarding. A Redis `MGET` costs the application 0.7 ms at 1 VU and
  3 to 4 ms at 50 VUs, while Redis itself spends about 2 µs on it (its `commandstats`). The Windows
  timer ran at 1 ms (in one run 0.5 ms; recorded per run), and latencies cluster on whole
  milliseconds as a result; k6's own clock resolves far below that (a 0.8 ms local request measured as
  0.8205 ms).
- **Background applications stayed open**, as on any developer machine: the editor and its Java
  language server, a browser, a chat client. Free memory ranged from 0.6 to 1.7 GB between runs; it
  and the timer resolution are recorded with every run.

## 2. Hardware

| | |
|---|---|
| CPU | AMD Ryzen 7 5800U, 8 cores, 16 threads |
| Memory | 15.3 GB; Docker's VM: 7.4 GiB and 16 CPUs |
| Power | High performance plan, on AC power, sleep off |
| Disk | The laptop's internal SSD; PostgreSQL's data on the WSL 2 VM's virtual disk |

## 3. Software versions

| Component | Version and settings |
|---|---|
| OS | Windows 10 (10.0.19045), 64-bit; Docker Desktop with WSL 2 (kernel 6.18.58.1) |
| Docker | 29.9.3 |
| Java | Temurin 21.0.13 |
| Application | Spring Boot 4.1.2: Spring Framework 7.0.10, Hibernate 7.4.13, HikariCP 7.0.2, Lettuce 7.5.2 |
| PostgreSQL | 18.6 (`postgres:18.6-alpine`): `shared_buffers` 160 MB, `synchronous_commit` on, `wal_sync_method` fdatasync, `work_mem` 4 MB, `max_connections` 100 |
| Redis | 8.10.3 (`redis:8.10.3-alpine`): `maxmemory` 128 MB, `allkeys-lru`, no snapshots, no AOF |
| k6 | v1.8.2 (windows/amd64) |

## 4. Dataset size

- **Demo data**, seeded once and only read: 10 active rooms, 120 active seats, 11 accounts, no
  reservations. Its fingerprint (an MD5 over every row of rooms, seats, amenities and accounts) was
  the same after every session as before.
- **The benchmark fixture**, created through the API at the start of each session and deleted at the
  end: room `TMP-S17-BENCH` (open 08:00 to 22:00) with 100 seats, 100 benchmark students, and 40
  "holders" with 120 background reservations on seats L61 to L100 over the next days, 40 of them in
  the hot interval.
- **Questions**: the hot workload asks one; the passes 440 (11 rooms, 5 days, 8 intervals); the diverse
  workload draws from about 4,950 (11 rooms, 5 days, 90 intervals on the 30-minute grid). With caching
  on, Redis held up to 4,700 entries (10.3 MB) in the diverse runs and 1.6 MB otherwise.
- **Churn**: every booking is cancelled again, so the reservation table grows during a session: 509,158
  rows by the end of the full run, all but 120 cancelled. Cancelled rows are outside the partial GiST
  index the availability query reads (`V3__create_reservation.sql`), so they cost it nothing but dead
  index entries until autovacuum removes them, on both modes alike.

## 5. Benchmark commands and method

```powershell
# From the repository root: the application packaged, PostgreSQL and Redis running
.\mvnw.cmd -f backend\pom.xml package -DskipTests
docker compose up -d --wait
docker compose up -d --wait redis            # needs STUDYROOM_REDIS_PASSWORD in .env

# Everything (about 95 minutes), as recorded in 2026-11-13-cache
.\benchmarks\run-cache-benchmarks.ps1 -K6 C:\tools\k6\k6.exe -OutDir benchmarks\results\2026-11-13-cache

# Two builds back to back, as in the -overhead-before and -overhead-after results
.\benchmarks\run-cache-benchmarks.ps1 -K6 k6 -Only overhead -Jar target\before-release-first.jar -OutDir benchmarks\results\2026-11-13-cache-overhead-before
.\benchmarks\run-cache-benchmarks.ps1 -K6 k6 -Only overhead -OutDir benchmarks\results\2026-11-13-cache-overhead-after

# A quick check of every experiment (5 VUs, 5-second runs); results.md again from recorded files
.\benchmarks\run-cache-benchmarks.ps1 -K6 k6 -Plan smoke
.\benchmarks\run-cache-benchmarks.ps1 -ReportOnly -OutDir benchmarks\results\2026-11-13-cache
```

**Method** (`benchmarks/run-cache-benchmarks.ps1`, described in
[benchmarks/README.md](../../benchmarks/README.md#the-cache-benchmarks-step-17)):

- **Per experiment and concurrency**: a 15-second warm-up of each instance (discarded), then three
  rounds of 30-second measured runs, caching off and on back to back, in ABBA order across rounds
  (off then on, on then off, off then on), each followed by 11 s of quiet. Before every run with
  caching on, the cache is emptied (cold), or emptied and primed with one request (warm, for the hot
  workload).
- **The workloads** (k6, `benchmarks/k6/`, no think time, every VU a different student):

  | | Script | Every VU, over and over | VUs |
  |---|---|---|---|
  | A | `availability-hot.js` | the same question as everyone (100-seat room, 10:00 to 12:00) | 1, 10, 50, 100 |
  | B | `availability-diverse.js` | one of about 4,950 questions at random | 10, 50 |
  | | `availability-passes.js` | 440 fixed questions shared out, each once per pass | 10 |
  | C | `mixed-reads-bookings.js` | 4 reads, books its own seat, checks it shows taken, 4 reads, cancels, checks it shows free | 50 |
  | D | `single-seat.js` | books the one seat everyone wants; the winner cancels | 50 |
  | E | `independent-seats.js` | books its own seat, cancels it | 50 |
  | F | `multi-instance.js` | as C, with a home instance and the other: book on one, check and read on the other, cancel there, check back home | 50 (two instances) |
  | G | `outage-timeline.js` | reads, and every fifth iteration a booking and its cancellation, while Redis is stopped (or paused) from 30 % to 60 % of a 100-second run | 20 |

- **Measured per run**: from k6, every request's outcome and latency (`http_req_duration`, without
  connection setup), per endpoint; from the application's metrics, cache lookups by result, the
  availability queries that reached PostgreSQL (`studyroom.availability.queries`), invalidations by
  outcome, the after-commit invalidation's duration (`studyroom.cache.availability.after-commit`),
  Redis errors, the Redis client's `MGET` and `SET` times, connection acquisitions, their wait and
  hold (`hikaricp.connections.*`), GC pauses, and the pool's active and pending connections every
  500 ms; from PostgreSQL, `pg_stat_database` and `pg_stat_activity` every 100 ms; from Redis, `INFO`
  stats, commandstats and memory; the CPU time of the PostgreSQL and Redis containers (their cgroups),
  of the JVMs and of k6.
- **Definitions.** Throughput: measured requests ÷ 30 s. Hit rate: hits ÷ (hits + misses + coalesced
  misses); fallbacks (Redis unusable) are counted apart. "PG queries/request": availability lookups
  that reached PostgreSQL (three SQL statements each) ÷ measured requests. A 409 is a decided booking
  ("no"), not a failure; 503s, 500s, network errors and unexpected statuses would be failures, and
  there were none.

## 6. Cache OFF results

| Workload | VUs | req/s | p50 ms | p95 ms | p99 ms | Mean ms |
|---|---|---|---|---|---|---|
| A, hot | 1 | 168.2 [162.2-169.8] | 5.47 [5.41-5.80] | 7.47 [7.47-8.12] | 9.33 [8.79-10.01] | 5.78 |
| A, hot | 10 | 851.1 [798.1-871.1] | 11.00 [11.00-12.00] | 14.08 [14.00-15.62] | 17.01 [16.00-18.40] | 11.49 |
| A, hot | 50 | 1049.6 [941.9-1080.1] | 46.00 [44.94-51.00] | 66.13 [63.84-74.89] | 80.00 [78.23-94.58] | 47.27 |
| A, hot | 100 | 1126.2 [1083.9-1167.7] | 86.00 [84.00-89.01] | 131.45 [125.99-139.21] | 166.99 [158.20-174.40] | 88.50 |
| B, diverse | 10 | 983.4 [974.6-996.4] | 10.00 [10.00-10.00] | 12.00 [12.00-12.00] | 14.00 [13.00-14.00] | 9.90 |
| B, diverse | 50 | 1317.6 [1316.6-1331.8] | 37.00 [36.81-37.00] | 50.15 [50.00-51.00] | 60.00 [59.56-61.00] | 37.58 |
| C, mixed | 50 | 1112.4 [1091.2-1112.8] | 44.00 [44.00-44.99] | 62.00 [61.99-63.04] | 74.34 [74.00-76.00] | 44.97 |
| D, contention | 50 | 351.1 [349.6-357.1] | 143.31 [139.00-143.46] | 165.89 [164.00-171.00] | 179.52 [179.32-184.08] | 142.54 |
| E, independent | 50 | 946.8 [940.6-954.7] | 51.98 [51.59-51.99] | 71.00 [68.99-71.06] | 86.00 [80.95-86.01] | 52.55 |

Without the cache the machine levels off at about 1,100 availability requests per second: from 50 to
100 VUs, throughput grows 7 % and latency doubles. The pool is saturated from 50 VUs on (19.2 of 20
connections busy on average, up to 30 requests waiting, a mean wait of 13 ms per checkout at 50 VUs
and 35 ms at 100), PostgreSQL uses 3 of the VM's cores and the JVM 3.3 to 3.5. D is bound by its one
seat's row lock (a connection is held 28 ms on average, and 94 % of the requests get 409
`SEAT_ALREADY_RESERVED`, as designed).

## 7. Cache ON results

| Workload | VUs | req/s | p50 ms | p95 ms | p99 ms | Mean ms | Hit % |
|---|---|---|---|---|---|---|---|
| A, hot | 1 | 310.1 [302.5-318.8] | 3.15 [2.83-3.18] | 4.00 [3.83-4.32] | 5.10 [4.80-5.18] | 3.10 | 100.0 |
| A, hot | 10 | 1618.4 [1586.4-1645.7] | 6.00 [6.00-6.00] | 8.00 [7.45-8.00] | 9.00 [8.59-9.63] | 5.94 | 100.0 |
| A, hot | 50 | 2576.7 [2519.8-2606.3] | 18.25 [18.00-18.99] | 26.41 [26.31-27.53] | 33.13 [32.27-33.72] | 18.95 | 99.9 |
| A, hot | 100 | 2709.0 [2705.4-2711.7] | 35.99 [35.68-36.00] | 59.01 [59.00-59.15] | 76.31 [75.48-77.00] | 36.49 | 99.8 |
| B, diverse | 10 | 1363.6 [1300.2-1369.2] | 6.00 [6.00-6.00] | 13.06 [13.00-14.00] | 16.00 [15.00-16.77] | 7.06 | 77.0 [76.0-77.1] |
| B, diverse | 50 | 2330.2 [2327.4-2362.0] | 18.00 [18.00-18.00] | 41.00 [40.96-42.00] | 50.00 [49.00-51.00] | 20.98 | 85.8 [85.8-86.0] |
| C, mixed | 50 | 1631.6 [1607.6-1699.6] | 29.52 [28.23-30.00] | 46.00 [45.00-47.00] | 54.32 [54.27-57.00] | 30.40 | 2.7 [1.8-4.7] |
| D, contention | 50 | 355.8 [354.7-358.1] | 139.62 [139.00-140.00] | 165.00 [162.00-173.04] | 180.50 [174.79-204.37] | 140.62 | (no reads) |
| E, independent | 50 | 882.5 [873.1-888.3] | 55.99 [55.31-56.01] | 75.00 [74.00-76.00] | 89.00 [86.65-89.26] | 56.41 | (no reads) |

What the cache did in each, per run (medians):

| Workload | VUs | Hits | Misses | Coalesced | Invalidations | Redis `MGET` ms | After-commit ms | Redis memory |
|---|---|---|---|---|---|---|---|---|
| A | 1 | 9,301 | 2 | 0 | 0 | 0.74 | - | 1.6 MB |
| A | 50 | 77,201 | 2 | 98 | 0 | 4.07 | - | 1.6 MB |
| A | 100 | 81,069 | 2 | 154 | 0 | 3.87 | - | 1.6 MB |
| B | 10 | 31,493 | 9,398 | 14 | 0 | 1.27 | - | 9.9 MB |
| B | 50 | 59,954 | 9,868 | 77 | 0 | 3.38 | - | 10.3 MB |
| C | 50 | 1,114 | 5,677 | 34,048 | 8,158 | 3.16 | 3.14 | 1.6 MB |
| D | 50 | 0 | 0 | 0 | 642 | - | 1.05 | 1.6 MB |
| E | 50 | 0 | 0 | 0 | 26,474 | - | 2.09 | 1.6 MB |

- **A, the hot key**: two misses per 30-second run, one per TTL; everything else is a hit. The cache
  moves the ceiling from about 1,100 to about 2,700 requests per second, where the JVM becomes the
  limit (4.3 to 4.4 cores; PostgreSQL down to 2.1).
- **B, diverse keys**: the hit rate depends on how often each question comes back within the TTL, so
  on the request rate: 77 % at about 1,360 requests per second, 86 % at 2,330 (a 5-second smoke run
  at 5 VUs saw 26 %, and caching on was slower then). A miss costs more than no cache at all, a Redis
  round trip before PostgreSQL and one after; at 10 VUs that shows in the tail (p95 13 ms against 12,
  p99 16 against 14), while the median and throughput improve. At 50 VUs, where PostgreSQL and the
  pool are saturated without the cache, every percentile is lower with it.
- **C, mixed**: 8,158 invalidations per run keep replacing the room's generation, so almost no read
  finds a current entry (2.7 % hits). The saving comes from **concurrent misses sharing one query**:
  34,048 of the 40,800 reads per run waited for another request's query instead of running their
  own, which cut the availability queries from 27,800 to 5,700 per run.
- **Correctness with caching on** is in section 13.4: read-your-writes checks, the booking tests
  run again with caching on, and the bounds on staleness.

## 8. Cold-cache and warm-cache results

Every question of a fixed list (440: 11 rooms, 5 days, 8 intervals) asked exactly once per pass, by
10 VUs; three rounds of four passes: caching off, then with caching on a cold pass right after the
cache was emptied (every answer a miss) and a warm pass with the same questions within the TTL (every
answer a hit), then caching off again.

| Pass | p50 ms | p95 ms | p99 ms | Mean ms | Server-side mean ms | Availability queries |
|---|---|---|---|---|---|---|
| Caching off | 10.00 [9.00-10.00] | 11.89 [10.00-12.00] | 13.62 [11.00-16.08] | 9.95 [8.95-10.11] | 9.59 | 440 |
| Cold (all misses) | 12.00 [11.03-12.00] | 14.00 [14.00-15.00] | 15.37 [14.01-16.37] | 12.09 [11.55-12.49] | 11.72 | 440 |
| Warm (all hits) | 5.99 [5.31-6.00] | 7.00 [6.42-7.61] | 7.47 [6.80-10.93] | 5.52 [5.38-5.79] | 5.15 | 0 |
| Caching off, again | 9.00 [8.38-11.20] | 12.00 [10.00-16.00] | 13.00 [10.68-19.00] | 9.23 [8.47-11.83] | 8.86 | 440 |

A cold lookup costs about 2.1 ms more than no cache (the mean: 12.09 against 9.95; two Redis round
trips, about 1 ms each here, and a generation started per room), a warm one 4.4 ms less (44 % lower).
So the cache pays for itself once an answer is read about once more within its TTL; workload B shows
where real traffic falls. The second caching-off pass, which asks the same questions again, is no
faster than the first beyond the noise: PostgreSQL's own buffers were warm from the start.

## 9. Mixed-workload results

### 9.1 Reads, bookings and cancellations (C), and writes only (D, E)

| Workload, 50 VUs | req/s off → on | Booking p50 ms off → on | Read p50 ms off → on | Conn. wait ms off → on | Read-your-writes checks, stale |
|---|---|---|---|---|---|
| C, mixed (83 % reads) | 1112.4 → 1631.6 (+46.7 %) | 53.0 → 43.4 | 43.0 → 28.0 | 12.7 → 3.8 | 24,694 with caching on, 0 |
| D, one seat | 351.1 → 355.8 (ranges overlap) | 143.6 → 140.0 | - | 42.2 → 41.6 | - |
| E, independent | 946.8 → 882.5 (−6.8 %) | 55.0 → 59.0 | - | 15.1 → 16.2 | - |

The reads of C get cheaper, and so do its writes: with the cache answering most of the reads'
questions (by hit or shared miss), the pool has connections to spare for bookings (the mean wait for
one falls from 12.7 to 3.8 ms). D is all lock waits either way. E is where the cache only costs: every
request is a booking or cancellation, each invalidates the room, and section 13 shows why that cost
6.8 % of the throughput, and what was done about it.

### 9.2 Two instances sharing PostgreSQL and Redis (F)

Two JVMs of one mode at a time, started for the experiment, in blocks off (round 1), on (1, 2), off
(2, 3), on (3), so neither mode always ran first after a start.

| Mode | req/s | p50 ms | p95 ms | p99 ms | Hit % | PG queries/request | Checks, stale |
|---|---|---|---|---|---|---|---|
| Off | 1054.0 [1013.2-1228.8] | 43.39 [39.00-44.00] | 78.45 [58.18-86.36] | 107.91 [69.98-122.83] | - | 0.833 | 16,480, 0 |
| On | 1416.8 [1334.8-1756.8] | 30.39 [24.99-34.00] | 68.78 [54.85-68.96] | 99.75 [67.76-111.93] | 29.4 [15.8-39.5] | 0.106 [0.090-0.131] | 22,542, 0 |

Every check here reads on the *other* instance right after a change (a booking on one, its check on
the other; a cancellation on the other, its check back home): an answer cached before the change and
not invalidated would show up as stale. None did, in 39,022 checks. Each instance hit what the other
had cached (hits split 5,154 / 5,267 in round 1). The two-instance runs vary more than any other
experiment (two JVMs warming up per block, on one CPU), so only the PostgreSQL reduction (87 %) and the
direction of the throughput gain are firm; the latency ranges overlap.

With Step 17's build (invalidation after the connection's release), in its own session
([`2026-11-13-cache-step17`](../../benchmarks/results/2026-11-13-cache-step17/results.md)):

| Mode | req/s | p50 ms | p95 ms | p99 ms | Hit % | PG queries/request | Checks, stale |
|---|---|---|---|---|---|---|---|
| Off | 1115.2 [1076.4-1309.6] | 41.85 [36.79-43.32] | 69.76 [54.02-72.89] | 94.75 [64.05-97.73] | - | 0.833 | 17,506, 0 |
| On | 1440.0 [1328.4-1915.2] | 32.00 [22.00-33.80] | 60.33 [52.80-69.82] | 83.47 [64.98-102.48] | 20.0 [11.7-46.0] | 0.123 [0.080-0.144] | 23,418, 0 |

The same picture: PostgreSQL's availability queries 85 % fewer, the throughput higher in the median
(+29 %) with overlapping ranges, and 0 stale answers in 40,924 more cross-instance checks with the
invalidation after the connection's release.

## 10. Redis outage results

A constant load of 20 VUs for 100 s; Redis stopped (`docker compose stop redis`) or paused (`docker
pause`, a Redis that hangs) from 30 s to 60 s, three rounds each, plus a control with caching off.
Availability requests, the median of the 5-second buckets in each phase:

| Run | Before (5-25 s): per 5 s, p50 | During (40-55 s): per 5 s, p50, max | After (70-95 s): per 5 s, p50 | Failed | Caching back |
|---|---|---|---|---|---|
| Stopped, round 1 | 4,590, 9.0 ms | 3,538, 17.5 ms, 48.7 ms | 4,388, 10.0 ms | 0 | 3.0 s after the restart |
| Stopped, round 2 | 4,799, 9.0 ms | 3,567, 17.0 ms, 52.3 ms | 4,529, 9.5 ms | 0 | 2.8 s |
| Stopped, round 3 | 4,745, 9.0 ms | 3,532, 17.5 ms, 46.3 ms | 4,564, 9.0 ms | 0 | 2.7 s |
| Paused, round 1 | 4,502, 10.0 ms | 3,333, 18.5 ms, 288.0 ms | 4,474, 10.0 ms | 0 | 1.4 s after the resume |
| Paused, round 2 | 4,829, 9.0 ms | 3,543, 17.0 ms, 283.0 ms | 4,590, 9.0 ms | 0 | 1.5 s |
| Paused, round 3 | 4,800, 9.0 ms | 3,505, 17.0 ms, 284.8 ms | 4,521, 9.5 ms | 0 | 1.5 s |
| Caching off, Redis stopped (control) | 3,746, 16.0 ms | 3,572, 17.0 ms, 108.0 ms | 3,540, 17.0 ms | 0 | - |

- **Nothing failed.** 711,215 requests through six outages, every one answered with the right
  seats; bookings and cancellations went on, their invalidations deferred (8,100 to 8,600 per run)
  and applied once Redis answered again.
- **During the outage the caching instance performs like caching off**: every lookup falls back to
  PostgreSQL (3,500 requests per 5 s, p50 17 ms, as the control).
- **A hung Redis costs a bounded wait, rarely.** The first command after the pause, and one probe per
  second after it (the breaker's backoff), waits out the 250 ms command timeout: hence maxima of 283 to
  288 ms in each bucket of the pause, while p99 stays at 26 to 28 ms. 43 Redis errors per run.
- **Recovery is quick**: after a pause, hits resumed 1.4 to 1.5 s after the resume (the breaker's next
  probe); after a restart, 2.7 to 3 s after the container was up (the client's reconnection, then the
  probe).
- **A finding: `docker compose stop redis` didn't stop Redis, it killed it.** The fallbacks began only
  when the stop command returned, 4.2 to 4.7 s after it was issued: until then Redis kept serving. Its
  entrypoint piped the configuration into `exec docker-entrypoint.sh`, which left the shell as the
  container's main process; the shell ignored SIGTERM, and Docker killed Redis after its grace period
  (exit code 137, no shutdown in its log). Section 13.5 has the fix and its effect.

## 11. Performance comparisons

From the medians, for each workload and concurrency:

- **Throughput change** = (req/s on − req/s off) ÷ req/s off;
- **Latency change** = (p on − p off) ÷ p off, for p50, p95 and p99 (negative is faster);
- **PostgreSQL availability-query reduction** = 1 − (queries per request on ÷ queries per request
  off), per request so that more throughput doesn't hide more queries.

| Workload | VUs | req/s off → on | Change | p50 change | p95 change | p99 change | Query reduction |
|---|---|---|---|---|---|---|---|
| A | 1 | 168.2 → 310.1 | **+84.3 %** | −42.4 % | −46.5 % | −45.3 % | 100 % |
| A | 10 | 851.1 → 1618.4 | **+90.2 %** | −45.5 % | −43.2 % | −47.1 % | 100 % |
| A | 50 | 1049.6 → 2576.7 | **+145.5 %** | −60.3 % | −60.1 % | −58.6 % | 100 % |
| A | 100 | 1126.2 → 2709.0 | **+140.5 %** | −58.2 % | −55.1 % | −54.3 % | 100 % |
| B | 10 | 983.4 → 1363.6 | **+38.7 %** | −40.0 % | **+8.8 %** | **+14.3 %** | 77.0 % |
| B | 50 | 1317.6 → 2330.2 | **+76.8 %** | −51.4 % | −18.2 % | −16.7 % | 85.9 % |
| C | 50 | 1112.4 → 1631.6 | **+46.7 %** | −32.9 % | −25.8 % | −26.9 % | 86.2 % |
| D | 50 | 351.1 → 355.8 | ranges overlap | ranges overlap | ranges overlap | ranges overlap | (no reads) |
| E | 50 | 946.8 → 882.5 | **−6.8 %** | +7.7 % | +5.6 % | +3.5 % | (no reads) |

For example, A at 50 VUs: (2576.7 − 1049.6) ÷ 1049.6 = +145.5 %; its p99, (33.13 − 80.00) ÷ 80.00 =
−58.6 %. The "100 %" of A is 2 queries per 30-second run against about 31,500.

## 12. PostgreSQL query reduction

Per measured request, medians, caching off → on (PostgreSQL's figures from `pg_stat_database` and its
container's cgroup, so everything it did in the run's window):

| Workload | VUs | Availability lookups | Transactions | Rows read by scans | PostgreSQL CPU ms | JVM CPU ms | Connection time ms |
|---|---|---|---|---|---|---|---|
| A | 1 | 1 → 0.0002 (−100 %) | 2.15 → 1.08 (−50 %) | 492 → 1.2 (−99.8 %) | 1.21 → 0.45 (−63 %) | 1.93 → 1.12 (−42 %) | 4.17 → 1.07 (−74 %) |
| A | 50 | 1 → 0.00003 (−100 %) | 2.03 → 1.01 (−50 %) | 492 → 1.0 (−99.8 %) | 2.86 → 0.81 (−72 %) | 3.14 → 1.71 (−45 %) | 17.9 → 7.2 (−60 %) |
| A | 100 | 1 → 0.00002 (−100 %) | 2.02 → 1.01 (−50 %) | 492 → 1.0 (−99.8 %) | 2.71 → 0.79 (−71 %) | 3.20 → 1.64 (−49 %) | 16.6 → 6.8 (−59 %) |
| B | 10 | 1 → 0.23 (−77 %) | 2.03 → 1.25 (−38 %) | 317 → 76 (−76 %) | 1.34 → 0.74 (−45 %) | 1.83 → 1.57 (−14 %) | 7.8 → 3.6 (−54 %) |
| B | 50 | 1 → 0.14 (−86 %) | 2.02 → 1.15 (−43 %) | 327 → 47 (−86 %) | 1.99 → 0.99 (−50 %) | 2.24 → 1.66 (−26 %) | 14.1 → 7.9 (−44 %) |
| C | 50 | 0.83 → 0.12 (−86 %) | 2.02 → 1.30 (−36 %) | 479 → 125 (−74 %) | 2.99 → 1.57 (−48 %) | 3.09 → 2.36 (−23 %) | 17.1 → 11.0 (−36 %) |
| E | 50 | 0 → 0 | 2.03 → 2.03 | 415 → 415 | 3.64 → 3.61 | 2.84 → 3.15 (+11 %) | 20.1 → 21.6 (+8 %) |

- **The cache removes the availability query, not the request's visit to PostgreSQL.** Every
  authenticated request reads its account's status (role and activity are checked against the
  database on every request, §10.6), in a transaction of its own; a hit skips the other, so
  transactions per request fall from 2 to 1 at most. Caching that check would be a security
  decision (a disabled account must be refused at once), not a performance one, and it's left as it is.
- **What remains of PostgreSQL's work per hit is tiny**: one row read by primary key against about
  490 rows the three availability statements scan, and PostgreSQL CPU per request down by up to
  72 %.
- **Redis's own CPU stays small**: 0.23 to 0.24 cores at 2,300 to 2,700 requests per second, 0.09
  to 0.1 ms per request.

## 13. Optimization decisions

### 13.1 Did the after-commit invalidation delay the connection's release?

**Yes, by exactly its own duration, in Step 16's code.** Spring commits a transaction in this order
(`AbstractPlatformTransactionManager.processCommit`, Spring Framework 7.0.10, read from its bytecode):

1. `doCommit`: the database commits.
2. The after-commit and after-completion callbacks. An `AFTER_COMMIT` `@TransactionalEventListener`,
   `AvailabilityInvalidation` among them, runs here (Spring runs that phase among the after-completion
   callbacks).
3. `cleanupAfterCompletion`: `JpaTransactionManager` closes the transaction's `EntityManager`, and only
   then does its connection go back to HikariCP.

So every invalidation's Redis `SET` ran with the connection still checked out, though the transaction
had nothing left to do with it. The overhead experiment measured it under each condition §7 of the
step asked about: Redis normal, slow (20 ms per packet from Redis, `tc netem`, below the 250 ms
timeout so the breaker never trips), stopped, and hung, with frequent bookings (E) and with high reads
among them (C), 50 VUs, three rounds each, conditions rotated per round:

| Workload | Redis | req/s | Booking p50 ms | After-commit ms | Conn. hold ms | Conn. wait ms | Pool busy (of 20), pending max |
|---|---|---|---|---|---|---|---|
| E | caching off | 950.6 [926.1-963.9] | 55.0 | - | 9.97 | 15.0 | 19.2, 30 |
| E | normal | 869.4 [860.0-885.4] | 60.0 | 2.12 | 10.95 | 16.5 | 19.3, 30 |
| E | 20 ms slower | 572.2 [545.9-573.1] | 88.1 | 21.38 | 16.94 | 25.6 | 19.3, 30 |
| E | stopped | 947.3 [911.0-966.7] | 55.0 | 0.01 | 10.01 | 15.1 | 19.3, 30 |
| E | hung | 934.7 [918.5-947.2] | 55.0 | 0.41 | 10.14 | 15.3 | 19.3, 30 |
| C | caching off | 1113.6 [1112.0-1118.0] | 53.0 | - | 8.49 | 12.7 | 19.3, 30 |
| C | normal | 1685.2 [1663.6-1691.6] | 41.8 | 3.04 | 8.24 | 3.6 | 17.4, 23 |
| C | 20 ms slower | 1342.8 [1342.8-1351.2] | 44.0 | 21.99 | 7.82 | 0.6 | 12.4, 8 |

**Why E loses throughput.** With 50 VUs and 20 connections, the pool is the bottleneck (19.2 busy on
average, 30 requests waiting), so throughput ≈ busy connections ÷ connection time per request. Each
request checks a connection out twice, for its account and for its transaction: about 2 × 10.0 ms
without the cache, 2 × 10.95 ms with it, 2 × 16.94 ms with Redis slow. The model predicts 963, 881 and
570 requests per second; measured: 951, 869 and 572. **The whole loss is connection time spent waiting
for Redis.**

- **Redis normal**: 2.1 ms per invalidation at this load (about 1 ms at 5 VUs), all of it holding a
  connection: −8.5 % throughput for a write-only load.
- **Redis slow**: every write holds its connection 21 ms longer, and a saturated pool loses 40 % of
  its throughput. The circuit breaker can't help: nothing fails. A merely slow cache would cut the
  booking capacity of the whole application, a dependency the cache was never meant to create.
- **Redis stopped or hung**: no cost. The breaker skips Redis after the first failure, so invalidations
  are deferred in 0.01 ms (stopped) or, with one 250 ms wait per backoff, 0.41 ms on average (hung).
- **High reads (C)**: the cache's savings on reads outweigh the invalidations' cost, and with Redis
  slow the pool isn't saturated at all (12.4 busy): there the time goes into the requests themselves
  (each read's `MGET` and each write's `SET` wait 20 ms more), not into holding connections.

### 13.2 The decision: invalidate after the connection's release, still before the response

Justified by E's −8.5 % with Redis normal and −40 % with Redis slow, both explained entirely by
connection time. The step allowed only a minimal change that keeps every guarantee, and no
fire-and-forget; the change:

- **`AvailabilityInvalidation` hands the invalidation to `common.persistence.AfterConnectionRelease`**
  instead of running it in the callback.
- **The application's transaction manager runs it once the connection is released**:
  `ReleaseAwareJpaTransactionManager`, Spring's `JpaTransactionManager` with two overrides, marks the
  start of each commit (`doCommit`) and its very end (`doCleanupAfterCompletion`, after the
  `EntityManager` is closed), and runs the work collected in between. `TransactionManagerConfig`
  builds it as Spring Boot builds its own (with Boot's customizers), so Boot's backs off.
- **Same thread, same order, before the call returns**, so before the response is written: the client
  that made a change still reads it on any instance, and everything else the guarantees of §9.2 rely
  on (after the commit, never for a rollback, deferral when Redis is down) is unchanged. Only the
  connection is free sooner.
- **No new window.** The time between the commit and the invalidation is the same; a lookup in
  between could already see the previous answer, and still can for no longer.
- **Nothing is lost or reordered.** Work handed over outside a commit (no transaction, a rollback's
  callbacks, a test slice with Boot's own manager) runs at once, as before. A transaction committed
  from another's callbacks (`REQUIRES_NEW`) keeps its work apart: each commit's work runs at its own
  release. A failing piece of work is logged and the rest still runs, as Spring does with completion
  callbacks.
- **Tests**: `AfterConnectionReleaseIT` (the work runs once the transaction's own connection is closed
  and its resources unbound, before the commit returns; at once outside a commit and during a
  rollback; nested commits apart; failures isolated) and a new `AvailabilityCacheIT` test (the
  invalidation isn't done during the commit's callbacks, and is when the commit returns). That test
  fails on Step 16's code (it sees the room already invalidated in the callback), which was checked.

### 13.3 Measured improvement

The overhead experiment again, with Step 16's build and then Step 17's, back to back in one session
(jars `14515b84…` and `41cf0899…`, recorded in each run's `environment.json`). The machine was
faster in this session than in the full run (caching off: 1,080 against 951 requests per second), so
only the two builds are compared with each other here, never with the full run:

| Workload, 50 VUs | Redis | Step 16 build, req/s | Step 17 build, req/s | Change | Conn. hold ms | Conn. wait ms | Booking p50 ms | Booking p99 ms | Pending max |
|---|---|---|---|---|---|---|---|---|---|
| E, independent | caching off (control) | 1079.6 [1054.9-1138.6] | 1089.4 [816.3-1096.5] | +0.9 % (ranges overlap) | 8.72 → 8.64 | 13.2 → 13.1 | 48.0 → 48.0 | 83.1 → 77.0 | 30 → 30 |
| E, independent | normal | 908.9 [853.8-951.5] | 991.5 [839.5-1042.4] | +9.1 % (ranges overlap) | 10.44 → 9.54 | 15.7 → 13.3 | 55.5 → 53.0 | 107.5 → 83.1 | 30 → 30 |
| E, independent | 20 ms slower | 583.5 [579.6-591.6] | 957.4 [956.9-991.3] | **+64.1 %** | 16.61 → 9.87 | 25.1 → 3.7 | 86.7 → 54.3 | 126.0 → 84.4 | 30 → 15 |
| E, independent | stopped | 992.6 [985.8-1024.1] | 1017.3 [1005.7-1025.7] | +2.5 % (ranges overlap) | 9.52 → 9.28 | 14.4 → 14.0 | 52.2 → 52.0 | 85.2 → 81.0 | 30 → 30 |
| E, independent | hung | 979.8 [969.9-1022.2] | 1012.7 [998.9-1023.0] | +3.4 % (ranges overlap) | 9.65 → 9.25 | 14.5 → 13.8 | 53.0 → 51.0 | 92.6 → 87.0 | 30 → 30 |
| C, mixed | caching off (control) | 1199.6 [1122.4-1205.6] | 1189.6 [1183.2-1199.6] | −0.8 % (ranges overlap) | 7.83 → 7.90 | 11.7 → 11.8 | 49.7 → 50.0 | 77.5 → 79.0 | 30 → 30 |
| C, mixed | normal | 1728.4 [1716.8-1772.0] | 1831.6 [1812.8-1847.6] | **+6.0 %** | 7.94 → 7.44 | 3.3 → 2.9 | 39.0 → 39.0 | 66.9 → 65.0 | 23 → 17 |
| C, mixed | 20 ms slower | 1392.4 [1390.0-1394.4] | 1437.2 [1436.4-1452.4] | **+3.2 %** | 7.36 → 4.56 | 0.60 → 0.13 | 42.0 → 42.0 | 66.4 → 60.1 | 7 → 1 |

Caching on against caching off in the same round (the conditions run back to back within a round,
which cancels the drift between rounds):

| Workload | Redis | Step 16 build, rounds 1, 2, 3 | Step 17 build, rounds 1, 2, 3 |
|---|---|---|---|
| E | normal | −20.2 %, −9.8 %, −20.9 % | +2.9 %, −4.9 %, −9.0 % |
| E | 20 ms slower | −48.0 %, −45.1 %, −46.0 % | +17.3 %, −12.7 %, −9.0 % |
| C | normal | +53.0 %, +47.0 %, +44.1 % | +52.4 %, +54.0 %, +54.8 % |
| C | 20 ms slower | +23.8 %, +15.7 %, +16.1 % | +20.8 %, +21.1 %, +21.4 % |

- **With Redis slow, the change removes most of the cost**: a write-only load keeps 87 % to 91 % of
  caching off's throughput (rounds 2 and 3; round 1, see below) instead of 52 % to 55 %; connections are held 9.9 ms instead of 16.6, the
  wait for one falls from 25 ms to 4, and the bookings' p99 from 126 ms to 84. What remains is the
  Redis round trip itself, still part of each request (as it must be, for the response to come after
  the invalidation), but no longer of the pool's time.
- **With Redis normal**, the medians improve (E +9.1 %, C +6.0 %), and so does every round of E taken
  against its own control; E's ranges overlap only because of the first round of the Step 17 session,
  which ran slow for every condition, caching off included (816 requests per second against 1,089 and
  1,097 in rounds 2 and 3). The remaining cost of caching for a write-only load is 5 % to 9 % (rounds 2 and
  3) against 10 % to 21 % before.
- **Redis stopped or hung**: unchanged within the noise, as expected (the breaker already skipped
  Redis).
- **No regression**: the controls didn't move (+0.9 %, −0.8 %); 0 stale answers in 131,560
  read-your-writes checks over both builds' runs; no failure.

### 13.4 Correctness with caching on, and the bounds on staleness

- **Read-your-writes, measured**: every check in C, F and in the overhead experiment's C read the
  availability right after the VU's own booking or cancellation: 142,402 checks in the full run
  (and 131,560 more in the two builds' overhead runs), on the same instance and across instances,
  and not one stale answer.
- **The correctness tests with caching on.** The cache's own tests run with caching on in every
  build (`AvailabilityCacheIT`, `AvailabilityCacheRaceIT`, `MultiInstanceCacheIT`, `RedisOutageIT`,
  `CachedAvailabilityIT`, `AfterConnectionReleaseIT`). The booking path's 16 integration-test classes,
  which run with caching off in the build, ran again with caching on, switched on through the
  environment (`STUDYROOM_CACHE_ENABLED=true`, `SPRING_DATA_REDIS_PORT`) against a throwaway Redis:
  bookings and their concurrency in bursts of up to 100, cancellations, check-in, the lifecycle job
  and its races, the booking rules and time zones, pool exhaustion, opening-hours changes,
  deactivation, administrators' room and seat changes, reservation lists and access. 282 tests, all
  passing, with Step 17's build; the Redis received 736 `SET`s and 23 `MGET`s meanwhile, so every
  change in them invalidated through it.
- **How stale an answer can be** (§9.2 of the architecture has the reasoning):

  | Situation | Stale for at most |
  |---|---|
  | The client that made a change, once its response arrived | Never: the invalidation is done (or deferred, and then this instance doesn't read Redis until it's applied) before the response |
  | Any other client, normally | The time between the commit and the invalidation: about 1 ms here (2 to 3 ms under load), the Redis `SET`'s round trip |
  | Redis slow | The same round trip, up to the command timeout (250 ms); then the invalidation is deferred |
  | Redis unreachable from one instance while others still reach it, an instance dying between its commit and its invalidation, a change made outside the application | The TTL, 15 s (a deferred invalidation ends it sooner when Redis answers again) |

  A stale answer can at worst show a taken seat as free (the booking then gets 409, decided by
  PostgreSQL) or a freed seat as taken.

### 13.5 Redis's shutdown

The outage runs found that `docker compose stop redis` killed Redis after a grace period instead of
stopping it (section 10). The entrypoint now hands Redis its configuration in a here-document, so its
`exec` replaces the shell and `redis-server` is the container's main process. Checked on a throwaway
container of each kind: with the pipe, the main process was `sh`, the stop took 3.4 s and ended with
exit code 137 and nothing in Redis's log; with the here-document, `redis-server`, 0.43 s, exit code 0,
and "Received SIGTERM scheduling shutdown… ready to exit, bye bye". The password is still required
(`NOAUTH` without it), still on no command line, and the container still refuses to start without
one. The outage experiment again, with Step 17's build and the new entrypoint
([`2026-11-13-cache-step17`](../../benchmarks/results/2026-11-13-cache-step17/results.md)):

| | Step 16's entrypoint (full run) | Step 17's entrypoint |
|---|---|---|
| `docker compose stop redis` done, after it was issued | 4.2 to 4.7 s | 1.0 to 1.6 s |
| The application sees Redis gone, after the stop was issued | 3.7 to 4.5 s | 1.2 to 1.4 s |
| Hits again, after the restart was done | 2.7 to 3.0 s | 2.2 to 2.9 s |
| Hits again, after a pause was resumed | 1.4 to 1.5 s | 1.4 to 1.6 s |
| Failed requests through the six outages | 0 of 711,215 | 0 of 668,649 (and 0 of 95,599 with caching off) |

The rest of the outage looked as before: the caching instance at caching off's throughput while Redis
was gone (3,090 to 3,400 availability requests per 5 s, against 3,317 for caching off), and with Redis
hung, one 250 ms wait per backoff (maxima of 282 to 287 ms, p99 30 to 32 ms).

### 13.6 Considered, and left as they are

- **The TTL (15 s).** The hit rates of A and B and the staleness bound both depend on it; nothing
  measured argues for another value: A misses once per TTL, B's misses are mostly first looks within
  a 15-second window, and a longer TTL would only lengthen the bound on a lost invalidation.
- **Diverse reads' slower misses.** A miss's two Redis round trips cost about 2 ms here; storing the
  answer asynchronously would save one, but it would make the cache's state depend on timing for a
  1 ms gain that a production network (0.1 to 0.3 ms per round trip) mostly removes.
- **Finer invalidation** (by day or interval instead of by room): C shows that shared misses already
  turn a room's constant invalidation into one query per miss burst; the gain wouldn't justify
  tracking which entries a change touches.
- **The account check per request**: section 12. A security decision, not this step's.

## 14. Reproducibility

- **Prerequisites**: Docker Desktop with the development database (`docker compose up -d --wait`) and
  Redis (`docker compose up -d --wait redis`, `STUDYROOM_REDIS_PASSWORD` in `.env`), the demo data
  seeded once (the administrator account must exist), the application packaged, k6 (these results:
  v1.8.2), ports 8080 to 8083 free, about 2 GB of free memory.
- **What the runner leaves**: nothing but its results. It creates its data through the API (room
  `TMP-S17-BENCH`, accounts `tmp-s17-*@example.test`), deletes exactly those rows at the end, checks
  that every other row of rooms, seats, amenities and accounts is unchanged (a fingerprint) and that no
  reservation is left, empties the cache's keys (`studyroom:availability:*`), removes its `tc` image,
  and leaves Redis running, healthy and without injected latency. If it's interrupted, the cleanup
  still runs; if it can't, the next run refuses to start until `-CleanupLeftovers` has removed the
  leftovers. Passwords and tokens reach k6 only through its environment, and are never printed.
- **What's committed**: per session, `results.md` (generated), `environment.json` (the machine, the
  versions and settings, the jar's SHA-256 from session 2 on), `after.json` (the end-of-run checks) and
  `raw/` (one JSON file per measured run, with everything listed in section 5). `work/` (application
  logs, k6's output, the fixture, the 100 ms samples) is git-ignored.
- **Expect other absolute numbers elsewhere**: compare caching off and on within one session, on one
  machine. Between sessions here, the same configuration differed by 8 % to 14 % (caching off in the
  overhead experiment: 951 against 1,080 requests per second with bookings only, 1,114 against 1,200
  with the mixed load); within a session, the ranges above.
- **The diverse workload draws its questions at random** (unseeded), so two runs never ask the same
  sequence; with 40,000 to 70,000 requests per run over about 4,950 questions, the hit rate varied by
  less than one percentage point between rounds.

## 15. Limitations of local benchmarks

- **One machine for everything.** k6, the JVMs, PostgreSQL and Redis share 16 threads, and the
  application under test competes with its load generator: at the hot workload's ceiling the JVM uses
  4.4 cores and k6 1.7. In production the database and Redis would have machines of their own, and
  several application instances would share them.
- **Round trips are slow and similar here.** Every PostgreSQL and Redis call crosses Docker Desktop's
  port forwarding (about 1 ms, more under load) where a data-center network takes 0.1 to 0.3 ms. That
  makes each Redis round trip expensive relative to the work it saves, so the cache's benefit on a hit
  is probably understated, and the invalidation's cost overstated, against a production network.
- **A small, regular dataset.** One benchmark room of 100 seats and the ten demo rooms. A campus with
  hundreds of rooms would spread the questions over more keys (a lower hit rate at a given request
  rate, more memory: about 1.8 KB per entry here); a busier history doesn't change the query's cost,
  which the partial index bounds by the room's active reservations.
- **Saturation, not a realistic arrival pattern.** The VUs have no think time, so most runs measure
  the ceiling; real users would read, think and book far more slowly.
- **Short runs, three rounds.** 30 s each; the ranges show the spread, and smaller effects aren't
  claimed. Background applications, free memory (0.6 to 1.7 GB) and the timer resolution (0.5 or
  1 ms) drifted between runs; the ABBA order spreads that drift over both modes.
- **Latency resolution.** With the Windows timer at 1 ms, latencies cluster on whole milliseconds, so
  percentiles move in steps of about 1 ms at the low end (A at 1 and 10 VUs, the passes).
- **Outages are staged, not real.** A stopped or paused container on the same machine; a network
  partition between one instance and Redis, or a Redis failing over, wasn't tested here (the
  integration tests cover a cut and a stalled connection through a TCP proxy, `RedisOutageIT`).
