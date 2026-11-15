# Cache benchmark results: 2026-11-13-cache-overhead-after

Measured by `benchmarks/run-cache-benchmarks.ps1` (method: `benchmarks/README.md`; analysis: `docs/performance/redis-benchmark.md`). Each cell is the median of the measured rounds, their range in brackets. One laptop runs k6, the application and Docker Desktop at once: the numbers compare caching off and on on this machine, measured the same way, and say nothing about production capacity.

## Environment

- **date**: 2026-11-13T20:30:19.2304554-08:00
- **cpu**: AMD Ryzen 7 5800U with Radeon Graphics
- **cores**: 8
- **logicalProcessors**: 16
- **memoryGB**: 15.3
- **availableMemoryMBAtStart**: 2446
- **timerResolutionMsAtStart**: 1
- **largestProcessesAtStart**: vmmem 2900 MB, ChatGPT Classic 516 MB, MsMpEng 438 MB, Code 426 MB, java 406 MB, Code 396 MB, Code 351 MB, Code 308 MB
- **os**: Microsoft Windows NT 10.0.19045.0, 64-bit
- **powerPlan**: High performance
- **java**: openjdk version "21.0.13" 2026-10-20 LTS / OpenJDK Runtime Environment Temurin-21.0.13+9 (build 21.0.13+9-LTS)
- **jvmOptions**: -Xms256m -Xmx256m
- **applicationJar**: target\study-room-reservation-0.1.0-SNAPSHOT.jar (SHA-256 41cf08990097726d5b9265e0427bfa27363a2f857bd55f353d4274528bbbc8b2)
- **docker**: 29.9.3 (linux/amd64)
- **dockerVm**: 16 CPUs, 7962750976 bytes, Docker Desktop, kernel 6.18.58.1-microsoft-standard-WSL2
- **postgres**: PostgreSQL 18.6 on x86_64-pc-linux-musl, compiled by gcc (Alpine 15.2.0) 15.2.0, 64-bit
- **postgresSettings**: deadlock_timeout=1000ms, effective_io_concurrency=16, lock_timeout=0ms, max_connections=100, shared_buffers=163848kB, synchronous_commit=on, wal_sync_method=fdatasync, work_mem=4096kB
- **redis**: Redis 8.10.3 (redis:8.10.3-alpine), maxmemory=134217728, maxmemory-policy=allkeys-lru, save='', appendonly=no
- **k6**: k6.exe v1.8.2 (commit/682f083071, go1.26.9, windows/amd64)
- **clientAndServer**: k6, the application instances (one JVM each) and Docker Desktop (PostgreSQL, Redis) share this one machine
- **instances**: caching off on 8080 and caching on on 8081, side by side; for the multi-instance experiment, two of each mode, started for it
- **application**: dev profile; pool 20 (connection-timeout 5000 ms); lifecycle job off; cache TTL 15 s; Redis timeout 250 ms, connect 500 ms; failure-backoff 1 s
- **dataset**: 10 active rooms, 120 active seats, 11 accounts, 0 reservations (before the fixture); fixture: room TMP-S17-BENCH with 100 seats, 100 students, 40 holders with 120 background reservations
- **plan**: full
- **experiments**: overhead
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15
- **outageSeconds**: 100
- **redisLatencyMs**: 20

## The after-commit invalidation's cost

Caching off, and caching on with Redis normal, slowed by 20 ms per packet from Redis (tc netem), stopped, and paused (hung). "After-commit" is the time each committing request spent invalidating, its database connection still checked out; "hold" how long requests held connections, all requests counted.

