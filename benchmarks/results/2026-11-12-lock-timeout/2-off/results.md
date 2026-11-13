# Benchmark results: 2-off

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T18:47:24.9080504-08:00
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
- **variant**: lock-timeout-off
- **appArguments**: --studyroom.booking.lock-timeout=0
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15

## Results

| Variant | Pool | Workload | VUs | Requests | Throughput (req/s) | ok | 409 | 503 | 500 | Network errors | avg ms | p50 ms | p95 ms | p99 ms | Mean wait for a connection (ms) | Mean connection hold (ms) | Pool timeouts | Transient failures |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| lock-timeout-off | 10 | booking-cancellation | 50 | 19680 [18670-19770] | 656.0 [622.3-659.0] | 14458 [13864-14540] | 5222 [4806-5230] | 0 | 0 | 0 | 57.6 [57.1-61.3] | 57.0 [56.0-60.0] | 76.0 [75.0-81.0] | 90.5 [87.6-99.9] | 20.56 [20.37-21.98] | 7.09 [7.05-7.50] | 0 | 0 |
| lock-timeout-off | 10 | independent-seats | 100 | 20360 [20332-20786] | 678.7 [677.7-692.9] | 20360 [20332-20786] | 0 | 0 | 0 | 0 | 147.6 [144.7-148.0] | 146.0 [143.0-146.0] | 178.4 [172.0-181.6] | 222.1 [218.2-233.1] | 65.61 [64.33-65.81] | 6.85 [6.70-6.87] | 0 | 0 |
| lock-timeout-off | 10 | single-seat | 100 | 9983 [9821-10352] | 332.8 [327.4-345.1] | 220 [214-224] | 9763 [9607-10128] | 0 | 0 | 0 | 301.8 [291.0-306.7] | 301.0 [287.5-304.1] | 348.0 [345.1-354.9] | 393.5 [383.0-406.7] | 134.51 [129.73-136.68] | 14.62 [14.04-14.86] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **lock-timeout-off, pool 10, booking-cancellation, 50 VUs**: active: Client ClientRead 0.23; active: CPU - 0.98; active: IO WalSync 0.75; active: IO WalWrite 0.01; active: Lock transactionid 0.52; active: Lock tuple 0.07; active: LWLock WALWrite 0.62; idle 1.82; idle in transaction 4.78; idle in transaction (aborted) 0.30
- **lock-timeout-off, pool 10, independent-seats, 100 VUs**: active: Client ClientRead 0.24; active: CPU - 1.00; active: IO WalSync 0.81; active: IO WalWrite 0.01; active: LWLock WALWrite 1.04; idle 1.81; idle in transaction 5.05
- **lock-timeout-off, pool 10, single-seat, 100 VUs**: active: Client ClientRead 0.06; active: CPU - 0.39; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 5.75; idle 0.68; idle in transaction 1.70; idle in transaction (aborted) 0.40

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
