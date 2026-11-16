# Study Room Reservation System

A full-stack reservation platform for a university library's study rooms. Students find a room, see which
seats are free for a time slot, book a seat, check in and cancel; administrators manage rooms, seats and
every reservation. The engineering focus is the backend: **PostgreSQL guarantees that no seat is ever booked
twice, even under concurrent requests**, and every design choice that affects correctness or performance is
tested or measured.

**Java 21 · Spring Boot 4.1 · PostgreSQL 18 · Redis 8 · React 19 · TypeScript · Docker · GitHub Actions**

> **Status:** feature-complete. It runs locally with Docker Compose. There is no public deployment and no live
> demo. The three GitHub Actions workflows are defined, and their steps were run locally, but they haven't run
> on GitHub yet: the repository hasn't been published.

![A room's page: the time picker in library time, the seat map with a seat chosen, and the booking panel](docs/screenshots/room-details.png)

## Highlights

- **Double booking is impossible at the database level.** GiST exclusion constraints on half-open
  `tstzrange` intervals (`btree_gist`) reject an overlapping active reservation for the same seat, or for the
  same student, whatever code writes it. In an integration test, 100 simultaneous HTTP requests for one seat
  and slot produce exactly one `201 Created` and 99 `409 SEAT_ALREADY_RESERVED`, with no 5xx and no retry.
- **Deterministic locking instead of deadlocks.** Every booking locks the student's, the room's and the seat's
  rows in a fixed order, so competing bookings queue and get a clean 409. Lock waits are bounded (2 s), a
  transaction PostgreSQL aborts as a deadlock victim or for a serialization failure is retried (at most 3
  attempts, jittered backoff), and an exhausted connection pool answers `503` with `Retry-After`, never a
  false "seat taken".
- **A reservation lifecycle that runs itself.** Check-in from 15 minutes before the start to 15 minutes after
  it; a scheduled job records no-shows and completions in batched `FOR UPDATE SKIP LOCKED` statements, so
  several instances can share the work without changing a reservation twice.
- **An optional Redis cache that can't break correctness.** Cache-aside for seat availability, never
  consulted for a booking; invalidated after every committed change, before the response; and when Redis is
  slow or down, a circuit breaker sends every read to PostgreSQL.
- **Security checked on every request.** Stateless HS256 JWTs, but the account's role and status are re-read
  from PostgreSQL on every request, so a demotion or a disabled account takes effect at once. BCrypt,
  strict request bodies, and RFC 9457 problem details for every error.
- **Measured, not guessed.** k6 load tests with recorded environments and raw results; three changes were
  made because of them: the connection pool (10 → 20), where the lock-wait bound is set, and when the cache's
  invalidation runs.
- **Tested against real infrastructure.** 1,804 backend tests (852 unit, 952 integration against real
  PostgreSQL 18 and Redis 8 in Testcontainers, no H2), 220 frontend tests, and 9 Playwright browser tests.
- **Deployable with Docker alone.** Multi-stage, non-root images pinned by digest; Nginx as the single origin
  (no CORS); internal networks for the backend and the data stores; health-gated start-up; generated secrets.

## Screenshots

| Browse rooms, with filters | A reservation: check-in and cancellation windows |
|---|---|
| ![The room list filtered to quiet study rooms](docs/screenshots/rooms.png) | ![A confirmed reservation with its check-in and cancellation times explained](docs/screenshots/reservation-details.png) |
| **Admin overview, from real counts** | **Admin: a version conflict, nothing overwritten** |
| ![The admin overview: rooms, seats in service, reservations in effect and today, and reservations by status](docs/screenshots/admin-overview.png) | ![The edit form after a conflict: the room changed since version 4; the latest is version 5](docs/screenshots/admin-edit-conflict.png) |

More, including phone-width layouts, in [`docs/screenshots/`](docs/screenshots/). All of them are captures of
the running application.

## Features

**Students**

- Register and sign in; the session's token is kept in memory only.
- Browse rooms with filters (type, floor, amenities, capacity), sorting and paging.
- Pick a date, start and length in the library's time zone (30-minute grid, up to 4 hours, up to 7 days
  ahead) and see the seat map with the seats free for that interval.
