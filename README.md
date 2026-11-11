# Study Room Reservation System

A university library study room and seat reservation platform, built as a production-style Java
backend. Students browse rooms, check seat availability and reserve seats for specific time slots.
Administrators manage rooms, seats and reservations.

The engineering focus is backend correctness. **PostgreSQL is the single source of truth for every
booking decision:** overlapping bookings are rejected by database exclusion constraints, not by
application checks. Redis is only a read cache and is never consulted when deciding whether a booking
is allowed. Concurrency behavior is proven with integration tests against a real PostgreSQL database.

> **Status: early development (Phase 1, foundation).** Steps 1–6 are complete: the project
> skeleton, the local PostgreSQL database, the persistence layer, the schema for user accounts,
> rooms, seats and amenities, RFC 9457 error handling, and stateless JWT security (login,
> `/users/me`, role-based access). Items marked *planned* below don't exist yet. See the
> [roadmap](#roadmap).

## Tech stack

| Area | Technology |
|---|---|
| Language | Java 21 (LTS) |
| Framework | Spring Boot 4.1 (Spring Framework 7, Spring MVC) |
| Persistence | Spring Data JPA / Hibernate 7, Flyway migrations, HikariCP |
| Database | PostgreSQL 18 via Docker Compose (local development) |
| API documentation | springdoc-openapi 3 (OpenAPI 3.1, Swagger UI) |
| Operations | Spring Boot Actuator (health, liveness and readiness probes) |
| Build | Maven, via the Maven Wrapper |
| Testing | JUnit Jupiter 6, AssertJ, Mockito, Spring Boot Test, Testcontainers (real PostgreSQL 18) |
| Security | Spring Security 7 (OAuth2 resource server): stateless HS256 JWTs, BCrypt, `STUDENT` and `ADMIN` roles |
| Cache *(planned)* | Redis 8, cache-aside, never authoritative |
| Frontend *(planned)* | React, TypeScript, Vite |
| CI *(planned)* | GitHub Actions |

## Getting started

### Prerequisites

- **JDK 21**, with `JAVA_HOME` pointing at it (for example, Eclipse Temurin 21). The build stops
  with a clear message on older JDKs.
- **No Maven installation needed.** The Maven Wrapper downloads a pinned Maven version and
  verifies its SHA-256 checksum.
- **Docker Desktop** (WSL 2 backend on Windows), running. It hosts the local database and the
  throwaway databases the integration tests use.

### Quick start (Windows PowerShell)

```powershell
# From the repository root: local settings and the database
Copy-Item .env.example .env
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

The quotes around `-Dspring-boot.run.profiles=dev` matter in PowerShell, which otherwise splits
the argument at the dots. In bash, use `./mvnw` and no quotes are needed.

## Running the backend

The `dev` profile ([`application-dev.yml`](backend/src/main/resources/application-dev.yml))
connects to the local PostgreSQL from `docker-compose.yml`. Start the database first, then run one
of these from `backend/`:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=dev"
# or, after a build, the packaged jar:
java -jar target\study-room-reservation-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
```

**Credentials come from environment variables.** For convenience, the `dev` profile also reads
them from the repository's `.env`, the same file Docker Compose uses. It finds that file as
`../.env`, so start the backend from `backend/`. Variables set in your shell (for example
`$env:STUDYROOM_DB_PASSWORD = "..."`) take precedence over the file.

| Variable | Used by | Meaning |
|---|---|---|
| `POSTGRES_DB` | Compose, `dev` profile | Database name (`studyroom`) |
| `POSTGRES_PORT` | Compose, `dev` profile | Host port of the database (`5432`) |
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | Compose | Bootstrap superuser, for maintenance through `psql` only |
| `STUDYROOM_DB_USERNAME`, `STUDYROOM_DB_PASSWORD` | Compose (role script), `dev` profile | The non-superuser application role the backend connects as |
| `STUDYROOM_JWT_SECRET` | The backend, in every environment | The HS256 key that signs access tokens: Base64 of at least 32 random bytes. It has no default. Never commit it. |

- **Without a profile the backend refuses to start:** it has no datasource. That's deliberate.
  Other environments supply `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and
  `SPRING_DATASOURCE_PASSWORD` instead.
- **Without a valid `STUDYROOM_JWT_SECRET` it refuses to start too.** The message explains how to
  generate a key, and never prints the configured value.
- **Passwords, keys and tokens are never logged.** Only the JDBC URL appears in the logs, and it
  holds no credentials.

The app listens on port 8080; set `SERVER_PORT` to change it.

| URL | What it serves |
|---|---|
| <http://localhost:8080/actuator/health> | Health status: `{"status":"UP"}`, which includes the database check. Public. |
| <http://localhost:8080/actuator/health/liveness>, `/readiness` | Liveness and readiness probes. Public. |
| <http://localhost:8080/swagger-ui.html> | Swagger UI (interactive API docs; "Authorize" takes an access token). `dev` profile only. |
| <http://localhost:8080/v3/api-docs> | OpenAPI 3.1 document (JSON). `dev` profile only. |
| `POST /api/v1/auth/login` | Exchanges an email and password for an access token (see [Security](#security)) |
| `GET /api/v1/users/me` | The caller's own account. Needs a token. |

The API docs are off by default, and in that case their paths don't exist. A demo deployment can
turn them on with `SPRINGDOC_API_DOCS_ENABLED=true` and `SPRINGDOC_SWAGGER_UI_ENABLED=true`.

## Building and testing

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

| Test class | Verifies |
|---|---|
| `UserTest`, `RoomTest`, `SeatTest` | The entities' own rules: normalization, required fields, opening hours, amenities |
| `UserRepositoryIT` | Saving and finding users, duplicate and case-variant emails, audit timestamps |
| `RoomRepositoryIT` | Saving and finding rooms, unique codes, amenities, timestamps, version increments, wall-clock opening hours |
| `SeatRepositoryIT` | Seats per room, unique labels, active-seat counts (capacity), lazy room loading, delete restrictions |
| `RoomOptimisticLockingIT` | Stale concurrent updates rejected, across real committed transactions |
| `AppUserTableIT`, `RoomTablesIT` | Columns, constraints, indexes and triggers, exercised with plain SQL that bypasses Java |
| `DatabaseMigrationIT` | Flyway history (V1 unchanged), schema built from empty, Hibernate schema validation |
| `DatabaseRoleIT` | The application-role script, and every migration run as that non-superuser role |
| `ErrorCodeTest`, `ApplicationExceptionsTest` | Error codes and their statuses stay stable; exceptions only accept matching codes |
| `DatabaseErrorTranslatorTest` | Translation of PostgreSQL errors by SQLSTATE and constraint name, through JPA, JDBC and batch wrappers |
| `GlobalExceptionHandlerTest` | Every error category over HTTP (web slice with a test-only controller): problem format, codes, field errors, no leaks |
| `DatabaseErrorHandlingIT` | Real PostgreSQL errors (duplicates, stale updates, unmapped violations, an overlong value, bad SQL) translated over real HTTP |
| `FatalErrorHandlingIT` | A fatal JVM error isn't treated as an ordinary exception: it reaches the container, and the client gets a generic 500 that reveals nothing |
| `JwtPropertiesTest` | The JWT settings are checked at startup: a missing, malformed or short key stops the application, and the error never quotes it |
| `TokenServiceTest`, `AccessTokenValidationTest` | Issued tokens carry exactly the server's claims. The decoder rejects every kind of bad token: unsigned, other algorithms or keys, tampered, expired, missing or malformed claims. |
| `AuthServiceTest`, `UserServiceTest` | Login rules: one answer and the same BCrypt work for every failure, the 72-byte limit, normalized emails, credentials never exposed |
| `AuthControllerTest` | The login endpoint with the real security configuration: public, validated, `no-store`, stale tokens ignored |
| `AuthenticationIT` | Login over real HTTP with PostgreSQL fixture accounts: token claims, `/users/me`, indistinguishable rejections, nothing secret in the logs |
| `SecurityRulesIT` | The access rules over real HTTP: public and protected paths, invalid tokens, roles and method security, hidden actuator endpoints and docs, no sessions |
| `ApplicationSmokeIT` | The whole app over HTTP: health, probes, OpenAPI with its Bearer scheme, Swagger UI, protected actuator endpoints, problem responses for unknown paths |

The test JVMs run in the `America/New_York` time zone, not UTC. That way any accidental time-zone
conversion shows up on every machine, including UTC build servers.

## Local database (PostgreSQL 18)

PostgreSQL runs in a Docker container defined in [`docker-compose.yml`](docker-compose.yml).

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
The backend also needs `STUDYROOM_JWT_SECRET`, which the template leaves empty on purpose. Generate
your own key as shown in the [quick start](#quick-start-windows-powershell).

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
| Maintenance user (superuser) | `studyroom` (`POSTGRES_USER`), password `POSTGRES_PASSWORD` |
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
| Port 5432 is "already allocated" or "not available" | Another program is using it. Find it with `Get-NetTCPConnection -LocalPort 5432 -State Listen`, then stop that program or set `POSTGRES_PORT=5433` in `.env`. |
| The container stays `starting` or turns `unhealthy` | Check `docker compose logs postgres` and `docker inspect --format '{{json .State.Health}}' studyroom-postgres`. |
| The backend fails with `Could not resolve placeholder 'STUDYROOM_DB_USERNAME'` | `.env` lacks the application-role variables, or the backend wasn't started from `backend/`. |
| The backend fails with `Binding to target ... JwtProperties failed ... studyroom.security.jwt.secret`, or `... must be a Base64-encoded key of at least 32 bytes` | `STUDYROOM_JWT_SECRET` is missing, empty, not Base64 or too short. Generate a key as in the [quick start](#quick-start-windows-powershell). |
| `password authentication failed for user "studyroom_app"` | The role doesn't exist yet, or its password changed. Run the role script (see [The application role](#the-application-role)). |
| `Validate failed ... checksum mismatch` at startup | An already-applied migration file was edited. Restore it and put the change in a new migration. |
| `verify` fails with `Could not find a valid Docker environment` | Docker Desktop isn't running. The integration tests need it. |
| In Git Bash, `-f /docker-entrypoint-initdb.d/...` reports "No such file" | Git Bash rewrites Unix-style paths. Prefix the command with `MSYS_NO_PATHCONV=1`, or use PowerShell. |
| A changed `POSTGRES_PASSWORD` in `.env` has no effect | It applies only when the volume is first initialized. Change it in place with `docker compose exec postgres psql -U studyroom -d studyroom -c "ALTER ROLE studyroom PASSWORD 'new-password';"`, then update `.env` to match. |
| You want to start over with an empty database (**deletes all data**) | `docker compose down -v`, then `docker compose up -d --wait`. The role script runs again automatically. |

## Database migrations (Flyway)

Flyway owns the schema. Hibernate runs with `ddl-auto=validate`: it checks its mappings against
the schema and refuses to start on a mismatch, but never creates or changes tables.

Migrations live in [`backend/src/main/resources/db/migration`](backend/src/main/resources/db/migration):

| Version | File | Creates |
|---|---|---|
| 1 | `V1__create_app_user.sql` | `app_user`: student and administrator accounts |
| 2 | `V2__create_room_and_seat.sql` | `room`, `seat`, `room_amenity`, and the trigger that keeps seats in their room |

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
app_user                                   (accounts; reservations will refer to them in Phase 2)

room 1 ──< seat            seat.room_id → room.id, ON DELETE RESTRICT; label unique per room
room 1 ──< room_amenity    PRIMARY KEY (room_id, amenity); room_id → room.id, ON DELETE RESTRICT
```

- **The database enforces every rule itself, independently of Java:**
  - unique, normalized room codes (`L2-Q03`) and seat labels (`B12`, unique within a room)
  - room types `QUIET`/`GROUP`/`COMPUTER`; amenities `WHITEBOARD`/`PROJECTOR`/`DISPLAY_SCREEN`/`MONITOR`
  - opening hours within one day (`closes_at > opens_at`)
  - required columns
  - a seat can never move to another room (enforced by a trigger)
- **Capacity isn't stored.** It's the number of the room's *active* seats, counted when needed, so
  it can't drift.
- **Nothing with history is deleted.** Rooms and seats are deactivated. PostgreSQL refuses to
  delete a room that still has seats or amenities.
- **Optimistic locking.** `room` and `seat` have a `version` column. Every update increments it,
  and an update based on a stale copy fails instead of silently overwriting newer data.
- **Indexes.** Only one exists beyond those of the primary keys and unique constraints:
  `seat_active_room_idx` (partial, active seats only), for capacity counts and, later, availability
  queries. Lookups of a room's seats or amenities use the existing `(room_id, …)` indexes, so no
  separate foreign-key indexes are needed.

See [docs/architecture.md](docs/architecture.md#6-data-model) for the full design.

## Error responses

Every API error is an [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem document, served as
`application/problem+json` whatever the client's `Accept` header. For example, a request body that
fails validation:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "Request validation failed.",
  "instance": "/api/v1/example",
  "code": "VALIDATION_FAILED",
  "timestamp": "2026-11-10T15:30:00.123Z",
  "fieldErrors": [
    { "field": "email", "message": "must be a well-formed email address" },
    { "field": "password", "message": "size must be between 8 and 72" }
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
| 409 | `RESOURCE_CONFLICT`, `DUPLICATE_EMAIL`, `DUPLICATE_ROOM_CODE`, `DUPLICATE_SEAT_LABEL`, `OPTIMISTIC_LOCK_CONFLICT` | Conflicts with the current data: duplicates, references, a stale version |
| 500 | `INTERNAL_SERVER_ERROR` | Anything unexpected. The detail is always generic; the cause is logged on the server. |
| other 4xx | `INVALID_REQUEST` | Rarer client errors the framework rejects |

Codes are part of the API contract: they're only ever added, never renamed or removed.
`ErrorCodeTest` enforces this.

**Database errors** are translated by SQLSTATE and constraint name, which the PostgreSQL driver
reports as structured fields; messages are never parsed.

- **Known unique constraints get their own code:** `app_user_email_unique` → `DUPLICATE_EMAIL`,
  `room_code_unique` → `DUPLICATE_ROOM_CODE`, `seat_room_label_unique` → `DUPLICATE_SEAT_LABEL`.
- **Other unique, foreign-key, restrict and exclusion violations** become 409 `RESOURCE_CONFLICT`.
- **Other integrity errors**, such as check and not-null violations or a value too long for its
  column, become 400 `DATA_INTEGRITY_VIOLATION`.
- **Any other database failure** becomes a generic 500.

**Stale updates** become 409 `OPTIMISTIC_LOCK_CONFLICT`. Optimistic locking prevents *lost
updates*: without it, when two people edit the same room at once, the second save silently
overwrites the first. With it, the second save is rejected, and that client reloads and reapplies
its change.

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
hand-written token filter. The full design is in [docs/architecture.md §10](docs/architecture.md#10-security).

**Logging in.** There's no registration yet (Step 7) and no demo data (Step 8), so in development
an account has to exist in the database first. The tests create their own fixture accounts.

```powershell
$login = Invoke-RestMethod -Method Post http://localhost:8080/api/v1/auth/login `
    -ContentType "application/json" -Body '{"email": "student@example.com", "password": "ExamplePassword123"}'
Invoke-RestMethod http://localhost:8080/api/v1/users/me -Headers @{ Authorization = "Bearer $($login.accessToken)" }
```

A successful login answers with `Cache-Control: no-store`:

```json
{ "accessToken": "<jwt>", "tokenType": "Bearer", "expiresIn": 3600 }
```

**The token.** It's signed with HS256 and carries only claims the server sets:

| Claim | Value |
|---|---|
| `sub` | The account id |
| `role` | `STUDENT` or `ADMIN`, read from the database at login, never from the request |
| `iss` | `study-room-reservation` |
| `iat`, `exp` | Issue and expiry time. The lifetime is 60 minutes by default (`studyroom.security.jwt.access-token-lifetime`). |
| `jti` | A unique token id |

Only HS256 signatures made with the configured key are accepted. Unsigned tokens, other algorithms,
tampered or expired tokens, and tokens with missing or invalid claims are all rejected. There are
no refresh tokens yet: a client logs in again when its token expires.

**Who may call what.**

| Endpoint | Access |
|---|---|
| `POST /api/v1/auth/login`, `GET /actuator/health` (and its probes) | Public |
| Swagger UI and `/v3/api-docs` | Public in the `dev` profile only. Off, and absent, elsewhere. |
| `/api/v1/admin/**`, and every actuator endpoint besides health | `ADMIN` only |
| Everything else, including `GET /api/v1/users/me` and unknown paths | Any valid token |

Roles map to Spring Security authorities `ROLE_STUDENT` and `ROLE_ADMIN`, and `@PreAuthorize`
method security is enabled for administrative services.

**Errors** are problem documents like any other (see [Error responses](#error-responses)), with the
RFC 6750 `WWW-Authenticate` challenge:

| Situation | Status, `code` | `WWW-Authenticate` |
|---|---|---|
| No token | 401 `AUTHENTICATION_REQUIRED` | `Bearer` |
| Invalid or expired token | 401 `INVALID_ACCESS_TOKEN` | `Bearer error="invalid_token"` |
| Wrong role | 403 `ACCESS_DENIED` | `Bearer error="insufficient_scope"` |
| Rejected login | 401 `INVALID_CREDENTIALS` | None (the login doesn't use HTTP authentication) |

**Security properties.**

- **A failed login reveals nothing.** An unknown email, a wrong password and a disabled account get
  the same answer, after the same BCrypt work.
- **Passwords are stored as BCrypt hashes.** Passwords over BCrypt's 72-byte limit are rejected.
- **Nothing secret leaves the server.** Passwords, hashes, tokens and the signing key are never
  logged or returned. The account response has no password field.
- **No sessions, no cookies, no CSRF exposure.** The only credential is the `Authorization` header,
  which browsers never attach on their own, so CSRF protection is off by design. Tokens in query
  strings or form bodies are ignored.
- **The signing key** comes only from external configuration and must be at least 256 bits. The
  application fails fast without it. Changing it logs everyone out.
- **Known limits:**
  - A token stays valid until it expires, so a role change or a disabled account takes effect at
    the next login.
  - Login has no rate limiting yet; it comes with Redis in Phase 3.

## Project layout

```text
.
├── backend/                     Spring Boot application (Maven)
│   └── src/
│       ├── main/java/com/studyroom/
│       │   ├── auth/            login (registration planned)
│       │   ├── user/            accounts: User entity, Role, UserService, GET /users/me
│       │   ├── room/            Room, Seat, RoomType, Amenity, RoomRepository, SeatRepository
│       │   ├── reservation/     reservations and their lifecycle (planned)
│       │   ├── availability/    availability queries and caching (planned)
│       │   ├── security/        Spring Security: JWT issuing and validation, access rules, CurrentUser
│       │   ├── common/          shared building blocks: error/ (RFC 9457 errors), persistence/ (auditing base class)
│       │   └── config/          clock, JPA auditing, OpenAPI
│       ├── main/resources/
│       │   ├── application.yml       shared settings (no credentials)
│       │   ├── application-dev.yml   local development database
│       │   └── db/migration/         Flyway migrations
│       ├── test/java/com/studyroom/  unit (*Test) and integration (*IT) tests; support/ helpers
│       └── test/resources/config/    test-only settings, such as the test signing key
├── infra/postgres/initdb/       database init scripts (application role)
├── frontend/                    React + TypeScript app (Phase 4)
├── benchmarks/                  load tests and recorded results (Phase 3)
├── docs/                        architecture and decision records
├── docker-compose.yml           local PostgreSQL 18
└── .env.example                 template for the git-ignored .env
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
- **The database enforces its own rules.** For example, emails are stored lower-case and unique,
  and roles are limited to `STUDENT` and `ADMIN`, whatever code writes to the table.
- **Stateless JWT security, consistent RFC 9457 error responses, and injectable time**, so
  time-based rules are testable.

The full design is in [docs/architecture.md](docs/architecture.md). It covers the schema, the
concurrency-control strategy, the reservation lifecycle, caching, security and testing.

## Roadmap

- [ ] **Phase 1, foundation:** database schema, authentication, basic REST APIs
  - [x] Step 1: project skeleton, health endpoint, OpenAPI/Swagger UI, smoke test
  - [x] Step 2: PostgreSQL via Docker Compose
  - [x] Step 3: persistence foundation (JPA, Flyway, Testcontainers) and the users table
  - [x] Step 4: rooms and seats schema
  - [x] Step 5: error handling (RFC 9457 problem details)
  - [x] Step 6: JWT security, login and `/users/me`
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
