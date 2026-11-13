# Benchmark results: 2026-11-12-full-pool10

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T18:56:41.3601885-08:00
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
- **plan**: full
- **variant**: default
- **appArguments**: none
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15

## Results

| Variant | Pool | Workload | VUs | Requests | Throughput (req/s) | ok | 409 | 503 | 500 | Network errors | avg ms | p50 ms | p95 ms | p99 ms | Mean wait for a connection (ms) | Mean connection hold (ms) | Pool timeouts | Transient failures |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| default | 10 | availability | 50 | 28285 [28050-28633] | 942.8 [935.0-954.4] | 28285 [28050-28633] | 0 | 0 | 0 | 0 | 52.8 [52.1-53.2] | 52.2 [52.0-53.0] | 67.5 [67.0-68.0] | 79.0 [77.4-79.0] | 20.41 [20.16-20.58] | 4.77 [4.71-4.82] | 0 | 0 |
| default | 10 | booking-cancellation | 50 | 19896 [19754-20054] | 663.2 [658.5-668.5] | 14636 [14570-14708] | 5260 [5184-5346] | 0 | 0 | 0 | 56.7 [55.9-57.2] | 56.0 [55.0-56.0] | 75.0 [73.0-76.0] | 89.2 [86.0-93.7] | 20.23 [19.92-20.39] | 7.00 [6.94-7.06] | 0 | 0 |
| default | 10 | independent-seats | 100 | 20856 [20830-21192] | 695.2 [694.3-706.4] | 20856 [20830-21192] | 0 | 0 | 0 | 0 | 144.2 [141.9-144.2] | 142.5 [141.0-143.0] | 171.4 [169.1-175.0] | 216.3 [212.8-218.3] | 64.12 [63.09-64.15] | 6.68 [6.56-6.68] | 0 | 0 |
| default | 10 | independent-seats | 10 | 19034 [17696-19616] | 634.5 [589.9-653.9] | 19034 [17696-19616] | 0 | 0 | 0 | 0 | 15.5 [15.1-16.7] | 15.0 [15.0-17.0] | 21.0 [20.0-22.0] | 25.0 [24.3-27.0] | 0.00 [0.00-0.00] | 6.65 [6.45-7.20] | 0 | 0 |
| default | 10 | independent-seats | 50 | 20972 [20870-21086] | 699.1 [695.7-702.9] | 20972 [20870-21086] | 0 | 0 | 0 | 0 | 71.4 [71.0-71.8] | 70.7 [70.0-71.0] | 90.0 [87.0-90.1] | 105.9 [105.0-109.0] | 27.93 [27.78-28.07] | 6.62 [6.59-6.65] | 0 | 0 |
| default | 10 | moderate-traffic | 30 | 978 [973-1000] | 32.6 [32.4-33.3] | 976 [971-1000] | 2 [0-2] | 0 | 0 | 0 | 8.3 [8.1-8.6] | 7.9 [7.8-8.0] | 10.8 [10.5-10.9] | 25.2 [23.7-30.7] | 0.30 [0.27-0.33] | 2.86 [2.81-2.98] | 0 | 0 |
| default | 10 | single-seat | 100 | 10455 [10449-10461] | 348.5 [348.3-348.7] | 230 | 10225 [10219-10231] | 0 | 0 | 0 | 287.9 [287.8-288.3] | 286.3 [284.3-289.3] | 323.1 [319.8-345.8] | 341.9 [337.0-373.5] | 128.38 [128.33-128.53] | 13.90 [13.87-13.92] | 0 | 0 |
| default | 10 | single-seat | 20 | 9807 [9546-10212] | 326.9 [318.2-340.4] | 1414 [1374-1474] | 8393 [8172-8738] | 0 | 0 | 0 | 61.0 [58.6-62.7] | 61.4 [59.0-62.7] | 74.8 [70.3-79.0] | 81.6 [80.2-89.1] | 14.69 [14.10-15.05] | 14.81 [14.16-15.24] | 0 | 0 |
| default | 10 | single-seat | 50 | 10515 [10305-10867] | 350.5 [343.5-362.2] | 486 [476-502] | 10029 [9829-10365] | 0 | 0 | 0 | 142.8 [138.2-145.7] | 142.0 [137.0-145.0] | 164.0 [159.0-165.6] | 178.8 [170.0-183.9] | 56.47 [54.64-57.59] | 13.76 [13.27-14.08] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **default, pool 10, availability, 50 VUs**: active: Client ClientRead 0.36; active: CPU - 0.53; idle 2.93; idle in transaction 6.10
- **default, pool 10, booking-cancellation, 50 VUs**: active: Client ClientRead 0.19; active: CPU - 0.97; active: IO WalSync 0.73; active: Lock transactionid 0.52; active: Lock tuple 0.09; active: LWLock WALWrite 0.69; idle 1.77; idle in transaction 4.70; idle in transaction (aborted) 0.26
- **default, pool 10, independent-seats, 100 VUs**: active: Client ClientRead 0.19; active: CPU - 0.89; active: IO WalSync 0.82; active: IO WalWrite 0.01; active: LWLock WALWrite 1.16; idle 1.85; idle in transaction 5.06
- **default, pool 10, independent-seats, 10 VUs**: active: Client ClientRead 0.20; active: CPU - 0.93; active: IO WalSync 0.76; active: IO WalWrite 0.01; active: LWLock WALWrite 0.93; idle 2.54; idle in transaction 4.71
- **default, pool 10, independent-seats, 50 VUs**: active: Client ClientRead 0.23; active: CPU - 0.92; active: IO WalSync 0.82; active: IO WalWrite 0.01; active: LWLock WALWrite 1.22; idle 1.83; idle in transaction 4.98
- **default, pool 10, moderate-traffic, 30 VUs**: active: CPU - 0.05; active: IO WalSync 0.01; idle 9.85; idle in transaction 0.08
- **default, pool 10, single-seat, 100 VUs**: active: Client ClientRead 0.06; active: CPU - 0.36; active: IO WalSync 0.02; active: Lock transactionid 0.98; active: Lock tuple 5.74; idle 0.74; idle in transaction 1.71; idle in transaction (aborted) 0.40
- **default, pool 10, single-seat, 20 VUs**: active: Client ClientRead 0.05; active: CPU - 0.35; active: IO WalSync 0.08; active: Lock transactionid 1.02; active: Lock tuple 5.77; idle 0.72; idle in transaction 1.67; idle in transaction (aborted) 0.31
- **default, pool 10, single-seat, 50 VUs**: active: Client ClientRead 0.06; active: CPU - 0.41; active: IO WalSync 0.03; active: Lock transactionid 0.99; active: Lock tuple 5.73; idle 0.70; idle in transaction 1.73; idle in transaction (aborted) 0.37

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
