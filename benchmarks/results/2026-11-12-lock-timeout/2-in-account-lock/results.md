# Benchmark results: 2-in-account-lock

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T18:38:41.1354948-08:00
- **cpu**: AMD Ryzen 7 5800U with Radeon Graphics
- **cores**: 8
- **logicalProcessors**: 16
- **memoryGB**: 15.3
- **os**: Microsoft Windows NT 10.0.19045.0, 64-bit
- **powerPlan**: High performance
- **java**: openjdk version "21.0.13" 2026-10-20 LTS / OpenJDK Runtime Environment Temurin-21.0.13+9 (build 21.0.13+9-LTS)
- **docker**: 29.9.3 (linux/amd64)
- **dockerVm**: 16 CPUs, 7962759168 bytes, Docker Desktop, kernel 6.18.58.1-microsoft-standard-WSL2
- **postgres**: PostgreSQL 18.6 on x86_64-pc-linux-musl, compiled by gcc (Alpine 15.2.0) 15.2.0, 64-bit
- **postgresSettings**: deadlock_timeout=1000ms, effective_io_concurrency=16, lock_timeout=0ms, max_connections=100, shared_buffers=163848kB, synchronous_commit=on, wal_sync_method=fdatasync, work_mem=4096kB
- **k6**: k6.exe v1.8.2 (commit/682f083071, go1.26.9, windows/amd64)
- **clientAndServer**: k6, the application (one JVM, default flags) and Docker Desktop share this one machine
- **poolSizes**: 10
- **connectionTimeout**: 5000 ms (application.yml)
- **lockTimeout**: 2s (application.yml)
- **plan**: pool
- **variant**: bound-in-account-lock
- **appArguments**: none
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15

## Results

| Variant | Pool | Workload | VUs | Requests | Throughput (req/s) | ok | 409 | 503 | 500 | Network errors | avg ms | p50 ms | p95 ms | p99 ms | Mean wait for a connection (ms) | Mean connection hold (ms) | Pool timeouts | Transient failures |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| bound-in-account-lock | 10 | booking-cancellation | 50 | 19770 [19522-21183] | 659.0 [650.7-706.1] | 14424 [14386-15436] | 5346 [5136-5747] | 0 | 0 | 0 | 57.0 [52.3-58.0] | 55.7 [52.0-57.0] | 77.7 [67.0-78.0] | 92.0 [78.0-94.1] | 20.34 [18.54-20.72] | 7.05 [6.54-7.15] | 0 | 0 |
| bound-in-account-lock | 10 | independent-seats | 100 | 20288 [19932-20306] | 676.3 [664.4-676.9] | 20288 [19932-20306] | 0 | 0 | 0 | 0 | 148.2 [148.1-150.8] | 147.0 [146.4-148.8] | 177.1 [177.0-181.0] | 224.9 [223.9-231.0] | 65.92 [65.85-67.05] | 6.88 [6.87-7.01] | 0 | 0 |
| bound-in-account-lock | 10 | single-seat | 100 | 10798 [10713-10894] | 359.9 [357.1-363.1] | 238 [234-238] | 10560 [10479-10656] | 0 | 0 | 0 | 278.8 [276.3-281.1] | 277.0 [275.0-278.2] | 311.0 [308.8-317.0] | 327.3 [326.2-347.6] | 124.35 [123.26-125.36] | 13.41 [13.28-13.54] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **bound-in-account-lock, pool 10, booking-cancellation, 50 VUs**: active: Client ClientRead 0.26; active: CPU - 0.94; active: IO WalSync 0.69; active: IO WalWrite 0.01; active: Lock transactionid 0.51; active: Lock tuple 0.08; active: LWLock WALWrite 0.61; idle 1.76; idle in transaction 4.73; idle in transaction (aborted) 0.31
- **bound-in-account-lock, pool 10, independent-seats, 100 VUs**: active: Client ClientRead 0.24; active: CPU - 0.98; active: IO WalSync 0.83; active: IO WalWrite 0.01; active: LWLock WALWrite 1.15; idle 1.86; idle in transaction 4.87
- **bound-in-account-lock, pool 10, single-seat, 100 VUs**: active: Client ClientRead 0.05; active: CPU - 0.36; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 5.68; idle 0.69; idle in transaction 1.81; idle in transaction (aborted) 0.38

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
