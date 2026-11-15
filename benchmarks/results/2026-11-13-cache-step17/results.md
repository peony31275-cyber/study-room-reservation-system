# Cache benchmark results: 2026-11-13-cache-step17

Measured by `benchmarks/run-cache-benchmarks.ps1` (method: `benchmarks/README.md`; analysis: `docs/performance/redis-benchmark.md`). Each cell is the median of the measured rounds, their range in brackets. One laptop runs k6, the application and Docker Desktop at once: the numbers compare caching off and on on this machine, measured the same way, and say nothing about production capacity.

## Environment

- **date**: 2026-11-13T20:51:48.9299242-08:00
- **cpu**: AMD Ryzen 7 5800U with Radeon Graphics
- **cores**: 8
- **logicalProcessors**: 16
- **memoryGB**: 15.3
- **availableMemoryMBAtStart**: 2431
- **timerResolutionMsAtStart**: 1
- **largestProcessesAtStart**: vmmem 2944 MB, ChatGPT Classic 455 MB, Code 444 MB, MsMpEng 436 MB, java 406 MB, Code 399 MB, Code 351 MB, Code 315 MB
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
- **experiments**: contention, outage, multi
- **repeats**: 3
- **measureSeconds**: 30
- **warmupSeconds**: 15
- **outageSeconds**: 100
- **redisLatencyMs**: 20

## Caching off against caching on

"Hit %" is hits among the lookups that reached the cache; "PG queries/req" is availability queries that reached PostgreSQL per measured request; "hold" is how long a request held a database connection, on average; "pending max" the most requests waiting for a connection in any 500 ms sample; CPU in cores (CPU seconds per second).

| Experiment | VUs | Cache | Requests | req/s | ok | 409 | 503 | 500 | avg ms | p50 ms | p95 ms | p99 ms | Hit % | PG queries/req | Invalidations | Cache errors | Conn wait ms | Conn hold ms | Pending max | PG CPU | Redis CPU | JVM CPU |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| contention | 50 | off | 9403 [9399-9434] | 313.4 [313.3-314.5] | 566 [566-568] | 8837 [8833-8866] | 0 | 0 | 159.71 [159.17-159.75] | 161.41 [161.00-161.50] | 172.00 [171.81-173.27] | 196.00 [179.66-202.24] | - | 0.000 | 0 | 0 | 47.24 [47.09-47.25] | 31.37 [31.25-31.37] | 30 | 0.79 [0.77-0.79] | 0.02 [0.02-0.02] | 0.94 [0.90-0.98] |
| contention | 50 | on | 9266 [9254-9429] | 308.9 [308.5-314.3] | 566 [562-572] | 8704 [8688-8857] | 0 | 0 | 162.09 [159.28-162.29] | 163.01 [161.02-163.70] | 176.01 [173.89-182.15] | 202.99 [184.00-212.56] | 0.0 | 0.000 | 566 [562-572] | 0 | 47.89 [47.08-47.94] | 31.84 [31.28-31.88] | 30 | 0.79 [0.79-0.80] | 0.02 [0.02-0.02] | 0.96 [0.93-1.19] |

### The change from caching off to caching on, from the medians

| Experiment | VUs | req/s off -> on | avg ms off -> on | p50 ms off -> on | p95 ms off -> on | p99 ms off -> on | PG queries/req off -> on |
|---|---|---|---|---|---|---|---|
| contention | 50 | 313.4 -> 308.9 (1.5 % less) | 159.71 -> 162.09 (1.5 % higher) | 161.41 -> 163.01 (1.0 % higher) | 172.00 -> 176.01 (2.3 % higher) | 196.00 -> 202.99 (3.6 % higher) | 0.000 -> 0.000 (-) |

### Per endpoint (medians)

