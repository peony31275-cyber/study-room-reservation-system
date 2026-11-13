# Benchmark results: 2026-11-12-pools

Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of 3 runs of 30 s each, the range in brackets; each configuration was warmed up first. One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations on this machine and say nothing about production capacity.

## Environment

- **date**: 2026-11-12T19:21:16.9981066-08:00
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
- **poolSizes**: 5 10 20 40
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
| default | 10 | booking-cancellation | 50 | 20161 [19818-20351] | 672.0 [660.6-678.4] | 14906 [14578-14920] | 5255 [5240-5431] | 0 | 0 | 0 | 55.6 [55.1-57.0] | 55.0 [54.0-56.0] | 74.0 [72.0-76.3] | 87.0 [86.0-94.0] | 19.80 [19.60-20.33] | 6.90 [6.83-7.03] | 0 | 0 |
| default | 10 | independent-seats | 100 | 20266 [19190-21248] | 675.5 [639.7-708.3] | 20266 [19190-21248] | 0 | 0 | 0 | 0 | 148.2 [141.5-156.6] | 146.0 [140.1-150.5] | 184.6 [169.2-216.2] | 231.0 [211.0-262.3] | 65.92 [62.95-69.61] | 6.88 [6.55-7.30] | 0 | 0 |
| default | 10 | single-seat | 100 | 10602 [9666-10673] | 353.4 [322.2-355.8] | 232 [212-234] | 10370 [9454-10439] | 0 | 0 | 0 | 284.0 [282.1-311.5] | 282.2 [280.0-308.4] | 321.0 [318.4-355.6] | 381.0 [354.3-393.6] | 126.66 [125.80-138.85] | 13.66 [13.55-15.11] | 0 | 0 |
| default | 20 | booking-cancellation | 50 | 25978 [24927-25988] | 865.9 [830.9-866.3] | 18760 [18234-18782] | 7206 [6693-7218] | 0 | 0 | 0 | 39.3 [39.0-41.6] | 37.0 [37.0-39.0] | 59.6 [59.0-64.0] | 73.0 [72.0-82.0] | 7.45 [7.33-8.07] | 11.00 [11.00-11.49] | 0 | 0 |
| default | 20 | independent-seats | 100 | 26228 [25208-28204] | 874.3 [840.3-940.1] | 26228 [25208-28204] | 0 | 0 | 0 | 0 | 114.4 [106.3-119.0] | 108.0 [104.2-117.0] | 171.5 [150.3-172.0] | 212.5 [184.0-238.6] | 44.90 [41.74-46.71] | 10.91 [10.10-11.36] | 0 | 0 |
| default | 20 | single-seat | 100 | 10630 [10111-10687] | 354.3 [337.0-356.2] | 266 [252-266] | 10364 [9859-10421] | 0 | 0 | 0 | 283.2 [281.8-297.9] | 282.0 [280.0-296.9] | 322.4 [320.9-339.6] | 370.3 [356.3-372.4] | 112.13 [111.58-117.94] | 27.75 [27.61-29.28] | 0 | 0 |
| default | 40 | booking-cancellation | 50 | 26116 [25265-26727] | 870.5 [842.2-890.9] | 19644 [19106-20146] | 6472 [6159-6581] | 0 | 0 | 0 | 38.4 [36.8-39.8] | 32.0 [31.0-33.0] | 77.0 [73.0-80.0] | 103.4 [101.0-109.2] | 0.03 [0.03-0.06] | 17.86 [17.08-18.51] | 0 | 0 |
| default | 40 | independent-seats | 100 | 30658 [27760-32932] | 1021.9 [925.3-1097.7] | 30658 [27760-32932] | 0 | 0 | 0 | 0 | 97.6 [90.9-107.9] | 94.0 [88.0-100.0] | 155.4 [141.6-175.6] | 196.0 [179.2-253.7] | 28.36 [26.38-31.36] | 18.98 [17.64-21.01] | 0 | 0 |
| default | 40 | single-seat | 100 | 9441 [8741-9561] | 314.7 [291.4-318.7] | 322 [300-324] | 9119 [8441-9237] | 0 | 0 | 0 | 319.5 [315.4-344.8] | 318.1 [312.0-330.1] | 376.5 [364.9-452.5] | 397.5 [395.7-519.2] | 94.46 [93.29-101.93] | 63.41 [62.53-68.40] | 0 | 0 |
| default | 5 | booking-cancellation | 50 | 12883 [12866-13338] | 429.4 [428.9-444.6] | 9798 [9742-9924] | 3124 [3085-3414] | 0 | 0 | 0 | 97.4 [93.4-97.7] | 95.0 [92.0-96.1] | 121.9 [116.0-125.1] | 150.1 [135.0-153.0] | 42.28 [40.56-42.42] | 5.36 [5.17-5.37] | 0 | 0 |
| default | 5 | independent-seats | 100 | 13908 [13534-14248] | 463.6 [451.1-474.9] | 13908 [13534-14248] | 0 | 0 | 0 | 0 | 216.8 [211.6-222.6] | 215.4 [210.4-217.8] | 255.4 [246.0-269.2] | 314.5 [306.7-349.2] | 102.11 [99.68-104.81] | 4.94 [4.80-5.10] | 0 | 0 |
| default | 5 | single-seat | 100 | 10577 [10336-10660] | 352.6 [344.5-355.3] | 218 [210-218] | 10359 [10126-10442] | 0 | 0 | 0 | 284.6 [282.6-291.2] | 281.0 [280.0-287.0] | 326.0 [315.3-327.9] | 352.0 [348.9-382.5] | 134.03 [133.09-137.12] | 6.57 [6.52-6.75] | 0 | 0 |

Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. "503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. Latency is k6's http_req_duration (sending, waiting, receiving).

