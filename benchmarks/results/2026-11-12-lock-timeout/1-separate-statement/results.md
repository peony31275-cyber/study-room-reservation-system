# Benchmark results: 1-separate-statement

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T18:18:13.4281089-08:00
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
- **variant**: default
- **appArguments**: none
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15

## Results

| Variant | Pool | Workload | VUs | Requests | Throughput (req/s) | ok | 409 | 503 | 500 | Network errors | avg ms | p50 ms | p95 ms | p99 ms | Mean wait for a connection (ms) | Mean connection hold (ms) | Pool timeouts | Transient failures |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| default | 10 | booking-cancellation | 50 | 20084 [20001-20428] | 669.5 [666.7-680.9] | 14802 [14720-15010] | 5282 [5281-5418] | 0 | 0 | 0 | 56.0 [54.9-56.5] | 56.0 [55.0-56.0] | 71.0 [70.0-72.0] | 82.0 [80.0-84.0] | 19.99 [19.59-20.19] | 6.93 [6.82-6.96] | 0 | 0 |
| default | 10 | independent-seats | 100 | 19538 [19478-19814] | 651.3 [649.3-660.5] | 19538 [19478-19814] | 0 | 0 | 0 | 0 | 153.8 [151.8-154.3] | 151.6 [150.0-152.0] | 190.0 [182.4-190.0] | 232.0 [224.0-238.2] | 68.38 [67.53-68.62] | 7.16 [7.06-7.19] | 0 | 0 |
| default | 10 | single-seat | 100 | 10157 [9614-10605] | 338.6 [320.5-353.5] | 222 [210-232] | 9935 [9404-10373] | 0 | 0 | 0 | 296.6 [283.9-313.4] | 291.9 [279.0-302.6] | 351.0 [348.2-413.3] | 409.9 [381.9-451.1] | 132.22 [126.59-139.67] | 14.34 [13.66-15.17] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **default, pool 10, booking-cancellation, 50 VUs**: active: Client ClientRead 0.23; active: CPU - 0.86; active: IO WalSync 0.71; active: Lock transactionid 0.39; active: Lock tuple 0.05; active: LWLock WALWrite 0.61; idle 1.67; idle in transaction 5.14; idle in transaction (aborted) 0.29
- **default, pool 10, independent-seats, 100 VUs**: active: Client ClientRead 0.22; active: CPU - 0.88; active: IO WalSync 0.79; active: IO WalWrite 0.01; active: LWLock WALWrite 1.01; idle 1.78; idle in transaction 5.31
- **default, pool 10, single-seat, 100 VUs**: active: Client ClientRead 0.05; active: CPU - 0.36; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 5.40; idle 0.76; idle in transaction 2.06; idle in transaction (aborted) 0.40

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