| Experiment | VUs | Cache | Endpoint | Requests | ok | 409 | p50 ms | p95 ms | p99 ms |
|---|---|---|---|---|---|---|---|---|---|
| contention | 50 | off | book | 9120 [9116-9150] | 283 [283-284] | 8837 [8833-8866] | 161.67 [161.01-161.73] | 172.01 [171.95-173.38] | 197.05 [179.86-202.32] |
| contention | 50 | off | cancel | 283 [283-284] | 283 [283-284] | 0 | 104.38 [104.00-104.61] | 110.99 [110.81-111.44] | 121.66 [117.39-126.50] |
| contention | 50 | on | book | 8985 [8971-9143] | 283 [281-286] | 8704 [8688-8857] | 163.43 [161.39-163.99] | 176.31 [174.00-182.72] | 203.39 [184.31-213.30] |
| contention | 50 | on | cancel | 283 [281-286] | 283 [281-286] | 0 | 105.33 [104.03-105.81] | 113.64 [111.82-117.29] | 154.40 [122.12-158.43] |

### Cache, Redis and PostgreSQL detail (caching on; medians)

| Experiment | VUs | Hits | Misses | Coalesced | Fallbacks | PG availability queries | PG query mean ms | MGET mean ms (client) | Redis commands | Redis used memory MB | After-commit mean ms | Stale reads | PG commits |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| contention | 50 | 0 | 0 | 0 | 0 | 0 | 0.00 | 0.00 | 580 [576-586] | 1.6 [1.6-1.6] | 1.30 [1.28-1.31] | 0 | 10654 [10630-10790] |

PostgreSQL commits per run, caching off, for comparison: contention 50 VUs: 10759.

## Redis outage and recovery

A constant load (availability reads, and every fifth iteration a booking and its cancellation) through an outage the runner staged. Times are seconds from the start of the run. Each bucket is 5 s of availability requests.

### pause, round 1, 20 VUs, caching on

Actions: pause Redis: issued at 31.06 s, done at 31.33 s; resume Redis: issued at 61.02 s, done at 61.29 s; Redis healthy (Docker health check) at 72.08 s. In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from 31.56 s to 61.57 s; hits again from 62.66 s. Totals: 112817 requests, ok 112817, 409 0, 503 0, 500 0, network errors 0; cache: hits 42197, misses 8413, fallbacks 18798, errors 43, invalidations done 24701, deferred 7529, retried 1.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 5599 | 0 | 7.00 | 17.00 | 20.00 | 24.41 | 0 | 2535 |
| 5 | 5101 | 0 | 8.00 | 18.99 | 21.00 | 29.00 | 0 | 3076 |
| 10 | 4803 | 0 | 8.99 | 20.00 | 23.00 | 36.01 | 0 | 2785 |
| 15 | 4747 | 0 | 9.00 | 20.00 | 23.00 | 31.00 | 0 | 2037 |
| 20 | 4579 | 0 | 9.00 | 21.00 | 24.99 | 39.02 | 0 | 2700 |
| 25 | 4471 | 0 | 9.00 | 21.99 | 25.00 | 32.05 | 0 | 2617 |
| 30 | 3380 | 0 | 18.99 | 24.00 | 27.00 | 271.00 | 2074 | 431 |
| 35 | 3169 | 0 | 19.99 | 25.00 | 31.98 | 281.00 | 2618 | 0 |
| 40 | 3131 | 0 | 20.00 | 25.01 | 32.02 | 282.28 | 2614 | 0 |
| 45 | 3146 | 0 | 20.00 | 25.01 | 32.34 | 286.75 | 2016 | 0 |
| 50 | 3091 | 0 | 20.00 | 26.00 | 31.00 | 286.84 | 2548 | 0 |
| 55 | 3089 | 0 | 20.00 | 26.00 | 31.00 | 284.00 | 2536 | 0 |
| 60 | 3384 | 0 | 19.00 | 27.00 | 32.00 | 285.99 | 663 | 704 |
| 65 | 4103 | 0 | 10.00 | 24.00 | 28.75 | 45.29 | 0 | 1890 |
| 70 | 4107 | 0 | 10.00 | 24.00 | 27.54 | 37.35 | 0 | 2238 |
| 75 | 4190 | 0 | 10.00 | 23.00 | 27.00 | 32.00 | 0 | 2457 |
| 80 | 4121 | 0 | 10.00 | 24.00 | 29.01 | 40.51 | 0 | 2199 |
| 85 | 4100 | 0 | 10.00 | 24.00 | 28.00 | 35.11 | 0 | 2327 |
| 90 | 4080 | 0 | 10.00 | 24.00 | 28.00 | 44.50 | 0 | 2371 |
| 95 | 4196 | 0 | 10.00 | 23.00 | 26.99 | 37.39 | 0 | 1869 |

