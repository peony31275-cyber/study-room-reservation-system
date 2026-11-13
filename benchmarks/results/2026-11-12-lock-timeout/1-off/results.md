# Benchmark results: 1-off

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T18:26:57.1763591-08:00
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
| lock-timeout-off | 10 | booking-cancellation | 50 | 19645 [18679-20369] | 654.8 [622.6-679.0] | 14530 [13856-14924] | 5115 [4823-5445] | 0 | 0 | 0 | 57.7 [55.0-61.2] | 56.0 [54.0-60.0] | 79.0 [72.0-82.5] | 96.0 [85.0-98.8] | 20.61 [19.55-21.94] | 7.10 [6.83-7.51] | 0 | 0 |
| lock-timeout-off | 10 | independent-seats | 100 | 20534 [20408-20968] | 684.5 [680.3-698.9] | 20534 [20408-20968] | 0 | 0 | 0 | 0 | 146.4 [143.4-147.2] | 144.3 [142.0-146.0] | 177.4 [172.0-181.6] | 223.4 [218.7-223.5] | 65.10 [63.79-65.47] | 6.78 [6.64-6.83] | 0 | 0 |
| lock-timeout-off | 10 | single-seat | 100 | 10623 [10372-10656] | 354.1 [345.7-355.2] | 232 [226-232] | 10391 [10146-10424] | 0 | 0 | 0 | 283.5 [282.6-290.3] | 281.0 [279.4-286.3] | 330.7 [318.2-334.0] | 359.4 [334.6-401.7] | 126.40 [126.03-129.42] | 13.64 [13.61-14.02] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **lock-timeout-off, pool 10, booking-cancellation, 50 VUs**: active: Client ClientRead 0.23; active: CPU - 0.98; active: IO WalSync 0.75; active: Lock transactionid 0.48; active: Lock tuple 0.07; active: LWLock WALWrite 0.66; idle 1.81; idle in transaction 4.75; idle in transaction (aborted) 0.25
- **lock-timeout-off, pool 10, independent-seats, 100 VUs**: active: Client ClientRead 0.18; active: CPU - 1.03; active: IO WalSync 0.82; active: IO WalWrite 0.01; active: LWLock WALWrite 1.12; idle 1.91; idle in transaction 4.87
- **lock-timeout-off, pool 10, single-seat, 100 VUs**: active: Client ClientRead 0.07; active: CPU - 0.38; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 5.69; idle 0.72; idle in transaction 1.75; idle in transaction (aborted) 0.40

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