## Where the database connections spent their time

The average number of the application's connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.

- **default, pool 10, booking-cancellation, 50 VUs**: active: Client ClientRead 0.24; active: CPU - 0.87; active: IO WalSync 0.73; active: IO WalWrite 0.01; active: Lock transactionid 0.51; active: Lock tuple 0.07; active: LWLock WALWrite 0.68; idle 1.77; idle in transaction 4.78; idle in transaction (aborted) 0.29
- **default, pool 10, independent-seats, 100 VUs**: active: Client ClientRead 0.21; active: CPU - 0.90; active: IO WalSync 0.83; active: IO WalWrite 0.01; active: LWLock WALWrite 1.13; idle 1.85; idle in transaction 5.09
- **default, pool 10, single-seat, 100 VUs**: active: Client ClientRead 0.07; active: CPU - 0.37; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 5.77; idle 0.73; idle in transaction 1.70; idle in transaction (aborted) 0.36
- **default, pool 20, booking-cancellation, 50 VUs**: active: Client ClientRead 0.63; active: CPU - 1.25; active: IO WalInitWrite 0.01; active: IO WalSync 0.86; active: IO WalWrite 0.01; active: Lock transactionid 2.07; active: Lock tuple 0.80; active: LWLock WALWrite 1.53; idle 3.45; idle in transaction 8.91; idle in transaction (aborted) 0.55
- **default, pool 20, independent-seats, 100 VUs**: active: Client ClientRead 0.72; active: CPU - 1.45; active: IO WalSync 0.89; active: IO WalWrite 0.02; active: LWLock BufferContent 0.01; active: LWLock WALWrite 2.64; idle 3.94; idle in transaction 10.23
- **default, pool 20, single-seat, 100 VUs**: active: Client ClientRead 0.14; active: CPU - 0.31; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 15.78; idle 0.72; idle in transaction 1.74; idle in transaction (aborted) 0.35
- **default, pool 40, booking-cancellation, 50 VUs**: active: Client ClientRead 1.14; active: CPU - 1.37; active: IO WalSync 0.88; active: IO WalWrite 0.01; active: Lock transactionid 4.15; active: Lock tuple 4.15; active: LWLock BufferContent 0.01; active: LWLock LockManager 0.01; active: LWLock WALWrite 2.37; idle 13.09; idle in transaction 12.34; idle in transaction (aborted) 0.66
- **default, pool 40, independent-seats, 100 VUs**: active: Client ClientRead 1.33; active: CPU - 1.76; active: IO WalSync 0.91; active: IO WalWrite 0.01; active: LWLock BufferContent 0.06; active: LWLock WALWrite 5.57; idle 8.81; idle in transaction 21.12
- **default, pool 40, single-seat, 100 VUs**: active: Client ClientRead 0.17; active: CPU - 0.25; active: IO WalSync 0.01; active: Lock transactionid 0.98; active: Lock tuple 35.75; idle 0.71; idle in transaction 1.75; idle in transaction (aborted) 0.39
- **default, pool 5, booking-cancellation, 50 VUs**: active: Client ClientRead 0.06; active: CPU - 0.52; active: IO WalSync 0.53; active: Lock transactionid 0.07; active: LWLock WALWrite 0.22; idle 1.00; idle in transaction 2.47; idle in transaction (aborted) 0.12
- **default, pool 5, independent-seats, 100 VUs**: active: Client ClientRead 0.04; active: CPU - 0.50; active: IO WalSync 0.69; active: LWLock WALWrite 0.29; idle 0.93; idle in transaction 2.50
- **default, pool 5, single-seat, 100 VUs**: active: Client ClientRead 0.04; active: CPU - 0.37; active: IO WalSync 0.01; active: Lock transactionid 0.94; active: Lock tuple 0.78; idle 0.69; idle in transaction 1.75; idle in transaction (aborted) 0.40

After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to 0 rows; pg_stat_database reports 0 deadlocks in this database since its statistics were last reset.