### pause, round 2, 20 VUs, caching on

Actions: pause Redis: issued at 31.01 s, done at 31.28 s; resume Redis: issued at 60.98 s, done at 61.26 s; Redis healthy (Docker health check) at 71.9 s. In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from 31.87 s to 61.68 s; hits again from 62.78 s. Totals: 112020 requests, ok 112020, 409 0, 503 0, 500 0, network errors 0; cache: hits 40961, misses 8964, fallbacks 18791, errors 43, invalidations done 24489, deferred 7511, retried 1.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 5584 | 0 | 7.26 | 17.00 | 19.00 | 28.59 | 0 | 2403 |
| 5 | 5116 | 0 | 8.00 | 19.00 | 22.00 | 28.00 | 0 | 2958 |
| 10 | 4879 | 0 | 8.00 | 20.00 | 23.00 | 31.00 | 0 | 2991 |
| 15 | 4661 | 0 | 9.00 | 20.00 | 23.00 | 31.55 | 0 | 2229 |
| 20 | 4664 | 0 | 9.00 | 20.99 | 23.00 | 27.00 | 0 | 2923 |
| 25 | 4428 | 0 | 9.00 | 22.00 | 25.01 | 33.00 | 0 | 2585 |
| 30 | 3387 | 0 | 18.01 | 24.00 | 27.00 | 286.34 | 2292 | 213 |
| 35 | 3069 | 0 | 20.00 | 27.00 | 33.01 | 284.00 | 1865 | 0 |
| 40 | 3181 | 0 | 19.99 | 25.00 | 29.01 | 281.70 | 2619 | 0 |
| 45 | 3112 | 0 | 20.00 | 26.00 | 31.00 | 282.49 | 2544 | 0 |
| 50 | 3148 | 0 | 20.00 | 25.00 | 28.34 | 37.01 | 2614 | 0 |
| 55 | 3056 | 0 | 20.00 | 26.95 | 33.15 | 281.98 | 2562 | 0 |
| 60 | 3044 | 0 | 21.00 | 27.01 | 32.99 | 49.44 | 478 | 5 |
| 65 | 3871 | 0 | 11.00 | 25.00 | 29.43 | 45.44 | 0 | 1690 |
| 70 | 4172 | 0 | 10.00 | 24.00 | 27.00 | 37.00 | 0 | 2451 |
| 75 | 4128 | 0 | 10.00 | 23.01 | 27.00 | 37.52 | 0 | 2443 |
| 80 | 4145 | 0 | 10.00 | 23.00 | 26.00 | 33.99 | 0 | 2459 |
| 85 | 4160 | 0 | 10.00 | 23.00 | 27.00 | 32.01 | 0 | 1789 |
| 90 | 4190 | 0 | 10.00 | 23.00 | 28.00 | 32.99 | 0 | 2481 |
| 95 | 4025 | 0 | 10.00 | 24.00 | 28.41 | 50.13 | 0 | 2290 |

### pause, round 3, 20 VUs, caching on

