# Local development

How to run the backend, its database and the web app on your own machine while you work on them: the
PostgreSQL container, the settings, the backend, the tests and CI, the development-only tools (Swagger UI and
demo data), and the migrations. To run the whole system without a JDK or Node.js, use the
[Docker deployment](deployment.md) instead. The web app's own setup is in
[frontend/README.md](../frontend/README.md#running-it); the API is described in the [API guide](api.md).

**Contents:** [Prerequisites](#local-prerequisites) · [PostgreSQL in Docker](#postgresql-docker-setup) ·
[Settings](#environment-configuration) · [Starting the backend](#starting-the-backend) ·
[Tests](#running-the-tests) · [CI](#continuous-integration) · [Swagger UI](#api-documentation-swagger-ui) ·
[Demo data](#demo-data-development-only) · [Migrations](#database-migrations-flyway)

## Local prerequisites

- **JDK 21**, with `JAVA_HOME` pointing at it (for example, Eclipse Temurin 21). The build stops
  with a clear message on older JDKs.
- **No Maven installation needed.** The Maven Wrapper downloads a pinned Maven version and
  verifies its SHA-256 checksum. On Linux and macOS it needs `unzip` and `sha256sum` (or `shasum`)
  for that, which most systems have; see [Troubleshooting](#troubleshooting) if `unzip` is missing.
- **Docker Desktop** (WSL 2 backend on Windows), running. It hosts the local database and the
  throwaway databases the integration tests use.
- **Git**, and a shell: Windows PowerShell 5.1 or 7 (the commands in this guide), or bash (shown
  where it differs).
- **Nothing else.** No local PostgreSQL, IDE or IDE settings: the database runs in Docker, and the
  build is the Maven Wrapper's.

To run the whole system rather than develop it, **Docker alone is enough**: see
[Full-stack deployment with Docker](deployment.md).

## PostgreSQL Docker setup

PostgreSQL 18 runs in a Docker container defined in [`docker-compose.yml`](../docker-compose.yml). It's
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
with caching switched on (see [Availability cache (Redis)](api.md#availability-cache-redis)):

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
[`infra/postgres/initdb/10-create-app-role.sql`](../infra/postgres/initdb/10-create-app-role.sql).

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
  ([`src/test/resources/config/application.yml`](../backend/src/test/resources/config/application.yml)).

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

The `dev` profile ([`application-dev.yml`](../backend/src/main/resources/application-dev.yml))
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
| `POST /api/v1/auth/register` | Creates a student account (see [Security](api.md#security)). Public. |
| `POST /api/v1/auth/login` | Exchanges an email and password for an access token (see [Security](api.md#security)) |
| `GET /api/v1/users/me` | The caller's own account. Needs a token. |
| `GET /api/v1/rooms` | Searches the active rooms: filters, pages, sorting (see [Browsing rooms](api.md#browsing-rooms)). Needs a token. |
| `GET /api/v1/rooms/{id}` | One active room, with its seat counts. Needs a token. |
| `GET /api/v1/rooms/{id}/seats` | The active seats of an active room. Needs a token. |
| `/api/v1/admin/rooms`, `/api/v1/admin/seats/{id}` | Room and seat management (see [Managing rooms](api.md#managing-rooms-administrators)). `ADMIN` only. |
| `GET /.well-known/oauth-protected-resource` | OAuth 2.0 protected-resource metadata (RFC 9728), served by Spring Security. Public by design. |

The API docs exist only in the `dev` profile; see [API documentation](#api-documentation-swagger-ui).

## Running the tests

This section is the backend's. The frontend's tests run with npm in `frontend/`: `npm test`, and
`npm run e2e` against a running backend or a Docker deployment (see
[frontend/README.md](../frontend/README.md#tests)). A running deployment is checked with
`sh deploy/smoke-test.sh` (see [Everyday deployment commands](deployment.md#everyday-deployment-commands)).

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
| [Backend CI](../.github/workflows/backend-ci.yml) | `./mvnw -B -ntp clean verify`: every unit and integration test, then the jar (details below) |
| [Frontend CI](../.github/workflows/frontend-ci.yml) | In `frontend/`, with the Node.js version of `.nvmrc`: `npm ci --ignore-scripts`, then `typecheck`, `lint`, `format:check`, `test` and `build` |
| [Containers CI](../.github/workflows/containers-ci.yml) | Generates throwaway settings with `deploy/init-env.sh`, validates `deploy/compose.yaml`, builds both images and checks that they run as unprivileged users, starts the stack, waits until every container is healthy, and runs `deploy/smoke-test.sh --register`; then again with the Redis cache on. The logs are printed if anything fails. |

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
`dev` profile. (A local Docker deployment can get the same dataset from a one-off container: see
[Demo data in the deployment guide](deployment.md#demo-data).)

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
[registration rules](api.md#security), the backend stops at startup with a message that never quotes it.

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

## Database migrations (Flyway)

Flyway owns the schema. Hibernate runs with `ddl-auto=validate`: it checks its mappings against
the schema and refuses to start on a mismatch, but never creates or changes tables.

Migrations live in [`backend/src/main/resources/db/migration`](../backend/src/main/resources/db/migration):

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