- Book with a confirmation; at most 3 reservations in effect at once.
- See the dashboard and the full history (upcoming, past, cancelled, no-shows).
- Check in during the check-in window; cancel until 15 minutes before the start.

**Administrators**

- An overview of rooms, seats and reservations.
- Create and edit rooms; every change carries the version it's based on (optimistic locking), and a stale
  one is refused and explained instead of overwriting someone else's change.
- Activate and deactivate rooms; add seats in batches, edit, retire and reinstate them. A room or seat with
  reservations in effect can't be taken out of service, and nothing is ever cancelled behind anyone's back.
- Search every student's reservations, and cancel eligible ones with a reason the student sees.

## Architecture

A **modular monolith**: one Spring Boot application organized into feature modules (`auth`, `user`, `room`,
`reservation`, `availability`), each layered controller → service → repository, with shared `security`,
`common`, `config` and `cache` packages. The React app is a pure client of the REST API.

```text
  Browser: React 19 + TypeScript (students and administrators)
      |
      |  one origin: the app's files, and /api/v1 forwarded by Nginx (Vite's proxy in development)
      v
  Nginx ── security headers, history fallback, problem details for its own errors
      |
      v
  Spring Boot 4.1 (Java 21)
    Spring Security   validates the JWT, then reads the account's role and status from PostgreSQL
    Controllers       /api/v1/auth, /users, /rooms, /reservations, /admin/... ; strict, validated bodies
    Services          one transaction per request; bookings: fixed lock order, bounded retries
    Repositories      Spring Data JPA / Hibernate 7; Flyway owns the schema
      |                                        |  only with caching on
      v                                        v
  PostgreSQL 18: the source of truth.      Redis 8: availability answers only,
  Exclusion constraints decide             invalidated after every committed change
  every booking.
```

**How a booking stays correct** (one transaction at READ COMMITTED):

1. Rules that need no data (the time grid, the duration, not in the past, the horizon): a `400` before any lock.
2. The student's row, `FOR NO KEY UPDATE`: that student's bookings queue, so the quota of 3 is counted after
   the previous booking has committed. The same statement sets the 2-second bound on lock waits.
3. The room's row, `FOR SHARE` (shared by all bookings in the room, conflicting with a deactivation), then
   the seat's, `FOR NO KEY UPDATE`.
4. The opening hours and the quota, read under those locks.
5. `INSERT`: the exclusion constraints decide. A violation (`23P01`) becomes `409 SEAT_ALREADY_RESERVED` or
   `409 OVERLAPPING_RESERVATION`; nothing in Java checks for an overlap first.

The full design, with the alternatives considered and the tests behind each guarantee, is in
[docs/architecture.md](docs/architecture.md): the data model (§6), concurrency control (§7), the lifecycle
(§8), the cache (§9), security (§10), the API conventions (§11), testing (§13), the frontend (§14) and the
deployment (§15).

## Measured performance

k6 load tests on **one laptop** (AMD Ryzen 7 5800U, 8 cores and 16 threads, 15.3 GB) that runs k6, the
application and Docker Desktop's PostgreSQL and Redis at once. Every figure is the median of three 30-second
runs, with a warm-up first. They compare configurations on that machine; **they are not production capacity
figures**, and an effect smaller than a workload's run-to-run spread isn't claimed.