| Workload | VUs | Condition | req/s | ok | 409 | 503 | 500 | book p50 ms | book p95 ms | book p99 ms | cancel p50 ms | availability p50 ms | After-commit mean ms | After-commit runs | Conn hold ms | Conn wait ms | Pending max | Invalidations done | Deferred | Cache errors |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| independent | 50 | off | 1089.4 [816.3-1096.5] | 32682 [24488-32894] | 0 | 0 | 0 | 48.00 [47.98-61.00] | 64.01 [64.00-97.94] | 77.00 [75.00-132.69] | 42.00 [41.01-53.00] | - | 0.000 | 0 | 8.64 [8.57-11.68] | 13.08 [12.99-17.47] | 30 | 0 | 0 | 0 |
| independent | 50 | on | 991.5 [839.5-1042.4] | 29744 [25186-31272] | 0 | 0 | 0 | 53.00 [50.00-60.00] | 70.00 [67.00-92.66] | 83.10 [77.99-119.15] | 46.00 [43.80-51.04] | - | 2.234 [2.103-2.677] | 29744 [25186-31272] | 9.54 [9.05-11.34] | 13.26 [12.61-15.60] | 30 [29-30] | 29744 [25186-31272] | 0 | 0 |
| independent | 50 | on-latency | 957.4 [956.9-991.3] | 28722 [28706-29740] | 0 | 0 | 0 | 54.28 [53.00-54.83] | 71.00 [65.90-72.78] | 84.43 [75.91-87.37] | 47.00 [46.00-47.00] | - | 22.283 [22.203-22.319] | 28722 [28706-29740] | 9.87 [9.51-9.87] | 3.74 [3.30-3.79] | 15 [12-15] | 28722 [28706-29740] | 0 | 0 |
| independent | 50 | on-stopped | 1017.3 [1005.7-1025.7] | 30518 [30172-30770] | 0 | 0 | 0 | 52.00 [51.00-52.00] | 68.53 [67.99-70.00] | 81.00 [79.70-82.83] | 45.00 [44.01-45.00] | - | 0.005 [0.005-0.006] | 30518 [30172-30770] | 9.28 [9.20-9.40] | 14.01 [13.89-14.17] | 30 | 0 | 30518 [30172-30770] | 30 [30-31] |
| independent | 50 | on-paused | 1012.7 [998.9-1023.0] | 30380 [29966-30690] | 0 | 0 | 0 | 51.00 [51.00-52.00] | 69.00 [67.32-70.21] | 86.99 [81.00-87.73] | 44.00 [44.00-45.00] | - | 0.634 [0.622-0.640] | 30380 [29966-30690] | 9.25 [9.15-9.38] | 13.84 [13.70-14.03] | 30 | 0 | 30380 [29966-30690] | 73 |
| mixed | 50 | off | 1189.6 [1183.2-1199.6] | 35688 [35496-35988] | 0 | 0 | 0 | 50.00 [49.96-50.99] | 67.01 [66.00-67.03] | 79.00 [77.00-79.27] | 41.99 [41.24-42.00] | 40.99 [40.01-41.00] | 0.000 | 0 | 7.90 [7.83-7.96] | 11.83 [11.74-11.90] | 30 | 0 | 0 | 0 |
| mixed | 50 | on | 1831.6 [1812.8-1847.6] | 54948 [54384-55428] | 0 | 0 | 0 | 39.00 [39.00-39.50] | 53.01 [51.00-54.00] | 65.05 [59.98-69.20] | 29.00 [29.00-30.00] | 25.00 [25.00-25.09] | 3.026 [3.021-3.085] | 9158 [9064-9238] | 7.44 [7.38-7.57] | 2.85 [2.82-2.86] | 17 [14-28] | 9158 [9064-9238] | 0 | 0 |
| mixed | 50 | on-latency | 1437.2 [1436.4-1452.4] | 43116 [43092-43572] | 0 | 0 | 0 | 42.00 [41.99-42.00] | 52.00 [51.24-54.00] | 60.12 [59.00-60.62] | 36.00 [36.00-37.00] | 31.00 [31.00-31.00] | 21.796 [21.775-21.857] | 7186 [7182-7262] | 4.56 [4.54-4.68] | 0.13 [0.10-0.13] | 1 [0-5] | 7186 [7182-7262] | 0 | 0 |

## After the runs

Every other row of rooms, seats, amenities and accounts unchanged: True; reservations 0 (before: 0); Redis running healthy, 0 keys, no injected latency; read-your-writes checks over all runs: 66952, stale: 0.

Windows timer resolution at the start of each run (set by whichever application asks for the finest): 0.5 ms in 1 run(s), 1 ms in 23 run(s).
