# Study Room Reservation System

A university library study room and seat reservation platform, built as a production-style Java
backend. Students browse rooms, check seat availability and reserve seats for specific time slots.
Administrators manage rooms, seats and reservations.

The engineering focus is backend correctness. **PostgreSQL is the single source of truth for every
booking decision:** overlapping bookings are rejected by database exclusion constraints, not by
application checks. Redis is only a read cache and is never consulted when deciding whether a booking
is allowed. Concurrency behavior is proven with integration tests against a real PostgreSQL database.

> **Status: Phase 1 (foundation) is complete, and Phase 2 (the reservation engine) has begun.**
> Steps 1–11 (with the Step 6.1 security hardening) are done: the project skeleton, the local
> PostgreSQL database, the persistence layer, the schema for user accounts, rooms, seats and
> amenities, RFC 9457 error handling, stateless JWT security (login, `/users/me`, role-based access
> checked against the database on every request), student registration, development demo data, the
> room browsing API, room and seat management for administrators, API documentation, and GitHub
> Actions CI. Step 12 adds the reservation schema: the `reservation` table, whose PostgreSQL
> exclusion constraints make double booking impossible, with its entity, lifecycle and repository
> (see [Reservations](#reservations)). There's no booking API yet. Items marked *planned* below
> don't exist yet. See the [roadmap](#roadmap).

**Contents:** [Technology stack](#technology-stack) ·
[System architecture](#system-architecture) · [Local prerequisites](#local-prerequisites) ·
[PostgreSQL Docker setup](#postgresql-docker-setup) ·
[Environment configuration](#environment-configuration) ·
[Starting the backend](#starting-the-backend) · [Running the tests](#running-the-tests) ·
[Continuous integration](#continuous-integration) ·
[API documentation](#api-documentation-swagger-ui) · [Demo data](#demo-data-development-only) ·
[Error responses](#error-responses) · [Security](#security) · [Browsing rooms](#browsing-rooms) ·
[Managing rooms](#managing-rooms-administrators) · [Reservations](#reservations) ·
[Migrations](#database-migrations-flyway) ·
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
| Testing | JUnit Jupiter 6, AssertJ, Mockito, Spring Boot Test, Testcontainers (real PostgreSQL 18) |
| Security | Spring Security 7 (OAuth2 resource server): stateless HS256 JWTs, BCrypt, `STUDENT` and `ADMIN` roles |
| Cache *(planned)* | Redis 8, cache-aside, never authoritative |
| Frontend *(planned)* | React, TypeScript, Vite |
| CI | GitHub Actions: the full Maven build, integration tests included, on every push and pull request to `main` |

## System architecture

The system is a **modular monolith**: one deployable Spring Boot application, organized into feature
modules (`auth`, `user`, `room`, `reservation`, whose persistence exists so far, and later
`availability`). Each is layered as
controller → service → repository → entity, with shared building blocks in `security`, `common` and
`config`.

```text
  Clients: Swagger UI, curl or PowerShell, later the React frontend (Phase 4)
                  |
                  |  JSON over HTTP, with "Authorization: Bearer <JWT>" (all but login and registration)
                  v
  +-------------------------------------------------------------------------+
  |  Spring Boot 4 application                                              |
  |                                                                         |
  |  Spring Security       validates the JWT, then reads the account's      |
  |  filter chain          current role and status from PostgreSQL          |
  |        |                                                                |
  |  REST controllers      /api/v1/auth, /users, /rooms, /admin/...         |
  |        |               request DTOs read strictly and validated         |
  |  Services              @Transactional: one transaction per request      |
  |        |                                                                |
  |  Repositories          Spring Data JPA, Hibernate 7                     |
  |                                                                         |
  |  Every error becomes an RFC 9457 problem document (one handler)         |
  +-----------------------------------+-------------------------------------+
                                      |  JDBC (HikariCP); Flyway migrations
                                      v
           +-----------------------------------+      +------------------------+
           |  PostgreSQL 18: the source of     |      |  Redis 8 (Phase 3):    |
           |  truth; constraints enforce rules |      |  read cache only       |
           +-----------------------------------+      +------------------------+
```

- **No double bookings, even under concurrency** (in the schema since Step 12; the booking API comes
  next). PostgreSQL exclusion constraints reject overlapping active reservations for the same seat
  (and for the same student) atomically, for every writer, at the default isolation level.
- **Cancellation frees the slot immediately** (Step 12). A cancelled row stays in the table for
  history, but it no longer takes part in the overlap constraints.
- **Redis can't break correctness** (Phase 3). If the cache is stale or down, at worst a taken seat
  looks free, and the booking attempt then gets a clean HTTP 409.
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
variable is required: without it, Compose stops with `required variable ... is missing a value`.
The backend also needs `STUDYROOM_JWT_SECRET`, which the template leaves empty on purpose. Generate
your own key as shown in the [quick start](#quick-start-windows-powershell).

`infra/postgres/superuser.env` holds only `POSTGRES_PASSWORD`, the bootstrap superuser's password.
It's kept out of `.env` because the backend's `dev` profile imports `.env` in full, and the backend
must never hold superuser credentials. Compose passes this file to the PostgreSQL container alone.
PostgreSQL applies the password only when it first initializes the volume.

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

- **Without a profile the backend refuses to start:** it has no datasource. That's deliberate.
  Other environments supply `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and
  `SPRING_DATASOURCE_PASSWORD` instead.
- **Without a valid `STUDYROOM_JWT_SECRET` it refuses to start too.** The message explains how to
  generate a key, and never prints the configured value.
- **Passwords, keys and tokens are never logged.** Only the JDBC URL appears in the logs, and it
  holds no credentials.
- **Tests and CI need none of it.** They never read `.env`: each test context gets a throwaway
  PostgreSQL container, and tokens are signed with a public test-only key
  ([`src/test/resources/config/application.yml`](backend/src/test/resources/config/application.yml)).

## Starting the backend

### Quick start (Windows PowerShell)

```powershell
# From the repository root: local settings, the database superuser's password file, the database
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

## Running the tests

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
| `ReservationQueryPlansIT` | Which index serves each repository query, from `EXPLAIN` on 2,000 rows of history and 3,360 active reservations: the overlap queries use the exclusion constraints' GiST indexes, the lists use the B-tree indexes |
| `ReservationConcurrencyIT` | Committed, competing transactions: an insert waits for an uncommitted conflicting one and then fails or succeeds; both transactions' pre-checks find the seat free; a booking racing a cancellation; 8 transactions racing for one seat, for one student, and for staggered slots (exactly one winner, no committed overlap, every loser refused by PostgreSQL); the contested row locked first; stale and racing status changes |
| `ErrorCodeTest`, `ApplicationExceptionsTest` | Error codes and their statuses stay stable; exceptions only accept matching codes |
| `DatabaseErrorTranslatorTest` | Translation of PostgreSQL errors by SQLSTATE and constraint name, through JPA, JDBC and batch wrappers, including the two reservation exclusion constraints, which count only as exclusion violations (`23P01`) |
| `GlobalExceptionHandlerTest` | Every error category over HTTP (web slice with a test-only controller): problem format, codes, field errors, a JSON member of the wrong type named, a member the request doesn't have named with its path (but never an unusual name, such as markup or control characters), no leaks |
| `DatabaseErrorHandlingIT` | Real PostgreSQL errors (duplicates, overlapping reservations, stale updates, unmapped violations such as a revived cancelled reservation, an overlong value, bad SQL) translated over real HTTP |
| `FatalErrorHandlingIT` | A fatal JVM error isn't treated as an ordinary exception: it reaches the container, and the client gets a generic 500 that reveals nothing |
| `JwtPropertiesTest` | The JWT settings are checked at startup: a missing, malformed or short key stops the application, and the error never quotes it |
| `TokenServiceTest`, `AccessTokenValidationTest` | Issued tokens carry exactly the server's claims. The decoder rejects every kind of bad token: unsigned, other algorithms or keys, tampered, expired, missing or malformed claims. |
| `AuthServiceTest`, `UserServiceTest` | Login rules: one answer and the same BCrypt work for every failure, the 72-byte limit, malformed Unicode, normalized emails, credentials never exposed. Registered accounts are enabled students. |
| `RegistrationRequestTest` | Every registration rule: email normalization (with the root locale) and format, password bytes in UTF-8 (multibyte, too short, too long, malformed, control characters, never trimmed), full names, `role` and `enabled` rejected |
| `RegistrationServiceTest` | The password is BCrypt-hashed exactly as sent, before the account is created; rule-breaking passwords are never hashed; duplicates are left to the central translation |
| `AuthControllerTest` | Login and registration with the real security configuration: public, validated, members the requests don't have rejected before anything is checked, stale tokens ignored, `no-store` login, 201 registration with the account only, 409 duplicates, and no password in the logs even with Spring MVC's debug logging on |
| `RegistrationIT` | Registration over real HTTP and PostgreSQL: stored BCrypt hash, register → login → `/users/me`, duplicates in any capitalization, 12 concurrent registrations of one email creating exactly one account, rejected input and roles, unknown members (`Role`, `isAdmin`, ...) refused without creating an account, no leaks, unchanged access rules |
| `AuthenticationIT` | Login over real HTTP with PostgreSQL fixture accounts: token claims, `/users/me`, a role sent with the login refused, indistinguishable rejections, nothing secret in the logs |
| `SecurityRulesIT` | The access rules over real HTTP: public and protected paths, invalid tokens, roles and method security, hidden actuator endpoints and docs, the RFC 9728 metadata, no sessions |
| `AccountPrincipalConverterTest` | Authorities come from the stored account, never the token's `role` claim. Disabled and deleted accounts are invalid tokens, and a failed lookup is a server error. |
| `BearerTokenAuthenticationTest` | The real filter chain with a mocked account lookup: one lookup per request and none for anonymous or invalid tokens; disabled and deleted accounts get identical 401s; a failed lookup is a 500 problem |
| `DatabaseBackedAuthorizationIT` | Real PostgreSQL, tokens from real logins, accounts then changed with SQL: disabled, re-enabled, deleted, demoted, promoted; a stale `ADMIN` claim; an account that doesn't exist |
| `DatabaseOutageIT` | PostgreSQL stopped mid-test: every request with a valid token, and the login, answer 500; nothing gets through |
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
| `AdminQueriesIT` | The SQL of every admin operation: four statements for a list page whatever its size, two for details, one `INSERT` per new row and nothing per seat otherwise, amenity rows written only where they differ, nothing at all for a change that changes nothing, and `WHERE id=? AND version=?` in every update |
| `DemoCatalogTest` | The demo dataset itself: 10 rooms and 120 seats in the specified distribution, three floors, values that fit the schema's constraints, amenities, seat labels, power outlets and window seats, eleven accounts at reserved `.test` addresses, and no password anywhere |
| `DemoDataSeederGateTest` | Spring's own condition evaluation: the seeder exists only with the `dev` profile and `app.demo.seed-enabled=true` together, never with either alone or in another profile. A missing or rule-breaking demo password stops the startup without being quoted. |
| `DemoDataSeederIT` | Seeding real PostgreSQL: exact counts, types, floors, seats and amenities read back through the JPA mappings; distinct BCrypt hashes; every demo account logs in, and only the administrator gets admin access. Seeding again changes nothing, not even ids or timestamps; later changes and unrelated accounts survive; partial data is completed; a taken room code or demo email is left alone and reported, never promoted; three seeders at once create every record exactly once; no password or hash in the log. |

The test JVMs run in the `America/New_York` time zone, not UTC. That way any accidental time-zone
conversion shows up on every machine, including UTC build servers.

## Continuous integration

[`.github/workflows/backend-ci.yml`](.github/workflows/backend-ci.yml) builds and tests the backend
on GitHub Actions.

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
  the public test-only key. It doesn't read `.env`, and it can't reach any development database.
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
| <http://localhost:8080/swagger-ui.html> | Swagger UI: every operation, grouped by tag (Account, Authentication, Room administration, Rooms), with "Try it out" |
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
Students get 403 from the **Room administration** operations, which need an `ADMIN`.

**What the document describes:**

- **Every operation**, with a summary, its parameters (paging and sorting with their defaults and
  limits) and its request and response schemas. The schemas are the API's request and response
  types; no JPA entity or security type appears. The caller isn't a parameter of any operation: it
  comes from the token.
- **The errors each operation can answer:** 400, 401, 403, 404 and 409 where they apply, each as
  `application/problem+json` with the `Problem` schema (RFC 9457), including the `code` to switch on.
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
| 401 | `AUTHENTICATION_REQUIRED`, `INVALID_ACCESS_TOKEN`, `INVALID_CREDENTIALS` | No access token; an invalid or expired one; a rejected login |
| 403 | `ACCESS_DENIED` | The account's role doesn't allow the request |
| 404 | `RESOURCE_NOT_FOUND` | The resource, or the URL itself, doesn't exist |
| 405, 406, 415 | `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `UNSUPPORTED_MEDIA_TYPE` | Wrong HTTP method, unservable `Accept`, unsupported `Content-Type` |
| 409 | `RESOURCE_CONFLICT`, `DUPLICATE_EMAIL`, `DUPLICATE_ROOM_CODE`, `DUPLICATE_SEAT_LABEL`, `OPTIMISTIC_LOCK_CONFLICT`, `SEAT_ALREADY_RESERVED`, `OVERLAPPING_RESERVATION` | Conflicts with the current data: duplicates, references, a stale version, a seat already reserved for part of the time, a student's own overlapping reservation |
| 500 | `INTERNAL_SERVER_ERROR` | Anything unexpected. The detail is always generic; the cause is logged on the server. |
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
  overlapping time."). No endpoint creates reservations yet; the booking API will answer with them.
- **Other unique, foreign-key, restrict and exclusion violations** become 409 `RESOURCE_CONFLICT`.
- **Other integrity errors**, such as check and not-null violations or a value too long for its
  column, become 400 `DATA_INTEGRITY_VIOLATION`.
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
  availability, which comes with reservations (Phase 2).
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

> **Built so far (Phase 2, Step 12):** the database schema and the persistence layer, with their
> guarantees proven by tests. There's no booking, cancellation or check-in endpoint yet, so nothing
> can create a reservation through the API.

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
reservation can't be revived, and history can't be rewritten. When each change may happen (the
check-in window, who may cancel, the no-show job) comes with the booking workflow and the scheduled
job (Step 15).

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
if that one commits. `ReservationConcurrencyIT` stages exactly this, and races 8 transactions at once
against real PostgreSQL:

| Race | Result |
|---|---|
| 8 students, the same seat and slot | 1 committed, 7 refused |
| 1 student, 8 seats, the same slot | 1 committed, 7 refused |
| 8 students, staggered overlapping slots on one seat | The committed reservations never overlap |

Inserts that collide at the very same moment are refused by PostgreSQL's deadlock detector
(`40P01`), about a second apart, rather than by the constraint (`23P01`). The data stays correct
either way. Locking the contested seat (or student) row first, as the booking workflow will, turned
every such loser into an immediate `23P01` in the same tests. See
[the design](docs/architecture.md#7-reservation-correctness-and-concurrency-control).

**Optimistic locking.** As with rooms and seats, every change to a reservation increments its
`version`. So of a check-in and a no-show (or a cancellation) racing for one reservation, only one
can win; the other fails instead of overwriting it.

**Planned booking API behavior** (not built yet):

- **Success.** A student books with `POST /api/v1/reservations` and gets 201 with the reservation.
- **The seat is taken** for any part of the time: 409 `SEAT_ALREADY_RESERVED`.
- **The student already has a reservation** then, on any seat: 409 `OVERLAPPING_RESERVATION`.
- **Times outside the opening hours or the booking rules:** 400.

Both 409 codes already exist, and PostgreSQL's errors are translated into them; `DatabaseErrorHandlingIT`
checks this over real HTTP.

**Room and seat deactivation.** Today an administrator can deactivate a room or retire a seat
freely, because no reservation can exist yet. Once bookings exist:

- **Refused with 409** while the room or seat has confirmed or checked-in reservations that haven't
  ended.
- **Never cancelled silently.** Students' reservations stay as they are.
- **No race.** Row locks make a booking and a deactivation that happen at the same time see each
  other.

Details are in [the design](docs/architecture.md#78-deactivating-a-room-or-seat-policy-decided-in-step-12).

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
  constraints: `seat_active_room_idx` (partial, active seats only), for capacity counts and, later,
  availability queries. Lookups of a room's seats or amenities use the existing `(room_id, …)`
  indexes, so no separate foreign-key indexes are needed. For reservations, the exclusion
  constraints' GiST indexes serve every query about active reservations in a period. Two B-tree
  indexes serve a student's reservations and a seat's, of every status, by start time. A test checks
  each query's plan.

See [docs/architecture.md](docs/architecture.md#6-data-model) for the full design.

## Project layout

```text
.
├── .github/workflows/           CI: backend-ci.yml (build and every test on GitHub Actions)
├── backend/                     Spring Boot application (Maven)
│   └── src/
│       ├── main/java/com/studyroom/
│       │   ├── auth/            login and student registration, password rules
│       │   ├── user/            accounts: User entity, Role, UserService, GET /users/me
│       │   ├── room/            Room, Seat, RoomType, Amenity and their repositories; room browsing API; room and seat administration API
│       │   ├── reservation/     Reservation entity, ReservationStatus (the lifecycle), repository; booking (planned)
│       │   ├── availability/    availability queries and caching (planned)
│       │   ├── security/        Spring Security: JWT issuing and validation, access rules, CurrentUser
│       │   ├── common/          shared building blocks: error/ (RFC 9457 errors), persistence/ (auditing base class), web/ (page DTO)
│       │   ├── config/          clock, JPA auditing, OpenAPI
│       │   └── demo/            development demo data: the dataset and its opt-in seeder (dev profile only)
│       ├── main/resources/
│       │   ├── application.yml       shared settings (no credentials)
│       │   ├── application-dev.yml   local development database
│       │   └── db/migration/         Flyway migrations
│       ├── test/java/com/studyroom/  unit (*Test) and integration (*IT) tests; support/ helpers
│       └── test/resources/config/    test-only settings, such as the test signing key
├── infra/postgres/
│   ├── initdb/                  database init scripts (application role)
│   └── superuser.env.example    template for the git-ignored superuser password file (container only)
├── frontend/                    React + TypeScript app (Phase 4)
├── benchmarks/                  load tests and recorded results (Phase 3)
├── docs/                        architecture and decision records
├── docker-compose.yml           local PostgreSQL 18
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
- [ ] **Phase 2, the reservation engine:** exclusion constraints, booking workflows, concurrency
  tests, scheduled status changes
  - [x] Step 12: reservation schema and persistence foundation (exclusion constraints over half-open
    ranges, the lifecycle enforced by PostgreSQL, entity, repository, error codes, database-level
    integrity and concurrency tests, the deactivation policy)
  - [ ] Next: the booking workflow, its API-level concurrency suite (Step 14), and scheduled status
    changes (Step 15)
- [ ] **Phase 3, performance:** Redis caching, benchmarks
- [ ] **Phase 4, product:** React frontend, admin dashboard, Docker, CI/CD, documentation

Performance figures will be published only after they've been measured (Phase 3). None are
claimed yet.