| Experiment | Result |
|---|---|
| Connection pool 10 → 20; 100 virtual users booking and cancelling their own seats | 676 → 874 requests/s (**+29 %**), p95 185 → 172 ms; measured in one session with pools of 5, 10, 20 and 40, which made 20 the default |
| 100 virtual users all booking the same seat | about 354 requests/s, every one decided: one winner at a time, every other attempt a clean 409 |
| Every measured booking run (126 runs, all workloads and pool sizes) | no 5xx, no network error, no pool timeout, no retry needed; PostgreSQL's deadlock counter stayed at 0 |
| Redis cache, one availability query repeated by 50 virtual users | 1,050 → 2,577 requests/s (**+146 %**), p95 66 → 26 ms (**−60 %**); PostgreSQL reached once per 15-second TTL |
| Redis cache, about 4,950 distinct availability queries | +39 % throughput at 10 virtual users (77 % hits; p95 **9 % higher**, the misses cost more), +77 % at 50 (86 % hits; p95 −18 %) |
| Redis cache, 83 % reads among bookings that keep invalidating | +47 % throughput; PostgreSQL's availability queries −86 % per request, mostly from concurrent misses sharing one query |
| Redis cache, bookings and cancellations only | −6.8 % throughput, the cost of the invalidations; 5 % to 9 % after the change below |
| Invalidation moved after the database connection's release, Redis slowed by 20 ms | write-only throughput 584 → 957 requests/s (**+64 %**), the two builds measured back to back |
| Redis stopped or paused during load, six outages | 0 failed requests out of 711,215; caching resumed 1.4 to 3 s after Redis returned |
| Read-your-writes checks with caching on, one instance and two | 0 stale answers out of 142,402 |

Sources: [benchmarks/README.md](benchmarks/README.md) (method and scripts),
[docs/architecture.md §7.12](docs/architecture.md#712-measured-behavior-step-14) (the booking engine, from
`benchmarks/results/2026-11-12-*`), and [docs/performance/redis-benchmark.md](docs/performance/redis-benchmark.md)
(the cache, from `benchmarks/results/2026-11-13-*`), each with its raw results.

## Quick start with Docker

Needs only Docker (Docker Desktop, or Docker Engine with Compose v2). From the repository root:

```powershell
.\deploy\init-env.ps1                                       # bash: ./deploy/init-env.sh
docker compose -f deploy/compose.yaml up -d --build --wait
```

Then open **http://127.0.0.1:8088**. `init-env` writes `deploy/.env` (git-ignored) with freshly generated
database passwords and token-signing key, and prints none of them. The first build takes a few minutes; the
stack then starts in about 20 seconds, with Flyway creating the schema.