Actions: pause Redis: issued at 31 s, done at 31.26 s; resume Redis: issued at 61.03 s, done at 61.29 s; Redis healthy (Docker health check) at 71.99 s. In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from 31.91 s to 61.83 s; hits again from 62.84 s. Totals: 109683 requests, ok 109683, 409 0, 503 0, 500 0, network errors 0; cache: hits 41151, misses 8033, fallbacks 18664, errors 43, invalidations done 23860, deferred 7478, retried 2.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 5176 | 0 | 8.00 | 18.01 | 24.00 | 56.55 | 0 | 2291 |
| 5 | 4888 | 0 | 8.00 | 20.00 | 24.00 | 28.39 | 0 | 2923 |
| 10 | 4694 | 0 | 8.99 | 20.29 | 24.01 | 31.68 | 0 | 2100 |
| 15 | 4742 | 0 | 8.99 | 20.01 | 22.99 | 26.99 | 0 | 2906 |
| 20 | 4566 | 0 | 9.00 | 21.00 | 24.32 | 41.11 | 0 | 2604 |
| 25 | 4514 | 0 | 9.00 | 22.00 | 25.00 | 31.34 | 0 | 2717 |
| 30 | 3211 | 0 | 18.00 | 26.01 | 66.58 | 275.17 | 2202 | 213 |
| 35 | 3174 | 0 | 20.00 | 25.00 | 31.57 | 273.62 | 1980 | 0 |
| 40 | 3112 | 0 | 20.00 | 26.00 | 30.29 | 56.60 | 2554 | 0 |
| 45 | 3155 | 0 | 20.00 | 25.00 | 28.58 | 287.00 | 2601 | 0 |
| 50 | 3085 | 0 | 20.00 | 26.00 | 30.41 | 275.64 | 2533 | 0 |
| 55 | 3134 | 0 | 20.00 | 25.00 | 30.00 | 279.26 | 2603 | 0 |
| 60 | 3384 | 0 | 19.00 | 28.00 | 33.00 | 276.46 | 330 | 1005 |
| 65 | 4110 | 0 | 10.00 | 23.37 | 27.00 | 41.50 | 0 | 1892 |
| 70 | 4100 | 0 | 10.00 | 24.00 | 27.01 | 33.00 | 0 | 2390 |
| 75 | 4196 | 0 | 10.00 | 23.00 | 26.08 | 32.40 | 0 | 2424 |
| 80 | 4104 | 0 | 10.00 | 23.01 | 28.99 | 39.01 | 0 | 2468 |
| 85 | 3845 | 0 | 11.00 | 26.00 | 30.66 | 44.70 | 0 | 2201 |
| 90 | 3473 | 0 | 12.00 | 28.75 | 35.57 | 56.51 | 0 | 1622 |
| 95 | 3682 | 0 | 11.00 | 26.00 | 32.25 | 49.00 | 0 | 2037 |

### stop, round 1, 20 VUs, caching on

