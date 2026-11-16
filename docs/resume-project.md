# Resume entry: Study Room Reservation System

A resume entry for this project, aimed at Software Engineer, Backend, Java and Full-stack internships. Every
figure below comes from a recorded result in this repository; the sources are listed at the end. Keep each
figure's context (a single machine, a specific workload) when you adapt a bullet.

## A. Title and technology stack

**Study Room Reservation System** (personal project; source on GitHub, no live deployment)

Java 21, Spring Boot 4.1, Spring Security (JWT), Spring Data JPA / Hibernate, PostgreSQL 18, Flyway, Redis 8,
REST APIs, React 19, TypeScript, Vite, Docker, Docker Compose, Nginx, GitHub Actions, JUnit, Mockito,
Testcontainers, Playwright, k6

## B. Recommended version (4 bullets)

- Engineered a concurrency-safe seat reservation REST API in Java 21 and Spring Boot 4 on PostgreSQL 18,
  using GiST exclusion constraints over time ranges to rule out double booking at the database level; in
  integration tests, 100 simultaneous HTTP requests for one seat produce exactly one booking and 99 clean 409
  conflicts, with no server errors.
- Designed deterministic row locking (student, room, seat), bounded lock waits and jittered retries for
  deadlocks and serialization failures, plus a scheduled no-show job using `SKIP LOCKED` batches; across 126
  single-machine k6 load-test runs there were zero 5xx errors and zero deadlocks, and resizing the connection
  pool from 10 to 20 raised throughput 29% (676 to 874 requests/s) for 100 users booking and cancelling seats.
- Built an optional Redis cache-aside layer for seat availability with post-commit invalidation, coalesced
  cache misses and a circuit-breaker fallback to PostgreSQL; in k6 benchmarks it raised repeated-read
  throughput 146% and cut p95 latency 60%, with 0 stale reads in 142,402 read-your-writes checks and 0 failed
  requests across six staged Redis outages.
- Delivered a React and TypeScript web app for students and administrators, and containerized the system with
  multi-stage Docker images, an Nginx reverse proxy and GitHub Actions workflows; verified with 1,804 backend
  tests (JUnit, Testcontainers), 220 frontend tests and 9 Playwright end-to-end tests.

## C. Condensed version (3 bullets, for a one-page resume)

- Engineered a concurrency-safe reservation API (Java 21, Spring Boot 4, PostgreSQL 18) in which exclusion
  constraints, a fixed row-lock order and bounded retries prevent double booking: 100 simultaneous requests for
  one seat yield exactly one booking, and 126 k6 load-test runs recorded zero 5xx errors or deadlocks.
- Added a Redis cache-aside layer with post-commit invalidation and PostgreSQL fallback, raising repeated-read
  throughput 146% and cutting p95 latency 60% in single-machine k6 tests, with 0 stale reads in 142,402 checks.
- Built a React/TypeScript student and admin UI, a Docker Compose deployment behind Nginx, and GitHub Actions
  workflows; covered by 1,804 backend tests (Testcontainers), 220 frontend tests and 9 Playwright E2E tests.

**Before you use them:** the GitHub Actions workflows haven't run on GitHub yet. Once the repository is
published and they pass, "GitHub Actions CI" is accurate; until then, "GitHub Actions workflows" is. Don't add a
"Live demo" link: none exists.

## D. Interview talking points

**PostgreSQL exclusion constraints.** Two partial GiST exclusion constraints compare each reservation's
interval as a half-open `tstzrange(start_time, end_time, '[)')`, with `btree_gist` for the seat and user ids.
They reject any active (confirmed or checked-in) reservation that overlaps another on the same seat, or for the
same student, whatever code writes it; cancelled and finished rows are outside them, so
they stay as history without blocking anything. Nothing in Java checks for an overlap before inserting: the
constraint violation (`23P01`) is translated to a 409. Why not a check-then-insert? At READ COMMITTED it races;
SERIALIZABLE would work but turns every conflict into retries. The constraint is atomic, works at the default
isolation level, and protects against every writer, including future code and manual SQL.

**Deterministic transaction locking.** The constraint alone is correct but, under a burst, concurrent inserts
wait on each other's uncommitted rows and PostgreSQL's deadlock detector aborts them one per second. So each
booking first locks the student's row (`FOR NO KEY UPDATE`, which also serializes the quota of 3 per student),
then the room's (`FOR SHARE`, so bookings in a room share it but a deactivation conflicts), then the seat's
(`FOR NO KEY UPDATE`). With one global order, bookings can't deadlock each other: conflicting ones queue and
each gets an immediate 409. Measured at the database with 8 racing transactions: without the locks, 7 deadlock
aborts over about 7 seconds; with them, 7 clean conflicts in 32 to 54 ms.