A new deployment is empty. For a local demo, one more command loads 10 rooms, 120 seats, an administrator and
10 students with a password you choose: see [Demo data](docs/deployment.md#demo-data), then follow the
[demo guide](docs/demo.md). Everyday commands, configuration, troubleshooting and what a public deployment
would still need: [docs/deployment.md](docs/deployment.md).

## Local development

For working on the code: JDK 21, Docker Desktop and Node.js 20.19 or later (24 is the tested version). The
development database runs in Docker (`docker-compose.yml`), the backend with the Maven Wrapper and the `dev`
profile, and the web app with Vite, whose proxy keeps the one-origin shape. The setup (local settings, a
generated JWT key, the database role, optional Redis and demo data) is in
[docs/development.md](docs/development.md); the web app's is in [frontend/README.md](frontend/README.md).

## Testing

| Suite | Command | What it covers |
|---|---|---|
| Backend | `cd backend; .\mvnw.cmd clean verify` (bash: `./mvnw`) | 852 unit and 952 integration tests; the integration tests start throwaway PostgreSQL 18 and Redis 8 containers and never touch the development database |
| Frontend | `cd frontend; npm ci; npm run typecheck; npm run lint; npm run format:check; npm test; npm run build` | 220 Vitest, React Testing Library and MSW tests against a fake of the API's contract, with time frozen at exact boundaries |
| Browser | `cd frontend; npm run e2e` | 9 Playwright tests in Edge against a running backend or a Docker deployment, nothing mocked; they need test accounts ([frontend/README.md](frontend/README.md#tests)) |
| Deployment | `sh deploy/smoke-test.sh --register` | A running deployment through its published port: headers, fallbacks, and the API behind the proxy |

Concurrency is tested with real races, not mocks: bursts of 20, 50 and 100 simultaneous requests over HTTP,
with the database's invariants checked independently after each one, and staged deadlocks, lock waits and
pool exhaustion. Details: [docs/development.md](docs/development.md#running-the-tests) and
[docs/architecture.md §13](docs/architecture.md#13-testing-strategy).

## Continuous integration

| Workflow | On every push and pull request to `main` |
|---|---|
| [`backend-ci.yml`](.github/workflows/backend-ci.yml) | `./mvnw -B -ntp clean verify`: every unit and integration test, then the jar |
| [`frontend-ci.yml`](.github/workflows/frontend-ci.yml) | `npm ci`, type check, ESLint, Prettier, Vitest, production build |
| [`containers-ci.yml`](.github/workflows/containers-ci.yml) | Both images built and checked for non-root users, the stack started and waited for, the smoke test run with and without the cache |

All three use pinned action SHAs, a read-only token and no repository secrets. **Status: pending.** They have
not run on GitHub yet; their steps were run locally, not on GitHub's runners.

## Security and limitations

- **Local deployment only:** plain HTTP on `127.0.0.1`. Going public needs TLS, a domain and host, a secret
  store instead of `deploy/.env`, backups and monitoring
  ([On the Internet](docs/deployment.md#on-the-internet)).
- **No rate limiting** on sign-in or registration, which a public deployment would need.
- **Tokens can't be revoked** before they expire (60 minutes); a role change or a disabled account takes
  effect at once, because both are read from the database on every request.
- **Registration** reveals whether an email address is already registered, and email ownership isn't verified
  (there's no email delivery).
- **The first administrator** of a real deployment is promoted with one SQL statement; no endpoint creates an
  administrator. The local demo data includes one.
- **One backend instance** in the Compose deployment: replacing it means about 10 to 15 seconds of `502`s.
- **Benchmarks** come from one laptop (above), not from a production environment.

The full security review is in [docs/architecture.md §15.6](docs/architecture.md#156-security-review) and
[§10](docs/architecture.md#10-security).

## Documentation

| Document | Contents |
|---|---|
| [docs/architecture.md](docs/architecture.md) | The design: data model, concurrency control, lifecycle, caching, security, API conventions, testing, frontend, deployment, risks |
| [docs/api.md](docs/api.md) | The REST API by topic, with examples: errors, security, rooms, administration, reservations, the cache |
| [docs/development.md](docs/development.md) | Local setup, the development database, settings, tests, CI, Swagger UI, demo data, migrations |
| [docs/deployment.md](docs/deployment.md) | The Docker deployment: starting it, demo data, commands, configuration and secrets, troubleshooting |
| [docs/demo.md](docs/demo.md) | A step-by-step demonstration script for the student and administrator features |
| [frontend/README.md](frontend/README.md) | The web app: pages, configuration, how it works, tests, production build |
| [benchmarks/README.md](benchmarks/README.md), [docs/performance/redis-benchmark.md](docs/performance/redis-benchmark.md) | The load tests, their method and the analysis of the cache |

## Project layout

```text
.
├── backend/            Spring Boot application (Maven Wrapper); Dockerfile for its image
│   └── src/main/java/com/studyroom/
│       ├── auth/  user/  room/  reservation/  availability/    feature modules
│       └── security/  cache/  common/  config/  demo/           shared building blocks; dev-only demo data
├── frontend/           React + TypeScript web app (Vite); Playwright tests; Nginx configuration and Dockerfile
├── deploy/             the Docker deployment: compose.yaml, .env.example, init-env.sh/.ps1, smoke-test.sh
├── benchmarks/         k6 workloads, their runners and the recorded results
├── docs/               architecture, API and setup guides, the demo guide, performance analysis, screenshots
├── infra/postgres/     database initialization (the application's non-superuser role)
├── docker-compose.yml  development PostgreSQL 18, and Redis 8 for the optional cache
└── .github/workflows/  CI: backend, frontend, containers
```

The project was built in numbered steps, each verified and committed on its own; the history is in
[docs/architecture.md §17](docs/architecture.md#17-roadmap). No open-source license has been chosen yet.
