# Study Room Reservation System

A university library study room and seat reservation platform: a production-style Java backend, and
a React web app for students. Students browse rooms, check seat availability and reserve seats for
specific time slots. Administrators manage rooms, seats and reservations (through the API for now).

The engineering focus is backend correctness. **PostgreSQL is the single source of truth for every
booking decision:** overlapping bookings are rejected by database exclusion constraints, not by
application checks. Redis is only a read cache and is never consulted when deciding whether a booking
is allowed. Concurrency behavior is proven with integration tests against a real PostgreSQL database.

> **Status: Phase 1 (foundation), Phase 2 (the reservation engine) and Phase 3 (performance) are
> complete, and Phase 4 (the product) has begun.**
> Steps 1–11 (with the Step 6.1 security hardening) are done: the project skeleton, the local
> PostgreSQL database, the persistence layer, the schema for user accounts, rooms, seats and
> amenities, RFC 9457 error handling, stateless JWT security (login, `/users/me`, role-based access
> checked against the database on every request), student registration, development demo data, the
> room browsing API, room and seat management for administrators, API documentation, and GitHub
> Actions CI. Step 12 added the reservation schema, whose PostgreSQL exclusion constraints make
> double booking impossible. Step 13 adds the booking API on top of it: booking with configurable
> rules, cancellation, the student's own reservations, administrators' search and cancellation,
> seat availability for an interval, and deactivation that respects reservations, all under a
> documented lock order with bounded retries (see [Reservations](#reservations)). Step 14 hardened
> it under load: bursts of up to 100 concurrent requests in the tests, opening-hours changes that
> respect reservations, bounded lock waits, 503 instead of 500 for an exhausted connection pool, and
> reproducible k6 benchmarks with recorded results (see
> [Reservations under load](#reservations-under-load)). Step 15 added check-in and the scheduled
> lifecycle job, which records no-shows and completions (see
> [Check-in and the lifecycle](#check-in-and-the-lifecycle)). Step 16 added an optional Redis cache
> of seat availability, off by default and never consulted for a booking (see
> [Availability cache (Redis)](#availability-cache-redis)). Step 17 measured it, caching off against
> caching on, moved its invalidation after the database connection's release because the
> measurements called for it, and made Redis optional in Docker Compose (see
> [Performance](#performance)). Step 18 added the web app for students: React, TypeScript and
> Vite against the real API, in library time, with the token kept in memory (see
> [Frontend](#frontend-the-web-app)). Step 19 added the administrators' area to the same app: rooms,
> seats and reservations managed through the admin API, optimistic locking shown in the forms, and
> routing by the role the server reports (see [Administration](#administration-step-19)). Step 20
> packaged the whole system for Docker: production images for the backend and the web app, Nginx as the
> one origin in front of both, PostgreSQL and the optional Redis on internal networks, generated secrets,
> and CI for the frontend and the containers (see
> [Full-stack deployment with Docker](#full-stack-deployment-with-docker)). Items marked *planned* below
> don't exist yet. See the [roadmap](#roadmap).

**Contents:** [Technology stack](#technology-stack) ·
[System architecture](#system-architecture) · [Local prerequisites](#local-prerequisites) ·
[PostgreSQL Docker setup](#postgresql-docker-setup) ·
[Environment configuration](#environment-configuration) ·
[Starting the backend](#starting-the-backend) · [Frontend](#frontend-the-web-app) ·
[Full-stack deployment with Docker](#full-stack-deployment-with-docker) ·
[Running the tests](#running-the-tests) ·
[Continuous integration](#continuous-integration) ·
[API documentation](#api-documentation-swagger-ui) · [Demo data](#demo-data-development-only) ·
[Error responses](#error-responses) · [Security](#security) · [Browsing rooms](#browsing-rooms) ·
[Managing rooms](#managing-rooms-administrators) · [Reservations](#reservations) ·
[Availability cache](#availability-cache-redis) · [Migrations](#database-migrations-flyway) ·
[Data model](#data-model) · [Project layout](#project-layout) · [Roadmap](#roadmap)

## Technology stack

| Area | Technology |
|---|---|
| Language | Java 21 (LTS) |
| Framework | Spring Boot 4.1 (Spring Framework 7, Spring MVC) |
| Persistence | Spring Data JPA / Hibernate 7, Flyway migrations, HikariCP |
| Database | PostgreSQL 18 via Docker Compose (local development); range types and GiST exclusion constraints (`btree_gist`) for reservations |
| API documentation | springdoc-openapi 3 (OpenAPI 3.1, Swagger UI) |
| Operations | Spring Boot Actuator (health, liveness and readiness probes) |
| Build | Maven 3.10, via the Maven Wrapper (checksum-verified); the Maven Enforcer requires JDK 21+ |
| Testing | JUnit Jupiter 6, AssertJ, Mockito, Spring Boot Test, Testcontainers (real PostgreSQL 18, and real Redis 8 for the cache tests) |
| Security | Spring Security 7 (OAuth2 resource server): stateless HS256 JWTs, BCrypt, `STUDENT` and `ADMIN` roles |
| Cache | Redis 8.10 with Spring Data Redis (Lettuce): an optional cache-aside layer for seat availability, off by default, never authoritative |
| Frontend | React 19 and TypeScript 5.9 (strict) on Vite 7; React Router 7, TanStack Query 5, the `Temporal` API (polyfill) for library time, CSS Modules; Vitest, React Testing Library, MSW and Playwright for its tests |
| Deployment | Docker multi-stage images (Temurin 21 JRE; unprivileged Nginx 1.30), base images pinned by digest; Docker Compose with health checks, internal networks and a persistent volume; Nginx as the reverse proxy and the one origin |
| CI | GitHub Actions on every push and pull request to `main`: the full Maven build with integration tests; the frontend's type check, lint, format check, tests and build; both images built and the whole stack smoke-tested |

## System architecture

The system is a **modular monolith**: one deployable Spring Boot application, organized into feature
modules (`auth`, `user`, `room`, `reservation` and `availability`). Each is layered as
controller → service → repository → entity, with shared building blocks in `security`, `common`,
`config` and `cache`.

```text
  Clients: the React web app for students and administrators (one origin, /api proxied),
           Swagger UI, curl or PowerShell
                  |
                  |  JSON over HTTP, with "Authorization: Bearer <JWT>" (all but login and registration)
                  v
  +-------------------------------------------------------------------------+
  |  Spring Boot 4 application                                              |
  |                                                                         |
  |  Spring Security       validates the JWT, then reads the account's      |
  |  filter chain          current role and status from PostgreSQL          |
  |        |                                                                |
  |  REST controllers      /api/v1/auth, /users, /rooms, /reservations, ... |
  |        |               request DTOs read strictly and validated         |
  |  Services              @Transactional: one transaction per request      |
  |        |                                                                |
  |  Repositories          Spring Data JPA, Hibernate 7                     |
  |                                                                         |
  |  Every error becomes an RFC 9457 problem document (one handler)         |
  +-----------------------------------+-------------------------------------+
                                      |  JDBC (HikariCP); Flyway   |  Lettuce, only with caching on
                                      v                            v
           +-----------------------------------+      +--------------------------+
           |  PostgreSQL 18: the source of     |      |  Redis 8 (optional):     |
           |  truth; constraints enforce rules |      |  availability cache only |
           +-----------------------------------+      +--------------------------+
```

- **No double bookings, even under concurrency.** PostgreSQL exclusion constraints reject
  overlapping active reservations for the same seat (and for the same student) atomically, for every
  writer, at the default isolation level. The booking API (Step 13) locks rows in a fixed order
  first, so competing bookings queue and get a clean 409 instead of deadlocking.
- **Cancellation frees the slot immediately.** A cancelled row stays in the table for history, but
  it no longer takes part in the overlap constraints.
- **A room or seat can't be deactivated under a student's reservation,** nor its opening hours changed
  to leave one out, and a booking never commits against a room or seat already deactivated or hours
  already changed: row locks make the two see each other.
- **Running out of resources is never mistaken for a decision.** A booking's lock waits are bounded,
  an exhausted connection pool answers 503 with `Retry-After`, and only a real conflict is a 409.
- **Redis can't break correctness** (Step 16). No booking asks it; every committed change invalidates
  its room's cached answers before the change's response; and if Redis is down, every request is
  answered from PostgreSQL. At worst a stale answer shows a taken seat as free for a few seconds, and
  the booking attempt then gets a clean HTTP 409.
- **The database enforces its own rules.** For example, emails are stored lower-case and unique,
  and roles are limited to `STUDENT` and `ADMIN`, whatever code writes to the table.
- **Stateless JWT security, consistent RFC 9457 error responses, and injectable time**, so
  time-based rules are testable.

The full design is in [docs/architecture.md](docs/architecture.md). It covers the schema, the
concurrency-control strategy, the reservation lifecycle, caching, security, testing and CI.

## Local prerequisites

- **JDK 21**, with `JAVA_HOME` pointing at it (for example, Eclipse Temurin 21). The build stops
  with a clear message on older JDKs.
- **No Maven installation needed.** The Maven Wrapper downloads a pinned Maven version and
  verifies its SHA-256 checksum. On Linux and macOS it needs `unzip` and `sha256sum` (or `shasum`)
  for that, which most systems have; see [Troubleshooting](#troubleshooting) if `unzip` is missing.
- **Docker Desktop** (WSL 2 backend on Windows), running. It hosts the local database and the
  throwaway databases the integration tests use.
- **Git**, and a shell: Windows PowerShell 5.1 or 7 (the commands in this README), or bash (shown
  where it differs).
- **Nothing else.** No local PostgreSQL, IDE or IDE settings: the database runs in Docker, and the
  build is the Maven Wrapper's.

To run the whole system rather than develop it, **Docker alone is enough**: see
[Full-stack deployment with Docker](#full-stack-deployment-with-docker).

## PostgreSQL Docker setup

PostgreSQL 18 runs in a Docker container defined in [`docker-compose.yml`](docker-compose.yml). It's
for local development only: the tests and CI start disposable databases of their own.

**Docker Desktop must be running before you start the database.** If `docker info` prints an error,
start Docker Desktop and wait until it says the engine is running.

Run all commands from the repository root. They're written for Windows PowerShell and work
unchanged in other shells, except `Copy-Item` (use `cp`).

### First start

```powershell
Copy-Item .env.example .env      # local settings; .env is git-ignored
Copy-Item infra/postgres/superuser.env.example infra/postgres/superuser.env   # git-ignored too
docker compose up -d --wait      # start PostgreSQL and wait until it reports healthy
docker compose ps                # STATUS should read "Up ... (healthy)"
```

`.env` holds local-development-only values. Docker Compose reads it automatically, and every
PostgreSQL variable is required: without it, Compose stops with `required variable ... is missing a
value`. The backend also needs `STUDYROOM_JWT_SECRET`, which the template leaves empty on purpose.
Generate your own key as shown in the [quick start](#quick-start-windows-powershell).

**Redis, the optional availability cache, starts only when asked for** (since Step 17), and only
with a password of its own in `.env`, also empty in the template; without one it stops at once
with `studyroom-redis: STUDYROOM_REDIS_PASSWORD must be set in .env`. The backend uses Redis only
with caching switched on (see [Availability cache (Redis)](#availability-cache-redis)):

```powershell
# Once: a random Redis password, written into .env
$r = New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($r)
(Get-Content .env) -replace '^STUDYROOM_REDIS_PASSWORD=.*', "STUDYROOM_REDIS_PASSWORD=$(($r | ForEach-Object { $_.ToString('x2') }) -join '')" | Set-Content .env
docker compose up -d --wait redis   # start Redis (or both: docker compose --profile cache up -d --wait)
```

In bash, generate the Redis password with
`sed -i "s|^STUDYROOM_REDIS_PASSWORD=.*|STUDYROOM_REDIS_PASSWORD=$(openssl rand -hex 24)|" .env`.

`infra/postgres/superuser.env` holds only `POSTGRES_PASSWORD`, the bootstrap superuser's password.
It's kept out of `.env` because the backend's `dev` profile imports `.env` in full, and the backend
must never hold superuser credentials. Compose passes this file to the PostgreSQL container alone.
PostgreSQL applies the password only when it first initializes the volume.

**Upgrading a checkout from before Step 16:** nothing is needed for PostgreSQL. To use the cache,
add the Redis lines of `.env.example` to `.env` (`STUDYROOM_REDIS_PASSWORD` with a password of your
own; `REDIS_PORT` defaults to 6379, `STUDYROOM_CACHE_ENABLED` to false). An `.env` that already has
them keeps working as it is; since Step 17, plain `docker compose up` just no longer starts Redis
with PostgreSQL. The database container and its data are unaffected either way.

**Upgrading a checkout from before Step 6.1**, whose `.env` still has a `POSTGRES_PASSWORD` line:
move that line into `infra/postgres/superuser.env` (create the file from its template), then delete
it from `.env`. The database and its data are unaffected: the value is unchanged, and Compose keeps
the running container.

### Everyday commands

| Task | Command |
|---|---|
| Start, waiting until healthy | `docker compose up -d --wait` |
| Show status and health | `docker compose ps` |
| Show logs | `docker compose logs postgres` |
| Follow logs (Ctrl+C to stop) | `docker compose logs -f --tail 100 postgres` |
| Check readiness | `docker compose exec postgres pg_isready -h 127.0.0.1 -U studyroom -d studyroom` |
| Open a psql shell (`\q` to quit) | `docker compose exec postgres psql -U studyroom -d studyroom` |
| Run a single query | `docker compose exec postgres psql -U studyroom -d studyroom -c "SELECT version();"` |
| Stop, keeping the container and data | `docker compose stop` |
| Stop and remove the container, keeping data | `docker compose down` |

> **Warning:** `docker compose down -v` also deletes the `studyroom_postgres-data` volume, which
> permanently erases the database. Use it only when you deliberately want an empty database.

The data lives in the named Docker volume `studyroom_postgres-data`. It survives `stop`, `down`,
restarts and container recreation.

### Connection details

| Setting | Value |
|---|---|
| Host | `localhost`, published on `127.0.0.1` only, so other machines can't connect |
| Port | `5432` (`POSTGRES_PORT` in `.env`) |
| Database | `studyroom` (`POSTGRES_DB`) |
| Application user (what the backend uses) | `studyroom_app` (`STUDYROOM_DB_USERNAME`), password `STUDYROOM_DB_PASSWORD` |
| Maintenance user (superuser) | `studyroom` (`POSTGRES_USER`), password `POSTGRES_PASSWORD` in `infra/postgres/superuser.env` |
| JDBC URL | `jdbc:postgresql://localhost:5432/studyroom` |

- **`psql` through `docker compose exec`** runs inside the container and connects without a
  password. Every connection through the published port (the backend, a GUI client) needs a
  password, checked with SCRAM-SHA-256.
- **Database settings:** UTF-8 with PostgreSQL's built-in `C.UTF-8` locale, the UTC time zone, and
  data checksums.

### The application role

The backend connects as `studyroom_app`, a **non-superuser** role created by
[`infra/postgres/initdb/10-create-app-role.sql`](infra/postgres/initdb/10-create-app-role.sql).

- **What it can do:** connect to `studyroom`, create schemas and trusted extensions there, and
  create tables in `public`. That's exactly what the app and Flyway need.
- **What it can't do:** create roles or databases, read password hashes, or bypass row security.
- **Who else can connect:** nobody but superusers. PUBLIC's default CONNECT privilege is revoked.

When the script runs:

- **New (empty) volume:** automatically, during the database's first initialization.
- **Existing volume:** run it once yourself. That covers a volume created before this role
  existed, and any time you change `STUDYROOM_DB_PASSWORD`. Check that `.env` has the
  `STUDYROOM_DB_*` variables from `.env.example`, then:

  ```powershell
  docker compose up -d --wait   # recreates the container if its configuration changed; data is kept
  docker compose exec postgres psql -v ON_ERROR_STOP=1 -U studyroom -d studyroom -f /docker-entrypoint-initdb.d/10-create-app-role.sql
  ```

  The script is idempotent, so running it again is harmless.

> **Production** should separate the two jobs this role does in development. A migration role owns
> the schema and runs Flyway. The runtime role only reads and writes data
> (`SELECT`/`INSERT`/`UPDATE`/`DELETE`) and can't change the schema.

### Inspecting the schema

```powershell
# Tables, and the structure of each one (columns, constraints, indexes, triggers)
docker compose exec postgres psql -U studyroom -d studyroom -c "\dt"
docker compose exec postgres psql -U studyroom -d studyroom -c "\d app_user"
docker compose exec postgres psql -U studyroom -d studyroom -c "\d room"
docker compose exec postgres psql -U studyroom -d studyroom -c "\d seat"
docker compose exec postgres psql -U studyroom -d studyroom -c "\d room_amenity"
docker compose exec postgres psql -U studyroom -d studyroom -c "\d reservation"

# Applied migrations
docker compose exec postgres psql -U studyroom -d studyroom -c "SELECT version, description, installed_by, installed_on, success FROM flyway_schema_history ORDER BY installed_rank;"

# Rooms with their capacity (number of active seats)
docker compose exec postgres psql -U studyroom -d studyroom -c "SELECT r.code, r.name, count(s.id) FILTER (WHERE s.active) AS capacity FROM room r LEFT JOIN seat s ON s.room_id = r.id GROUP BY r.id ORDER BY r.code;"
```

### Troubleshooting

| Symptom | What to do |
|---|---|
| `docker` commands fail with `error during connect` (often mentioning `dockerDesktopLinuxEngine`) | Docker Desktop isn't running. Start it and retry once `docker info` succeeds. |
| `required variable ... is missing a value` | `.env` is missing, or lacks a variable that `.env.example` has. Copy the template or add the variable. |
| `env file ...\infra\postgres\superuser.env not found` | Create it: `Copy-Item infra/postgres/superuser.env.example infra/postgres/superuser.env`. For a database initialized before Step 6.1, move the `POSTGRES_PASSWORD` line from `.env` into it instead (see [First start](#first-start)). |
| Port 5432 is "already allocated" or "not available" | Another program is using it. Find it with `Get-NetTCPConnection -LocalPort 5432 -State Listen`, then stop that program or set `POSTGRES_PORT=5433` in `.env`. |
| `studyroom-redis: STUDYROOM_REDIS_PASSWORD must be set in .env`, and Redis stops (or keeps restarting) | Redis was started without a password. Add the Redis lines of `.env.example` with a password of your own (see [First start](#first-start)), then `docker compose up -d --wait redis`. PostgreSQL doesn't need them. |
| With caching on, the log warns `Redis is unavailable (...)` | The backend answers from PostgreSQL and keeps working. Start Redis (`docker compose up -d --wait redis`); caching resumes about a second after it answers. `NOAUTH` or `WRONGPASS` in the message: the password in `.env` isn't the one Redis was started with, for example after a change to `.env`; `docker compose up -d --wait redis` recreates the container with the current one. |
| The container stays `starting` or turns `unhealthy` | Check `docker compose logs postgres` and `docker inspect --format '{{json .State.Health}}' studyroom-postgres`. |
| The backend fails with `Could not resolve placeholder 'STUDYROOM_DB_USERNAME'` | `.env` lacks the application-role variables, or the backend wasn't started from `backend/`. |
| The backend fails with `Binding to target ... JwtProperties failed ... studyroom.security.jwt.secret`, or `... must be a Base64-encoded key of at least 32 bytes` | `STUDYROOM_JWT_SECRET` is missing, empty, not Base64 or too short. Generate a key as in the [quick start](#quick-start-windows-powershell). |
| The backend stops with `Demo seeding is enabled ..., but no demo password is set`, or `The demo password (STUDYROOM_DEMO_PASSWORD) must ...` | Seeding was switched on without a usable demo password. Set `STUDYROOM_DEMO_PASSWORD` in `.env` as in [Demo data](#demo-data-development-only), or start without `--app.demo.seed-enabled=true`. |
| No `Demo data:` line in the log, although `--app.demo.seed-enabled=true` was given | The `dev` profile isn't active. Seeding never runs in any other profile. |
| The log warns `Demo data: room ... already exists as ...` or `Demo data: account ... already exists as ...` | A record with that demo code or email existed before, and differs from the demo's. The seeder never changes existing data, so it left that record alone and seeded everything else. |
| `password authentication failed for user "studyroom_app"` | The role doesn't exist yet, or its password changed. Run the role script (see [The application role](#the-application-role)). |
| `Validate failed ... checksum mismatch` at startup | An already-applied migration file was edited. Restore it and put the change in a new migration. |
| `verify` fails with `Could not find a valid Docker environment` | Docker Desktop isn't running. The integration tests need it. |
| `./mvnw` stops with `Failed to validate Maven distribution SHA-256` (Linux, macOS) | `unzip` isn't installed. Without it, the wrapper downloads Maven's `.tar.gz` instead of the `.zip`, and the configured checksum belongs to the `.zip`. Install `unzip` (`sudo apt-get install unzip` on Debian and Ubuntu) and run it again. |
| In Git Bash, `-f /docker-entrypoint-initdb.d/...` reports "No such file" | Git Bash rewrites Unix-style paths. Prefix the command with `MSYS_NO_PATHCONV=1`, or use PowerShell. |
| A changed `POSTGRES_PASSWORD` in `infra/postgres/superuser.env` has no effect | It applies only when the volume is first initialized. Change it in place with `docker compose exec postgres psql -U studyroom -d studyroom -c "ALTER ROLE studyroom PASSWORD 'new-password';"`, then update the file to match. |
| You want to start over with an empty database (**deletes all data**) | `docker compose down -v`, then `docker compose up -d --wait`. The role script runs again automatically. |

## Environment configuration

**Credentials come from environment variables.** For convenience, the `dev` profile also reads
them from the repository's `.env`, the same file Docker Compose uses. It finds that file as
`../.env`, so start the backend from `backend/`. Variables set in your shell (for example
`$env:STUDYROOM_DB_PASSWORD = "..."`) take precedence over the file.

**The `dev` profile imports every variable in `.env`, so `.env` holds nothing the backend
shouldn't see.** The database superuser's password lives in `infra/postgres/superuser.env`, which
only the PostgreSQL container reads. The backend connects as a non-superuser role and never needs
it.

| Variable | Where | Used by | Meaning |
|---|---|---|---|
| `POSTGRES_DB` | `.env` | Compose, `dev` profile | Database name (`studyroom`) |
| `POSTGRES_PORT` | `.env` | Compose, `dev` profile | Host port of the database (`5432`) |
| `POSTGRES_USER` | `.env` | Compose | The bootstrap superuser's name, for maintenance through `psql` only |
| `POSTGRES_PASSWORD` | `infra/postgres/superuser.env` | The PostgreSQL container only | The bootstrap superuser's password. Applied only when the volume is first initialized. |
| `STUDYROOM_DB_USERNAME`, `STUDYROOM_DB_PASSWORD` | `.env` | Compose (role script), `dev` profile | The non-superuser application role the backend connects as |
| `STUDYROOM_JWT_SECRET` | `.env` | The backend, in every environment | The HS256 key that signs access tokens: Base64 of at least 32 random bytes. It has no default. Never commit it. |
| `STUDYROOM_DEMO_PASSWORD` | `.env` | `dev` profile, only while seeding demo data | The password of every demo account: 8 to 72 bytes in UTF-8. Empty in the template. Never commit it. |
| `REDIS_PORT` | `.env` | Compose, `dev` profile | Host port of Redis (`6379`), bound to `127.0.0.1` |
| `STUDYROOM_REDIS_PASSWORD` | `.env` | Compose, `dev` profile | The password every Redis client must give: hex digits, generated by you. Empty in the template. Never commit it. |
| `STUDYROOM_CACHE_ENABLED` | `.env` | `dev` profile | `true` switches the availability cache on (default `false`); `--studyroom.cache.enabled=true` does the same for one run |

- **Without a profile the backend refuses to start:** it has no datasource. That's deliberate.
  Other environments supply `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and
  `SPRING_DATASOURCE_PASSWORD` instead.
- **Without a valid `STUDYROOM_JWT_SECRET` it refuses to start too.** The message explains how to
  generate a key, and never prints the configured value.
- **Passwords, keys and tokens are never logged.** Only the JDBC URL appears in the logs, and it
  holds no credentials.
- **Other environments set Redis with Spring Boot's variables** (`SPRING_DATA_REDIS_HOST`,
  `SPRING_DATA_REDIS_PORT`, `SPRING_DATA_REDIS_PASSWORD`, or `SPRING_DATA_REDIS_URL`), and
  `STUDYROOM_CACHE_ENABLED=true`.
- **Tests and CI need none of it.** They never read `.env`: each test context gets a throwaway
  PostgreSQL container (and the cache tests a throwaway Redis), and tokens are signed with a public test-only key
  ([`src/test/resources/config/application.yml`](backend/src/test/resources/config/application.yml)).

## Starting the backend

### Quick start (Windows PowerShell)

```powershell
# From the repository root: local settings, the database superuser's password file, the database
# (Redis, the optional cache, isn't needed to start: see "Availability cache (Redis)")
Copy-Item .env.example .env
Copy-Item infra/postgres/superuser.env.example infra/postgres/superuser.env
docker compose up -d --wait

# A random JWT signing key, written into .env (the backend refuses to start without one)
$k = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($k)
(Get-Content .env) -replace '^STUDYROOM_JWT_SECRET=.*', "STUDYROOM_JWT_SECRET=$([Convert]::ToBase64String($k))" | Set-Content .env

# Then the backend, with the development profile
cd backend
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=dev"
```

In bash, generate the key with
`sed -i "s|^STUDYROOM_JWT_SECRET=.*|STUDYROOM_JWT_SECRET=$(openssl rand -base64 32)|" .env`.

On first start, Flyway creates the schema in the local database. Then open
<http://localhost:8080/actuator/health> (expect `{"status":"UP"}`) or
<http://localhost:8080/swagger-ui.html>. Stop the backend with Ctrl+C.

The database starts empty. For rooms, seats and accounts to try the API with, seed the
[demo data](#demo-data-development-only).

The quotes around `-Dspring-boot.run.profiles=dev` matter in PowerShell, which otherwise splits
the argument at the dots. In bash, use `./mvnw` and no quotes are needed.

### Running it

The `dev` profile ([`application-dev.yml`](backend/src/main/resources/application-dev.yml))
connects to the local PostgreSQL from `docker-compose.yml`. Start the database first, then run one
of these from `backend/`:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=dev"
# or, after a build, the packaged jar:
java -jar target\study-room-reservation-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
```

The app listens on port 8080; set `SERVER_PORT` to change it.

| URL | What it serves |
|---|---|
| <http://localhost:8080/actuator/health> | Health status: `{"status":"UP"}`, which includes the database check. Public. |
| <http://localhost:8080/actuator/health/liveness>, `/readiness` | Liveness and readiness probes. Public. |
| <http://localhost:8080/swagger-ui.html> | Swagger UI: interactive API docs; "Authorize" takes an access token (see [API documentation](#api-documentation-swagger-ui)). `dev` profile only. |
| <http://localhost:8080/v3/api-docs> | OpenAPI 3.1 document (JSON). `dev` profile only. |
| `POST /api/v1/auth/register` | Creates a student account (see [Security](#security)). Public. |
| `POST /api/v1/auth/login` | Exchanges an email and password for an access token (see [Security](#security)) |
| `GET /api/v1/users/me` | The caller's own account. Needs a token. |
| `GET /api/v1/rooms` | Searches the active rooms: filters, pages, sorting (see [Browsing rooms](#browsing-rooms)). Needs a token. |
| `GET /api/v1/rooms/{id}` | One active room, with its seat counts. Needs a token. |
| `GET /api/v1/rooms/{id}/seats` | The active seats of an active room. Needs a token. |
| `/api/v1/admin/rooms`, `/api/v1/admin/seats/{id}` | Room and seat management (see [Managing rooms](#managing-rooms-administrators)). `ADMIN` only. |
| `GET /.well-known/oauth-protected-resource` | OAuth 2.0 protected-resource metadata (RFC 9728), served by Spring Security. Public by design. |

The API docs exist only in the `dev` profile; see [API documentation](#api-documentation-swagger-ui).

## Frontend: the web app

A React + TypeScript app for students (Step 18): sign in or register, browse and filter rooms, pick a
time and see which seats are free, book with a confirmation, check in, cancel, and look back at every
reservation. Administrators get an admin area in the same app (Step 19, [below](#administration-step-19)).
It's a client of the API above and nothing more: the backend decides every booking, cancellation, check-in
and administrative change, and the app explains its answers.

| A room: time, seats, booking | At phone width |
|---|---|
| ![A room's page: the time picker, the seat map with a seat chosen, and the booking panel](docs/screenshots/room-details.png) | ![The same page on a phone-sized screen](docs/screenshots/mobile-room-details.png) |

More screenshots (sign-in, the dashboard, rooms, the confirmation, a reservation, the history) are in
[`docs/screenshots/`](docs/screenshots/), all taken from the app running against the development
backend. There's no public demo.

Run it next to the backend (port 8080; Redis isn't needed), with Node.js 20.19 or later:

```powershell
cd frontend
npm ci
npm run dev        # http://localhost:5173, with /api proxied to http://localhost:8080
```

- **One origin, no CORS.** The browser calls `/api/v1` on the app's own origin, and Vite's proxy
  forwards it to Spring Boot. The backend needs no CORS rule, and the token is sent nowhere else. The
  [Docker deployment](#full-stack-deployment-with-docker) has the same shape, with Nginx in front of the
  built files and the API.
- **The token stays in memory,** never in web storage or a cookie, so reloading the page signs you
  out. The session also ends at the token's expiry (60 minutes) or at the API's first 401 for it, with
  a notice, and the next sign-in returns to the page.
- **Library time everywhere.** Dates and times are chosen and shown in the library's zone, whatever
  the browser's, and sent with explicit offsets (`-08:00` in winter, `-07:00` in summer), correctly
  across daylight-saving changes.
- **The booking rules are mirrored, for guidance only.** The API has no endpoint for its rules, so the
  app is configured with the same values (`VITE_*` settings, by default the backend's defaults) to offer
  only valid times and to explain the check-in and cancellation windows. The server still checks every
  request, and its refusals (a seat just taken, the reservation limit, a busy server) are explained.
- **Tested at two levels:** 216 unit and component tests (Vitest, React Testing Library, MSW), the
  student and admin pages against a fake of the API's contract, with time frozen at exact boundaries; and
  7 browser tests (Playwright, in Edge) against the real backend and database, with nothing mocked.

### Administration (Step 19)

Administrators get an admin area at `/admin`: an overview of rooms, seats and reservations; rooms
created, edited, activated and deactivated; seats added as a row or a list, edited, retired and
reinstated; and every student's reservations, searched and, when the rules allow, cancelled with a reason.
It uses the administrators' API (`/api/v1/admin/**`) and nothing else, and is loaded only when an
administrator opens it.

| The overview, from real counts | A deactivation refused: a reservation is in effect |
|---|---|
| ![The admin overview: rooms, seats in service, reservations in effect and today, and every reservation by status](docs/screenshots/admin-overview.png) | ![A room's page: the status card explains that the room still has reservations, nothing was changed, and links to them](docs/screenshots/admin-deactivation-refused.png) |
| **A version conflict: explained, nothing overwritten** | **Every reservation; one cancelled with a reason** |
| ![The edit form after a conflict: the room changed since version 4, the latest is version 5 with a new name, and a button loads it](docs/screenshots/admin-edit-conflict.png) | ![The reservation list with one cancelled reservation's details open](docs/screenshots/admin-reservations.png) |

More admin screenshots (the room list, a new room, adding seats, the cancellation dialog, a phone-sized
screen) are in [`docs/screenshots/`](docs/screenshots/), from the app running against the development
backend.

- **The server decides who's an administrator.** After signing in, administrators start at `/admin` and
  students at `/`. The role is the one `GET /api/v1/users/me` reports, read again whenever the admin area
  is entered and after any 403, never taken from the token: an administrator demoted while signed in
  leaves the admin area at the server's first refusal. A student who opens an admin page is taken to the
  student app, which says why. None of this is authorization: Spring Security refuses every admin endpoint
  to everyone but administrators.
- **Optimistic locking, visible.** A change sends the version it's based on, and only the fields that
  changed. If someone else saved first, the server answers 409 and nothing is overwritten: the page says
  which fields changed, and loads the latest version only when asked. Leaving a form with unsaved changes
  asks first.
- **Refusals explained, nothing implied.** A room or seat with reservations that haven't ended can't be
  deactivated or retired: the page says why and links to the reservations that block it. Nothing is ever
  cancelled automatically, and no page says otherwise. Duplicate codes and labels are shown at their
  fields.
- **Real numbers only.** The overview's counts come from the admin API: one-row searches read for their
  totals, and every room paged through for the seat totals. A number that can't be read says so.

Pages, configuration, design, tests and limitations: [frontend/README.md](frontend/README.md). The
architecture: [docs/architecture.md §14](docs/architecture.md#14-frontend).

## Full-stack deployment with Docker

The whole system in containers (Step 20), from one Compose file,
[`deploy/compose.yaml`](deploy/compose.yaml): the web app's production build served by Nginx, which also
forwards `/api` to the Spring Boot backend, so the browser sees one origin; PostgreSQL; and, optionally,
the Redis cache. It needs **Docker alone**: no JDK, Node.js or PostgreSQL on the machine. It's a **local,
production-like deployment** at `http://127.0.0.1:8088`, separate from the development setup above (its
own project, containers, networks and database volume), and not a public one: see
[On the Internet](#on-the-internet).

```text
  browser ── http://127.0.0.1:8088 ──> frontend: Nginx, unprivileged           network edge (the only published port)
                                         ├─ /assets/...   the built files, cached for a year
                                         ├─ /api/...      ──> backend:8080      network app (internal)
                                         │                    Spring Boot, default profile
                                         │                      ├──> db:5432     network data (internal)
                                         │                      │    PostgreSQL 18, volume studyroom-deploy_postgres-data
                                         │                      └──> redis:6379  network data (internal), optional
                                         └─ anything else  index.html (the app's routes)
```

### Starting it

From the repository root, in PowerShell (the bash form in the comment):

```powershell
.\deploy\init-env.ps1                                       # bash: ./deploy/init-env.sh
docker compose -f deploy/compose.yaml up -d --build --wait
```

Then open **http://127.0.0.1:8088**.

- `init-env` writes `deploy/.env` (git-ignored) from [`deploy/.env.example`](deploy/.env.example), with new
  random database passwords, token-signing key and Redis password. It prints none of them, and it never
  overwrites an existing file.
- `up` builds both images (a few minutes the first time, while Maven and npm download the dependencies
  inside the build), starts PostgreSQL, then the backend, then Nginx, each once the one before reports
  healthy, and returns when all of them do. Flyway creates the schema at the first start.

**The first administrator.** A new deployment is empty: demo data exists only for development, and
registration creates students. Register in the app, then promote that account in the database (the
user and database names are `POSTGRES_USER` and `POSTGRES_DB` from `deploy/.env`):

```powershell
docker compose -f deploy/compose.yaml exec db psql -U studyroom -d studyroom -c "UPDATE app_user SET role = 'ADMIN' WHERE email = 'you@example.edu'"
```

Sign in again, and the app opens the admin area, where rooms and seats are created.

### Everyday deployment commands

All of them from the repository root.

| | |
|---|---|
| Health of each container | `docker compose -f deploy/compose.yaml ps` |
| Logs | `docker compose -f deploy/compose.yaml logs -f backend` (or `frontend`, `db`, `redis`) |
| Stop, and start again | `docker compose -f deploy/compose.yaml stop`, then `... up -d --wait` |
| Remove the containers and networks, keep the data | `docker compose -f deploy/compose.yaml down`, then `... up -d --wait` |
| After a code change | `docker compose -f deploy/compose.yaml up -d --build --wait`: rebuilds what changed; the data stays, and Flyway applies new migrations only |
| Check it | `sh deploy/smoke-test.sh` (Git Bash on Windows): the app, its headers and fallbacks, the API behind the proxy. `--register` also creates a throwaway student account. |
| Back up the database | `docker compose -f deploy/compose.yaml exec db pg_dump -U studyroom -d studyroom --format=custom --file=/tmp/studyroom.dump`, then `docker compose -f deploy/compose.yaml cp db:/tmp/studyroom.dump .` |

**The cache.** Set `COMPOSE_PROFILES=cache` and `STUDYROOM_CACHE_ENABLED=true` in `deploy/.env`, then
`up -d --wait` again: a Redis container starts, and the backend is recreated to use it. To switch it off,
set both lines back and run `up -d --wait` (the backend is recreated without the cache), then remove the
Redis container, which Compose no longer manages once its profile is off (not even `down` removes it):
`docker compose -f deploy/compose.yaml --profile cache rm --stop --force redis`.

**The data** lives in the Docker volume `studyroom-deploy_postgres-data`. It survives restarts, `stop`,
`down` and new images; only `docker compose down -v` or `docker volume rm` deletes it. Never run either
against the development project (`studyroom`), whose volume holds the development database.

### Configuration and secrets

Everything comes from `deploy/.env`. Compose stops before starting anything if a required value is
missing, and names it.

| Setting | Meaning |
|---|---|
| `STUDYROOM_HTTP_ADDRESS`, `STUDYROOM_HTTP_PORT` | Where the app is published: `127.0.0.1:8088`, so only this machine reaches it |
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | The database and its bootstrap superuser, created at the first start. Only the database container gets the password. |
| `STUDYROOM_DB_USERNAME`, `STUDYROOM_DB_PASSWORD` | The role the backend connects as: no superuser rights; it owns the schema and runs Flyway |
| `STUDYROOM_JWT_SECRET` | The key that signs access tokens: Base64 of at least 32 random bytes (`init-env` uses 48) |
| `COMPOSE_PROFILES`, `STUDYROOM_CACHE_ENABLED`, `STUDYROOM_REDIS_PASSWORD` | The optional cache: off, unless the first two say `cache` and `true` |

- **Generated, never committed, never reused.** `init-env` creates 32 random bytes (64 hex digits) per
  password and 48 for the token key, from the operating system's generator. The template documents the
  commands for doing it by hand. Development values from `.env` don't belong here.
- **The database keeps the passwords it was created with.** Changing them in `deploy/.env` later locks the
  backend out (see [Troubleshooting](#troubleshooting-the-deployment)). A new token key signs everyone
  out.
- **Nothing secret is in an image or in the browser.** The images are built without any setting, and the
  bundle holds only the API's path (`/api/v1`) and the default booking rules. Both were checked: no secret
  value in either image's configuration or history, or in any file Nginx serves.
- **Environment variables are visible** to anyone who may run `docker inspect` on this machine (who controls
  Docker anyway). A public deployment keeps them in a secret manager instead.

### What it's made of

| | Backend image ([`backend/Dockerfile`](backend/Dockerfile)) | Frontend image ([`frontend/Dockerfile`](frontend/Dockerfile)) |
|---|---|---|
| Build stage | Temurin 21 JDK (Alpine): the Maven Wrapper (checksum-verified Maven), `package` without tests, then Spring Boot's layered extraction | Node 24 (Alpine): `npm ci --ignore-scripts` from the lockfile, then `npm run build` (type check and Vite) |
| Runtime | Temurin 21 **JRE** (Alpine): the application jar and its libraries in four layers; no Maven, JDK, sources or build cache | `nginxinc/nginx-unprivileged` 1.30 (Alpine, slim): the built files and the Nginx configuration; no Node, `node_modules` or sources |
| User | `studyroom`, UID 10001, no shell; the files belong to root, read-only for it | `nginx`, UID 101 |
| Size | 144 MB compressed | 8.4 MB compressed |
| Stops | SIGTERM to the JVM: Spring Boot's graceful shutdown | SIGQUIT: Nginx finishes its requests |

- **Reproducible:** every base image is pinned by version and digest; dependencies come from the lockfile
  and the wrapper's checksum-verified Maven. [`.dockerignore`](backend/.dockerignore) files admit only what
  each build reads, so no `.env`, `target/` or `node_modules/` can reach a build. The tests don't run inside
  the image builds (the backend's need Docker for Testcontainers): CI runs them.
- **Production-like settings:** the backend runs with its default profile, so no Swagger UI, no API
  documentation and no demo data; Flyway migrates at startup; Hibernate only validates the schema.
- **Nginx** (`frontend/nginx/`): the history fallback for the app's routes, but never for `/api` (the
  backend's own 401, 404 and problem details come back unchanged) and never for `/assets/` (a missing chunk
  is a 404); security headers on every response, among them a Content-Security-Policy without inline code;
  build files cached for a year, `index.html` revalidated, API responses never stored. When Nginx itself
  fails, the answer is a problem document as well: `502 BACKEND_UNAVAILABLE`, `504 BACKEND_TIMEOUT`,
  `413 REQUEST_TOO_LARGE`. It looks the backend up in Docker's DNS every few seconds, so a recreated
  backend container is found at its new address without restarting Nginx. The actuator and the API
  documentation aren't reachable through it. See [`frontend/README.md`](frontend/README.md#production-build).
- **Containers:** health checks on all of them (the backend's readiness probe, `pg_isready` over TCP,
  Nginx's own page, Redis's `PING` with its password), started in dependency order, restarted unless
  stopped, stopped gracefully, with rotated logs. The backend and Nginx run with a read-only file system,
  no Linux capabilities and `no-new-privileges`; the backend's memory is capped at 1 GB (the heap at 75 %
  of it).
- **Networks:** only Nginx publishes a port. Nginx and the backend share an internal network; the backend,
  PostgreSQL and Redis share another. Internal networks have no route out of Docker, and Nginx can't
  even resolve the database's name.

### Troubleshooting the deployment

| Symptom | Cause, and what to do |
|---|---|
| `required variable POSTGRES_PASSWORD is missing a value` | No `deploy/.env`: run `init-env` first |
| `ports are not available: exposing port TCP 127.0.0.1:8088` (Docker Desktop), `address already in use` or `port is already allocated` | Something else uses the port: set `STUDYROOM_HTTP_PORT` in `deploy/.env` |
| `up --wait` fails with an unhealthy backend | `docker compose -f deploy/compose.yaml logs backend` says why: often a key that isn't Base64 of 32+ bytes, or a password the database doesn't know |
| `password authentication failed for user "studyroom_app"` in the backend's log | `deploy/.env`'s passwords changed after the database was created. Put the old ones back, or start over with an empty database: `docker compose -f deploy/compose.yaml down`, then `docker volume rm studyroom-deploy_postgres-data` (this deployment's data only, never the development database's), then `up` |
| The API answers `502 BACKEND_UNAVAILABLE` for a few seconds | The backend is starting or restarting; the app itself keeps loading |
| Nothing answers after the laptop slept | Docker Desktop stopped: start it, and the containers start again by themselves |
| The build fails while downloading | Docker Hub, Maven Central or the npm registry was unreachable: the first build needs the network |

### On the Internet

Nothing is deployed publicly. This setup serves plain HTTP on the loopback interface; exposing it beyond
this machine needs, at least:

- **HTTPS:** TLS terminated in front of Nginx (a reverse proxy or load balancer with a certificate for the
  domain), HTTP redirected to HTTPS, HSTS. Plain HTTP must never be published beyond the loopback interface.
  The backend would then be told to trust the proxy's forwarded headers (`server.forward-headers-strategy`),
  so that `Location` headers say `https`.
- **A domain and a host:** a VM or a container platform with only port 443 open, and the database
  unreachable from outside.
- **Secret management:** the platform's secret store instead of `deploy/.env`, separate credentials per
  environment, and a rotation procedure.
- **Operations:** automated database backups with tested restores (or a managed PostgreSQL), monitoring and
  alerting, log retention, images built by CI into a registry, and rebuilt when their base images get
  security fixes (the digests pin them until changed).
- **Abuse protection:** rate limits for sign-in and registration (the application has none), and possibly a
  web application firewall.

## Running the tests

This section is the backend's. The frontend's tests run with npm in `frontend/`: `npm test`, and
`npm run e2e` against a running backend or a Docker deployment (see
[frontend/README.md](frontend/README.md#tests)). A running deployment is checked with
`sh deploy/smoke-test.sh` (see [Everyday deployment commands](#everyday-deployment-commands)).

Run these from `backend/`. Use `.\mvnw.cmd` in PowerShell, or `./mvnw` in bash:

| Command | What runs | Needs Docker |
|---|---|---|
| `.\mvnw.cmd test` | Unit tests only (`*Test`, via Surefire) | No |
| `.\mvnw.cmd verify` | Unit tests, then integration tests (`*IT`, via Failsafe), then packaging | Yes |
| `.\mvnw.cmd verify "-Dit.test=UserRepositoryIT"` | All unit tests and a single integration test class | Yes |

- **Integration tests never touch your local database.** Each test context starts a throwaway
  PostgreSQL 18.6 container (the same image as `docker-compose.yml`), lets Flyway migrate it and
  Hibernate validate it, and removes the container afterwards. JPA tests roll back after each test,
  so runs are repeatable.
- **There's no in-memory database (H2) anywhere.** PostgreSQL-specific behavior is always tested
  against PostgreSQL.
- **Nothing local is needed besides Docker.** The tests don't read `.env` and never connect to the
  development database, so they run the same on a fresh clone, on Linux and in
  [CI](#continuous-integration), which runs exactly `./mvnw -B -ntp clean verify`.
- **No Redis server needed either.** Only the cache tests start one, a throwaway Redis 8.10.3
  container (the same image as `docker-compose.yml`); every other context runs with caching off, and
  never connects to Redis.

| Test class | Verifies |
|---|---|
| `UserTest`, `RoomTest`, `SeatTest` | The entities' own rules: normalization, required fields, opening hours, amenities (replaced only where they differ), changes checked like new values |
| `UserRepositoryIT` | Saving and finding users, duplicate and case-variant emails, audit timestamps, the status projection that authorization reads |
| `RoomRepositoryIT` | Saving and finding rooms, unique codes, amenities, timestamps, version increments, wall-clock opening hours |
| `SeatRepositoryIT` | Seats per room, unique labels, active-seat counts (capacity), lazy room loading, delete restrictions |
| `RoomOptimisticLockingIT` | Stale concurrent updates rejected, across real committed transactions |
| `AppUserTableIT`, `RoomTablesIT` | Columns, constraints, indexes and triggers, exercised with plain SQL that bypasses Java |
| `DatabaseMigrationIT` | Flyway history (V1, V2 and V3 unchanged since first applied), schema built from empty, Hibernate schema validation |
| `DatabaseRoleIT` | The application-role script, and every migration run as that non-superuser role, which installs `btree_gist` itself but can't create an untrusted extension |
| `ReservationStatusTest`, `ReservationTest` | The reservation lifecycle (exactly four status changes, three final statuses), construction (times in whole microseconds, end after start), what each change records, refused changes changing nothing, no cancellation reason in `toString()` |
| `ReservationTableIT` | The `reservation` table with plain SQL that bypasses Java: columns, constraints, indexes, triggers; overlapping reservations of one seat, or of one student on two seats, refused in every shape (one shared microsecond is enough), back-to-back ones accepted; only `CONFIRMED` and `CHECKED_IN` blocking; cancellation and no-show freeing the slot; all 20 status changes agreeing with the Java lifecycle; foreign keys, deletions refused, column rules |
| `ReservationRepositoryIT` | The `Reservation` mapping and every repository query against PostgreSQL: exact instants across a daylight-saving change, lazy user and seat, versions and audit times, newest-first pages, history, overlap queries; valid Java objects that overlap still refused by PostgreSQL and translated |
| `ReservationQueryPlansIT` | Which index serves each repository query, from `EXPLAIN` on 2,000 rows of history and 3,360 active reservations: the overlap queries, the quota count, the deactivation checks, the taken seats and the opening-hours count use the exclusion constraints' GiST indexes, the lists use the B-tree indexes; an end at "now" counts as ended; the opening-hours count reads local times in the zone it's given; the lifecycle job's statements use the GiST indexes too, and find exactly what's due |
| `ReservationConcurrencyIT` | Committed, competing transactions: an insert waits for an uncommitted conflicting one and then fails or succeeds; both transactions' pre-checks find the seat free; a booking racing a cancellation; 8 transactions racing for one seat, for one student, and for staggered slots (exactly one winner, no committed overlap, every loser refused by PostgreSQL); the contested row locked first; stale and racing status changes |
| `BookingPolicyTest` | The booking rules with a fixed "now": every boundary on both sides (grid, duration, past, horizon, opening hours, cutoff, the check-in window and the no-show that follows it), their precedence, both daylight-saving changes, a zone with a 45-minute offset, and the settings binding from properties, defaults included (the lock-wait bound too, zero meaning none), while nonsense settings stop the startup |
| `TransientFailureRetryTest` | The retry: only `40P01` and `40001`, never a constraint violation or a business rule; doubling, capped, jittered backoff; a 503 carrying the last failure when the attempts run out; refused inside a transaction; an interrupt kept; every transient failure counted by SQLSTATE and outcome |
| `ReservationControllerTest`, `ReservationSortTest`, `ReservationSearchCriteriaTest` | The reservation endpoints' HTTP contract with the real security configuration: 401 and 403 first, the caller always from the token, bodies naming a user or a status refused, a check-in that's a `POST` only and never reads a body, timestamps without an offset or as numbers refused, every parameter bound and every bad one refused before a service runs; the sort allow-list; the filters |
| `BookingRulesIT`, `BookingTimeZoneIT` | Booking over real HTTP and PostgreSQL: a valid booking, every rule with its boundary, any offset for the same instant, inactive and unknown seats, the quota (ended, cancelled and checked-in reservations counted right), seat and student conflicts decided by PostgreSQL, back-to-back slots, a refused booking leaving no trace and no lock; both daylight-saving nights, the horizon in calendar days, and opening hours in the library's zone, found from the clock and the zone's rules rather than fixed dates |
| `CancellationIT`, `ReservationListsIT` | Cancellation by the owner (recorded, kept, the time freed, the cutoff on both sides, final statuses refused, others' reservations absent) and by administrators (with a reason the owner sees, after the cutoff, not once ended); a student's own list and details only, paging, sorting and filters, and the administrators' search across every user |
| `AvailabilityIT`, `CachedAvailabilityIT` | The free seats of a room for an interval: overlap at either end, adjacency, cancelled and checked-in reservations, retired seats, inactive and unknown rooms, the interval's rules, availability being only informational, and three statements however many seats. The same scenarios (`AvailabilityScenarios`) run twice: with caching off, and through the Redis cache, where each must come out exactly the same |
| `AvailabilityCacheIT` | The cache against real Redis and PostgreSQL: a miss reads PostgreSQL and is stored with the configured TTL, which Redis enforces; a hit reads no SQL; equal instants share an answer whatever their offsets, different intervals never do; a booking, both cancellations, a no-show, a completion, a room's deactivation and reactivation, its new name and hours, a seat retired and back, new and changed seats each invalidate their room at once, and no other; a refused or rolled-back change invalidates nothing; a lost generation or an unreadable entry costs a miss, never an old answer; PostgreSQL decides every booking whatever the cache says; anonymous, invalid and disabled callers never reach it; only room and seat details are stored, under keys of rooms and instants |
| `AvailabilityCacheRaceIT` | The cache's races, staged with latches and a held table lock: a miss whose answer predates a booking and is written after its invalidation (the late write lands, and is never served), the booking between a miss's generation and its query, 8 concurrent misses sharing one query (seen waiting in `pg_stat_activity`), and readers racing bookings in eight rounds |
| `MultiInstanceCacheIT` | A second, complete application on the same PostgreSQL and Redis: an answer one caches is a hit on the other; a booking, a cancellation, an administrator's change or the lifecycle job on one invalidates the room for both; a late write is harmless when the booking came from the other |
| `RedisOutageIT` | Redis cut, stalled and restored under the running application through a TCP proxy: every request answered from PostgreSQL with the right seats, bookings, cancellations, check-ins and lifecycle changes as without a cache, a hung Redis costing one request the 250 ms timeout; the invalidations missed applied before any cached answer is served again; caching resuming; the outage logged once, no token in the log |
| `CacheDisabledIT` | Caching off, with Redis's address on a socket that counts connections: availability, bookings, cancellations, administrators' changes, the lifecycle job and health all as before, no cache bean, and not one connection to Redis |
| `AvailabilityCacheFormatTest`, `AvailabilityServiceTest` | The keys (offsets, intervals, rooms, nanoseconds, length) and the stored JSON, pinned to its version and read strictly; the interval's rules checked before the cache, and the opening hours on a cached answer too |
| `RedisCircuitBreakerTest`, `CacheConfigTest` | The breaker on a clock the test moves: no Redis call for a backoff after a failure, then exactly one, logged once per outage; the settings and their bounds; the Redis client failing fast while disconnected, reconnecting at most a backoff apart, with Boot's timeouts kept; the defaults in `application.yml`, the Redis health indicator off |
| `ReservationAccessIT` | Who may do what: 401 everywhere without a token, 403 for students on the administration, administrators booking for themselves, disabled accounts and demotions taking effect at once, the service's own role check, and an account disabled while its booking waits for the account's lock |
| `HighConcurrencyBookingIT` | Bursts over real HTTP with the application's own resources: 20, 50 and 100 students for one seat (exactly one 201, every other a 409); one student's 20 bookings of 20 seats, of 20 separate slots (the quota stops them at three) and of 20 overlapping slots (no two winners overlap); 50 students on 50 seats of one room (all 201) and 8 bookings holding the room's lock at once; ten rounds of a cancellation racing 11 bookings of its slot (exactly one gets it); ten rounds each of a room deactivation and a seat retirement racing 10 bookings (either it comes first and alone, or it's refused); a shuffled burst of 100 mixed requests; a deadlock victim's retry written by a new transaction while the aborted one left nothing. After every race the table is checked independently (`ReservationInvariants`), and the application counted no deadlock |
| `ConstrainedResourcesIT` | A pool of 3 with a 500 ms wait, on purpose: while blocked bookings hold every connection, the account lookup, a login and a booking get 503 `SERVER_BUSY` (never 409 or 500), liveness stays UP, and the pool recovers; a burst of 20 tallies exactly 1 × 201, 2 × 409, 17 × 503; bookings waiting for a lock held too long give up at the lock timeout and hand their connections back while it's still held; a deadlock victim with no attempt left gets 503 and leaves nothing |
| `OpeningHoursChangeIT` | Opening hours changed under reservations: longer hours, shorter ones with no reservation, hours that just hold them, every way of leaving one out refused with nothing changed (the other fields sent along included), a checked-in reservation under way, history and other rooms ignored, both daylight-saving nights read in local time, and a booking racing the change in both orders and in ten free rounds |
| `BookingConcurrencyIT` | Bookings racing over real HTTP: 8 students for one seat, one student for 8 seats, one student past the quota, 8 cancellations of one reservation, a real deadlock and its retry, bookings against room and seat deactivations in both orders, bookings of different seats not waiting for each other, a writer that skips the locks still stopped by the constraint, a booking of a slot being cancelled, and the version catching a concurrent cancellation |
| `CheckInIT` | Check-in over real HTTP: what's recorded and what's kept, the window to the microsecond on both sides of both boundaries, the end, every other status refused, others' reservations looking like unknown ones, a disabled account, the owner's cancellation closing exactly as check-in opens, and the window in elapsed time on the night the clocks go forward |
| `ReservationLifecycleIT` | The lifecycle job run at chosen instants: a no-show a microsecond after its window, a completion at the end, what each records and keeps, runs repeated changing nothing, a run after downtime settling everything, a backlog of 500 in batches of 100 (each its own transaction), a batch of due and other rows, a row the database refuses isolated and retried, the trigger refusing every forbidden change, the quota and availability after a no-show, a checked-in reservation counting until its end, history, deactivation, one log line of counts, the metrics |
| `LifecycleConcurrencyIT` | The job racing check-ins, cancellations and other instances of itself, each race staged with a transaction held open, then free: a check-in against the no-show in both orders, two and eight check-ins at once, a second instance passing over another's batch, four instances sharing a backlog, a completion of a held row, an administrator's cancellation against a check-in. Exactly one change wins each time |
| `LifecycleConfigTest` | The schedule: present unless switched off (then there's no scheduler at all), a fixed delay of the configured interval, runs at the application clock's time; nonsense settings stop the startup; the defaults in `application.yml` |
| `ReservationAwareDeactivationIT` | Deactivating a room or retiring a seat with reservations: refused with 409 while a confirmed or checked-in one hasn't ended (up to the very instant it ends), never cancelling it, history not blocking, other changes still allowed |
| `ReservationStatementsIT` | The SQL of a booking: the bound on its lock waits, then the student's row, the room and the seat locked in that order with exactly those lock modes, then the quota count, then the insert; no statement at all for a rule needing no data; the lock methods refusing to run outside a transaction; one query per page with seats and rooms, and the owners in one more |
| `ErrorCodeTest`, `ApplicationExceptionsTest` | Error codes and their statuses stay stable; exceptions only accept matching codes |
| `DatabaseErrorTranslatorTest` | Translation of PostgreSQL errors by SQLSTATE and constraint name, through JPA, JDBC and batch wrappers, including the two reservation exclusion constraints, which count only as exclusion violations (`23P01`) |
| `GlobalExceptionHandlerTest` | Every error category over HTTP (web slice with a test-only controller): problem format, codes, field errors, a JSON member of the wrong type named, a member the request doesn't have named with its path (but never an unusual name, such as markup or control characters), a deadlock or exhausted retries answered 503 with `Retry-After`, an exhausted pool answered 503 `SERVER_BUSY` and an unreachable database 500, no leaks |
| `ConnectionPoolExhaustionTest` | Real HikariCP pools: an exhausted one's timeout (no cause attached) recognized however Spring, Hibernate or Spring Security wrap it; an unreachable database's timeout (the refused connection attached) never taken for exhaustion |
| `ProblemAuthenticationFailureHandlerTest` | The security filters' answer when the token's account can't be read: 503 `SERVER_BUSY` with `Retry-After` and no challenge for an exhausted pool, 500 for an unreachable database, 401 with a challenge for a rejected token |
| `DatabaseErrorHandlingIT` | Real PostgreSQL errors (duplicates, overlapping reservations, stale updates, unmapped violations such as a revived cancelled reservation, an overlong value, bad SQL) translated over real HTTP |
| `FatalErrorHandlingIT` | A fatal JVM error isn't treated as an ordinary exception: it reaches the container, and the client gets a generic 500 that reveals nothing |
| `JwtPropertiesTest` | The JWT settings are checked at startup: a missing, malformed or short key stops the application, and the error never quotes it |
| `TokenServiceTest`, `AccessTokenValidationTest` | Issued tokens carry exactly the server's claims. The decoder rejects every kind of bad token: unsigned, other algorithms or keys, tampered, expired, missing or malformed claims. |
| `AuthServiceTest`, `UserServiceTest` | Login rules: one answer and the same BCrypt work for every failure, the 72-byte limit, malformed Unicode, normalized emails, credentials never exposed. Registered accounts are enabled students. The locked account read and the account summaries carry no credentials. |
| `RegistrationRequestTest` | Every registration rule: email normalization (with the root locale) and format, password bytes in UTF-8 (multibyte, too short, too long, malformed, control characters, never trimmed), full names, `role` and `enabled` rejected |
| `RegistrationServiceTest` | The password is BCrypt-hashed exactly as sent, before the account is created; rule-breaking passwords are never hashed; duplicates are left to the central translation |
| `AuthControllerTest` | Login and registration with the real security configuration: public, validated, members the requests don't have rejected before anything is checked, stale tokens ignored, `no-store` login, 201 registration with the account only, 409 duplicates, and no password in the logs even with Spring MVC's debug logging on |
| `RegistrationIT` | Registration over real HTTP and PostgreSQL: stored BCrypt hash, register → login → `/users/me`, duplicates in any capitalization, 12 concurrent registrations of one email creating exactly one account, rejected input and roles, unknown members (`Role`, `isAdmin`, ...) refused without creating an account, no leaks, unchanged access rules |
| `AuthenticationIT` | Login over real HTTP with PostgreSQL fixture accounts: token claims, `/users/me`, a role sent with the login refused, indistinguishable rejections, nothing secret in the logs |
| `SecurityRulesIT` | The access rules over real HTTP: public and protected paths, invalid tokens, roles and method security, hidden actuator endpoints and docs, the RFC 9728 metadata, no sessions |
| `AccountPrincipalConverterTest` | Authorities come from the stored account, never the token's `role` claim. Disabled and deleted accounts are invalid tokens, and a failed lookup is a server error. |
| `BearerTokenAuthenticationTest` | The real filter chain with a mocked account lookup: one lookup per request and none for anonymous or invalid tokens; disabled and deleted accounts get identical 401s; a failed lookup is a 500 problem |
| `DatabaseBackedAuthorizationIT` | Real PostgreSQL, tokens from real logins, accounts then changed with SQL: disabled, re-enabled, deleted, demoted, promoted; a stale `ADMIN` claim; an account that doesn't exist |
| `DatabaseOutageIT` | PostgreSQL stopped mid-test: every request with a valid token, and the login, answer 500, not the 503 of a merely busy pool; nothing gets through |
| `ApplicationSmokeIT` | The whole app over HTTP: health, probes, Swagger UI, protected actuator endpoints, problem responses for unknown paths, and the OpenAPI document checked against the controllers as a contract: every operation with exactly its parameters (no caller parameter), the errors each kind of operation answers as problem documents, real problem documents matching the documented schema, only the API's own schemas (no entities), tags, Bearer authentication, request schemas with their limits, hidden rejected-only fields |
| `RoomSortTest`, `SeatLabelsTest`, `RoomSearchCriteriaTest`, `PageResponseTest` | The sort allow-list (pattern and parser agree; id breaks ties), natural label order (a total order, no overflow), search criteria, the page DTO |
| `RoomControllerTest` | The room endpoints' HTTP contract with the real security configuration: defaults, every parameter bound, every rejection (range, type, sort, injection attempts) before the service is called, the JSON of each response, 404 and 405 |
| `RoomBrowsingIT` | Room browsing over real HTTP and PostgreSQL: every filter alone and combined, inactive rooms and retired seats left out, pages and totals, all eight sort orders with ties, details and seat counts, seats that never leak across rooms, 404 for inactive rooms, 401 for anonymous and disabled accounts, students and administrators alike |
| `RoomQueriesIT` | The SQL Hibernate sends, recorded: filters, sort and paging in the database, a fixed number of statements whatever the page size (no N+1), no joins that could duplicate rooms, and in-memory pagination switched off |
| `RoomAdministrationRequestsTest` | Every rule of the administrators' request bodies, with the exact messages: normalization, codes and labels, names, floors, descriptions, opening hours (whole minutes, closing after opening), versions, distinct labels in a batch, `active` and `roomId` rejected |
| `AdminRoomControllerTest` | The admin endpoints' HTTP contract with the real security configuration: 401 and 403 before anything else, binding, every rejection before the service is called, wrong JSON types and unknown members named without their values, explicit nulls in changes kept as "unchanged", decimals refused for integers, 201 with `Location`, 409s, 405 for every way of deleting, the JSON of each response |
| `AdminRoomManagementIT` | Room management over real HTTP and PostgreSQL: the list and details with inactive rooms, paging and sorting, creating (also inactive), changing every field or a few, removing a description, replacing amenities, a misspelled member changing nothing, duplicate codes rolled back completely, deactivating and reactivating with every seat kept, nothing deletable, and the student API following every change |
| `AdminSeatManagementIT` | Seat management: batches created in service and in order, labels taken in the room (retired seats included) refusing the whole batch, a batch the database rejects halfway through (a concurrent insert of the same label) leaving no seat behind, relabeling, features, retiring and restoring, no moving to another room, unknown members in a batch or a change refused without effect |
| `AdminOptimisticLockingIT` | Versions over real HTTP and committed transactions: every write increments the version and answers with it, stale and unknown versions refused without effect, eight concurrent updates with one winner, six concurrent batches creating the seats once, and a lost update that passes the version check caught by the versioned `UPDATE` |
| `AdminAccessIT` | Every admin endpoint: anonymous 401 and student 403 without any effect, administrators allowed, a disabled administrator turned away at once, a demoted one too with the same token (and back after promotion), and `@PreAuthorize` on the service itself |
| `AdminQueriesIT` | The SQL of every admin operation: four statements for a list page whatever its size, two for details, one `INSERT` per new row and nothing per seat otherwise, amenity rows written only where they differ, nothing at all for a change that changes nothing, `WHERE id=? AND version=?` in every update, and a deactivation, a retirement or an opening-hours change that locks its row before it looks for reservations |
| `DemoCatalogTest` | The demo dataset itself: 10 rooms and 120 seats in the specified distribution, three floors, values that fit the schema's constraints, amenities, seat labels, power outlets and window seats, eleven accounts at reserved `.test` addresses, and no password anywhere |
| `DemoDataSeederGateTest` | Spring's own condition evaluation: the seeder exists only with the `dev` profile and `app.demo.seed-enabled=true` together, never with either alone or in another profile. A missing or rule-breaking demo password stops the startup without being quoted. |
| `DemoDataSeederIT` | Seeding real PostgreSQL: exact counts, types, floors, seats and amenities read back through the JPA mappings; distinct BCrypt hashes; every demo account logs in, and only the administrator gets admin access. Seeding again changes nothing, not even ids or timestamps; later changes and unrelated accounts survive; partial data is completed; a taken room code or demo email is left alone and reported, never promoted; three seeders at once create every record exactly once; no password or hash in the log. |

The test JVMs run in the `America/New_York` time zone, not UTC. That way any accidental time-zone
conversion shows up on every machine, including UTC build servers.

## Continuous integration

Three workflows run on GitHub Actions, on every push to `main`, every pull request targeting `main`, and on
demand:

| Workflow | What it does |
|---|---|
| [Backend CI](.github/workflows/backend-ci.yml) | `./mvnw -B -ntp clean verify`: every unit and integration test, then the jar (details below) |
| [Frontend CI](.github/workflows/frontend-ci.yml) | In `frontend/`, with the Node.js version of `.nvmrc`: `npm ci --ignore-scripts`, then `typecheck`, `lint`, `format:check`, `test` and `build` |
| [Containers CI](.github/workflows/containers-ci.yml) | Generates throwaway settings with `deploy/init-env.sh`, validates `deploy/compose.yaml`, builds both images and checks that they run as unprivileged users, starts the stack, waits until every container is healthy, and runs `deploy/smoke-test.sh --register`; then again with the Redis cache on. The logs are printed if anything fails. |

**None of them has run on GitHub yet:** the repository has no remote. They pass actionlint 1.7.12 (with
shellcheck for their scripts), and their steps were run locally: the frontend job's in a Linux container
with Node.js 24, also on 2 CPUs like the smallest GitHub runner; the container job's verbatim on a copy of
the repository without any ignored file, as a fresh clone has it. Benchmarks never run in CI.

The backend's workflow in detail:

| | |
|---|---|
| Runs on | Every push to `main`, every pull request targeting `main`, and on demand ("Run workflow" on the repository's Actions tab) |
| Runner | GitHub-hosted `ubuntu-24.04`, which has Docker running |
| JDK | Eclipse Temurin 21, installed by `actions/setup-java` |
| Command | `./mvnw -B -ntp clean verify` in `backend/`: unit tests, integration tests, packaging. Nothing is skipped. |
| Database | None to provide: Testcontainers starts disposable PostgreSQL 18.6 containers on the runner's Docker engine, as it does locally |
| Cache | The Maven repository and the wrapper's Maven distribution, keyed on `pom.xml` and the wrapper properties |
| Time limits | 25 minutes for the build step, 30 for the job |
| On failure | The Surefire and Failsafe reports are uploaded as the `test-reports` artifact, kept for 7 days |

- **No secrets, and nothing from a developer's machine.** The build needs no repository secrets: the
  databases are throwaway containers with Testcontainers' own credentials, and tokens are signed with
  the public test-only key. It doesn't read `.env`, and it can't reach any development database. The same
  holds for the other two: the frontend's tests run against a fake API, and the container job generates
  its own throwaway secrets on the runner, which is discarded afterwards.
- **Least privilege.** The workflow's token can only read the repository (`contents: read`), and the
  checkout doesn't keep it in `.git/config`, because the job never pushes.
- **Pinned actions.** Each action is pinned to a full commit SHA, with the release in a comment. A
  SHA can't be moved to other code the way a tag can. Update the SHA and the comment together.
- **One run per change.** A newer push to a pull request cancels the run it supersedes. Runs on
  `main` always finish, so every commit there gets a result.
- **The same build as yours.** The workflow adds no flags or profiles of its own, so a green local
  `.\mvnw.cmd clean verify` and a green CI run test the same thing. The Maven Wrapper verifies the
  Maven download's SHA-256, and the Enforcer stops the build on a JDK older than 21.

## API documentation (Swagger UI)

With the `dev` profile, the backend serves interactive API documentation, generated from the
controllers by springdoc-openapi:

| URL | What it serves |
|---|---|
| <http://localhost:8080/swagger-ui.html> | Swagger UI: every operation, grouped by tag (Account, Authentication, Reservation administration, Reservations, Room administration, Rooms), with "Try it out" |
| <http://localhost:8080/v3/api-docs> | The OpenAPI 3.1 document (JSON), for client generators and other tools |

**Calling protected endpoints from Swagger UI:**

1. Open **Authentication → `POST /api/v1/auth/login`**, choose **Try it out**, enter an email and
   password (a [demo account](#demo-data-development-only), for example), then **Execute**.
2. Copy the `accessToken` from the response body, without the quotes.
3. Choose **Authorize** at the top of the page, paste the token into **bearerAuth**, then choose
   **Authorize** and **Close**. Paste the token alone: Swagger UI adds the word `Bearer` itself.
4. Every request Swagger UI sends now carries `Authorization: Bearer <token>`; the closed lock
   icons show it. Try **Account → `GET /api/v1/users/me`**.

Tokens last 60 minutes, and Swagger UI forgets yours when the page reloads; log in again then.
Students get 403 from the **Room administration** and **Reservation administration** operations,
which need an `ADMIN`.

**What the document describes:**

- **Every operation**, with a summary, its parameters (paging and sorting with their defaults and
  limits) and its request and response schemas. The schemas are the API's request and response
  types; no JPA entity or security type appears. The caller isn't a parameter of any operation: it
  comes from the token.
- **The errors each operation can answer:** 400, 401, 403, 404 and 409 where they apply, and 503
  for a booking the database kept aborting, each as `application/problem+json` with the `Problem`
  schema (RFC 9457), including the `code` to switch on.
- **Bearer JWT authentication**, required by every operation except registration and login, which
  declare that they're public.

`ApplicationSmokeIT` checks the document against the controllers on every build: every operation
with exactly its parameters, the error responses each kind of operation must document, real problem
documents against the documented schema, and the list of schemas itself.

The docs are off by default, and then their paths don't exist: anonymous requests get 401, signed-in
ones 404. A demo deployment can turn them on with `SPRINGDOC_API_DOCS_ENABLED=true` and
`SPRINGDOC_SWAGGER_UI_ENABLED=true`; while they're on, they're public.

## Demo data (development only)

The backend can fill the local database with a demo dataset: ten study rooms with 120 seats on
three floors, one administrator and ten students. It never runs by default, and never outside the
`dev` profile.

**Seeding it** (Windows PowerShell, from the repository root):

```powershell
# Once: a password for every demo account, written into .env (8 to 72 bytes; this one is random)
$d = New-Object byte[] 12; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($d)
(Get-Content .env) -replace '^STUDYROOM_DEMO_PASSWORD=.*', "STUDYROOM_DEMO_PASSWORD=Demo-$([Convert]::ToBase64String($d))" | Set-Content .env

# Then start the backend with seeding switched on, explicitly
cd backend
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=dev" "-Dspring-boot.run.arguments=--app.demo.seed-enabled=true"
# or, after a build, the packaged jar:
java -jar target\study-room-reservation-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev --app.demo.seed-enabled=true
```

The log reports what was created:

```text
Demo data: 10 of 10 rooms created with 120 seats (0 already present); 11 of 11 accounts created (0 already present)
```

- **Running it again changes nothing.** The next run reports
  `0 of 10 rooms created with 0 seats (10 already present); 0 of 11 accounts created (11 already present)`.
- **An `.env` from before Step 8** has no `STUDYROOM_DEMO_PASSWORD=` line, so the command above
  finds nothing to replace. Add the line yourself (see `.env.example`).
- **In bash:** `sed -i "s|^STUDYROOM_DEMO_PASSWORD=.*|STUDYROOM_DEMO_PASSWORD=Demo-$(openssl rand -base64 12)|" .env`.

**When it runs.** Only when both of these hold, so neither a forgotten setting nor another profile
can seed by accident:

- the `dev` profile is active, and
- `app.demo.seed-enabled=true`, as a command-line argument like above or as the environment
  variable `APP_DEMO_SEED_ENABLED=true`. It defaults to `false`.

While seeding is enabled, `STUDYROOM_DEMO_PASSWORD` is required: without it, or if it breaks the
[registration rules](#security), the backend stops at startup with a message that never quotes it.

**What it never does.** It only adds what's missing; it never updates or deletes anything.

- **Existing accounts** keep their password, role, name and enabled flag. An account that already
  uses a demo address is **never promoted**: if someone registered `admin@example.test` first, it
  stays a student, and the log warns about it.
- **Existing rooms** keep their seats and amenities. A room that already holds a demo code but
  differs from the demo room is left alone, with a warning.
- **Unrelated data** isn't touched at all.
- **Several instances starting at once** still create every record exactly once: PostgreSQL's
  unique constraints decide (`INSERT ... ON CONFLICT DO NOTHING`).

**The rooms:**

| Code | Name | Floor | Type | Seats | Open | Amenities |
|---|---|---|---|---|---|---|
| Q01 | Main Quiet Reading Room | 2 | QUIET | 20 | 08:00–22:00 | None |
| Q02 | East Quiet Study | 2 | QUIET | 16 | 08:00–22:00 | None |
| Q03 | Silent Study Room | 3 | QUIET | 16 | 07:30–23:00 | None |
| Q04 | Postgraduate Reading Room | 3 | QUIET | 12 | 09:00–21:00 | None |
| G01 | Maple Group Room | 1 | GROUP | 6 | 08:00–22:00 | Whiteboard, display screen |
| G02 | Cedar Group Room | 1 | GROUP | 6 | 08:00–22:00 | Whiteboard |
| G03 | Birch Project Room | 2 | GROUP | 8 | 08:00–22:00 | Whiteboard, projector |
| G04 | Willow Seminar Room | 2 | GROUP | 8 | 09:00–21:00 | Whiteboard, projector, display screen |
| C01 | Computer Lab 1 | 1 | COMPUTER | 14 | 08:00–21:00 | Monitors, projector |
| C02 | Digital Media Lab | 1 | COMPUTER | 14 | 09:00–21:00 | Monitors, display screen |

- **Seat labels:** lettered rows of numbered desks (`A1`, `A2`, ..., `B1`) in quiet and group rooms,
  and workstations `PC01` to `PC14` in the labs.
- **Power outlets** are at the end of each row in quiet rooms, at every desk in Q04, and at every
  seat in group rooms and labs: 92 seats in all.
- **Window seats:** 26.

**The accounts** all share the password from `STUDYROOM_DEMO_PASSWORD`:

| Email | Role | Name |
|---|---|---|
| `admin@example.test` | `ADMIN` | Demo Administrator |
| `student01@example.test` to `student10@example.test` | `STUDENT` | Ava Thompson, Liam Chen, Sofia Garcia, Noah Okafor, Mia Kowalski, Ethan Nguyen, Zara Ahmed, Lucas Rossi, Hana Suzuki, Omar Haddad |

`.test` is a reserved top-level domain (RFC 6761), so no real person can own these addresses.

**Logging in as a demo account** (repository root, backend running):

```powershell
$demoPassword = (Get-Content .env | Where-Object { $_ -like 'STUDYROOM_DEMO_PASSWORD=*' } | Select-Object -First 1) -replace '^STUDYROOM_DEMO_PASSWORD=', ''
$credentials = @{ email = "admin@example.test"; password = $demoPassword } | ConvertTo-Json
$login = Invoke-RestMethod -Method Post http://localhost:8080/api/v1/auth/login -ContentType "application/json" -Body $credentials
Invoke-RestMethod http://localhost:8080/api/v1/users/me -Headers @{ Authorization = "Bearer $($login.accessToken)" }
```

**Checking the database:**

```powershell
docker compose exec postgres psql -U studyroom -d studyroom -c "SELECT r.room_type, count(DISTINCT r.id) AS rooms, count(s.id) AS seats FROM room r JOIN seat s ON s.room_id = r.id GROUP BY r.room_type ORDER BY r.room_type;"
docker compose exec postgres psql -U studyroom -d studyroom -c "SELECT r.code, r.floor, r.name, count(s.id) AS seats FROM room r LEFT JOIN seat s ON s.room_id = r.id GROUP BY r.id ORDER BY r.code;"
docker compose exec postgres psql -U studyroom -d studyroom -c "SELECT email, role, enabled FROM app_user WHERE email LIKE '%@example.test' ORDER BY email;"
```

Expect `COMPUTER` 2 rooms with 28 seats, `GROUP` 4 with 28 and `QUIET` 4 with 64, then the ten rooms
with their seats, and one `ADMIN` with ten `STUDENT`s.

## Error responses

Every API error is an [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem document, served as
`application/problem+json` whatever the client's `Accept` header. For example, a registration whose
body fails validation:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "Request validation failed.",
  "instance": "/api/v1/auth/register",
  "code": "VALIDATION_FAILED",
  "timestamp": "2026-11-10T15:30:00.123Z",
  "fieldErrors": [
    { "field": "email", "message": "must be a well-formed email address" },
    { "field": "password", "message": "must be at least 8 bytes long in UTF-8" }
  ]
}
```

| Member | Meaning |
|---|---|
| `type`, `title`, `status` | `about:blank`, the HTTP reason phrase, and the HTTP status |
| `detail` | A safe, human-readable explanation. Never contains SQL, stack traces or internal names. |
| `instance` | The request path, without the query string |
| `code` | A stable, machine-readable error code (table below). Clients should switch on this. |
| `timestamp` | When the error happened: UTC, ISO-8601, millisecond precision |
| `fieldErrors` | Only for `VALIDATION_FAILED`: the invalid fields or parameters, sorted by field. Rejected values are never echoed. |

| Status | Codes | When |
|---|---|---|
| 400 | `VALIDATION_FAILED`, `MALFORMED_REQUEST`, `INVALID_PARAMETER`, `BUSINESS_RULE_VIOLATION`, `DATA_INTEGRITY_VIOLATION` | Invalid input, malformed JSON, a bad or missing parameter, a broken business rule, data the database rejects |
| 400 | `INVALID_TIME_RANGE`, `RESERVATION_TOO_LONG`, `START_TIME_IN_PAST`, `BEYOND_BOOKING_HORIZON`, `OUTSIDE_OPENING_HOURS` | A booking's (or availability query's) times break a [booking rule](#reservations) |
| 401 | `AUTHENTICATION_REQUIRED`, `INVALID_ACCESS_TOKEN`, `INVALID_CREDENTIALS` | No access token; an invalid or expired one; a rejected login |
| 403 | `ACCESS_DENIED` | The account's role doesn't allow the request |
| 404 | `RESOURCE_NOT_FOUND` | The resource, or the URL itself, doesn't exist |
| 405, 406, 415 | `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `UNSUPPORTED_MEDIA_TYPE` | Wrong HTTP method, unservable `Accept`, unsupported `Content-Type` |
| 409 | `RESOURCE_CONFLICT`, `DUPLICATE_EMAIL`, `DUPLICATE_ROOM_CODE`, `DUPLICATE_SEAT_LABEL`, `OPTIMISTIC_LOCK_CONFLICT`, `SEAT_ALREADY_RESERVED`, `OVERLAPPING_RESERVATION` | Conflicts with the current data: duplicates, references, a stale version, a seat already reserved for part of the time, a student's own overlapping reservation |
| 409 | `RESERVATION_LIMIT_REACHED`, `RESERVATION_NOT_CANCELLABLE`, `CANCELLATION_DEADLINE_PASSED`, `ROOM_HAS_ACTIVE_RESERVATIONS`, `SEAT_HAS_ACTIVE_RESERVATIONS`, `OPENING_HOURS_CONFLICT` | The student's quota is full; a reservation that isn't confirmed, or has ended, can't be cancelled; too close to its start for its owner to cancel; a room or seat with reservations that haven't ended can't be taken out of service; new opening hours would leave such a reservation out |
| 409 | `CHECK_IN_TOO_EARLY`, `CHECK_IN_TOO_LATE`, `INVALID_STATUS_TRANSITION` | Before the reservation's [check-in window](#check-in-and-the-lifecycle) opens; after it has closed, or once the reservation has ended; a reservation that isn't `CONFIRMED` (already checked in, cancelled, completed or a no-show) can't be checked in to |
| 500 | `INTERNAL_SERVER_ERROR` | Anything unexpected, a database that can't be reached included. The detail is always generic; the cause is logged on the server. |
| 503 | `TEMPORARILY_UNAVAILABLE` | PostgreSQL aborted the request's transaction for a transient reason: a deadlock through every retry, or a lock waited for longer than the booking's bound. Nothing was changed; send it again after `Retry-After` (1 s). |
| 503 | `SERVER_BUSY` | No database connection became free within the pool's wait (5 s): every connection was in use. The request wasn't carried out, and nothing was changed; send it again after `Retry-After` (2 s). |
| other 4xx | `INVALID_REQUEST` | Rarer client errors the framework rejects |

Codes are part of the API contract: they're only ever added, never renamed or removed.
`ErrorCodeTest` enforces this.

**Database errors** are translated by SQLSTATE and constraint name, which the PostgreSQL driver
reports as structured fields; messages are never parsed.

- **Known unique constraints get their own code:** `app_user_email_unique` → `DUPLICATE_EMAIL`,
  `room_code_unique` → `DUPLICATE_ROOM_CODE`, `seat_room_label_unique` → `DUPLICATE_SEAT_LABEL`.
- **So do the reservation exclusion constraints** (SQLSTATE `23P01`): `reservation_seat_no_overlap`
  → `SEAT_ALREADY_RESERVED` ("The seat is already reserved for an overlapping time."),
  `reservation_user_no_overlap` → `OVERLAPPING_RESERVATION` ("You already have a reservation for an
  overlapping time."). The booking API answers every overlap with them.
- **Other unique, foreign-key, restrict and exclusion violations** become 409 `RESOURCE_CONFLICT`.
- **Other integrity errors**, such as check and not-null violations or a value too long for its
  column, become 400 `DATA_INTEGRITY_VIOLATION`.
- **A transaction PostgreSQL aborted for a transient reason** (a deadlock, `40P01`; a serialization
  failure, `40001`; a lock it couldn't get in time, `55P03`) becomes 503 `TEMPORARILY_UNAVAILABLE`
  with `Retry-After: 1`, never a 500: nothing was changed, and the request may be sent again.
  Bookings retry the first two themselves before answering so.
- **No free connection in the pool** becomes 503 `SERVER_BUSY` with `Retry-After: 2`, wherever the
  connection was asked for: in the security filters (the access token's account lookup) or in a
  controller. It's recognized by the pool's own timeout exception, which carries no connection
  failure when every connection was merely in use (`ConnectionPoolExhaustion`), never by its message.
  A database that refuses connections makes the pool time out too, but with the refusal attached: that
  stays a 500, the server being broken rather than busy (see
  [Reservations](#reservations-under-load)).
- **Any other database failure** becomes a generic 500.

**Stale updates** become 409 `OPTIMISTIC_LOCK_CONFLICT`. Optimistic locking prevents *lost
updates*: without it, when two people edit the same room at once, the second save silently
overwrites the first. With it, the second save is rejected, and that client reloads and reapplies
its change.

**A JSON member of the wrong type** gets 400 `MALFORMED_REQUEST` with a detail that names the member
and what it must be, never its value: `"Field 'roomType' must be one of QUIET, GROUP, COMPUTER."`,
`"Field 'openingHours.opensAt' must be a time (HH:mm)."`. A decimal sent for an integer, such as a
`floor` of `1.5`, is refused the same way rather than silently truncated. A body that isn't JSON at
all gets the generic `"The request body is missing or isn't valid JSON."`.

**A member the request doesn't have**, such as a misspelled `"nam"` for `"name"`, gets 400
`MALFORMED_REQUEST` that names it with its path: `"Field 'nam' isn't recognized."`,
`"Field 'seats[1].lable' isn't recognized."`. Every request body is read strictly, so no part of a
request is dropped while the rest goes through. The name is quoted only if it's an ordinary member
name (letters, digits and underscores, up to 64 characters); anything else gets
`"The request body has a field that isn't recognized."`. Optional members may still be left out or
sent as `null`, which means the same. Query parameters are a different matter: unknown ones are
ignored.

**Raising errors from new endpoints.** Throw an application exception, and the handler produces the
response, so never build error responses by hand:

```java
throw ResourceNotFoundException.of("Room", roomId);                       // 404 RESOURCE_NOT_FOUND
throw new BusinessRuleViolationException("A room can't close before it opens."); // 400 BUSINESS_RULE_VIOLATION
throw new ResourceConflictException(ErrorCode.DUPLICATE_ROOM_CODE,
        "A room with this code already exists.");                         // 409 DUPLICATE_ROOM_CODE
```

The message becomes the `detail` sent to the client, so write it for API users. Bean Validation
on `@Valid` request bodies and `@RequestParam` constraints produce `VALIDATION_FAILED` by
themselves, and database duplicates and stale versions are translated automatically.

**Security.**
- **Responses** never contain stack traces, SQL, constraint names, class names or rejected
  values.
- **Unexpected errors** are logged on the server with their stack trace.
- **Fatal JVM errors** (`OutOfMemoryError`, `StackOverflowError` and other `Error`s) are never
  handled like ordinary exceptions. They propagate to the servlet container, and the client gets
  Spring Boot's generic 500, which reveals nothing either.
- **Unmapped database violations** are logged with their SQLSTATE and constraint name, but not the
  offending values.
- **Validation messages** are always English, whatever the client's `Accept-Language`.

## Security

The API is stateless: every request after login carries a signed JWT access token in the
`Authorization` header. Spring Security's OAuth2 resource server validates the token; there's no
hand-written token filter. **The token proves who the caller is; PostgreSQL decides what they may
do,** on every request. The full design is in [docs/architecture.md §10](docs/architecture.md#10-security).
The Docker deployment adds its own layer (unprivileged, read-only containers, internal networks, one
loopback port, generated secrets, security headers from Nginx), reviewed in
[docs/architecture.md §15.6](docs/architecture.md#156-security-review).

**Registering.** Anyone can create a student account; no token is needed. Registering doesn't log
the user in: the client logs in next, with the same email and password.

```powershell
$account = @{ email = "student@example.com"; password = "ExamplePassword123"; fullName = "Test Student" } | ConvertTo-Json
Invoke-RestMethod -Method Post http://localhost:8080/api/v1/auth/register -ContentType "application/json" -Body $account
```

A successful registration answers `201 Created` with the new account, and nothing else:

```json
{ "id": 7, "email": "student@example.com", "fullName": "Test Student", "role": "STUDENT" }
```

**Logging in** exchanges the email and password for an access token, which then authorizes requests
such as `GET /api/v1/users/me`:

```powershell
$credentials = @{ email = "student@example.com"; password = "ExamplePassword123" } | ConvertTo-Json
$login = Invoke-RestMethod -Method Post http://localhost:8080/api/v1/auth/login -ContentType "application/json" -Body $credentials
Invoke-RestMethod http://localhost:8080/api/v1/users/me -Headers @{ Authorization = "Bearer $($login.accessToken)" }
```

A successful login answers with `Cache-Control: no-store`:

```json
{ "accessToken": "<jwt>", "tokenType": "Bearer", "expiresIn": 3600 }
```

- **Seeing an error.** `Invoke-RestMethod` throws on error statuses. Windows PowerShell 5.1 leaves
  `$_.ErrorDetails` empty for these responses, so read the problem document from the response
  stream:

  ```powershell
  try { Invoke-RestMethod -Method Post http://localhost:8080/api/v1/auth/register -ContentType "application/json" -Body $account }
  catch { $stream = $_.Exception.Response.GetResponseStream(); $stream.Position = 0; (New-Object IO.StreamReader $stream).ReadToEnd() }
  ```

- **The example credentials are illustrative.** For ready-made accounts, seed the
  [demo data](#demo-data-development-only) instead. Delete accounts you registered yourself when
  you're done:
  `docker compose exec postgres psql -U studyroom -d studyroom -c "DELETE FROM app_user WHERE email = 'student@example.com';"`.

**Registration rules.** The request is validated before anything is stored. Every violation is an
entry in the `fieldErrors` of a 400 `VALIDATION_FAILED` problem, and no response ever echoes the
password.

| Field | Rules |
|---|---|
| `email` | Required. Trimmed and lower-cased (with `Locale.ROOT`) exactly like stored emails; then at most 254 characters, a well-formed address, ASCII only, with a dot in the domain. |
| `password` | Required, and never trimmed or otherwise changed. 8 to 72 bytes in UTF-8, BCrypt's input limit. An ASCII character takes 1 byte and others 2 to 4, so 4 Chinese characters (12 bytes) are long enough while 25 (75 bytes) are too long. It must be well-formed Unicode, without control characters such as line breaks, tabs or NUL. |
| `fullName` | Required. Trimmed; then at most 100 characters, without control characters. Any script. |
| `role`, `enabled` | Rejected, whatever the value: every registered account is an enabled `STUDENT`. |

Any other member, such as `Role` or `isAdmin`, gets 400 `MALFORMED_REQUEST` ("Field 'Role' isn't
recognized."), as in every request body of this API, and no account is created. Nothing but the three
fields above ever reaches the new account.

**Duplicate emails** get 409 `DUPLICATE_EMAIL` ("An account with this email address already
exists."), whatever their capitalization or surrounding whitespace.

- **PostgreSQL decides.** The unique constraint on the normalized email admits exactly one of any
  number of simultaneous registrations; `RegistrationIT` proves it with twelve concurrent requests.
  There's no `existsByEmail` pre-check, which couldn't prevent that race anyway.
- **This reveals whether an email is registered.** The login never does, but a sign-up has to tell
  users that their address is taken, and without email delivery there's no other way to do it. An
  attacker can therefore probe addresses one registration at a time. Rate limiting (Phase 3) will
  slow that down. The alternative, answering every registration alike and emailing the owner
  instead, needs email delivery, which this project doesn't have yet.
- **Email ownership isn't verified.** Anyone can register any address that isn't taken yet.
  Verification needs email delivery too, and is out of scope for now.

**The token.** It's signed with HS256 and carries only claims the server sets:

| Claim | Value |
|---|---|
| `sub` | The account id |
| `role` | `STUDENT` or `ADMIN`, read from the database at login, never from the request. Informational only: clients may use it to adapt their interface, but authorization never reads it. |
| `iss` | `study-room-reservation` |
| `iat`, `exp` | Issue and expiry time. The lifetime is 60 minutes by default (`studyroom.security.jwt.access-token-lifetime`). |
| `jti` | A unique token id |

Only HS256 signatures made with the configured key are accepted. Unsigned tokens, other algorithms,
tampered or expired tokens, and tokens with missing or invalid claims are all rejected. There are
no refresh tokens yet: a client logs in again when its token expires.

**Authorization reads the database, on every request.** Once a token's signature and claims check
out, the backend reads the account's current role and enabled flag from PostgreSQL. It's one
primary-key lookup, which loads neither the password hash nor the email.

| The account in the database | What a request with an existing token gets |
|---|---|
| Enabled | Access according to the role stored *now* |
| Role changed since login | The new role, from the very next request. A promotion applies at once, and a demoted admin loses admin access at once. |
| Disabled | 401 `INVALID_ACCESS_TOKEN` |
| Deleted | The same 401: the response doesn't reveal which case applied |
| Can't be read (database unavailable) | 500 `INTERNAL_SERVER_ERROR`. Access is never granted. |

The token's `role` claim never becomes an authority, so an outdated `ADMIN` claim grants nothing.
Requests without a token, and tokens that fail validation, are turned away before any database
access.

**Who may call what.**

| Endpoint | Access |
|---|---|
| `POST /api/v1/auth/register`, `POST /api/v1/auth/login`, `GET /actuator/health` (and its probes) | Public (only `POST` on the two `auth` paths) |
| Swagger UI and `/v3/api-docs` | Public in the `dev` profile only. Off, and absent, elsewhere. |
| `GET /.well-known/oauth-protected-resource` | Public: RFC 9728 metadata (base URL, token in the header only), served by Spring Security |
| `/api/v1/admin/**` (room and seat management), and every actuator endpoint besides health | `ADMIN` only |
| Everything else, including `GET /api/v1/users/me`, the room browsing endpoints `GET /api/v1/rooms/**` and unknown paths | Any valid token |

The account's current role maps to Spring Security authority `ROLE_STUDENT` or `ROLE_ADMIN`.
`@PreAuthorize` method security guards the administrative service as well
(`@PreAuthorize("hasRole('ADMIN')")` on `RoomAdministrationService`), so no caller other than an
administrator reaches it, whatever the URL rules say.

**Errors** are problem documents like any other (see [Error responses](#error-responses)), with the
RFC 6750 `WWW-Authenticate` challenge:

| Situation | Status, `code` | `WWW-Authenticate` |
|---|---|---|
| No token | 401 `AUTHENTICATION_REQUIRED` | `Bearer` |
| Invalid or expired token, or its account disabled or deleted since | 401 `INVALID_ACCESS_TOKEN` | `Bearer error="invalid_token"` |
| Wrong role (the role stored now) | 403 `ACCESS_DENIED` | `Bearer error="insufficient_scope"` |
| The token's account can't be read (database unavailable) | 500 `INTERNAL_SERVER_ERROR` | None (the token isn't at fault) |
| Rejected login | 401 `INVALID_CREDENTIALS` | None (the login doesn't use HTTP authentication) |
| Invalid registration | 400 `VALIDATION_FAILED`, with `fieldErrors` | None |
| A login or registration with a member it doesn't have, such as `role` | 400 `MALFORMED_REQUEST`, naming it | None |
| Registration with an email that's taken | 409 `DUPLICATE_EMAIL` | None |

**Security properties.**

- **A failed login reveals nothing.** An unknown email, a wrong password and a disabled account get
  the same answer, after the same BCrypt work.
- **Passwords are stored as BCrypt hashes,** hashed at registration with the same encoder that
  verifies them at login. Both treat a password as its exact UTF-8 bytes, up to BCrypt's 72.
- **Registration can't create administrators.** The server assigns the role, and the method that
  creates accounts has no role parameter at all. The only administrator the backend ever creates is
  the development-only [demo](#demo-data-development-only) `admin@example.test`, and only if that
  address is still free.
- **Nothing secret leaves the server.** Passwords, hashes, tokens and the signing key are never
  logged or returned. The account responses have no password field. Request DTOs redact their
  `toString()`.
- **Rejected passwords stay out of the logs, even with Spring MVC's debug logging on.** At debug
  level, Spring's exception resolver would log a failed validation with its rejected values,
  passwords included. `application.yml` pins that one logger to `info`, and `AuthControllerTest`
  checks it with `org.springframework.web` at debug. Debug logging for the servlet container itself
  (`org.apache`) prints raw requests, so never enable it outside your own machine.
- **No sessions, no cookies, no CSRF exposure.** The only credential is the `Authorization` header,
  which browsers never attach on their own, so CSRF protection is off by design. Tokens in query
  strings or form bodies are ignored.
- **The signing key** comes only from external configuration and must be at least 256 bits. The
  application fails fast without it. Changing it logs everyone out.
- **The database superuser's password never reaches the backend.** It lives in
  `infra/postgres/superuser.env`, which only the PostgreSQL container reads, not in the `.env` that
  the `dev` profile imports.
- **Known limits:**
  - A single token can't be revoked before it expires (no logout yet). Disabling the account stops
    all of its tokens at once.
  - Every authenticated request costs one primary-key query. While the database is down,
    authenticated requests fail with 500 (by design: fail closed).
  - Registration doesn't verify email ownership, and its 409 reveals whether an email is
    registered (see [Duplicate emails](#security)).
  - Login and registration have no rate limiting yet; it comes with Redis in Phase 3. Every login,
    and every valid registration, costs one BCrypt computation.

## Browsing rooms

Every signed-in user, student or administrator, can browse the active rooms and their seats. The
three endpoints are read-only and need an access token; without one they answer 401 like any
other protected path.

| Endpoint | Returns |
|---|---|
| `GET /api/v1/rooms` | One page of active rooms, filtered and sorted |
| `GET /api/v1/rooms/{id}` | One active room, with its seat counts |
| `GET /api/v1/rooms/{id}/seats` | The active seats of an active room |

**Trying it** (Windows PowerShell, backend running, signed in as in
[Logging in as a demo account](#demo-data-development-only), so `$login` holds the token):

```powershell
$auth = @{ Authorization = "Bearer $($login.accessToken)" }
$api = "http://localhost:8080/api/v1/rooms"

# Group rooms on floor 2 with a whiteboard and at least 5 seats
(Invoke-RestMethod "${api}?floor=2&type=GROUP&amenity=WHITEBOARD&minSeats=5" -Headers $auth).content | Format-Table code, name, floor, activeSeats, amenities

# Every active room, 5 per page, largest floor first
Invoke-RestMethod "${api}?page=0&size=5&sort=floor,desc" -Headers $auth | ConvertTo-Json -Depth 4

# One room and its seats, found by code
$g04 = (Invoke-RestMethod "${api}?size=50" -Headers $auth).content | Where-Object code -eq 'G04'
Invoke-RestMethod "$api/$($g04.id)" -Headers $auth
Invoke-RestMethod "$api/$($g04.id)/seats" -Headers $auth | Format-Table
```

**Search parameters.** All are optional, and those given must all hold (logical AND).

| Parameter | Meaning | Accepted values |
|---|---|---|
| `floor` | The exact floor | An integer, -32768 to 32767 |
| `type` | The room type | `QUIET`, `GROUP`, `COMPUTER` (upper case) |
| `amenity` | An amenity the room must have. Repeat it to require several, all of them: `amenity=WHITEBOARD&amenity=PROJECTOR`. A comma-separated list in one parameter works too. | `WHITEBOARD`, `PROJECTOR`, `DISPLAY_SCREEN`, `MONITOR` |
| `minSeats` | The minimum number of **active** seats: the room's capacity | 0 or more |
| `page` | The page number, from 0 | 0 (the default) to 10000 |
| `size` | Rooms per page | 1 to 50; 10 by default |
| `sort` | `name`, `code`, `floor` or `type`, optionally followed by `,asc` (the default) or `,desc` | `code` by default; for example `floor,desc` |

- **Only active rooms, whatever the filters and whoever asks.** Administrators see no more than
  students here; they see inactive rooms through the [admin API](#managing-rooms-administrators).
  An active room whose seats are all retired is listed, with `activeSeats: 0`.
- **`minSeats` counts seats in service, not free seats.** Whether a seat is free at a given time is
  [availability](#reservations): `GET /api/v1/rooms/{id}/availability`.
- **A room appears once** however many amenities it has, and the totals count rooms, never rows.
- **Ties are broken by id**, ascending, so the order is total: paging through the results never
  repeats or skips a room. `type` sorts by name (`COMPUTER`, `GROUP`, `QUIET`). Names sort by Unicode
  code point, as the database's `C.UTF-8` collation does: upper-case letters before lower-case.
- **A page past the last one** is empty but still carries the totals.
- **Unknown parameters are ignored.**
- **Invalid values are rejected before any query runs,** with a 400 problem. A value of the wrong
  type gets `INVALID_PARAMETER`: `floor=two`, `type=quiet`, `amenity=SAUNA`. A value out of range or
  an unsupported sort gets `VALIDATION_FAILED`, with every invalid parameter in `fieldErrors`:
  `size=51`, `page=-1`, `sort=price`. No response echoes the rejected value.

**A page of rooms** (the demo data):

```json
{
  "content": [
    { "id": 7, "code": "G03", "name": "Birch Project Room", "floor": 2, "roomType": "GROUP",
      "openingHours": { "opensAt": "08:00:00", "closesAt": "22:00:00" },
      "amenities": ["WHITEBOARD", "PROJECTOR"], "activeSeats": 8 },
    { "id": 8, "code": "G04", "name": "Willow Seminar Room", "floor": 2, "roomType": "GROUP",
      "openingHours": { "opensAt": "09:00:00", "closesAt": "21:00:00" },
      "amenities": ["WHITEBOARD", "PROJECTOR", "DISPLAY_SCREEN"], "activeSeats": 8 }
  ],
  "page": 0,
  "size": 10,
  "totalElements": 2,
  "totalPages": 1
}
```

**A room** has the same fields plus `description` (`null` when there's none) and two seat counts,
both counted by the database on every request (no capacity is stored):

```json
{ "id": 8, "code": "G04", "name": "Willow Seminar Room", "floor": 2, "roomType": "GROUP",
  "description": "A seminar table for eight with a projector, a wall screen and a whiteboard.",
  "openingHours": { "opensAt": "09:00:00", "closesAt": "21:00:00" },
  "amenities": ["WHITEBOARD", "PROJECTOR", "DISPLAY_SCREEN"], "totalSeats": 8, "activeSeats": 8 }
```

- `totalSeats` counts every seat, retired ones included; `activeSeats` only those in service.
- Opening hours are local wall-clock times (`HH:mm:ss`) and never cross midnight. Amenities are
  always listed in the same order.
- An unknown room and an inactive one get the same 404 `RESOURCE_NOT_FOUND` ("Room 42 was not
  found."), on both `/{id}` and `/{id}/seats`, so the answer doesn't reveal that an inactive room
  exists. An id that isn't an integer gets 400 `INVALID_PARAMETER`.

**A room's seats** are its active seats only, ordered by label as people read them (`A2` before
`A10`, `PC09` before `PC10`). An active room without active seats gets an empty list. `active` is
always `true` here:

```json
[
  { "id": 85, "label": "A1", "hasPowerOutlet": true, "nearWindow": false, "active": true },
  { "id": 86, "label": "A2", "hasPowerOutlet": true, "nearWindow": false, "active": true }
]
```

**How the database is queried** (details in
[docs/architecture.md §11.7](docs/architecture.md#117-room-browsing-api-step-9)):

- **PostgreSQL filters, sorts, counts and pages.** The filters are JPA Criteria specifications, so a
  search is one SQL statement with the filters in `WHERE`, `ORDER BY <field>, id`, and
  `OFFSET ... FETCH FIRST ... ROWS ONLY`. Nothing is filtered or paged in Java.
- **No duplicates.** The amenity filter is an `EXISTS` subquery and `minSeats` a correlated `count`,
  never a join, so each room is one row and the `COUNT` behind `totalElements` is exact.
- **A fixed number of queries, whatever the page size (no N+1).** A page costs at most four: the
  rooms, the total (skipped when the page itself shows it), then the amenities and the active-seat
  counts of that page's rooms, one query each. A room's details cost two queries, and its seats
  one. Every request also reads the caller's account once, for authorization.
- **No new index.** The existing primary key of `room_amenity` and the partial index of active seats
  serve the subqueries. The room table holds one row per physical room, small enough for
  PostgreSQL to scan.

## Managing rooms (administrators)

Administrators create and change rooms and seats, and see every room, active or not. Every endpoint
needs the token of an account that is an `ADMIN` at the time of the request: the database decides
on every call, so a disabled administrator gets 401 and a demoted one 403 at once, with the token
they already hold. Students get 403, anonymous requests 401.

| Endpoint | Does | Answers |
|---|---|---|
| `GET /api/v1/admin/rooms` | Lists rooms, inactive ones included | 200, one page |
| `GET /api/v1/admin/rooms/{id}` | One room, active or not, with every seat, retired ones included | 200 |
| `POST /api/v1/admin/rooms` | Creates a room | 201, with `Location` |
| `PATCH /api/v1/admin/rooms/{id}` | Changes some of a room's fields | 200 |
| `PATCH /api/v1/admin/rooms/{id}/status` | Activates or deactivates a room | 200 |
| `POST /api/v1/admin/rooms/{id}/seats` | Adds 1 to 200 seats to a room, all of them or none | 201, the new seats |
| `PATCH /api/v1/admin/seats/{id}` | Changes a seat: label, features, in service or retired | 200 |

**Nothing is ever deleted.** There's no `DELETE` (405), because reservations refer to seats, and
through them to rooms. A room is deactivated instead: it disappears from the student API, with its seats, as if it
didn't exist (404), but keeps its id, its seats and its history, and reactivating it brings it back
exactly as it was, since each seat keeps its own status. A seat is retired (`"active": false`)
rather than deleted, and it never moves to another room: a `roomId` in a seat update is rejected
with 400. Retire the seat and create a new one in the other room instead.

**Reservations block deactivation** (Step 13). While any seat of a room has a confirmed or
checked-in reservation that hasn't ended, the room can't be deactivated (409
`ROOM_HAS_ACTIVE_RESERVATIONS`), and such a seat can't be retired (409
`SEAT_HAS_ACTIVE_RESERVATIONS`). Nothing changes, and no reservation is ever cancelled
automatically: cancel them first through the [reservation administration](#reservations), or wait
until they have ended. History (completed, cancelled, no-show) blocks nothing. Reactivating, and any
other change of a seat, needs no check.

**Reservations block opening hours that would leave them out** (Step 14). New opening hours must
still hold every confirmed or checked-in reservation of the room that hasn't ended, by the rule a
booking is checked with: start and end on one local date of the library's time zone, the start at or
after the new opening time, the end at or before the new closing time. Otherwise the whole request is
refused with 409 `OPENING_HOURS_CONFLICT`, which says how many reservations are in the way, and
nothing changes: not the hours, nor any other field sent with them. Longer hours, and any hours of a
room without such reservations, are applied at once. A reservation under way counts whole: one that
began at 08:00 keeps an opening time of 08:30 from taking effect until it ends. The change locks the
room's row before it counts, exactly like a deactivation, so a booking and an hours change in the same
room run one after the other: the booking that commits first is counted, and the one that comes later
is checked against the new hours. Daylight-saving days are read in local time: on the night the
clocks go forward, a reservation from 01:00 to 03:00 is one hour long, and its hours are 01:00 and
03:00 (`OpeningHoursChangeIT`).

**Every update names the version it's based on.** Rooms and seats carry a `version`, which every
admin response includes. An update sends back the version it last read:

- it matches: the change is applied, the version goes up by one, and the response carries the new
  one;
- it doesn't: 409 `OPTIMISTIC_LOCK_CONFLICT` ("Room 12 is at version 4, not 3: it was changed in
  the meantime. ..."), and nothing changes. Reload the room and apply the change again;
- two administrators change the same room at once: exactly one succeeds. The other gets 409, even if
  both passed the version check before either wrote, because the database's
  `UPDATE ... WHERE version = ?` catches the second;
- a request that changes nothing, such as the name the room already has, writes nothing and keeps
  the version.

**Trying it** (Windows PowerShell, backend running, signed in as `admin@example.test` as in
[Logging in as a demo account](#demo-data-development-only), so `$login` holds the token):

```powershell
$admin = @{ Authorization = "Bearer $($login.accessToken)" }
$adminApi = "http://localhost:8080/api/v1/admin"

# Every room, the inactive ones too, with status, seat counts and version
(Invoke-RestMethod "$adminApi/rooms?size=50" -Headers $admin).content | Format-Table id, code, active, totalSeats, activeSeats, version

# A new room, created inactive so students don't see it before it has seats
$room = @{ code = "L2-Q05"; name = "West Reading Room"; floor = 2; roomType = "QUIET"
           description = "Desks by the west windows."; openingHours = @{ opensAt = "08:00"; closesAt = "21:00" }
           amenities = @("WHITEBOARD"); active = $false } | ConvertTo-Json
$created = Invoke-RestMethod -Method Post "$adminApi/rooms" -Headers $admin -ContentType "application/json" -Body $room

# Three seats for it, created together or not at all
$seats = @{ seats = @(@{ label = "A1"; hasPowerOutlet = $true; nearWindow = $true }, @{ label = "A2"; nearWindow = $true }, @{ label = "A3" }) } | ConvertTo-Json -Depth 3
Invoke-RestMethod -Method Post "$adminApi/rooms/$($created.id)/seats" -Headers $admin -ContentType "application/json" -Body $seats | Format-Table

# Open it to students, then rename it: each change names the version it's based on
$opened = Invoke-RestMethod -Method Patch "$adminApi/rooms/$($created.id)/status" -Headers $admin -ContentType "application/json" -Body (@{ active = $true; version = $created.version } | ConvertTo-Json)
$renamed = Invoke-RestMethod -Method Patch "$adminApi/rooms/$($created.id)" -Headers $admin -ContentType "application/json" -Body (@{ name = "West Quiet Room"; version = $opened.version } | ConvertTo-Json)
$renamed | Format-List code, name, active, activeSeats, version

# The same version again is stale now: 409 OPTIMISTIC_LOCK_CONFLICT, and nothing changes
try { Invoke-RestMethod -Method Patch "$adminApi/rooms/$($created.id)" -Headers $admin -ContentType "application/json" -Body (@{ name = "Lost Update"; version = $opened.version } | ConvertTo-Json) } catch { (New-Object IO.StreamReader $_.Exception.Response.GetResponseStream()).ReadToEnd() }
```

Windows PowerShell 5.1 doesn't put the body of these error responses in `$_.ErrorDetails` (it does so
only for responses with a `Content-Length`, and these are chunked), hence the stream in the last
line. In PowerShell 7, use `$_.ErrorDetails.Message` instead.

The API never deletes, so the example room stays in your development database. To remove it again
(development only; deactivating it hides it just as well):

```powershell
docker compose exec postgres psql -U studyroom -d studyroom -c "DELETE FROM seat WHERE room_id IN (SELECT id FROM room WHERE code = 'L2-Q05'); DELETE FROM room_amenity WHERE room_id IN (SELECT id FROM room WHERE code = 'L2-Q05'); DELETE FROM room WHERE code = 'L2-Q05';"
```

**Listing rooms.** `GET /api/v1/admin/rooms` takes every [search parameter](#browsing-rooms) of the
student search (filters, `page`, `size`, `sort`, with the same limits), plus `active`: `true` for
active rooms only, `false` for inactive ones only, and both when left out. Each room comes with
`active`, `totalSeats`, `activeSeats`, `version` and `updatedAt`.

**A room's fields.** When creating a room, everything is required except `description`, `amenities`
and `active`. When changing one, everything is optional except `version`; a field left out keeps its
value.

| Field | Rules |
|---|---|
| `code` | 1 to 20 letters and digits, with single hyphens between them, such as `L2-Q05`. Any case; stored upper-case. Unique: another room's code gets 409 `DUPLICATE_ROOM_CODE`, in any capitalization. |
| `name` | 1 to 100 characters, one line |
| `floor` | -10 to 200 |
| `roomType` | `QUIET`, `GROUP` or `COMPUTER` |
| `description` | Up to 500 characters; line breaks are allowed. In a change, an empty text removes it. |
| `openingHours` | `{ "opensAt": "08:00", "closesAt": "21:00" }`: whole minutes, closing after opening on the same day. In a change, always both times. |
| `amenities` | Any of `WHITEBOARD`, `PROJECTOR`, `DISPLAY_SCREEN`, `MONITOR`. In a change, the complete new set; `[]` removes them all. |
| `active` | Creation only: `false` creates the room hidden from students (the default is `true`). Afterwards the status changes only through `PATCH .../status`, with `{ "active": false, "version": 3 }`; an `active` sent to `PATCH /api/v1/admin/rooms/{id}` is rejected rather than ignored. |
| `version` | Changes only, required: the version the change is based on |

Surrounding whitespace is removed from text before it's checked. Any other member, such as a
misspelled `nam` or an `id`, is rejected with 400 `MALFORMED_REQUEST`, which names it, and nothing
changes.

**A seat's fields.** `label`: 1 to 10 letters and digits, with single hyphens between them, such as
`A12`; any case, stored upper-case; unique within the room, retired seats included.
`hasPowerOutlet` and `nearWindow`: `false` unless given. A new seat is in service; a change can set
`active` to retire it or bring it back, and needs `version`. The labels of a batch must be distinct
(`a1` and `A1` are the same label); a repeated one gets 400, naming both entries.

**All or nothing.** Every request runs in one database transaction, and a rejected write rolls all
of it back. If any label of a batch is already taken in the room, retired seats included, the whole
batch is refused with 409 `DUPLICATE_SEAT_LABEL`, which names the taken labels, and no seat is
created. That also holds when another request takes a label at the same moment, after the check: the
database's unique constraint rejects that insert, and the seats inserted before it are rolled back
with it. A change that would give a room another room's code, or a seat another seat's label, leaves
everything as it was.

**A room, as administrators see it** (the example room above, after opening and renaming it; ids
depend on your database):

```json
{ "id": 35, "code": "L2-Q05", "name": "West Quiet Room", "floor": 2, "roomType": "QUIET",
  "description": "Desks by the west windows.",
  "openingHours": { "opensAt": "08:00:00", "closesAt": "21:00:00" }, "amenities": ["WHITEBOARD"],
  "active": true, "totalSeats": 3, "activeSeats": 3,
  "seats": [
    { "id": 131, "roomId": 35, "label": "A1", "hasPowerOutlet": true, "nearWindow": true, "active": true, "version": 0 },
    { "id": 132, "roomId": 35, "label": "A2", "hasPowerOutlet": false, "nearWindow": true, "active": true, "version": 0 },
    { "id": 133, "roomId": 35, "label": "A3", "hasPowerOutlet": false, "nearWindow": false, "active": true, "version": 0 }
  ],
  "version": 2, "createdAt": "2026-11-12T06:40:25.243987Z", "updatedAt": "2026-11-12T06:40:25.503764Z" }
```

**Errors.**

| Situation | Status, `code` |
|---|---|
| No token; a student's token | 401 `AUTHENTICATION_REQUIRED`; 403 `ACCESS_DENIED` |
| A field breaks a rule | 400 `VALIDATION_FAILED`, every invalid field in `fieldErrors` |
| A member of the wrong type, such as `"floor": "two"` or `"roomType": "LOUNGE"` | 400 `MALFORMED_REQUEST`, naming the member |
| A member the request doesn't have, such as `"nam"` or `"capacity"` | 400 `MALFORMED_REQUEST`, naming the member |
| No room or seat with this id | 404 `RESOURCE_NOT_FOUND` |
| A code another room has; a label the room already has | 409 `DUPLICATE_ROOM_CODE`; 409 `DUPLICATE_SEAT_LABEL` |
| A version that isn't the current one | 409 `OPTIMISTIC_LOCK_CONFLICT` |
| `DELETE` or `PUT` | 405 `METHOD_NOT_ALLOWED` |

**Audit trail.** Every change is logged at `INFO` with the administrator's account id and the
version it changed, such as `Admin 1 updated room 11 (version 1 -> 2)`.

**How the database is queried** (details in
[docs/architecture.md §11.8](docs/architecture.md#118-room-administration-api-step-10)): the list
costs at most four statements whatever the page size, like the student search; a room's details
two; creating a room one `INSERT`, plus one per amenity; a change one read, one version-checked
`UPDATE` and one read of the seats; adding seats one read of the room, one query for taken labels,
and one `INSERT` per seat.

## Reservations

> **Built so far:** the schema and its guarantees (Phase 2, Step 12), the booking API on top of
> them (Step 13): booking, cancellation, a student's own reservations, administrators' search and
> cancellation, seat availability for an interval, and room and seat deactivation that respects
> reservations; and its hardening under load (Step 14): opening-hours changes that respect
> reservations, bounded lock waits, 503 for an exhausted connection pool, bursts of up to 100
> requests in the tests, and measured benchmarks ([Reservations under load](#reservations-under-load)).
> Then check-in, and the scheduled lifecycle job that records no-shows and completions (Step 15,
> [Check-in and the lifecycle](#check-in-and-the-lifecycle)).

| Endpoint | Who | Does | Success |
|---|---|---|---|
| `POST /api/v1/reservations` | Any signed-in user, for themselves | Books a seat for an interval | 201, with `Location` |
| `GET /api/v1/reservations/my` | The caller | Their own reservations: paged, sorted, filtered by status and time | 200 |
| `GET /api/v1/reservations/{id}` | The owner | One of their reservations; anyone else's is 404 | 200 |
| `DELETE /api/v1/reservations/{id}` | The owner | Cancels it; it stays as history | 200, the reservation `CANCELLED` |
| `POST /api/v1/reservations/{id}/check-in` | The owner | Checks in, from 15 minutes before the start to 15 minutes after it | 200, the reservation `CHECKED_IN` |
| `GET /api/v1/rooms/{id}/availability` | Any signed-in user | The room's seats free for `startTime` to `endTime` | 200 |
| `GET /api/v1/admin/reservations` | `ADMIN` | Every user's reservations, filtered by user, room, seat, status and time | 200 |
| `DELETE /api/v1/admin/reservations/{id}` | `ADMIN` | Cancels anyone's, with an optional `reason` the owner sees | 200 |

**Trying it** (Windows PowerShell, backend running with the [demo data](#demo-data-development-only),
signed in as a demo student so that `$login` holds the token). Times are ISO-8601 with an explicit
offset; in a query string, `[uri]::EscapeDataString` encodes a `+` offset as `%2B`:

```powershell
$student = @{ Authorization = "Bearer $($login.accessToken)" }
$api = "http://localhost:8080/api/v1"
# Tomorrow, 10:00 to 12:00 in the library's time zone (America/Los_Angeles by default)
$tz = [TimeZoneInfo]::FindSystemTimeZoneById("Pacific Standard Time")
$day = [TimeZoneInfo]::ConvertTimeFromUtc([DateTime]::UtcNow, $tz).Date.AddDays(1)
$start = (New-Object DateTimeOffset $day.AddHours(10), $tz.GetUtcOffset($day.AddHours(10))).ToString("yyyy-MM-dd'T'HH:mm:sszzz")
$end = (New-Object DateTimeOffset $day.AddHours(12), $tz.GetUtcOffset($day.AddHours(12))).ToString("yyyy-MM-dd'T'HH:mm:sszzz")

# Which seats of room 1 are free then? Then book the first of them.
$free = Invoke-RestMethod "$api/rooms/1/availability?startTime=$([uri]::EscapeDataString($start))&endTime=$([uri]::EscapeDataString($end))" -Headers $student
$booking = @{ seatId = $free.availableSeats[0].id; startTime = $start; endTime = $end } | ConvertTo-Json
$reservation = Invoke-RestMethod -Method Post "$api/reservations" -Headers $student -ContentType "application/json" -Body $booking

# The caller's reservations still to come, then a cancellation
Invoke-RestMethod "$api/reservations/my?from=$([uri]::EscapeDataString((Get-Date).ToUniversalTime().ToString('o')))&sort=startTime,asc" -Headers $student
Invoke-RestMethod -Method Delete "$api/reservations/$($reservation.id)" -Headers $student
```

A booking sends the seat and the times, and nothing else. The response is the reservation, in UTC:

```json
{ "seatId": 12, "startTime": "2026-11-20T10:00:00-08:00", "endTime": "2026-11-20T12:00:00-08:00" }
```

```json
{
  "id": 42, "status": "CONFIRMED",
  "startTime": "2026-11-20T18:00:00Z", "endTime": "2026-11-20T20:00:00Z",
  "room": { "id": 1, "code": "Q01", "name": "Main Quiet Reading Room", "floor": 2 },
  "seat": { "id": 12, "label": "A12" },
  "createdAt": "2026-11-12T22:39:25.123456Z",
  "checkedInAt": null, "cancelledAt": null, "cancelledBy": null, "cancellationReason": null,
  "version": 0
}
```

**The booking rules.** They're settings (`studyroom.booking.*` in `application.yml`), checked at
startup, not part of the schema. Where local time matters it's the library's time zone; everything
else compares instants, so a client may send any offset.

| Rule | Default | Boundary | Refused with |
|---|---|---|---|
| The interval is half-open, `[startTime, endTime)` | | `endTime` after `startTime` | 400 `INVALID_TIME_RANGE` |
| Times on the slot grid of local time | `slot: 30m` | :00 and :30, no seconds | 400 `INVALID_TIME_RANGE` |
| Longest reservation, in elapsed time | `max-duration: 4h` | exactly 4 hours is allowed | 400 `RESERVATION_TOO_LONG` |
| Not in the past | | a start at "now" is allowed, a moment before isn't | 400 `START_TIME_IN_PAST` |
| How far ahead | `horizon: 7d` | the same local time 7 calendar days later, inclusive | 400 `BEYOND_BOOKING_HORIZON` |
| Within the room's opening hours | | from opening to closing, inclusive, on one local date | 400 `OUTSIDE_OPENING_HOURS` |
| Reservations that haven't ended, per user | `max-active-reservations: 3` | confirmed or checked in, end after now; the new one included | 409 `RESERVATION_LIMIT_REACHED` |
| The seat is free | | decided by PostgreSQL: `reservation_seat_no_overlap` | 409 `SEAT_ALREADY_RESERVED` |
| The student is free | | decided by PostgreSQL: `reservation_user_no_overlap` | 409 `OVERLAPPING_RESERVATION` |
| An owner's cancellation | `cancellation-cutoff: 15m` | until 15 minutes before the start, exclusive | 409 `CANCELLATION_DEADLINE_PASSED` |
| An owner's check-in | `check-in.opens-before: 15m`, `check-in.closes-after: 15m` | from 15 minutes before the start to 15 minutes after it, both included, and before the end | 409 `CHECK_IN_TOO_EARLY`, `CHECK_IN_TOO_LATE` |
| Only a confirmed reservation is checked in to | | checked before the window | 409 `INVALID_STATUS_TRANSITION` |
| The seat and its room are in service | | a retired seat, or one in an inactive room, doesn't exist | 404 `RESOURCE_NOT_FOUND` |

- **Daylight saving.** Elapsed time counts: on the night the clocks go back, local 00:00 to 04:00 is
  five hours and too long, and the two 01:30s are told apart by their offsets. The horizon counts
  calendar days, so across a change it's 167 or 169 hours. Opening hours are the library's wall
  clock on either side of the change. The test JVMs run in another zone (America/New_York), so a rule
  evaluated in the wrong zone would fail.
- **A body names the seat and the times only.** A `userId`, `status` or any other member is refused
  with 400 `MALFORMED_REQUEST`, so the reservation always belongs to the token's account. Timestamps
  without an offset, or numbers, are refused the same way.
- **Administrators may book for themselves**, under the same rules and quota. They act on other
  people's reservations only through `/api/v1/admin/reservations`.

**How a booking runs.** One transaction per attempt, at PostgreSQL's default READ COMMITTED:

1. The rules that need no data (grid, duration, past, horizon), before any lock.
2. The student's `app_user` row, `FOR NO KEY UPDATE`: bookings by the same student queue here, so
   the quota is counted after the previous one committed. The account is read again under the lock:
   one disabled since the request was authenticated gets 401. The same statement bounds every lock
   wait of the transaction, this one included, to `lock-timeout` (2 s; see
   [below](#reservations-under-load)).
3. The room's row, `FOR SHARE` (bookings of every seat in the room share it; a deactivation's lock
   conflicts with it), then the seat's, `FOR NO KEY UPDATE` (bookings of the same seat queue here).
   Each lock reads `active` with it, so a committed deactivation is always seen.
4. The opening hours and the quota, read under those locks.
5. The insert, flushed. **PostgreSQL's exclusion constraints decide** whether the seat and the student
   are free; nothing in Java checks for overlaps first.

Every booking takes the same locks in the same order, so bookings can't deadlock each other over
them. Should PostgreSQL still abort one (`40P01` as a deadlock victim, `40001`), for example against
a writer that ignores the order, the booking runs again in a new transaction: at most 3 attempts in
all, with jittered backoff (50 ms doubling, at most 500 ms). If every attempt fails that way, the
answer is 503 `TEMPORARILY_UNAVAILABLE` with `Retry-After: 1`, never a 409 that would claim the seat
was taken. A conflict (`23P01`) or a broken rule is never retried.

**Cancellation.** The owner cancels a `CONFIRMED` reservation until the cutoff; an administrator
cancels any `CONFIRMED` one that hasn't ended, even after the cutoff or once it has started, with an
optional reason. Either way it becomes `CANCELLED`, recording when and by whom, and stays as history,
while its time is free again at once. A checked-in, completed, no-show or already cancelled
reservation gets 409 `RESERVATION_NOT_CANCELLABLE`. Two changes of one reservation at the same
moment can't both win: the reservation's version settles it, and the loser gets 409
`OPTIMISTIC_LOCK_CONFLICT`. The owner sees `"cancelledBy": "ADMINISTRATOR"` and the reason, never
who.

**Availability** lists the active seats of an active room without a confirmed or checked-in
reservation that overlaps `[startTime, endTime)`. The interval follows the booking rules, so a seat
listed is one the caller could book for exactly that interval. It's three queries (the room, its
active seats, and the ids of the taken seats, from the GiST index), and it's informational: a seat
can be taken a moment later, and only the booking decides.

**Lists.** A student's list (`/my`) and the administrators' search are paged (`page`, `size` 1 to
50) and sorted (`startTime` or `createdAt`, `,asc` or `,desc`; newest start first by default; ties by
id). `status` repeats for several statuses; `from` and `to` keep the reservations that overlap
`[from, to)`. Each page is one query with its seats and rooms (plus a count unless the page shows
the total); the administrators' owners come in one more, with their id, name and email only.

**Deactivation** of a room or seat with reservations that haven't ended is refused (see
[Managing rooms](#managing-rooms-administrators)). A deactivation locks its row first, then looks for
reservations; a booking locks the same row before it inserts. So whichever comes first, the other
sees it: a booking never commits on a room or seat already deactivated, and a deactivation never
commits under a reservation that blocks it.

**The schema.** A reservation is one student's claim on one seat for the half-open interval
`[start_time, end_time)`. The `reservation` table (migration `V3`) holds `timestamptz` instants, a
`status`, the check-in and cancellation details, audit timestamps and an optimistic-locking
`version`. It refers to `app_user` (the owner, and whoever cancelled) and to `seat`, with
`ON DELETE RESTRICT`: an account or seat that any reservation refers to, history included, can't
be deleted.

**The lifecycle**

```text
CONFIRMED ──check-in──▶ CHECKED_IN ──the reservation ends──▶ COMPLETED
    ├──no check-in in time──▶ NO_SHOW
    └──cancellation──▶ CANCELLED
```

| Status | Meaning | Blocks the seat and the student's time |
|---|---|---|
| `CONFIRMED` | Reserved, not checked in yet | Yes |
| `CHECKED_IN` | The student is using the seat | Yes |
| `COMPLETED` | Checked in, and ended: history | No |
| `CANCELLED` | Cancelled before check-in: history, and the slot is free again at once | No |
| `NO_SHOW` | Not checked in in time: history, and the rest of the slot is free again at once | No |

Only these four changes are possible, and PostgreSQL enforces them too, with a trigger: a cancelled
reservation can't be revived, and history can't be rewritten. Cancellation exists since Step 13;
check-in, no-shows and completion since Step 15 ([below](#check-in-and-the-lifecycle)).

**How double booking is prevented: PostgreSQL exclusion constraints**

```sql
EXCLUDE USING gist (seat_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&)
  WHERE (status IN ('CONFIRMED', 'CHECKED_IN'))           -- reservation_seat_no_overlap
EXCLUDE USING gist (user_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&)
  WHERE (status IN ('CONFIRMED', 'CHECKED_IN'))           -- reservation_user_no_overlap
```

- **A range type.** `tstzrange(start, end, '[)')` is an interval of instants that includes its start
  and excludes its end. So 10:00–11:00 and 11:00–12:00 don't overlap, while 10:00–12:00 and
  11:00–13:00 do.
- **`&&` means "overlaps".** Each constraint says that no two active rows for the same seat (or the
  same student) may have overlapping ranges.
- **A GiST index enforces it.** The `btree_gist` extension lets that index combine `=` on an id with
  `&&` on a range.
- **Only active reservations count.** The `WHERE` clause leaves the others out, so a cancellation or
  a no-show frees the slot immediately, while the row stays as history.

**Why the database, and not a check in Java.** At PostgreSQL's default isolation level (READ
COMMITTED), two transactions that each check that the seat is free and then insert can both find it
free, because neither sees the other's uncommitted row. `@Transactional` makes each transaction
all-or-nothing; it doesn't stop two of them from interleaving. An exclusion constraint does stop
them, because it sees uncommitted rows: the second insert waits for the first transaction, and fails
if that one commits.

**Measured races** (one development laptop; the counts are what the tests assert, the times are
the range of three or four runs). At the database (Step 12), 8 transactions inserting at once,
without the booking's locks, are mostly settled by PostgreSQL's deadlock detector, about a second
apart; with the contested row locked first, every loser gets the constraint's refusal at once.
Through the API (Step 13), with the booking's locks:

| 8 requests at once | Result | Time |
|---|---|---|
| 8 students, the same seat and slot | 1 × 201, 7 × 409 `SEAT_ALREADY_RESERVED` | 51–79 ms |
| 1 student, 8 seats, the same slot | 1 × 201, 7 × 409 `OVERLAPPING_RESERVATION` | 185–270 ms |
| 1 student, 8 slots that don't overlap | 3 × 201, 5 × 409 `RESERVATION_LIMIT_REACHED` | 68–85 ms |
| 8 cancellations of one reservation | 1 × 200, 7 × 409: `OPTIMISTIC_LOCK_CONFLICT` (all 7, in every run), or `RESERVATION_NOT_CANCELLABLE` for one that reads the row after the winner committed | 17–32 ms |

No race produced a deadlock or a 5xx. `BookingConcurrencyIT` also stages a real deadlock against a
writer that takes the locks in the opposite order (the booking is retried and gets 201), bookings
against deactivations in both orders, and a writer that skips the locks, which the constraint still
stops. See [the design](docs/architecture.md#7-reservation-correctness-and-concurrency-control).

### Check-in and the lifecycle

Step 15 completes the lifecycle: the owner checks in, and a scheduled job records what nobody did.

| Change | Who | When | Otherwise |
|---|---|---|---|
| `CONFIRMED` → `CHECKED_IN` | The owner: `POST /api/v1/reservations/{id}/check-in`, no body | From 15 minutes before the start to 15 minutes after it, both instants included, and before the end | 409 `CHECK_IN_TOO_EARLY` or `CHECK_IN_TOO_LATE`; 409 `INVALID_STATUS_TRANSITION` for any other status, a second check-in included; 404 for anyone else's reservation |
| `CONFIRMED` → `NO_SHOW` | The lifecycle job | From the first instant after the window has closed: at 10:15:00 a reservation starting at 10:00 can still be checked in to, at 10:15:00.000001 it's a no-show | |
| `CHECKED_IN` → `COMPLETED` | The lifecycle job | At its end | |

```powershell
# Check in to the reservation booked above (in its window), then try again
$checkedIn = Invoke-RestMethod -Method Post "$api/reservations/$($reservation.id)/check-in" -Headers $student
$checkedIn | Format-List id, status, checkedInAt, version
try { Invoke-RestMethod -Method Post "$api/reservations/$($reservation.id)/check-in" -Headers $student } catch { (New-Object IO.StreamReader $_.Exception.Response.GetResponseStream()).ReadToEnd() }
```

Outside its window, a check-in says when it opens or closed, in the library's local time with the
offset (on the night the clocks go back, a local time happens twice):

```json
{ "status": 409, "code": "CHECK_IN_TOO_EARLY",
  "detail": "Check-in opens at 2026-11-20 09:45 -08:00 (America/Los_Angeles), 15 minutes before the reservation starts." }
```

- **Elapsed time.** The window is counted from the start instant, so on the night the clocks go
  forward, a reservation at 03:00 opens for check-in at 01:45, fifteen real minutes earlier.
- **What a check-in changes:** the status, the check-in time (from the server's clock), the update
  time and the `version`, which every reservation response now carries. The seat stays the owner's
  until the end.
- **It can't be lost in a race.** A check-in and anything else that changes the reservation at the
  same moment (the job's no-show at the window's last instant, an administrator's cancellation, a
  second check-in) can't both win: the loser gets 409 `OPTIMISTIC_LOCK_CONFLICT`, and asking again says
  why. The owner's own cancellation closes exactly when check-in opens, so those two never overlap.

**The lifecycle job** runs every minute (`studyroom.lifecycle.interval`), on every instance, and records
everything due at that moment, however long ago it became due: the first run after downtime catches up
at once. A batch of up to 100 reservations is one `UPDATE` statement in a transaction of its own, so
nothing is loaded into memory, no transaction runs long, and no connection is held between batches.
Each batch locks its rows `FOR UPDATE SKIP LOCKED`: instances share the work without waiting for each
other or for a check-in in progress, and no reservation is ever changed twice. Every change bumps the
`version` and the update time, as a change through the API does. A row the database refuses is logged
(its id and SQLSTATE, nothing else), left as it was and tried again next run, without holding up the
others. The job needs no index of its own: its conditions are written for the exclusion constraints'
GiST indexes, which hold active reservations only (`ReservationQueryPlansIT` reads the plans). A run
that changed anything logs one line of counts, never one per reservation:

```text
Reservation lifecycle at 2026-11-20T20:00:00Z: no-shows recorded 3, completions recorded 12, skipped 0 (held by another transaction), failed 0, in 9 ms
```

The same counts go to the Micrometer counter `studyroom.lifecycle.reservations`. No notifications and
no penalties: a no-show is recorded, nothing more.

| Setting | Default | Meaning |
|---|---|---|
| `studyroom.booking.check-in.opens-before` | `15m` | How long before the start check-in opens (0 to a day) |
| `studyroom.booking.check-in.closes-after` | `15m` | How long after the start it closes (0 to one slot) |
| `studyroom.lifecycle.enabled` | `true` | Whether this instance runs the job; off in the tests, which run it themselves |
| `studyroom.lifecycle.interval` | `1m` | The pause between runs: how long a no-show's seat can stay taken after its window has closed |
| `studyroom.lifecycle.batch-size` | `100` | The most reservations one transaction changes |

**After a change.** A no-show or a completion blocks nothing: the rest of a no-show's time can be
booked by anyone, its former owner included, and its owner's quota is back. A checked-in reservation
counts toward the quota until its end, even before the job completes it. Both stay in the history, with
their status, in the owner's list and in the administrators' search.

**Races** (`LifecycleConcurrencyIT`: each one staged with a transaction held open, then free rounds):

| Race | Result |
|---|---|
| A check-in against the job's no-show | Exactly one wins. The job holding the row makes the check-in wait, then fail on the version; the check-in holding it makes the job pass it over. |
| Two check-ins at once, or eight | One 200, the others 409 |
| Two or four instances of the job at once | They split the backlog, and every reservation changes exactly once |
| A completion while another transaction holds the row | Passed over, completed by the next run, once |
| An administrator's cancellation against the owner's check-in | One 200, one 409 |
| A run after missed runs | Everything due is settled in that one run, in batches |

The design is in [docs/architecture.md, section 8](docs/architecture.md#8-reservation-lifecycle).

### Reservations under load

Step 14 checked the booking engine under concurrency and scarce resources, and made what a client
sees when resources run out unambiguous.

**409 versus 503.** A 409 is a decision: the seat or the student is taken, the quota is full. A 503
means the request wasn't decided at all, nothing was changed, and it may be sent again after
`Retry-After`. Resource exhaustion is never turned into a 409.

| Situation | Answer | Retried by the server |
|---|---|---|
| The seat or the student is taken, the quota is full | 409 `SEAT_ALREADY_RESERVED`, `OVERLAPPING_RESERVATION`, `RESERVATION_LIMIT_REACHED` | No: decided |
| PostgreSQL aborted the booking as a deadlock victim (`40P01`) or for a serialization failure (`40001`) | the booking runs again in a new transaction; 503 `TEMPORARILY_UNAVAILABLE` once 3 attempts have failed | Yes |
| A lock waited for longer than `studyroom.booking.lock-timeout` (2 s; `55P03`) | 503 `TEMPORARILY_UNAVAILABLE`, `Retry-After: 1` | No |
| No database connection free within the pool's 5-second wait | 503 `SERVER_BUSY`, `Retry-After: 2` | No |
| The database can't be reached | 500 `INTERNAL_SERVER_ERROR` | No |

- **An exhausted pool is recognized precisely.** HikariCP times out with the same exception whether
  every connection was in use or the database refused new ones; only the second attaches the
  connection failure. `ConnectionPoolExhaustion` reads that structure, never a message, so a busy pool
  answers 503 `SERVER_BUSY` and an outage stays a 500. Both the security filters (the access token's
  account lookup) and the controllers answer it the same way, without a challenge and without revealing
  the pool, the driver or the database.
- **Lock waits are bounded.** A booking's first statement, the student's row lock, sets PostgreSQL's
  `lock_timeout` for the rest of its transaction (`SET LOCAL`, through `set_config` in the same
  statement, so it costs no round trip). A lock held for long, by a stalled transaction or an open
  `psql` session, then holds a pooled connection for at most 2 seconds per waiting booking, instead of
  until it's released: without the bound, a single held seat lock could exhaust the pool for every
  endpoint, given enough bookings of that seat. `0` removes the bound.
- **The pool has 20 connections, by measurement** (it had 10): on the reference machine, 20
  connections served about 29% more uncontended bookings and cancellations per second than 10, with
  shorter tails, and decided a contended seat at the same rate; 40 gained only on uncontended bookings,
  while the contended seat got 11% slower and the tails longer. The size is per instance: across
  instances, the sum must stay well below PostgreSQL's `max_connections` (100 by default).
- **Opening-hours changes respect reservations**, under the same lock as deactivation (see
  [Managing rooms](#managing-rooms-administrators)).

**Bursts in the test suite** (`HighConcurrencyBookingIT`, real HTTP and PostgreSQL, the application's
own settings; the counts are asserted, the times are from runs on one development laptop):

| Requests released at once | Result |
|---|---|
| 20, 50, 100 students, one seat and slot | 1 × 201, the rest 409 `SEAT_ALREADY_RESERVED`, in 81-100, 206-257 and 371-551 ms (three runs) |
| 1 student, 20 seats, one slot | 1 × 201, 19 × 409 `OVERLAPPING_RESERVATION` |
| 1 student, 20 slots that don't overlap | 3 × 201, 17 × 409 `RESERVATION_LIMIT_REACHED` |
| 1 student, 20 slots overlapping in a chain | at most 3 × 201, none overlapping another; every 409 explained by them |
| 50 students, 50 seats of one room | 50 × 201 |
| A cancellation and 11 bookings of its slot, 10 rounds | exactly one 201 per round |
| A room deactivation, or a seat retirement, and 10 bookings, 10 rounds each | either it comes first and alone, or it's refused; both happened |
| 100 mixed requests (bookings, cancellations, availability, lists) | no 5xx; every answer of its kind |

After each race the database is checked independently (`ReservationInvariants`): no overlaps on a seat
or for a user, nobody over the quota, nothing active on a retired seat, in an inactive room or outside
its room's hours, and exactly the rows the 201s announced. The application counted no deadlock in any
of these races. `ConstrainedResourcesIT` makes resources scarce on purpose (a pool of 3, a 500 ms
wait): a burst of 20 bookings of one seat while three hold every connection tallies exactly 1 × 201,
2 × 409 and 17 × 503 `SERVER_BUSY`, and the pool recovers once the lock is released.

**Benchmarks** (k6, [`benchmarks/`](benchmarks/README.md)). On one development laptop (Ryzen 7 5800U,
with k6, the application and PostgreSQL in Docker Desktop's VM all on it), with the default pool of 20
connections, three 30-second runs per configuration after a warm-up; medians, the range in brackets:

| Workload | VUs | Requests/s | p50 | p95 | p99 |
|---|---|---|---|---|---|
| Single seat: everyone books one seat, the winner cancels at once (nearly all 409) | 100 | 326 [326-334] | 305 ms | 354 ms | 396 ms |
| Independent seats: each VU books its own seat, then cancels | 10 | 594 [570-614] | 16 ms | 23 ms | 29 ms |
| | 100 | 855 [810-868] | 114 ms | 171 ms | 209 ms |
| Booking and cancellation, 10 seats and 6 slots at random (27% 409) | 50 | 796 [710-809] | 42 ms | 66 ms | 81 ms |
| Availability of 100 seats | 50 | 1,051 [1,034-1,079] | 46 ms | 66 ms | 82 ms |
| Moderate traffic, with think time | 30 | 32.1 [31.5-32.2] | 8 ms | 12 ms | 27 ms |

In all 126 measured runs (every workload, pool size and variant), no request got a 5xx or a network
error, the application counted no transient database failure and no pool timeout, and PostgreSQL
counted no deadlock. Two changes came from the measurements: the pool went from 10 to 20 connections
(about +29% on uncontended work in the same session, the contended seat decided at the same rate, while
40 made it 11% slower), and the lock bound moved into the account lock's statement (as a statement of
its own it cost about 5%). On uncontended bookings a busy connection spends about two thirds of its
time waiting for the application between statements, a quarter on the WAL, a tenth on the CPU. These
numbers compare configurations on one machine; they aren't production capacity. The analysis is in
[docs/architecture.md, section 7.12](docs/architecture.md#712-measured-behavior-step-14).

**Known limitations.**

- **A no-show's seat stays taken until the lifecycle job's next run** records it: up to one interval
  (1 minute) after its window has closed. PostgreSQL's constraint counts the row until its status
  changes, and nothing in Java second-guesses it.
- **The administrators' search without a user or seat filter reads the whole table** (there's no
  index on the start time alone); an index can be added if `EXPLAIN` on real volumes asks for one.
- **A burst larger than the pool can drain within 5 seconds still gets 503s**, by design: the excess is
  refused quickly instead of queuing without end. Every request is decided only while the pool keeps
  up.
- **Administrative waits aren't bounded.** A deactivation or an hours change waits for the bookings
  of its room under way, which are bounded; a continuous stream of bookings in one room can delay it.
- **The JVM and PostgreSQL must agree on the library's time zone rules**, since bookings are checked in
  Java and hours changes in SQL; both ship their own time-zone database.
- **The benchmarks ran on one laptop** that also ran k6 and the database's VM: they compare
  configurations, they don't measure production capacity.

## Availability cache (Redis)

`GET /api/v1/rooms/{id}/availability` can be answered from Redis (Step 16). It's **off by default**:
then nothing connects to Redis, and every request reads PostgreSQL exactly as before. **On**, Redis
spares PostgreSQL repeated identical looks; it never takes part in a booking, which PostgreSQL's
exclusion constraints decide as always. The design in full, with its guarantees and limits, is in
[docs/architecture.md, §9.2](docs/architecture.md#92-the-redis-cache-implemented-in-step-16).

### Switching it on locally

```powershell
docker compose up -d --wait redis        # from the repository root; needs STUDYROOM_REDIS_PASSWORD in .env
cd backend
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=dev" "-Dspring-boot.run.arguments=--studyroom.cache.enabled=true"
```

Or set `STUDYROOM_CACHE_ENABLED=true` in `.env`. The dev profile reads Redis's port and password from
`.env` too. Elsewhere, use Spring Boot's `SPRING_DATA_REDIS_*` variables (see
[Environment configuration](#environment-configuration)).

| Redis service | |
|---|---|
| Container | `studyroom-redis`, image `redis:8.10.3-alpine`, published on `127.0.0.1:6379` only (`REDIS_PORT`, default 6379) |
| Started | Only when asked for (Compose profile `cache`): `docker compose up -d --wait redis`, or both services with `docker compose --profile cache up -d --wait`. Plain `docker compose up` starts PostgreSQL alone. Stop it with `docker compose stop redis`, which shuts it down cleanly in under a second. |
| Password | `STUDYROOM_REDIS_PASSWORD` from `.env`, required of every client; passed to the server on its standard input, never on a command line. Without one, the container refuses to start. |
| Persistence | None, on purpose: no snapshots, no append-only file, `/data` in memory. A restart starts empty. |
| Memory | Capped at 128 MB, least recently used keys evicted first; every key expires anyway |
| Health check | `redis-cli ping` with the password (`docker compose ps` shows `healthy`) |
| Inspect it | `docker compose exec redis sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --scan --pattern "studyroom:*"'` |
| Logs | `docker compose logs redis` |

The PostgreSQL container and its `studyroom_postgres-data` volume are separate, and unaffected by
anything done to Redis.

### How it works

- **Cache-aside.** The request is authenticated and authorized, and its interval checked against the
  booking rules, before the cache is asked. A hit is answered from Redis, after its opening hours
  are checked again; a miss runs the usual three PostgreSQL queries and stores the answer. A refused
  request (400, 404) caches nothing.
- **Keys** name the room and the two instants, in epoch seconds:
  `studyroom:availability:v1:{room:42}:1795197600:1795204800`. The same instants written with
  different offsets share an answer; different intervals never do. No key holds anything about a
  user, and no value either: only the room's and its free seats' public details.
- **A 15-second TTL** (`studyroom.cache.availability-ttl`), which Redis enforces. It isn't what keeps
  answers current; invalidation is. It bounds how stale an answer can get when an invalidation is
  lost.
- **Invalidation after every committed change**: a booking, a cancellation, a no-show or completion
  recorded by the lifecycle job, and any change to a room or its seats. The room's answers are
  invalidated once the transaction has committed (never for one that rolls back) and its database
  connection is back in the pool, before the change's response, on every instance. Each room has a random *generation*, recorded in every entry; replacing
  it hides all of the room's cached intervals with one `SET`, without scanning keys, and an answer
  computed before a change can't be written back over its invalidation.
- **Concurrent misses of one interval share one query** on each instance.
- **Several instances** share PostgreSQL and Redis, and nothing else: what one caches, the others hit,
  and what one invalidates, none serves.
- **When Redis fails**, every request is answered from PostgreSQL: commands time out after 250 ms, a
  circuit breaker then leaves Redis alone for a second at a time, and the invalidations that failed are
  applied as soon as Redis answers again. Bookings, cancellations, check-ins and the lifecycle job
  never need Redis, and `/actuator/health` stays `UP`.

### Consistency, honestly

- **What's guaranteed:** PostgreSQL decides every booking; every request is validated, hit or miss;
  once a change's response is sent and its invalidation has reached Redis, every lookup on every
  instance reflects it.
- **What isn't:** a lookup at the very moment of a change can return the answer from just before it,
  as a database read a moment earlier would. If an invalidation is lost (Redis unreachable from one
  instance while others still use it, an instance dying right after its commit, a change made with
  `psql`), the room's cached answers can be stale for up to the TTL, 15 seconds. A stale answer at
  worst lists a taken seat as free, and booking it then gets 409 `SEAT_ALREADY_RESERVED`.

### Observability

| Metric | Tags |
|---|---|
| `studyroom.cache.availability.lookups` | `result`: `hit`, `miss`, `coalesced` (waited for another request's query), `fallback` (answered without Redis) |
| `studyroom.cache.availability.invalidations` | `cause`: `booking`, `cancellation`, `no-show`, `completion`, `room`, `seat`; `outcome`: `done`, `deferred`, `retried` |
| `studyroom.cache.availability.deferred` | (gauge) rooms whose invalidation is still due |
| `studyroom.cache.errors` | `operation`: `lookup`, `store`, `invalidation`, `decode` |
| `studyroom.cache.availability.after-commit` | (timer) each after-commit invalidation's duration |
| `studyroom.availability.queries` | (timer) availability lookups that reached PostgreSQL, caching on or off |

No tag holds a room, a seat, a user or a time. The log says once that Redis is unavailable, and once
that it's back; hits and misses aren't logged.

### Performance

Measured in Step 17, caching off against caching on, on one laptop that runs k6, the application and
Docker at once: medians of three 30-second rounds. The analysis, the method and every figure are in
[docs/performance/redis-benchmark.md](docs/performance/redis-benchmark.md); the raw results in
[`benchmarks/results/`](benchmarks/README.md#the-cache-benchmarks-step-17).

| Workload | VUs | req/s off → on | p99 ms off → on | Availability queries per request |
|---|---|---|---|---|
| One question, over and over | 1 | 168 → 310 (+84 %) | 9.3 → 5.1 | −100 % |
| One question, over and over | 50 | 1,050 → 2,577 (+146 %) | 80 → 33 | −100 % |
| One question, over and over | 100 | 1,126 → 2,709 (+141 %) | 167 → 76 | −100 % |
| About 4,950 questions at random | 10 | 983 → 1,364 (+39 %) | 14 → 16 (slower) | −77 % |
| About 4,950 questions at random | 50 | 1,318 → 2,330 (+77 %) | 60 → 50 | −86 % |
| Reads among constant bookings and cancellations (83 % reads) | 50 | 1,112 → 1,632 (+47 %) | 74 → 54 | −86 % |
| One seat everyone books | 50 | 351 → 356 (within the noise) | 179.5 → 180.5 | - |
| Own seats booked and cancelled (Step 16's invalidation) | 50 | 947 → 883 (−6.8 %) | 86 → 89 | - |

- **Reads**: a hit skips the three availability statements; the account check that authorizes every
  request still reads PostgreSQL (see [Security](#security)), so PostgreSQL's transactions per request
  halve rather than vanish, and its CPU per request falls by up to 72 %. A miss costs about 2 ms more
  than no cache (two Redis round trips), which shows in the tail when few questions repeat.
- **Writes** pay one Redis round trip each for their invalidation. Measured with Step 16's timing, it
  held a database connection: 8.5 % of a write-only load's throughput with Redis normal, 40 % with
  Redis 20 ms slower. Since Step 17 the invalidation waits for the connection's release (still before
  the response): measured back to back with Step 16's build in a later session, a write-only load's throughput rose 64 % with Redis 20 ms slower (keeping 87 % to 91 % of caching off's instead of 52 % to 55 %), and with Redis normal its cost fell from 10 % to 21 % to 5 % to 9 %; a mixed load gained 6 %.
- **Redis stopped or hung**: 0 failed requests through six outages (711,215 requests), at the
  throughput of caching off; caching resumes 1.4 to 3 seconds after Redis is back.
- **Consistency**: 0 stale answers in 142,402 read-your-writes checks, on one instance and across two.

## Database migrations (Flyway)

Flyway owns the schema. Hibernate runs with `ddl-auto=validate`: it checks its mappings against
the schema and refuses to start on a mismatch, but never creates or changes tables.

Migrations live in [`backend/src/main/resources/db/migration`](backend/src/main/resources/db/migration):

| Version | File | Creates |
|---|---|---|
| 1 | `V1__create_app_user.sql` | `app_user`: student and administrator accounts |
| 2 | `V2__create_room_and_seat.sql` | `room`, `seat`, `room_amenity`, and the trigger that keeps seats in their room |
| 3 | `V3__create_reservation.sql` | `reservation`, with its two exclusion constraints and the triggers that keep its lifecycle, its student and its seat; the `btree_gist` extension |

**When they run:**

- **Local database:** at startup with the `dev` profile, as `studyroom_app`. Applied migrations are
  recorded in `flyway_schema_history`. A later start reports "Schema is up to date".
- **Tests:** on every throwaway test container. `DatabaseRoleIT` also runs them as the
  non-superuser application role.

**To add a migration:**

1. Create `V<next number>__<what_it_does>.sql` in that folder, for example
   `V2__create_room_and_seat.sql`. Note the two underscores.
2. Write plain PostgreSQL SQL. Give constraints explicit names; error handling and tests refer to
   them.
3. Add or update the JPA entities to match. Hibernate validation catches any drift.
4. Run `.\mvnw.cmd verify`. Every integration test applies all migrations to a fresh PostgreSQL 18
   database, including once as the non-superuser role.
5. Start the backend with the `dev` profile to apply the migration to your local database.

**Rules:**

- Never edit, rename or delete a migration once it has been applied anywhere. Flyway checks
  checksums and refuses to start. Fix mistakes with a new migration.
- Migrations must work as the non-superuser application role. Superuser-only setup, such as roles,
  belongs in `infra/postgres/initdb/`.
- `flyway clean`, which drops everything, is disabled.

## Data model

```text
app_user 1 ──< reservation    reservation.user_id → app_user.id, and cancelled_by → app_user.id; ON DELETE RESTRICT
seat     1 ──< reservation    reservation.seat_id → seat.id, ON DELETE RESTRICT
room     1 ──< seat           seat.room_id → room.id, ON DELETE RESTRICT; label unique per room
room     1 ──< room_amenity   PRIMARY KEY (room_id, amenity); room_id → room.id, ON DELETE RESTRICT
```

- **The database enforces every rule itself, independently of Java:**
  - unique, normalized room codes (`L2-Q03`) and seat labels (`B12`, unique within a room)
  - room types `QUIET`/`GROUP`/`COMPUTER`; amenities `WHITEBOARD`/`PROJECTOR`/`DISPLAY_SCREEN`/`MONITOR`
  - opening hours within one day (`closes_at > opens_at`)
  - required columns
  - a seat can never move to another room (enforced by a trigger)
  - no two active reservations of one seat, or of one student, overlap (exclusion constraints)
  - reservation statuses, and the order in which they change (a trigger); a reservation never moves
    to another seat or student (a trigger)
- **Capacity isn't stored.** It's the number of the room's *active* seats, counted when needed, so
  it can't drift.
- **Nothing with history is deleted.** Rooms and seats are deactivated, and reservations change
  status. PostgreSQL refuses to delete a room that still has seats or amenities, and an account or
  seat that a reservation refers to.
- **Optimistic locking.** `room`, `seat` and `reservation` have a `version` column. Every update
  increments it, and an update based on a stale copy fails instead of silently overwriting newer
  data.
- **Indexes.** For rooms and seats, only one exists beyond those of the primary keys and unique
  constraints: `seat_active_room_idx` (partial, active seats only), meant for capacity counts and
  the active-seat lookups of availability. Lookups of a room's seats or amenities use the existing `(room_id, …)`
  indexes, so no separate foreign-key indexes are needed. For reservations, the exclusion
  constraints' GiST indexes serve every query about active reservations in a period. Two B-tree
  indexes serve a student's reservations and a seat's, of every status, by start time. A test checks
  each query's plan.

See [docs/architecture.md](docs/architecture.md#6-data-model) for the full design.

## Project layout

```text
.
├── .github/workflows/           CI: backend-ci.yml, frontend-ci.yml, containers-ci.yml
├── backend/                     Spring Boot application (Maven); Dockerfile for its image
│   └── src/
│       ├── main/java/com/studyroom/
│       │   ├── auth/            login and student registration, password rules
│       │   ├── user/            accounts: User entity, Role, UserService, GET /users/me
│       │   ├── room/            Room, Seat, RoomType, Amenity and their repositories; room browsing API; room and seat administration API
│       │   ├── reservation/     Reservation entity, ReservationStatus (the lifecycle), repository; booking with its rules,
│       │   │                    locks and retries; cancellation; check-in; the scheduled lifecycle job (no-shows,
│       │   │                    completions); the owner's and administrators' APIs
│       │   ├── availability/    free seats of a room for an interval, and its optional Redis cache-aside layer
│       │   ├── cache/           the Redis cache's settings, client adjustments and circuit breaker
│       │   ├── security/        Spring Security: JWT issuing and validation, access rules, CurrentUser
│       │   ├── common/          shared building blocks: error/ (RFC 9457 errors), persistence/ (auditing base class), web/ (page DTO)
│       │   ├── config/          clock, JPA auditing, OpenAPI
│       │   └── demo/            development demo data: the dataset and its opt-in seeder (dev profile only)
│       ├── main/resources/
│       │   ├── application.yml       shared settings (no credentials)
│       │   ├── application-dev.yml   local development database and Redis
│       │   └── db/migration/         Flyway migrations
│       ├── test/java/com/studyroom/  unit (*Test) and integration (*IT) tests; support/ helpers
│       └── test/resources/config/    test-only settings, such as the test signing key
├── infra/postgres/
│   ├── initdb/                  database init scripts (application role)
│   └── superuser.env.example    template for the git-ignored superuser password file (container only)
├── frontend/                    the web app: students (Step 18) and administrators (Step 19); React, TypeScript, Vite
│   ├── src/                     api/ (client, errors, queries), auth/, time/, components/, features/, pages/ (admin/ for the admin area); tests next to the code
│   ├── e2e/                     Playwright tests against the running backend or a deployment: the student smoke tests, the admin flows, the deployment's headers and fallbacks
│   ├── nginx/                   the reverse proxy's configuration and security headers, for the image
│   └── Dockerfile               the web app's image: built with Node, served by Nginx
├── benchmarks/                  k6 load tests, their runner, recorded results (Step 14)
├── docs/                        architecture, decision records, performance analysis, screenshots of the web app
├── deploy/                      the full-stack deployment: compose.yaml, .env.example, init-env.sh/.ps1, smoke-test.sh
├── docker-compose.yml           local PostgreSQL 18, and Redis 8 for the optional cache (development)
└── .env.example                 template for the git-ignored .env
```

## Roadmap

- [x] **Phase 1, foundation:** database schema, authentication, basic REST APIs
  - [x] Step 1: project skeleton, health endpoint, OpenAPI/Swagger UI, smoke test
  - [x] Step 2: PostgreSQL via Docker Compose
  - [x] Step 3: persistence foundation (JPA, Flyway, Testcontainers) and the users table
  - [x] Step 4: rooms and seats schema
  - [x] Step 5: error handling (RFC 9457 problem details)
  - [x] Step 6: JWT security, login and `/users/me`
  - [x] Step 6.1: security hardening (authorization from the database on every request; the
    superuser password kept out of the backend)
  - [x] Step 7: student registration
  - [x] Step 8: development demo data (10 rooms, 120 seats, 1 administrator, 10 students)
  - [x] Step 9: room browsing API (search with filters, pagination and sorting; room details; seats)
  - [x] Step 10: admin room and seat management (optimistic locking, atomic seat batches, nothing
    ever deleted)
  - [x] Step 11: GitHub Actions CI, API documentation (Swagger UI with JWT, documented errors),
    strict request bodies, and the final Phase 1 review
- [x] **Phase 2, the reservation engine:** exclusion constraints, booking workflows, concurrency
  tests, scheduled status changes
  - [x] Step 12: reservation schema and persistence foundation (exclusion constraints over half-open
    ranges, the lifecycle enforced by PostgreSQL, entity, repository, error codes, database-level
    integrity and concurrency tests, the deactivation policy)
  - [x] Step 13: the booking API (configurable rules in the library's time zone, a fixed lock order,
    bounded retries with a 503 when they run out), cancellation, the student's and administrators'
    reservation APIs, seat availability for an interval, and reservation-aware deactivation
  - [x] Step 14: concurrency at scale and reliability (bursts of up to 100 requests with independent
    invariant checks, opening-hours changes that respect reservations, bounded lock waits, 503 for an
    exhausted pool, retries counted), and reproducible k6 benchmarks with recorded results
  - [x] Step 15: check-in with a configurable window in elapsed time, and the scheduled lifecycle job
    (no-shows and completions in batched `SKIP LOCKED` statements on the existing indexes, safe on any
    number of instances, catching up after downtime), with every race tested
- [x] **Phase 3, performance:** Redis caching, and benchmarks comparing it
  - [x] Step 16: the optional Redis cache of seat availability (cache-aside, invalidation after every
    committed change by room generations, several instances, fallback to PostgreSQL when Redis fails),
    see [Availability cache (Redis)](#availability-cache-redis)
  - [x] Step 17: benchmarks of the cache, caching off against on (repeated, diverse and mixed reads,
    bookings, two instances, Redis slow, stopped and hung), the invalidation moved after the
    connection's release because they called for it, Redis optional in Docker Compose, see
    [docs/performance/redis-benchmark.md](docs/performance/redis-benchmark.md)
- [ ] **Phase 4, product:** React frontend, admin dashboard, Docker, CI/CD, documentation
  - [x] Step 18: the student web app (React, TypeScript, Vite): sign-in and registration, rooms with
    filters, availability in library time, booking with a confirmation, check-in, cancellation and the
    history, against the real API through a same-origin proxy, with the token in memory; component
    tests with a fake of the API's contract, and browser smoke tests against the real backend, see
    [Frontend](#frontend-the-web-app)
  - [x] Step 19: the admin area in the same app: an overview from real counts, room management with
    optimistic locking in the forms, seat management in batches, reservation search and cancellation with a
    reason, routing by the role the server reports (a demotion takes effect at the first 403), and the
    admin area loaded on demand; component tests and browser tests against the real backend, see
    [Administration](#administration-step-19)
  - [x] Step 20: reproducible full-stack deployment with Docker (multi-stage images, unprivileged and
    pinned; Nginx as the one origin, with security headers, the history fallback and problem details for its
    own failures; Compose with health checks, internal networks, one loopback port and a persistent volume;
    generated secrets), and CI for the frontend and the containers; verified on disposable deployments,
    restarts and failures included, see [Full-stack deployment with Docker](#full-stack-deployment-with-docker)

Performance figures are published only once measured, with their script, environment and raw
output: the booking engine's are in [`benchmarks/`](benchmarks/README.md) (Step 14), the cache's in
[docs/performance/redis-benchmark.md](docs/performance/redis-benchmark.md) (Step 17).