**Deadlock handling.** A writer outside the lock order can still cause a deadlock, so a booking aborted with
`40P01` (deadlock) or `40001` (serialization failure) runs again in a new transaction, up to 3 attempts with
jittered exponential backoff (50 to 500 ms); then the answer is 503 with `Retry-After`, never a 409 that would
falsely claim the seat was taken. Lock waits are capped at 2 seconds (`lock_timeout`, set in the first lock's
own statement, which a benchmark showed costs nothing measurable), and an exhausted connection pool answers 503
too: running out of resources is never reported as a business decision. An integration test stages a real
deadlock to prove the retry uses a fresh transaction.

**Redis cache invalidation.** Only availability reads are cached; no booking ever consults Redis. Keys include
a per-room generation number: every committed change (a booking, a cancellation, a lifecycle change, an admin
edit) replaces the room's generation, so older entries become unreachable without scanning keys, and a slow
write can't bring stale data back. The invalidation runs after the commit and before the response, so the
client that made a change always reads it back. Benchmarks found that running it inside Spring's after-commit
callback held the database connection during the Redis round trip; moving it after the connection's release
raised write throughput 64% with Redis slowed by 20 ms. If Redis fails, a circuit breaker sends reads to
PostgreSQL, and missed invalidations are deferred and applied when it returns; the TTL (15 s) bounds anything
lost.

**Benchmark methodology.** k6 scripts with a constant number of virtual users, each a different student; a
15-second warm-up, then three 30-second measured runs, reporting the median and the range; caching off and on
measured back to back in ABBA order to cancel drift; the environment, settings and raw output committed with
each result; temporary data created through the API and removed afterwards, with a fingerprint check that
nothing else changed. Everything ran on one laptop, so the numbers compare configurations; they aren't
capacity figures. Effects smaller than the run-to-run spread weren't claimed, and one hypothesis (that a pool
of 10 was enough) was disproved by the data.

**Docker and CI.** Multi-stage images: the backend built with the Maven Wrapper on a JDK and run on a JRE as a
non-root user; the web app built with Node and served by unprivileged Nginx. Base images are pinned by digest,
`.dockerignore` files admit only what each build needs, and no secret is baked into an image. Compose starts
PostgreSQL, the backend and Nginx in health-gated order on internal networks, with only Nginx published, on
`127.0.0.1`. Nginx makes the app and the API one origin (no CORS) and returns problem details for its own
errors. Three GitHub Actions workflows (backend tests, frontend checks, image build and smoke test) use pinned
action SHAs and a read-only token.

**Trade-offs and limitations.** Authorization re-reads the account on every request (one primary-key query)
so a demotion or a disabled account takes effect immediately; the price is that tokens can't be revoked
individually and the database is in every request's path. There's no rate limiting on login or registration,
and registration reveals whether an email is registered (no email delivery). The deployment is local only: no
TLS, secrets in an environment file, one backend instance (about 10 to 15 seconds of 502s when it's replaced),
manual backups. The cache helps reads but costs a write-only workload 5 to 9% of its throughput; the booking rules
are configured in both the backend and the frontend bundle. Benchmarks come from a single machine, where every
database and Redis round trip crosses a VM boundary.

## Sources

| Figure | Where it's recorded |
|---|---|
| 100 simultaneous requests, one booking and 99 conflicts | `backend/src/test/java/com/studyroom/reservation/HighConcurrencyBookingIT.java` |
| 1,804 backend tests (852 unit, 952 integration), 220 frontend tests, 9 browser tests | the full verification of Step 21 (`mvnw clean verify`, `npm test`, Playwright against the Docker deployment) |
| 126 runs with zero 5xx and zero deadlocks; pool 10 to 20, 676 to 874 requests/s | [architecture §7.12](architecture.md#712-measured-behavior-step-14), `benchmarks/results/2026-11-12-pools` |
| 7 deadlocks over about 7 s against 7 conflicts in 32 to 54 ms | [architecture §7.3](architecture.md#73-the-booking-transaction-implemented-in-step-13) (`ReservationConcurrencyIT`) |
| Repeated reads +146%, p95 −60%; 142,402 checks with 0 stale; 0 failures in six outages | [redis-benchmark.md](performance/redis-benchmark.md), `benchmarks/results/2026-11-13-cache` |
| Invalidation after the connection's release, +64% | [redis-benchmark.md §13.3](performance/redis-benchmark.md#133-measured-improvement), `benchmarks/results/2026-11-13-cache-overhead-*` |
