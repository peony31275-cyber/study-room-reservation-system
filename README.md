# Study Room Reservation System

A university library study room and seat reservation platform, built as a production-style Java
backend. Students browse rooms, check seat availability and reserve seats for specific time slots.
Administrators manage rooms, seats and reservations.

The engineering focus is backend correctness. **PostgreSQL is the single source of truth for every
booking decision:** overlapping bookings are rejected by database exclusion constraints, not by
application checks. Redis is only a read cache and is never consulted when deciding whether a booking
is allowed. Concurrency behavior is proven with integration tests against a real PostgreSQL database.

> **Status: early development (Phase 1, foundation).** Steps 1–2 are complete: the project
> skeleton and the local PostgreSQL database. Items marked *planned* below don't exist yet. See
> the [roadmap](#roadmap).

## Tech stack

| Area | Technology |
|---|---|
| Language | Java 21 (LTS) |
| Framework | Spring Boot 4.1 (Spring Framework 7, Spring MVC) |
| API documentation | springdoc-openapi 3 (OpenAPI 3.1, Swagger UI) |
| Operations | Spring Boot Actuator (health, liveness and readiness probes) |
| Build | Maven, via the Maven Wrapper |
| Testing | JUnit Jupiter 6, AssertJ, Mockito, Spring Boot Test |
| Database | PostgreSQL 18 via Docker Compose (local development) |
| Persistence *(planned)* | Flyway migrations, Spring Data JPA / Hibernate |
| Security *(planned)* | Spring Security with stateless JWT; `STUDENT` and `ADMIN` roles |
| Cache *(planned)* | Redis 8, cache-aside, never authoritative |
| Integration testing *(planned)* | Testcontainers (real PostgreSQL and Redis) |
| Frontend *(planned)* | React, TypeScript, Vite |
| CI *(planned)* | GitHub Actions |

## Getting started

### Prerequisites

- **JDK 21**, with `JAVA_HOME` pointing at it (for example, Eclipse Temurin 21). The build stops
  with a clear message on older JDKs.
- **No Maven installation needed.** The Maven Wrapper downloads a pinned Maven version and
  verifies its SHA-256 checksum.
- **Docker Desktop** (WSL 2 backend on Windows), running. It hosts the local PostgreSQL database,
  and the integration tests will need it from Step 3 for Testcontainers.

### Build and test

Run these from the `backend/` directory:

```bash
./mvnw verify        # macOS, Linux, Git Bash
mvnw.cmd verify      # Windows (cmd or PowerShell)
```

`verify` compiles the code, runs unit tests (`*Test`, via Surefire) and integration tests (`*IT`,
via Failsafe), and packages the application.

### Run

```bash
./mvnw spring-boot:run                                    # mvnw.cmd on Windows
# or run the packaged jar after a build:
java -jar target/study-room-reservation-0.1.0-SNAPSHOT.jar
```

The app listens on port 8080; set `SERVER_PORT` to change it. Stop it with Ctrl+C.

| URL | What it serves |
|---|---|
| <http://localhost:8080/actuator/health> | Health status: `{"status":"UP"}` |
| <http://localhost:8080/actuator/health/liveness>, `/readiness` | Liveness and readiness probes |
| <http://localhost:8080/swagger-ui.html> | Swagger UI (interactive API docs) |
| <http://localhost:8080/v3/api-docs> | OpenAPI 3.1 document (JSON) |

## Local database (PostgreSQL 18)

PostgreSQL runs in a Docker container defined in [`docker-compose.yml`](docker-compose.yml). The
backend starts using it in Phase 1, Step 3.

**Docker Desktop must be running before you start the database.** If `docker info` prints an error,
start Docker Desktop and wait until it says the engine is running.

Run all commands from the repository root. They're written for Windows PowerShell and work
unchanged in other shells, except `Copy-Item` (use `cp`).

### First start

```powershell
Copy-Item .env.example .env      # local settings; .env is git-ignored
docker compose up -d --wait      # start PostgreSQL and wait until it reports healthy
docker compose ps                # STATUS should read "Up ... (healthy)"
```

`.env` holds local-development-only values. Docker Compose reads it automatically, and every
variable is required: without it, Compose stops with `required variable ... is missing a value`.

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
| User | `studyroom` (`POSTGRES_USER`) |
| Password | The value of `POSTGRES_PASSWORD` in `.env` |
| JDBC URL | `jdbc:postgresql://localhost:5432/studyroom` |

- `psql` through `docker compose exec` runs inside the container and connects without a password.
  Every connection through the published port (the backend, a GUI client) needs the password,
  checked with SCRAM-SHA-256.
- The database uses UTF-8 with PostgreSQL's built-in `C.UTF-8` locale, the UTC time zone, and data
  checksums.
- The `studyroom` user is the container's bootstrap superuser. That's acceptable for a local,
  loopback-only database; shared and production environments should use a least-privilege
  application role.

### Troubleshooting

| Symptom | What to do |
|---|---|
| `docker` commands fail with `error during connect` (often mentioning `dockerDesktopLinuxEngine`) | Docker Desktop isn't running. Start it and retry once `docker info` succeeds. |
| `required variable POSTGRES_... is missing a value` | `.env` is missing. Run `Copy-Item .env.example .env`. |
| Port 5432 is "already allocated" or "not available" | Another program is using it. Find it with `Get-NetTCPConnection -LocalPort 5432 -State Listen`, then stop that program or set `POSTGRES_PORT=5433` in `.env`. |
| The container stays `starting` or turns `unhealthy` | Check `docker compose logs postgres` and `docker inspect --format '{{json .State.Health}}' studyroom-postgres`. |
| A changed `POSTGRES_PASSWORD` in `.env` has no effect | These values apply only when the volume is first initialized. Change the password in place with `docker compose exec postgres psql -U studyroom -d studyroom -c "ALTER ROLE studyroom PASSWORD 'new-password';"`, then update `.env` to match. |
| You want to start over with an empty database (**deletes all data**) | `docker compose down -v`, then `docker compose up -d --wait` |

## Project layout

```text
.
├── backend/                Spring Boot application (Maven)
│   └── src/main/java/com/studyroom/
│       ├── auth/           registration and login (planned)
│       ├── user/           student and administrator accounts (planned)
│       ├── room/           rooms, seats, amenities (planned)
│       ├── reservation/    reservations and their lifecycle (planned)
│       ├── availability/   availability queries and caching (planned)
│       ├── security/       Spring Security and JWT (planned)
│       ├── common/         error handling, shared web types (planned)
│       └── config/         application-wide configuration
├── frontend/               React + TypeScript app (Phase 4)
├── benchmarks/             load tests and recorded results (Phase 3)
├── docs/                   architecture and decision records
├── docker-compose.yml      local PostgreSQL 18
└── .env.example            template for the git-ignored .env
```

## Architecture

The system is a modular monolith: one deployable Spring Boot application, organized into feature
modules (`auth`, `user`, `room`, `reservation`, `availability`), each layered as
controller → service → repository → entity. Key design points:

- **No double bookings, even under concurrency.** PostgreSQL exclusion constraints reject
  overlapping active reservations for the same seat (and for the same student) atomically, for every
  writer, at the default isolation level.
- **Cancellation frees the slot immediately.** A cancelled row stays in the table for history, but
  it no longer takes part in the overlap constraints.
- **Redis can't break correctness.** If the cache is stale or down, at worst a taken seat looks free,
  and the booking attempt then gets a clean HTTP 409.
- **Stateless JWT security, consistent RFC 9457 error responses, and injectable time**, so
  time-based rules are testable.

The full design is in [docs/architecture.md](docs/architecture.md). It covers the schema, the
concurrency-control strategy, the reservation lifecycle, caching, security and testing.

## Roadmap

- [ ] **Phase 1, foundation:** database schema, authentication, basic REST APIs
  - [x] Step 1: project skeleton, health endpoint, OpenAPI/Swagger UI, smoke test
  - [x] Step 2: PostgreSQL via Docker Compose
  - [ ] Step 3: persistence foundation (JPA, Flyway, Testcontainers) and the users table
  - [ ] Step 4: rooms and seats schema
  - [ ] Step 5: error handling (RFC 9457 problem details)
  - [ ] Step 6: JWT security, login and `/users/me`
  - [ ] Step 7: student registration
  - [ ] Step 8: demo seed data
  - [ ] Step 9: room browsing API
  - [ ] Step 10: admin room and seat management
  - [ ] Step 11: API docs polish and GitHub Actions CI
- [ ] **Phase 2, reservations:** booking workflows, exclusion constraints, concurrency tests
- [ ] **Phase 3, performance:** Redis caching, scheduled jobs, benchmarks
- [ ] **Phase 4, product:** React frontend, admin dashboard, Docker, CI/CD, documentation

Performance figures will be published only after they've been measured (Phase 3). None are
claimed yet.