Actions: stop Redis: issued at 31.01 s, done at 32.05 s; start Redis: issued at 61 s, done at 62.32 s; Redis healthy (Docker health check) at 63.51 s. In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from 32.28 s to 63.78 s; hits again from 64.85 s. Totals: 112882 requests, ok 112882, 409 0, 503 0, 500 0, network errors 0; cache: hits 31889, misses 13210, fallbacks 22373, errors 48, invalidations done 23301, deferred 8951, retried 1.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 4200 | 0 | 10.00 | 24.63 | 30.69 | 40.77 | 0 | 1843 |
| 5 | 5420 | 0 | 7.00 | 18.00 | 39.51 | 87.04 | 0 | 3272 |
| 10 | 5980 | 0 | 7.00 | 15.00 | 18.00 | 24.00 | 0 | 3647 |
| 15 | 5885 | 0 | 7.00 | 16.00 | 18.62 | 25.73 | 0 | 2688 |
| 20 | 5715 | 0 | 7.00 | 17.00 | 19.00 | 25.00 | 0 | 3403 |
| 25 | 5800 | 0 | 7.00 | 16.99 | 20.08 | 26.00 | 0 | 2669 |
| 30 | 4255 | 0 | 15.00 | 23.24 | 29.00 | 39.38 | 2129 | 1151 |
| 35 | 3790 | 0 | 16.00 | 21.24 | 25.58 | 47.06 | 3112 | 0 |
| 40 | 3661 | 0 | 17.00 | 21.54 | 24.58 | 33.08 | 3059 | 0 |
| 45 | 3391 | 0 | 18.00 | 25.01 | 30.25 | 47.21 | 1998 | 0 |
| 50 | 3409 | 0 | 18.01 | 23.28 | 29.00 | 39.87 | 2809 | 0 |
| 55 | 3302 | 0 | 19.00 | 24.11 | 28.33 | 40.72 | 2758 | 0 |
| 60 | 3070 | 0 | 20.01 | 28.25 | 34.00 | 39.00 | 1927 | 3 |
| 65 | 2970 | 0 | 22.00 | 30.99 | 35.00 | 41.00 | 0 | 8 |
| 70 | 2865 | 0 | 23.00 | 30.99 | 35.92 | 43.08 | 0 | 17 |
| 75 | 2833 | 0 | 23.00 | 31.54 | 36.01 | 45.00 | 0 | 12 |
| 80 | 2745 | 0 | 24.00 | 32.01 | 39.39 | 56.32 | 0 | 1 |
| 85 | 3536 | 0 | 12.00 | 27.01 | 32.26 | 43.30 | 0 | 1967 |
| 90 | 3907 | 0 | 10.01 | 24.01 | 29.00 | 42.00 | 0 | 2264 |
| 95 | 3896 | 0 | 11.00 | 25.00 | 28.99 | 39.29 | 0 | 1738 |

### stop, round 2, 20 VUs, caching on

Actions: stop Redis: issued at 30.97 s, done at 32.62 s; start Redis: issued at 60.93 s, done at 62.35 s; Redis healthy (Docker health check) at 63.49 s. In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from 32.4 s to 63.66 s; hits again from 64.55 s. Totals: 110648 requests, ok 110648, 409 0, 503 0, 500 0, network errors 0; cache: hits 41286, misses 8068, fallbacks 19339, errors 39, invalidations done 23887, deferred 7725, retried 1.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 5500 | 0 | 7.00 | 17.01 | 20.31 | 27.30 | 0 | 2518 |
| 5 | 4800 | 0 | 9.00 | 20.00 | 24.00 | 37.00 | 0 | 2939 |
| 10 | 4600 | 0 | 9.00 | 20.56 | 24.76 | 35.00 | 0 | 2708 |
| 15 | 4420 | 0 | 9.00 | 21.01 | 25.91 | 37.01 | 0 | 2619 |
| 20 | 4580 | 0 | 9.00 | 20.99 | 24.00 | 30.00 | 0 | 2062 |
| 25 | 4324 | 0 | 10.00 | 22.30 | 26.94 | 34.97 | 0 | 2575 |
| 30 | 3673 | 0 | 17.99 | 24.00 | 29.00 | 53.40 | 1678 | 947 |
| 35 | 3212 | 0 | 19.02 | 25.00 | 29.07 | 37.00 | 2671 | 0 |
| 40 | 3207 | 0 | 19.85 | 24.99 | 29.53 | 41.00 | 2638 | 0 |
| 45 | 3070 | 0 | 20.01 | 26.01 | 31.00 | 50.22 | 2523 | 0 |
| 50 | 2923 | 0 | 21.00 | 27.40 | 34.90 | 53.39 | 1900 | 0 |
| 55 | 3104 | 0 | 20.00 | 26.00 | 30.00 | 40.61 | 2595 | 0 |
| 60 | 3083 | 0 | 21.00 | 27.00 | 31.00 | 36.09 | 1599 | 26 |
| 65 | 4134 | 0 | 10.00 | 23.72 | 27.51 | 36.68 | 0 | 2428 |
| 70 | 4211 | 0 | 10.00 | 22.99 | 26.00 | 30.99 | 0 | 2633 |
| 75 | 4190 | 0 | 10.00 | 23.00 | 27.00 | 33.63 | 0 | 1937 |
| 80 | 4264 | 0 | 10.00 | 22.99 | 27.00 | 35.78 | 0 | 2559 |
| 85 | 3827 | 0 | 11.00 | 25.00 | 30.34 | 41.36 | 0 | 2223 |
| 90 | 3765 | 0 | 11.00 | 25.13 | 30.83 | 37.00 | 0 | 2156 |
| 95 | 4149 | 0 | 10.00 | 23.00 | 28.00 | 37.00 | 0 | 1917 |

