# Benchmark results: 2026-11-12-full-pool20

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T19:57:08.4802802-08:00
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
- **poolSizes**: 20
- **connectionTimeout**: 5000 ms (application.yml)
- **lockTimeout**: 2s (application.yml)
- **plan**: full
- **variant**: default
- **appArguments**: none
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15

## Results

| Variant | Pool | Workload | VUs | Requests | Throughput (req/s) | ok | 409 | 503 | 500 | Network errors | avg ms | p50 ms | p95 ms | p99 ms | Mean wait for a connection (ms) | Mean connection hold (ms) | Pool timeouts | Transient failures |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| default | 20 | availability | 50 | 31525 [31033-32371] | 1050.8 [1034.4-1079.0] | 31525 [31033-32371] | 0 | 0 | 0 | 0 | 47.1 [45.9-47.9] | 46.0 [45.0-47.0] | 65.9 [64.0-66.7] | 82.0 [77.9-83.9] | 13.21 [12.86-13.43] | 8.94 [8.69-9.09] | 0 | 0 |
| default | 20 | booking-cancellation | 50 | 23892 [21299-24277] | 796.4 [710.0-809.2] | 17392 [15744-17792] | 6485 [5555-6500] | 0 | 0 | 0 | 44.0 [43.0-51.3] | 42.0 [41.0-48.0] | 66.0 [65.0-81.0] | 81.0 [79.3-106.7] | 8.70 [8.42-10.75] | 12.01 [11.81-13.52] | 0 | 0 |
| default | 20 | independent-seats | 100 | 25658 [24312-26030] | 855.3 [810.4-867.7] | 25658 [24312-26030] | 0 | 0 | 0 | 0 | 116.9 [115.2-123.4] | 114.2 [113.5-120.0] | 170.8 [166.6-182.1] | 209.0 [206.6-232.7] | 45.91 [45.26-48.45] | 11.16 [10.99-11.80] | 0 | 0 |
| default | 20 | independent-seats | 10 | 17806 [17092-18428] | 593.5 [569.7-614.3] | 17806 [17092-18428] | 0 | 0 | 0 | 0 | 16.6 [16.0-17.3] | 16.0 [16.0-17.0] | 23.0 [21.0-23.0] | 29.0 [26.0-29.9] | 0.00 [0.00-0.00] | 7.14 [6.89-7.48] | 0 | 0 |
| default | 20 | independent-seats | 50 | 25648 [23906-26494] | 854.9 [796.9-883.1] | 25648 [23906-26494] | 0 | 0 | 0 | 0 | 58.2 [56.3-62.4] | 57.0 [55.0-61.0] | 80.0 [77.0-88.6] | 97.0 [93.5-111.5] | 16.64 [16.10-17.84] | 11.15 [10.77-11.99] | 0 | 0 |
| default | 20 | moderate-traffic | 30 | 962 [944-966] | 32.1 [31.5-32.2] | 959 [943-962] | 3 [1-4] | 0 | 0 | 0 | 9.1 [8.7-9.2] | 8.4 [8.2-8.7] | 12.4 [11.7-13.1] | 27.0 [24.8-28.9] | 0.30 [0.28-0.33] | 3.16 [3.02-3.21] | 0 | 0 |
| default | 20 | single-seat | 100 | 9785 [9781-10027] | 326.2 [326.0-334.2] | 244 [244-252] | 9541 [9537-9775] | 0 | 0 | 0 | 307.9 [300.4-308.0] | 305.0 [300.0-305.2] | 354.4 [341.9-357.1] | 395.5 [379.1-408.9] | 121.83 [118.87-121.86] | 30.31 [29.54-30.32] | 0 | 0 |
| default | 20 | single-seat | 20 | 9048 [8536-9192] | 301.6 [284.5-306.4] | 4654 [4350-4718] | 4394 [4186-4474] | 0 | 0 | 0 | 66.1 [65.1-70.1] | 82.5 [81.9-86.0] | 102.3 [99.1-110.9] | 124.4 [111.0-130.6] | 0.00 [0.00-0.00] | 32.04 [31.53-33.99] | 0 | 0 |
| default | 20 | single-seat | 50 | 9622 [8951-9945] | 320.7 [298.4-331.5] | 582 [540-596] | 9040 [8411-9349] | 0 | 0 | 0 | 156.0 [151.0-167.7] | 155.0 [150.1-166.0] | 189.9 [181.0-207.0] | 210.9 [196.0-237.3] | 46.04 [44.57-49.47] | 30.73 [29.71-33.08] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **default, pool 20, availability, 50 VUs**: active: Client ClientRead 0.67; active: CPU - 0.80; idle 5.90; idle in transaction 12.53
- **default, pool 20, booking-cancellation, 50 VUs**: active: Client ClientRead 0.64; active: CPU - 1.36; active: IO WalSync 0.87; active: IO WalWrite 0.01; active: Lock transactionid 1.95; active: Lock tuple 0.83; active: LWLock BufferContent 0.01; active: LWLock WALWrite 1.55; idle 3.45; idle in transaction 8.76; idle in transaction (aborted) 0.58
- **default, pool 20, independent-seats, 100 VUs**: active: Client ClientRead 0.66; active: CPU - 1.46; active: IO WalSync 0.88; active: IO WalWrite 0.02; active: LWLock WALWrite 2.77; idle 4.04; idle in transaction 10.26
- **default, pool 20, independent-seats, 10 VUs**: active: Client ClientRead 0.33; active: CPU - 0.81; active: IO WalSync 0.78; active: IO WalWrite 0.02; active: LWLock WALWrite 1.03; idle 12.53; idle in transaction 4.52
- **default, pool 20, independent-seats, 50 VUs**: active: Client ClientRead 0.55; active: CPU - 1.44; active: IO WalSync 0.88; active: IO WalWrite 0.01; active: LWLock WALWrite 2.72; idle 4.25; idle in transaction 10.14
- **default, pool 20, moderate-traffic, 30 VUs**: active: CPU - 0.03; active: IO WalSync 0.02; idle 19.87; idle in transaction 0.08
- **default, pool 20, single-seat, 100 VUs**: active: Client ClientRead 0.12; active: CPU - 0.34; active: IO WalSync 0.02; active: Lock transactionid 0.98; active: Lock tuple 15.74; idle 0.68; idle in transaction 1.73; idle in transaction (aborted) 0.37
- **default, pool 20, single-seat, 20 VUs**: active: Client ClientRead 0.07; active: CPU - 0.33; active: IO WalSync 0.27; active: Lock transactionid 1.07; active: Lock tuple 15.55; idle 0.95; idle in transaction 1.58; idle in transaction (aborted) 0.16
- **default, pool 20, single-seat, 50 VUs**: active: Client ClientRead 0.11; active: CPU - 0.35; active: IO WalSync 0.03; active: Lock transactionid 0.98; active: Lock tuple 15.83; idle 0.68; idle in transaction 1.67; idle in transaction (aborted) 0.39

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
