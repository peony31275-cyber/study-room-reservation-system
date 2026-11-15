# Cache benchmark results: 2026-11-13-cache-overhead-before

Measured by `benchmarks/run-cache-benchmarks.ps1` (method: `benchmarks/README.md`; analysis: `docs/performance/redis-benchmark.md`). Each cell is the median of the measured rounds, their range in brackets. One laptop runs k6, the application and Docker Desktop at once: the numbers compare caching off and on on this machine, measured the same way, and say nothing about production capacity.

## Environment

- **date**: 2026-11-13T20:08:50.1182452-08:00
- **cpu**: AMD Ryzen 7 5800U with Radeon Graphics
- **cores**: 8
- **logicalProcessors**: 16
- **memoryGB**: 15.3
- **availableMemoryMBAtStart**: 2911
- **timerResolutionMsAtStart**: 1
- **largestProcessesAtStart**: vmmem 2562 MB, MsMpEng 448 MB, Code 437 MB, ChatGPT Classic 422 MB, Code 389 MB, java 372 MB, Code 340 MB, claude 286 MB
- **os**: Microsoft Windows NT 10.0.19045.0, 64-bit
- **powerPlan**: High performance
- **java**: openjdk version "21.0.13" 2026-10-20 LTS / OpenJDK Runtime Environment Temurin-21.0.13+9 (build 21.0.13+9-LTS)
- **jvmOptions**: -Xms256m -Xmx256m
- **applicationJar**: target\before-release-first.jar (SHA-256 14515b84fdb681851d7c07f33dca2eb536d15d531d486d65118fa13ed5c8df00)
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
| independent | 50 | off | 1079.6 [1054.9-1138.6] | 32388 [31648-34158] | 0 | 0 | 0 | 48.00 [44.00-49.00] | 67.00 [64.61-68.00] | 83.14 [77.71-88.86] | 42.00 [38.99-43.00] | - | 0.000 | 0 | 8.72 [8.23-8.93] | 13.20 [12.49-13.51] | 30 | 0 | 0 | 0 |
| independent | 50 | on | 908.9 [853.8-951.5] | 27268 [25614-28544] | 0 | 0 | 0 | 55.53 [54.00-56.00] | 85.84 [75.00-97.56] | 107.52 [90.37-142.80] | 48.22 [48.00-49.00] | - | 1.973 [1.899-2.125] | 27268 [25614-28544] | 10.44 [9.96-11.15] | 15.67 [15.01-16.75] | 30 | 27268 [25614-28544] | 0 | 0 |
| independent | 50 | on-latency | 583.5 [579.6-591.6] | 17504 [17388-17748] | 0 | 0 | 0 | 86.71 [85.37-87.00] | 106.84 [105.97-109.41] | 126.00 [120.00-127.26] | 82.00 [81.01-82.01] | - | 21.302 [21.264-21.311] | 17504 [17388-17748] | 16.61 [16.39-16.73] | 25.11 [24.78-25.26] | 30 | 17504 [17388-17748] | 0 | 0 |
| independent | 50 | on-stopped | 992.6 [985.8-1024.1] | 29778 [29574-30722] | 0 | 0 | 0 | 52.24 [51.01-52.90] | 71.94 [68.01-73.29] | 85.24 [81.00-91.00] | 45.01 [44.99-45.99] | - | 0.005 [0.005-0.006] | 29778 [29574-30722] | 9.52 [9.22-9.60] | 14.35 [13.91-14.46] | 30 | 0 | 29778 [29574-30722] | 30 |
| independent | 50 | on-paused | 979.8 [969.9-1022.2] | 29394 [29096-30666] | 0 | 0 | 0 | 52.99 [51.00-53.00] | 73.00 [68.00-73.00] | 92.55 [83.00-95.00] | 45.58 [44.00-46.00] | - | 0.386 [0.369-0.387] | 29394 [29096-30666] | 9.65 [9.24-9.75] | 14.55 [13.95-14.70] | 30 | 0 | 29394 [29096-30666] | 43 |
| mixed | 50 | off | 1199.6 [1122.4-1205.6] | 35988 [33672-36168] | 0 | 0 | 0 | 49.73 [49.55-52.98] | 67.00 [66.08-72.00] | 77.51 [77.00-92.79] | 41.00 [41.00-44.00] | 40.00 [40.00-43.00] | 0.000 | 0 | 7.83 [7.80-8.45] | 11.74 [11.69-12.59] | 30 | 0 | 0 | 0 |
| mixed | 50 | on | 1728.4 [1716.8-1772.0] | 51852 [51504-53160] | 0 | 0 | 0 | 39.00 [39.00-39.99] | 54.00 [52.44-56.43] | 66.87 [64.30-68.16] | 30.00 [29.89-30.00] | 27.00 [26.01-27.00] | 2.942 [2.868-2.944] | 8642 [8584-8860] | 7.94 [7.73-7.95] | 3.33 [3.33-3.35] | 23 [16-23] | 8642 [8584-8860] | 0 | 0 |
| mixed | 50 | on-latency | 1392.4 [1390.0-1394.4] | 41772 [41700-41832] | 0 | 0 | 0 | 42.00 [42.00-42.00] | 53.00 [52.00-53.00] | 66.43 [65.06-67.21] | 36.83 [36.34-36.93] | 32.18 [32.00-32.39] | 21.758 [21.755-21.759] | 6962 [6950-6972] | 7.36 [7.32-7.36] | 0.60 [0.59-0.61] | 7 [5-13] | 6962 [6950-6972] | 0 | 0 |

## After the runs

Every other row of rooms, seats, amenities and accounts unchanged: True; reservations 0 (before: 0); Redis running healthy, 0 keys, no injected latency; read-your-writes checks over all runs: 64608, stale: 0.

Windows timer resolution at the start of each run (set by whichever application asks for the finest): 0.5 ms in 1 run(s), 1 ms in 23 run(s).