### stop, round 3, 20 VUs, caching on

Actions: stop Redis: issued at 31.01 s, done at 32.35 s; start Redis: issued at 61.05 s, done at 62.58 s; Redis healthy (Docker health check) at 63.81 s. In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from 32.16 s to 64.47 s; hits again from 65.48 s. Totals: 110599 requests, ok 110599, 409 0, 503 0, 500 0, network errors 0; cache: hits 39006, misses 9010, fallbacks 19870, errors 50, invalidations done 23657, deferred 7927, retried 1.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 5596 | 0 | 7.01 | 17.00 | 20.00 | 24.00 | 0 | 2366 |
| 5 | 5113 | 0 | 8.00 | 18.38 | 21.01 | 37.61 | 0 | 3016 |
| 10 | 4817 | 0 | 8.99 | 20.00 | 24.00 | 33.59 | 0 | 2748 |
| 15 | 4713 | 0 | 9.00 | 20.01 | 24.09 | 38.25 | 0 | 2746 |
| 20 | 4561 | 0 | 9.00 | 21.00 | 23.01 | 30.00 | 0 | 2625 |
| 25 | 4401 | 0 | 9.00 | 22.00 | 25.00 | 37.21 | 0 | 1905 |
| 30 | 3448 | 0 | 19.00 | 26.00 | 31.00 | 36.76 | 1564 | 935 |
| 35 | 3234 | 0 | 19.99 | 24.61 | 27.48 | 38.95 | 2682 | 0 |
| 40 | 3155 | 0 | 20.00 | 25.76 | 30.00 | 49.87 | 2684 | 0 |
| 45 | 3148 | 0 | 20.00 | 25.37 | 30.08 | 42.14 | 2588 | 0 |
| 50 | 3098 | 0 | 20.01 | 26.01 | 30.51 | 38.35 | 2521 | 0 |
| 55 | 3097 | 0 | 20.01 | 25.99 | 29.74 | 41.19 | 1940 | 0 |
| 60 | 2811 | 0 | 22.01 | 30.70 | 36.00 | 54.07 | 2017 | 0 |
| 65 | 3263 | 0 | 20.99 | 27.00 | 30.40 | 42.54 | 0 | 69 |
| 70 | 4100 | 0 | 10.00 | 23.00 | 27.53 | 36.00 | 0 | 2334 |
| 75 | 4114 | 0 | 10.00 | 24.00 | 28.00 | 43.80 | 0 | 1885 |
| 80 | 4036 | 0 | 10.00 | 24.00 | 30.00 | 39.19 | 0 | 2321 |
| 85 | 4160 | 0 | 10.00 | 23.53 | 27.00 | 37.00 | 0 | 2391 |
| 90 | 4050 | 0 | 10.00 | 23.01 | 27.00 | 37.00 | 0 | 2408 |
| 95 | 4100 | 0 | 10.00 | 23.01 | 27.00 | 37.10 | 0 | 1772 |

### stop-control, round 1, 20 VUs, caching off

Actions: stop Redis: issued at 30.97 s, done at 32.26 s; start Redis: issued at 61 s, done at 62.39 s; Redis healthy (Docker health check) at 63.54 s. Totals: 95599 requests, ok 95599, 409 0, 503 0, 500 0, network errors 0; cache: hits 0, misses 0, fallbacks 0, errors 0, invalidations done 0, deferred 0, retried 0.

| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |
|---|---|---|---|---|---|---|---|---|
| 0 | 4232 | 0 | 14.00 | 18.61 | 23.11 | 40.27 | 0 | 0 |
| 5 | 3989 | 0 | 15.00 | 20.00 | 23.01 | 31.34 | 0 | 0 |
| 10 | 3727 | 0 | 16.00 | 21.37 | 26.00 | 34.00 | 0 | 0 |
| 15 | 3604 | 0 | 16.99 | 22.00 | 29.00 | 37.13 | 0 | 0 |
| 20 | 3630 | 0 | 17.00 | 21.06 | 25.00 | 38.68 | 0 | 0 |
| 25 | 3304 | 0 | 18.00 | 25.26 | 31.55 | 55.17 | 0 | 0 |
| 30 | 3228 | 0 | 18.18 | 25.00 | 36.91 | 62.34 | 0 | 0 |
| 35 | 3187 | 0 | 19.00 | 26.11 | 41.04 | 59.00 | 0 | 0 |
| 40 | 3146 | 0 | 19.00 | 26.00 | 31.50 | 38.00 | 0 | 0 |
| 45 | 3319 | 0 | 18.00 | 23.99 | 29.12 | 48.00 | 0 | 0 |
| 50 | 3315 | 0 | 18.01 | 23.60 | 26.97 | 33.54 | 0 | 0 |
| 55 | 3357 | 0 | 18.00 | 23.00 | 26.66 | 32.01 | 0 | 0 |
| 60 | 3194 | 0 | 19.00 | 25.00 | 28.74 | 38.98 | 0 | 0 |
| 65 | 3305 | 0 | 18.01 | 24.00 | 27.77 | 39.49 | 0 | 0 |
| 70 | 3260 | 0 | 19.00 | 24.00 | 29.70 | 46.84 | 0 | 0 |
| 75 | 3335 | 0 | 18.01 | 22.99 | 25.67 | 36.49 | 0 | 0 |
| 80 | 3269 | 0 | 18.99 | 24.85 | 29.00 | 42.72 | 0 | 0 |
| 85 | 3335 | 0 | 18.01 | 23.00 | 26.06 | 32.00 | 0 | 0 |
| 90 | 3268 | 0 | 18.99 | 23.53 | 27.16 | 36.51 | 0 | 0 |
| 95 | 3289 | 0 | 18.99 | 23.44 | 26.37 | 36.40 | 0 | 0 |
| 100 | 2 | 0 | 16.50 | 16.96 | 17.00 | 17.01 | 0 | 0 |

## Two instances sharing PostgreSQL and Redis

| Cache | VUs | Rounds | Requests | req/s | ok | 409 | 503 | 500 | p50 ms | p95 ms | p99 ms | Hit % | PG queries/req | Read-your-writes checks | Stale | Hits on instance a / b | Misses on a / b |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| off | 50 | 3 | 33456 [32292-39288] | 1115.2 [1076.4-1309.6] | 33456 [32292-39288] | 0 | 0 | 0 | 41.85 [36.79-43.32] | 69.76 [54.02-72.89] | 94.75 [64.05-97.73] | - | 0.833 | 5576 [5382-6548] | 0 | 0 / 0 | 0 / 0 |
| on | 50 | 3 | 43200 [39852-57456] | 1440.0 [1328.4-1915.2] | 43200 [39852-57456] | 0 | 0 | 0 | 32.00 [22.00-33.80] | 60.33 [52.80-69.82] | 83.47 [64.98-102.48] | 20.0 [11.7-46.0] | 0.123 [0.080-0.144] | 7200 [6642-9576] | 0 | 3330 [2052-10977] / 3306 [2152-11046] | 2434 [2290-3143] / 2479 [2312-3077] |

## After the runs

Every other row of rooms, seats, amenities and accounts unchanged: True; reservations 0 (before: 0); Redis running healthy, 0 keys, no injected latency; read-your-writes checks over all runs: 40924, stale: 0.

Windows timer resolution at the start of each run (set by whichever application asks for the finest): 0.5 ms in 2 run(s), 1 ms in 17 run(s).
