# Architecture

This is the design document for the Study Room Reservation System: what each part does, why it was
built that way, the alternatives considered, and the tests or measurements behind each guarantee. Each
section notes the step that implemented it.

**Status: complete** (Steps 1 to 21, §17). The backend, with the reservation engine and its concurrency
control (§6 to §8), the optional Redis cache (§9), security (§10) and the API (§11); the web app for students
and administrators (§14); and a reproducible, local Docker deployment with CI workflows (§15). Step 21 was a
final review: no feature was added. Nothing is deployed publicly (§15.8), and the CI workflows haven't run on
GitHub yet (§15.7). How to run it: the [README](../README.md), the [development guide](development.md) and the
[deployment guide](deployment.md); the API by example: the [API guide](api.md).

## Contents

1. [Goals and scope](#1-goals-and-scope)
2. [Design principles](#2-design-principles)
3. [System overview](#3-system-overview)
4. [Modules and layering](#4-modules-and-layering)
5. [Technology choices](#5-technology-choices)
6. [Data model](#6-data-model)
7. [Reservation correctness and concurrency control](#7-reservation-correctness-and-concurrency-control)
8. [Reservation lifecycle](#8-reservation-lifecycle)
9. [Availability and caching](#9-availability-and-caching)
10. [Security](#10-security)
11. [API conventions and errors](#11-api-conventions-and-errors)
12. [Time handling](#12-time-handling)
13. [Testing strategy](#13-testing-strategy)
14. [Frontend](#14-frontend)
15. [Deployment](#15-deployment)
16. [Repository layout](#16-repository-layout)
17. [Roadmap](#17-roadmap)
18. [Risks and trade-offs](#18-risks-and-trade-offs)

## 1. Goals and scope

**Goals**

- Students register, log in, browse and filter study rooms, check seat availability, reserve seats
  for specific time intervals, check in, cancel, and view their reservation history.
- Administrators manage rooms, seats and reservations.
- Reservations change status automatically: no-shows are released and finished reservations are
  completed.
- Correct under concurrency: no sequence or interleaving of requests can produce two overlapping
  active reservations for the same seat.

**Out of scope for now:** whole-room group bookings, payments, email or push notifications,
multi-campus tenancy, and WebSocket push updates.

**Demo dataset** (development profile only, on explicit request): 10 study rooms with 120 seats on
three floors, one administrator and ten students (Step 8, §6.3). It holds no reservations: they're
made through the booking API.

## 2. Design principles

1. **PostgreSQL is the source of truth for reservation correctness.** Every invariant that can be
   declared in the schema is a database constraint. Application-level checks exist only to give
   fast, friendly feedback.
2. **Redis is never authoritative.** It caches availability reads. No write path, booking included,
   reads the cache to make a decision. If Redis is stale or unavailable, the system stays correct;
   only read latency changes.
3. **Measure, don't guess.** Performance claims come from recorded benchmark runs, committed together
   with their methodology and raw output.
4. **Simple over clever.** There is one deployable (a modular monolith), with plainly layered modules
   and no speculative abstractions.

## 3. System overview

```text
  React + TypeScript SPA (Vite): student booking UI (Step 18); admin area (Step 19)
          |  JSON over HTTP on the app's own origin (/api proxied to the backend),
          |  "Authorization: Bearer <JWT>", errors as problem+json
          v
+--------------- Spring Boot 4.1 modular monolith (Java 21) ---------------+
| Security filter chain: JWT validation, account lookup, role rules        |
| Controllers (/api/v1) -> Services (@Transactional) -> Repositories (JPA) |
| Modules: auth, user, room, reservation, availability                     |
| Cross-cutting: error handling, config, OpenAPI, Clock, scheduled jobs    |
+-------------+------------------------------------------+-----------------+
              | JDBC (HikariCP)                          | Lettuce
              v                                          v
  PostgreSQL 18: source of truth              Redis 8: availability cache only, optional
  Flyway schema, exclusion constraints        cache-aside, TTL, invalidated after commit
```

## 4. Modules and layering

| Module | Responsibility | Phase |
|---|---|---|
| `auth` | Login: `AuthController`, `AuthService` (Step 6); student registration: `RegistrationService`, `RegistrationRequest`, and `PasswordPolicy`, which login and the demo seeder share (Step 7) | 1 |
| `user` | Student and administrator accounts: `User` entity, `Role`, package-private `UserRepository` (Step 3); `UserService` for other modules and `GET /api/v1/users/me` (Step 6); `AccountStatus`, the per-request authorization lookup (Step 6.1); `registerStudent`, the only method that creates accounts (Step 7; the development-only demo seeder inserts its own with SQL, §6.3); `lockAccount`, a booking's account row lock, and `findSummaries`, accounts' id, name and email for listings (Step 13) | 1–2 |
| `room` | Rooms, seats and amenities: `Room`, `Seat`, `RoomType`, `Amenity` and their repositories (Step 4); browsing for every signed-in user: `RoomController`, `RoomBrowsingService`, `RoomSpecifications` (Step 9, §11.7); management for administrators: `AdminRoomController`, `AdminSeatController`, `RoomAdministrationService`, with the request DTOs and their constraints (Step 10, §11.8); `BookableSeats`, the room and seat row locks of a booking and availability's view of a room, and `ActiveReservations`, the interface through which deactivation asks about reservations (Step 13, §7.8) | 1–2 |
| `reservation` | The persistence foundation (Step 12, §6.4): the `Reservation` entity, `ReservationStatus` with the lifecycle, the package-private `ReservationRepository`. The workflow (Step 13): `BookingPolicy` (the rules, `studyroom.booking.*`), `BookingService` and `TransientFailureRetry` around `BookingAttempt` (§7.3–§7.4), `ReservationService` (the owner's list, details and cancellation), `ReservationAdministrationService`, the two controllers, `ActiveReservationsQuery` (implements the room module's interface), `SeatOccupancy` (for availability). The lifecycle (Step 15, §8): check-in (`ReservationService.checkInOwn`), and the job that records no-shows and completions (`ReservationLifecycle`, run by `ReservationLifecycleScheduler`; `LifecycleSettings`, `LifecycleConfig`) | 2 |
| `availability` | Free seats of a room for an interval: `AvailabilityController`, `AvailabilityService`, and `AvailabilityQuery`, composing the room and reservation modules' views (Step 13, §9.1). The optional Redis cache-aside layer (Step 16, §9.2): `AvailabilityCache` (keys, generations, shared misses, fallback, deferred invalidations) and `AvailabilityInvalidation` (the after-commit listener), both created by `AvailabilityCacheConfig` only with `studyroom.cache.enabled=true` | 2–3 |
| `cache` | The cache's infrastructure (Step 16, §9.2): `CacheSettings` (`studyroom.cache.*`), `CacheConfig` (the Redis client's adjustments), `RedisCircuitBreaker` | 3 |
| `security` | Spring Security configuration, token issuing (`TokenService`) and validation, access rules, `CurrentUser` (Step 6); each request's account loaded from the database (`AccountPrincipalConverter`, Step 6.1) | 1 |
| `common` | Shared building blocks: `AuditableEntity` (Step 3), error handling (RFC 9457), web types: `PageResponse`, the page DTO, and `ProblemSchema`, the OpenAPI reference for error responses (Step 9) | 1 |
| `config` | Application-wide configuration: `Clock`, JPA auditing, OpenAPI metadata | 1 |
| `demo` | Development demo data: `DemoCatalog`, the dataset, and `DemoDataSeeder`, which writes whatever part of it is missing when the `dev` profile and `app.demo.seed-enabled=true` are both active (Step 8, §6.3) | 1 |

**Layering rules**

- Every module follows controller → service → repository → entity, with DTOs (Java records) at the
  edges.
- Controllers are thin: they validate input, call one service and map the result. They never touch
  repositories or entities.
- Services own transactions and return DTOs. `spring.jpa.open-in-view` is disabled, so lazy
  loading can't leak into the web layer.
- Modules call each other only through services, never through another module's repositories.
  Repositories are package-private, so the compiler enforces this.
- **Dependencies point one way:** `reservation` and `availability` depend on `room` and `user`;
  `room` never depends on `reservation`. Where it needs to know about reservations (before a
  deactivation), it declares an interface, `ActiveReservations`, which the reservation module
  implements (§7.8).
- **Changes are announced, not pushed (Step 16).** The modules that own the data publish what changed,
  as Spring application events inside the change's transaction: `room.RoomChanged` and
  `reservation.SeatOccupancyChanged`. The availability cache listens, after the commit; the
  publishers don't know it exists, and with caching off nobody listens (§9.2).
- **A service method that takes a row lock for its caller** (`UserService.lockAccount`,
  `BookableSeats.lockForBooking`, and `ActiveReservations`, whose answer counts only under the
  caller's lock) is `@Transactional(propagation = MANDATORY)`: called outside a transaction, where the
  lock would be released at once, it fails instead.
- **One deliberate exception: `demo`.** Like a migration, it inserts rows into the `user` and `room`
  modules' tables with SQL instead of calling those modules. `user` deliberately has no public way
  to create an administrator, and production code shouldn't gain one just for demo data. It runs
  only in the `dev` profile, on explicit request (§6.3).
- Admin endpoints live in the module they administer (for example `AdminRoomController` in `room`)
  and are guarded by role.
- There's no Lombok or MapStruct. Records and explicit mapping keep the code obvious.

## 5. Technology choices

| Concern | Choice | Notes |
|---|---|---|
| Runtime | Java 21 (LTS) | The build requires JDK 21+ and compiles with `--release 21` |
| Framework | Spring Boot 4.1.2 | Spring Framework 7.0, Spring MVC, Jackson 3 |
| Build | Maven 3.10.0 via Maven Wrapper 3.3.4 | The wrapper verifies the Maven download's pinned SHA-256. `.mvn/maven.config` sets `--ignore-transitive-repositories`, so artifacts come only from repositories this build declares (Maven Central), never from ones a dependency's POM adds. |
| API docs | springdoc-openapi 3.2.0 | OpenAPI 3.1 and Swagger UI. Its swagger-core library still uses Jackson 2 internally, alongside Spring's Jackson 3; the two use separate packages. |
| Operations | Spring Boot Actuator | Only `health` is exposed, plus liveness and readiness probes |
| Testing | JUnit Jupiter 6, AssertJ, Mockito 5, Spring Boot Test | JUnit 6 succeeds JUnit 5 and keeps the same Jupiter API |
| Database | PostgreSQL 18.6 (`postgres:18.6-alpine`) | Local instance via Docker Compose (Step 2). Testcontainers uses the same image tag, locally and in CI. |
| Persistence | Spring Data JPA 4.1, Hibernate 7.4, Flyway 12.4, HikariCP 7, PostgreSQL JDBC 42.7 | All versions from Spring Boot's dependency management (Step 3) |
| Security | Spring Security 7.1: OAuth2 resource server with HS256 JWTs (`spring-security-oauth2-jose`, built on Nimbus JOSE+JWT), BCrypt password hashes | No hand-written token filter and no separate JWT library (Step 6) |
| Integration tests | Testcontainers 2.0.5 | Real PostgreSQL 18.6 (Step 3), and real Redis 8.10.3 for the cache tests (Step 16), each a plain `GenericContainer`. No H2, no embedded Redis. |
| Cache *(Step 16, optional)* | Redis 8.10.3 (`redis:8.10.3-alpine`), Spring Data Redis 4.1 with Lettuce 7.5, through `spring-boot-starter-data-redis` | Off by default (`studyroom.cache.enabled`). Redis Open Source, self-hosted: no paid service. 8.10.3 is the latest 8.x release, a security fix (2026-10-26). |
| Load testing *(Phase 3)* | k6 | |
| Frontend *(Step 18)* | React 19.3, TypeScript 5.9 (strict), Vite 7.3, React Router 7, TanStack Query 5, `temporal-polyfill` 1.0 (the `Temporal` API); CSS Modules with design tokens | No UI framework. Tests: Vitest 4, React Testing Library, MSW 2, Playwright 1.64 (§14.8). Every version pinned exactly, with `package-lock.json`. |
| CI | GitHub Actions | `.github/workflows/backend-ci.yml` (Step 11): the Maven build with every test, Testcontainers on GitHub's `ubuntu-24.04` runner (§13.1) |

**Why not H2 for tests?** H2 doesn't support PostgreSQL exclusion constraints or range types. Tests
against it would hide exactly the behavior that matters most, so every database test runs against
real PostgreSQL through Testcontainers.

**Local development database (Phase 1, Step 2).** [`docker-compose.yml`](../docker-compose.yml)
runs a single PostgreSQL service:

- **Container and access.** The container is `studyroom-postgres`, with Compose project name
  `studyroom` and restart policy `unless-stopped`. It's published on `127.0.0.1:5432` only, so it
  isn't reachable from the network.
- **Storage.** Data lives in the named volume `studyroom_postgres-data`, mounted at
  `/var/lib/postgresql`. That's the layout PostgreSQL 18+ images expect: they set `PGDATA` to
  `/var/lib/postgresql/18/docker` and declare `/var/lib/postgresql` as the volume. Mounting the
  pre-18 path would silently leave the data in an anonymous volume. The data was verified to
  survive container recreation even with anonymous volumes discarded.
- **Initialization:**
  - UTF-8 with PostgreSQL's builtin `C.UTF-8` locale. Collation is deterministic and doesn't depend
    on the operating system's C library, so OS updates can't silently change sort order or
    invalidate text indexes.
  - Data checksums (a PostgreSQL 18 default), UTC time zone, and SCRAM-SHA-256 password hashing.
  - Connections from inside the container are trusted; connections through the published port
    need the password.
- **Health check.** `pg_isready` runs over TCP, because during first-time initialization the image's
  temporary server listens only on the Unix socket. The container therefore turns healthy only once
  initialization has finished.
- **Configuration.** Values come from a git-ignored `.env` (template: `.env.example`). Every
  variable is required, so a missing file fails fast instead of starting with hidden defaults.
  - **The superuser's password isn't in `.env` (Step 6.1).** The backend's dev profile imports the
    whole of `.env` into its Spring `Environment`, and it never needs superuser credentials. So
    `POSTGRES_PASSWORD` lives in `infra/postgres/superuser.env` (git-ignored; template
    `superuser.env.example`), which Compose passes to the PostgreSQL container alone (`env_file`).
  - PostgreSQL reads that password only when it initializes an empty volume. Maintenance through
    `docker compose exec postgres psql` uses the container's local trust and needs no password.
  - Moving it changed nothing in the running container: the resolved environment is identical, and
    Compose kept the container as it was.
- **Application role (Step 3).** The backend connects as `studyroom_app`, a non-superuser role
  created by [`infra/postgres/initdb/10-create-app-role.sql`](../infra/postgres/initdb/10-create-app-role.sql).
  The script is mounted at `/docker-entrypoint-initdb.d`, so it runs automatically on an empty
  volume. It's idempotent, so it can be re-run by hand on an existing volume. It takes the role
  name and password from the container's environment, so the file holds no credentials.
  - **Has:** `LOGIN`; `CONNECT` and `CREATE` on the database (`CREATE` covers schemas and trusted
    extensions such as `btree_gist`, which V3 creates, Step 12); `USAGE` and `CREATE` on schema
    `public`. It therefore owns the tables Flyway creates, and the extension.
  - **Lacks:** superuser, `CREATEDB`, `CREATEROLE`, replication and `BYPASSRLS`.
  - **Others:** PUBLIC's default `CONNECT` and `TEMPORARY` on the database are revoked.
  - **Production** should split this role in two. A migration role owns the schema and runs Flyway.
    A runtime role gets only `CONNECT`, schema `USAGE`, `SELECT`/`INSERT`/`UPDATE`/`DELETE` and
    sequence `USAGE` (via `ALTER DEFAULT PRIVILEGES`), so the running application can't change the
    schema.

**Local Redis (Phase 3, Step 16; optional since Step 17).** The same file runs a second service,
`redis`, for the optional availability cache (§9.2). The backend needs it only with caching on;
everything else works without it.

- **Started only when asked for.** The service is in the Compose profile `cache`:
  `docker compose up -d --wait redis` starts it (naming a service enables its profile), and
  `docker compose --profile cache up -d --wait` both services. Plain `docker compose up` starts
  PostgreSQL alone, so caching off, the default, needs no Redis at all (Step 17; until then, plain
  `up` started both).
- **Container and access.** `studyroom-redis`, image `redis:8.10.3-alpine`, restart policy
  `unless-stopped`, published on `127.0.0.1:${REDIS_PORT}` only (6379 when unset).
- **A password from `.env`, and no Redis without one.** Every client must authenticate with
  `STUDYROOM_REDIS_PASSWORD`, which `.env` holds (deliberately empty in `.env.example`: each developer
  generates one) and the backend's dev profile reads too. Compose doesn't require the variable, so
  that an `.env` without it still starts PostgreSQL; the container's entrypoint does: without a
  password it stops at once with `studyroom-redis: STUDYROOM_REDIS_PASSWORD must be set in .env`,
  rather than serve an open cache. The password reaches `redis-server` on its standard input, as a
  line of configuration, never on a command line where the process list would show it; the health
  check passes it to `redis-cli` through `REDISCLI_AUTH`, for the same reason.
- **A clean shutdown.** The entrypoint hands the configuration over in a here-document, so its
  `exec` replaces the shell and `redis-server` is the container's main process: `docker compose stop
  redis` sends it SIGTERM, and it exits at once with code 0. Until Step 17 a pipe kept the shell in
  its place, which ignored SIGTERM, and Docker killed Redis after its grace period (exit code 137,
  about 3 to 4 seconds, with Redis still serving meanwhile; found by the outage benchmark).
- **A cache, not a store.** No snapshots, no append-only file, and `/data` on a `tmpfs`: a restart
  starts empty, so it can never bring back answers older than the invalidations made since (§9.2), and
  nothing reaches the disk. Memory is capped at 128 MB with `allkeys-lru` eviction; every key expires
  anyway.
- **Health check.** `redis-cli ping`, answered `PONG` only after authentication.
- **The PostgreSQL service and its volume are unchanged.** Starting or stopping Redis
  (`docker compose up -d --wait redis`, `docker compose stop redis`) leaves the database container as
  it is (checked in Step 17: the same container, never restarted), and an `.env` from before Step 16,
  without any Redis line, starts PostgreSQL as before.

## 6. Data model

Phase 1 creates `app_user` (Step 3, migration `V1__create_app_user.sql`), and `room`, `seat` and
`room_amenity` (Step 4, migration `V2__create_room_and_seat.sql`). Phase 2 adds `reservation`
(Step 12, migration `V3__create_reservation.sql`, §6.4).

```text
app_user  1 --- N  reservation    via reservation.user_id
seat      1 --- N  reservation    via reservation.seat_id
room      1 --- N  seat           via seat.room_id
room      1 --- N  room_amenity   via room_amenity.room_id
app_user  1 --- N  reservation    via reservation.cancelled_by (nullable: owner or admin)
```

```text
app_user                                                 (implemented: V1)
  id                       bigint        GENERATED BY DEFAULT AS IDENTITY, PK app_user_pkey
  email                    varchar(254)  NOT NULL        UNIQUE app_user_email_unique;
                                                         CHECK app_user_email_lowercase (email = lower(email));
                                                         CHECK app_user_email_format (one "@", no whitespace)
  password_hash            varchar(255)  NOT NULL        CHECK app_user_password_hash_not_blank
  full_name                varchar(100)  NOT NULL        CHECK app_user_full_name_not_blank
  role                     varchar(16)   NOT NULL        CHECK app_user_role_valid: STUDENT | ADMIN
  enabled                  boolean       NOT NULL        default true
  created_at, updated_at   timestamptz   NOT NULL        no default: set from the application Clock;
                                                         CHECK app_user_updated_not_before_created

room                                                     (implemented: V2)
  id                       bigint        GENERATED BY DEFAULT AS IDENTITY, PK room_pkey
  code                     varchar(20)   NOT NULL        UNIQUE room_code_unique;
                                                         CHECK room_code_format: ^[A-Z0-9]+(-[A-Z0-9]+)*$ ("L2-Q03")
  name                     varchar(100)  NOT NULL        CHECK room_name_not_blank
  floor                    smallint      NOT NULL
  room_type                varchar(16)   NOT NULL        CHECK room_type_valid: QUIET | GROUP | COMPUTER
  description              varchar(500)                  CHECK room_description_not_blank (NULL or text)
  opens_at, closes_at      time          NOT NULL        CHECK room_hours_valid: closes_at > opens_at;
                                                         CHECK room_closes_before_midnight: closes_at < '24:00'
  active                   boolean       NOT NULL        default true
  created_at, updated_at   timestamptz   NOT NULL        CHECK room_updated_not_before_created
  version                  bigint        NOT NULL        default 0 (optimistic locking)

room_amenity                                             (implemented: V2)
  room_id                  bigint        NOT NULL        FK room_amenity_room_fk -> room ON DELETE RESTRICT
  amenity                  varchar(32)   NOT NULL        CHECK room_amenity_valid:
                                                           WHITEBOARD | PROJECTOR | DISPLAY_SCREEN | MONITOR
  PRIMARY KEY room_amenity_pkey (room_id, amenity)       an amenity at most once per room

seat                                                     (implemented: V2)
  id                       bigint        GENERATED BY DEFAULT AS IDENTITY, PK seat_pkey
  room_id                  bigint        NOT NULL        FK seat_room_fk -> room ON DELETE RESTRICT;
                                                         immutable: trigger seat_room_id_immutable
  label                    varchar(10)   NOT NULL        UNIQUE seat_room_label_unique (room_id, label);
                                                         CHECK seat_label_format (same pattern as room codes)
  has_power_outlet         boolean       NOT NULL        default false
  near_window              boolean       NOT NULL        default false
  active                   boolean       NOT NULL        default true
  created_at, updated_at   timestamptz   NOT NULL        CHECK seat_updated_not_before_created
  version                  bigint        NOT NULL        default 0 (optimistic locking)
  INDEX seat_active_room_idx (room_id) WHERE active      capacity counts, availability candidates

reservation                                              (implemented: V3)
  id                       bigint        GENERATED BY DEFAULT AS IDENTITY, PK reservation_pkey
  user_id                  bigint        NOT NULL        FK reservation_user_fk -> app_user ON DELETE RESTRICT
  seat_id                  bigint        NOT NULL        FK reservation_seat_fk -> seat ON DELETE RESTRICT;
                                                         both immutable: trigger reservation_user_and_seat_immutable
  start_time, end_time     timestamptz   NOT NULL        the half-open interval [start_time, end_time);
                                                         CHECK reservation_end_after_start: end_time > start_time
  status                   varchar(16)   NOT NULL        CHECK reservation_status_valid: CONFIRMED | CHECKED_IN |
                                                           COMPLETED | CANCELLED | NO_SHOW;
                                                         changes only along the lifecycle (§8):
                                                           trigger reservation_status_transition_allowed
  checked_in_at            timestamptz                   CHECK reservation_checked_in_at_matches_status:
                                                           set exactly for CHECKED_IN and COMPLETED
  cancelled_at             timestamptz                   CHECK reservation_cancelled_at_matches_status:
                                                           set exactly for CANCELLED
  cancelled_by             bigint                        FK reservation_cancelled_by_fk -> app_user ON DELETE RESTRICT
  cancellation_reason      varchar(255)                  CHECK reservation_cancellation_reason_not_blank;
                                                         CHECK reservation_cancellation_only_when_cancelled:
                                                           cancelled_by and the reason only on CANCELLED rows
  created_at, updated_at   timestamptz   NOT NULL        CHECK reservation_updated_not_before_created
  version                  bigint        NOT NULL        default 0 (optimistic locking)
  EXCLUDE reservation_seat_no_overlap, EXCLUDE reservation_user_no_overlap      (below)
  INDEX reservation_user_start_idx (user_id, start_time) a user's reservations and history
  INDEX reservation_seat_start_idx (seat_id, start_time) a seat's reservations
```

The two constraints that make double booking impossible (V3, Step 12, declared in its
`CREATE TABLE`):

```sql
CREATE EXTENSION IF NOT EXISTS btree_gist;  -- lets one GiST index combine "=" on ids with "overlaps"

CONSTRAINT reservation_seat_no_overlap EXCLUDE USING gist (
    seat_id WITH =,
    tstzrange(start_time, end_time, '[)') WITH &&
) WHERE (status IN ('CONFIRMED', 'CHECKED_IN')),

CONSTRAINT reservation_user_no_overlap EXCLUDE USING gist (
    user_id WITH =,
    tstzrange(start_time, end_time, '[)') WITH &&
) WHERE (status IN ('CONFIRMED', 'CHECKED_IN'))
```

**Design notes**

- **Half-open intervals.** Time ranges are `[start, end)`, so back-to-back bookings (10:00–11:00
  and 11:00–12:00) don't conflict.
- **Separate start and end columns.** They map to plain `Instant` fields in JPA. The range type
  exists only inside the constraints and native queries, so no custom Hibernate type is needed.
- **No hard deletes of anything with history.** Rooms and seats are deactivated; reservations change
  status. Foreign keys use `ON DELETE RESTRICT`. Deleting a room that still has seats or amenities
  fails with SQLSTATE `23001` (`restrict_violation`). That's a different code from the `23503` raised
  when an insert references a missing room, and error mapping must handle both.
- **No stored capacity.** A room's capacity is the number of its active seats
  (`SeatRepository.countByRoom_IdAndActiveTrue`, served by `seat_active_room_idx`), so it can't drift.
- **A seat never changes rooms.** Reservations refer to seats, so moving a seat would rewrite
  where past reservations took place. Retire the seat and create a new one instead. The trigger
  `seat_room_id_immutable` rejects any change of `seat.room_id` (SQLSTATE `23000`) from any writer.
  JPA maps the association with `updatable = false` and offers no setter.
- **Normalized identifiers.** Room codes and seat labels are upper-case letters and digits with
  single hyphens. Uniqueness is therefore case-insensitive, as with emails.
- **Opening hours stay within one calendar day** (`closes_at > opens_at`); overnight hours aren't
  supported. `TIME '24:00'` is rejected because `java.time.LocalTime` can't represent it.
- **Status values are `varchar` with `CHECK` constraints,** mapped with `@Enumerated(STRING)`. That's
  easier to evolve through Flyway migrations than PostgreSQL enum types.
- **Optimistic locking.** `version` columns on room, seat and reservation turn concurrent edits into
  HTTP 409 instead of lost updates.
- **One role column.** A single `role` column is enough while each user holds exactly one of two
  roles. A join table would only pay off for multiple roles or fine-grained permissions.
- **`bigint` identity keys.** They're compact and fast in B-tree and GiST indexes. Authorization
  checks, not hard-to-guess IDs, prevent enumeration.
- **Case-insensitive email uniqueness without a functional index.** Only lower-case emails can be
  stored, so a plain `UNIQUE (email)` already rejects every case variant.
- **Audit timestamps have no database default.** The application sets them. A write path that
  forgets them fails loudly on `NOT NULL` instead of silently using the database server's clock.

### 6.1 Persistence layer (implemented in Step 3)

- **Flyway owns the schema.** Versioned migrations live in `backend/src/main/resources/db/migration`.
  An applied migration is never edited; changes go in a new migration. `flyway clean` is disabled.
  Every migration must run as the non-superuser application role, and `DatabaseRoleIT` checks
  exactly that.
- **Hibernate only validates.** With `spring.jpa.hibernate.ddl-auto=validate`, Hibernate compares its
  mappings with the migrated schema at startup and refuses to start on a mismatch. It never creates
  or alters tables. The dialect isn't configured: Hibernate detects PostgreSQL and its version from
  the JDBC connection.
- **`spring.jpa.open-in-view=false`.** No lazy loading outside service transactions.
- **Connection pool.** HikariCP, named `studyroom-db`: a fixed 20 connections (10 until Step 14,
  which measured the difference, §7.12), and a 5-second wait for a free one before failing, with 503
  `SERVER_BUSY` since Step 14 (§7.11). The JDBC URL carries `ApplicationName`, so connections are
  identifiable in `pg_stat_activity`.
- **`User` entity** (`com.studyroom.user`, table `app_user`):
  - It normalizes emails itself (trimmed, lower-cased with `Locale.ROOT`) through
    `User.normalizeEmail`, and rejects blank values and a missing role.
  - `Role` is a Java enum stored by name (`@Enumerated(STRING)`).
  - The password hash has no public getter (package-private accessor only) and is left out of
    `toString()`, as is the email.
  - API responses will be DTOs, never entities.
- **`UserRepository`.** A package-private Spring Data JPA repository: `save`/`findById` (inherited),
  plus `findByEmail` and `existsByEmail`, which expect an already-normalized email. Other modules
  will reach accounts through a user service, not the repository.
- **Audit timestamps.** Spring Data JPA auditing (`@CreatedDate` / `@LastModifiedDate` on the
  `AuditableEntity` mapped superclass) takes "now" from the injected `Clock` through a
  `DateTimeProvider`. Values are truncated to microseconds, the precision of `timestamptz`, so the
  in-memory value equals the stored one. `created_at` is never updated.
- **Configuration and credentials.** Shared settings live in `application.yml`, which holds no
  credentials. The `dev` profile builds the JDBC URL for `localhost` and reads
  `STUDYROOM_DB_USERNAME` / `STUDYROOM_DB_PASSWORD` from the environment. It falls back to the
  repository's git-ignored `.env`, imported with `spring.config.import`. Without a profile the
  application has no datasource and refuses to start.
- **No `hibernate.jdbc.time_zone`.** `Instant` fields are stored as UTC instants in `timestamptz`
  regardless of the setting, and the setting makes Hibernate shift `LocalTime` values by the JVM's
  UTC offset. Step 4 found this: on a JVM at UTC−8, a room open 08:00–22:00 was sent as
  16:00–06:00, which the `room_hours_valid` constraint rejected. To keep such bugs visible on UTC
  build servers too, the test JVMs run in `America/New_York`.

### 6.2 Rooms, seats and amenities (implemented in Step 4)

**JPA relationships**

```text
Room 1 ── * Seat       Seat.room: @ManyToOne(fetch = LAZY, optional = false)
                       @JoinColumn(name = "room_id", updatable = false); no Room → seats collection
Room ── {Amenity}      @ElementCollection Set<Amenity> in room_amenity, loaded lazily
```

- **Seat → Room is unidirectional.** A room's seats are loaded through `SeatRepository`. The `Room`
  entity stays small, and no bidirectional association has to be kept in sync. Loading a seat
  doesn't load its room; `Seat.getRoomId()` reads the foreign key without initializing the proxy.
- **Amenities are value objects without identity, so they're an element collection.** The `Set`
  matches the composite primary key. The database's primary key and `CHECK` remain the authority on
  duplicates and allowed values.
- **Equality and `toString`.** `equals`/`hashCode` keep `Object` identity. Comparing on a generated
  id breaks before the first insert, and comparing on mutable fields breaks `Set`s. `toString()`
  shows only simple columns, so it never triggers lazy loading or recursion.

**Optimistic locking**

- **How it works.** `room.version` and `seat.version` are mapped with `@Version`. Hibernate adds
  `WHERE version = ?` to every update and increments the value. An update based on a stale copy
  matches no row and fails with `ObjectOptimisticLockingFailureException`, which the API answers
  with HTTP 409. No locks are held between reading and writing. The admin API (Step 10, §11.8)
  makes every client name the version it read, and checks it before changing anything.
- **Amenity changes count as updates.** They increment the room's version and `updated_at`.
- **Detached copies are covered too.** Merging one with an old version, as a client sending back
  what it read earlier would, is rejected the same way.
- **Verified across real, committed transactions** (`RoomOptimisticLockingIT`): transaction A reads
  a row, transaction B updates and commits it, then A's write is rejected and B's data survives.

**Indexes: one beyond the constraint indexes**

| Query pattern | Served by | Why no additional index |
|---|---|---|
| Room by code | `room_code_unique` | — |
| Seats of a room, room → seat joins, FK check on room delete | `seat_room_label_unique (room_id, label)` | `room_id` leads the unique index, so a separate `seat(room_id)` index would duplicate it |
| Active seats of a room, capacity count: `activeSeats` and the `minSeats` filter (Step 9) | **`seat_active_room_idx (room_id) WHERE active`** | Partial, so retired seats don't take up space, and the count can be answered from the index. Meant also for the active seats that availability (Step 13) starts from; not plan-checked. |
| Amenities of a room, the `amenity` filter's `EXISTS` (Step 9), FK check on room delete | `room_amenity_pkey (room_id, amenity)` | `room_id` leads the primary key, and the pair answers `room_id = ? AND amenity = ?` exactly |
| Rooms by floor, type or active flag: the room search's filters and sorts (Step 9), the administrators' list (Step 10) | sequential scan | The table holds one row per physical room (tens or hundreds), which PostgreSQL reads faster than any index. Revisit with `EXPLAIN` if that changes. |
| All seats and active seats of a page of rooms, counted; labels already taken in a room (Step 10) | `seat_room_label_unique (room_id, label)` | `room_id` leads it; `room_id = ? AND label IN (...)` is an exact lookup of the unique key |

Step 9 reviewed these indexes against the browsing queries and added none (§11.7). Step 10 did
the same for the administration queries, and added none either (§11.8).

**Repositories** (package-private, in `com.studyroom.room`):

- `RoomRepository`: `findByCode`, `existsByCode`, plus `findById`/`save` inherited. Steps 9 and 10
  added the browsing and administration queries (§11.7, §11.8).
- `SeatRepository`: `findByRoom_IdOrderByLabel`, `findByRoom_IdAndActiveTrueOrderByLabel`,
  `findByRoom_IdAndLabel`, `countByRoom_IdAndActiveTrue`. The `_` marks an explicit traversal
  (seat → room → id). Without it, Spring Data would resolve `RoomId` to the unmapped
  `Seat.getRoomId()` getter.

### 6.3 Demo data (implemented in Step 8)

Package `com.studyroom.demo`. `DemoCatalog` defines the dataset as plain records, and
`DemoDataSeeder`, an `ApplicationRunner`, writes whatever part of it is missing at startup.

**The dataset**

| Type | Rooms (seats) | Floors |
|---|---|---|
| `QUIET` | Q01 (20), Q02 (16), Q03 (16), Q04 (12) | 2, 3 |
| `GROUP` | G01 (6), G02 (6), G03 (8), G04 (8) | 1, 2 |
| `COMPUTER` | C01 (14), C02 (14) | 1 |

- **Rooms.** 10 rooms with 120 seats: four on floor 1, four on floor 2, two on floor 3. Each has a
  name, a description and its own opening hours, between 07:30 and 23:00.
- **Amenities** suit the room type: none in quiet rooms; a whiteboard in every group room, most with
  a projector or display screen too; monitors in the labs, with a projector or a display screen.
  12 in all.
- **Seats.** Lettered rows of numbered desks (`A1`, `A2`, …, `B1`) in quiet and group rooms, and
  workstations `PC01` to `PC14` in the labs. Power outlets are at the row ends in quiet rooms (at
  every desk in Q04) and at every seat elsewhere: 92 seats. 26 seats are by a window.
- **Accounts.** `admin@example.test` (`ADMIN`) and `student01@example.test` to
  `student10@example.test` (`STUDENT`), all enabled. `.test` is a reserved top-level domain
  (RFC 6761), so no real mailbox can be behind them.

**When it runs**

- **Only with the `dev` profile and the setting together.** The bean is annotated
  `@Profile("dev")` and `@ConditionalOnBooleanProperty("app.demo.seed-enabled")`.
  `application-dev.yml` sets the flag to `false`, and no other configuration defines it. So an
  ordinary `dev` start doesn't seed, and neither does another environment that sets the flag by
  mistake: it has no seeder at all.
- **Once per startup,** as an `ApplicationRunner`, after the application context has started.
- **The demo password** comes from `STUDYROOM_DEMO_PASSWORD` (the environment or `.env`) through
  `app.demo.password`, with no default. When seeding is on, the constructor checks it against the
  registration rules (`PasswordPolicy`, §10.4). A missing or invalid password stops the startup,
  with a message that never quotes it.

**Idempotent, and it never changes what exists**

- **PostgreSQL decides what's missing.** Every write is an `INSERT ... ON CONFLICT DO NOTHING` on a
  unique key: the room code or the email. The insert itself decides, so there's no
  check-then-insert race, and several instances seeding at once still create every record exactly
  once. (An account is looked up first only to skip the BCrypt work when it exists.)
- **No UPDATE, no DELETE.** Existing rooms, seats, amenities and accounts are never modified, nor
  are passwords, roles, names or enabled flags, nor unrelated data.
- **An existing account is never promoted.** Registration is public, so someone could register
  `admin@example.test` before the first seeding. That account stays a `STUDENT`, the seeder logs a
  warning, and the dataset has no administrator until a developer resolves it by hand.
- **A demo room code that's taken** is skipped together with the room's seats and amenities. If the
  existing room's type or seat count differs from the demo room's, a warning says so.
- **Partial data is completed.** Missing rooms and accounts are created; the existing ones keep
  their ids.

**Transactions**

- **One transaction per room** for the room, its amenities and its seats: a room never exists
  without its seats. The room's `ON CONFLICT` decides whether its seats are written at all.
- **One autocommit INSERT per account.** The BCrypt hash is computed before, outside any
  transaction, and only for an account that's missing, so a repeated run hashes nothing. Every
  account gets its own salt, so the hashes differ even though the password is shared.
- **A failed run leaves only complete records,** and the next run adds the rest.

**Why SQL instead of the modules' services**

- **No new production API.** The repositories are package-private (§4), and `user` deliberately
  offers no public way to create an administrator (§10.4). Room management arrives in Step 10.
- **The same rules as the application's own writes.** The seeder uses the entities' normalization
  (`Room.normalizeCode`, `Seat.normalizeLabel`, `User.normalizeEmail`) and the application's
  `PasswordEncoder` bean. It takes timestamps from the injected `Clock`, truncated to microseconds,
  as JPA auditing does. The schema's constraints check every row, as they do for any writer.
- **Proven compatible.** `DemoDataSeederIT` loads the rows through the JPA mappings, and logs in
  with every account.

**Why not a Flyway migration.** Migrations run in every environment and become permanent history;
demo data belongs to development only and must stay optional. Flyway keeps owning the schema
alone: V1 and V2 are unchanged, and no migration contains demo data.

**Logging.** One INFO summary per run, such as `Demo data: 10 of 10 rooms created with 120 seats
(0 already present); 11 of 11 accounts created (0 already present)`, plus one WARN per conflict.
Never the password or a hash.

**Tests**

- `DemoCatalogTest` checks the dataset itself, without Spring.
- `DemoDataSeederGateTest` runs Spring's own condition evaluation (`ApplicationContextRunner`, with
  stand-in beans). The seeder exists only with both the profile and the setting, and the password
  checks stop the startup.
- `DemoDataSeederIT` seeds real PostgreSQL and drives the result over HTTP. Its context enables the
  setting without the `dev` profile, which proves the setting alone doesn't seed. The tests then
  construct the seeder themselves. They cover:
  - counts, types and the JPA mappings;
  - BCrypt hashes, and login and authorization for every account;
  - repeated runs, checked against full-table snapshots;
  - changes made after seeding, partial data and conflicts;
  - the never-promoted administrator address;
  - three concurrent seeders;
  - the log.

### 6.4 Reservations (implemented in Step 12)

Package `com.studyroom.reservation`, migration `V3__create_reservation.sql`. Step 12 built the
storage and its guarantees; Step 13 the workflow that uses them (§7, §11.10), with no change to the
schema; Step 15 check-in and the lifecycle job (§8), again without one.

**What PostgreSQL guarantees by itself**, for every writer (the application, an administrator's SQL,
a future import), whatever the Java code does:

| Rule | Enforced by |
|---|---|
| A seat never has two overlapping active reservations | Exclusion constraint `reservation_seat_no_overlap` (§7) |
| A user never holds two overlapping active reservations, on any seats | Exclusion constraint `reservation_user_no_overlap` |
| Intervals are half-open, `[start_time, end_time)`, and never empty | Both constraints compare `tstzrange(start_time, end_time, '[)')`; CHECK `reservation_end_after_start` |
| Only `CONFIRMED` and `CHECKED_IN` reservations block | The constraints' predicate, `WHERE (status IN ('CONFIRMED', 'CHECKED_IN'))` |
| Statuses come from a fixed list and change only along the lifecycle (§8) | CHECK `reservation_status_valid`; trigger `reservation_status_transition_allowed` (SQLSTATE `23000`) |
| The check-in and cancellation columns match the status | CHECKs `reservation_checked_in_at_matches_status`, `reservation_cancelled_at_matches_status`, `reservation_cancellation_only_when_cancelled`, `reservation_cancellation_reason_not_blank` |
| A reservation keeps its user and its seat | Trigger `reservation_user_and_seat_immutable` (SQLSTATE `23000`) |
| History can't be orphaned, or deleted along with what it refers to | `ON DELETE RESTRICT` on all three foreign keys: no account, seat or canceller that any reservation refers to, completed and cancelled ones included, can be deleted (SQLSTATE `23001`) |

**Range types and GiST.** A `tstzrange` is an interval of `timestamptz` values. `'[)'` includes the
lower bound and excludes the upper one, so a reservation that ends at 11:00 and one that starts at
11:00 share no instant, while 10:00–12:00 and 11:00–13:00 share an hour. `&&` is the overlap
operator. An exclusion constraint generalizes a unique constraint: instead of "no two rows are
equal", it says "no two rows make every listed operator true", here `seat_id = seat_id` and
`range && range`. PostgreSQL enforces it with an index that can search on those operators. GiST
supports `&&` on ranges, and the `btree_gist` extension adds GiST operator classes for plain
scalars such as `bigint`, so one index covers `=` on the id and `&&` on the range. `btree_gist` is
a trusted extension: V3 creates it as the non-superuser application role (§5), which
`DatabaseRoleIT` checks.

**Why the constraints are partial.** Their `WHERE` clause leaves cancelled, no-show and completed
rows out of the check and out of the index. A cancellation therefore frees its interval at once,
while the row stays as history, and the indexes hold active reservations only, however long the
history grows. PostgreSQL 18's temporal keys (`WITHOUT OVERLAPS`) can't take such a predicate (§7.6).

**Columns that follow the status**

| Status | `checked_in_at` | `cancelled_at` | `cancelled_by`, `cancellation_reason` | Blocks |
|---|---|---|---|---|
| `CONFIRMED` | — | — | — | Yes |
| `CHECKED_IN` | Set | — | — | Yes |
| `COMPLETED` | Set | — | — | No |
| `CANCELLED` | — | Set | Optional | No |
| `NO_SHOW` | — | — | — | No |

`cancelled_by` stays optional on a cancelled row, so a cancellation that no person made could still
be recorded. None exists, and `Reservation.cancel` always records who cancelled.

**JPA mapping**

```text
Reservation * ── 1    User   user:        @ManyToOne(LAZY, optional = false), user_id, updatable = false
Reservation * ── 1    Seat   seat:        @ManyToOne(LAZY, optional = false), seat_id, updatable = false
Reservation * ── 0..1 User   cancelledBy: @ManyToOne(LAZY), cancelled_by
```

- **Unidirectional and lazy.** Neither `User` nor `Seat` has a reservation collection, so there's
  no cycle to keep in sync, and loading an account never drags its history along. `getUserId()`
  and `getSeatId()` read the foreign keys without initializing the proxies: `ReservationRepositoryIT`
  checks that `findById` sends one statement, without a join.
- **Instants.** `startTime`, `endTime`, `checkedInAt` and `cancelledAt` are `Instant`s in
  `timestamptz` columns, like the audit timestamps of `AuditableEntity`, which come from the
  injected `Clock`. The constructor refuses a start or an end more precise than a microsecond, the
  precision of `timestamptz`, rather than let PostgreSQL round a booked time. Event times
  (`checkIn(at)`, `cancel(…, at)`) are truncated to microseconds, as the audit timestamps are.
- **The lifecycle in Java.** A new reservation is `CONFIRMED`. `checkIn`, `complete`, `cancel` and
  `markNoShow` allow exactly the changes of `ReservationStatus.canChangeTo`, and leave the entity
  unchanged when they refuse. `ReservationTableIT` checks the database's trigger against
  `canChangeTo`, pair by pair. The methods guard the state machine only. When a change is allowed
  (the check-in window, who may cancel, when a no-show is due) is booking logic: `BookingPolicy` and
  the services (Steps 13 and 15).
- **Optimistic locking.** `@Version`, as on rooms and seats. Of a check-in and a no-show, or a
  cancellation, racing for one reservation, only one can win (§7.2, I5).
- **Not an API type.** Responses will be DTOs. `toString()` shows ids, the interval and the status,
  never the cancellation reason, which is free text.

**Repository** (`ReservationRepository`, package-private)

| Method | Returns | Served by |
|---|---|---|
| `findById` (inherited) | One reservation | `reservation_pkey` |
| `findAllOfUser(userId, page)` | A user's reservations, every status, newest first | `reservation_user_start_idx` |
| `findHistoryOfUser(userId, now, page)` | What's over: ended (`end_time <= now`) or no longer active, newest first | `reservation_user_start_idx`, plus a filter |
| `findAllOfSeat(seatId, page)` | A seat's reservations, every status, newest first | `reservation_seat_start_idx` |
| `findAllWithStatus(status, page)` | Reservations in one status, earliest first | A sequential scan, on purpose (below) |
| `findActiveOnSeatOverlapping(seatId, from, to)` | The seat's active reservations that share an instant with `[from, to)` | The index of `reservation_seat_no_overlap` |
| `findActiveOfUserOverlapping(userId, from, to)` | The user's active reservations, on any seat, that share an instant with `[from, to)` | The index of `reservation_user_no_overlap` |
| `countNotEndedOfUser(userId, now)` (Step 13) | How many of the user's active reservations haven't ended: the booking quota | The index of `reservation_user_no_overlap` |
| `existsNotEndedOnSeat(seatId, now)`, `existsNotEndedInRoom(roomId, now)` (Step 13) | Whether an active reservation that hasn't ended blocks a deactivation | The index of `reservation_seat_no_overlap`; for a room, once per seat of the room |
| `findOccupiedSeatIdsOfRoom(roomId, from, to)` (Step 13) | The ids of the room's seats with an active reservation overlapping `[from, to)`: availability | The same, once per seat of the room |
| `findOwnedById(id, userId)`, `findWithSeatAndRoomById(id)` (Step 13) | One reservation with its seat and room, scoped to its owner or not | `reservation_pkey` |
| `findAll(specification, page)` (Step 13) | Filtered, sorted, paged lists, with seats and rooms fetched (`ReservationSpecifications`) | Filtered, sorted and paged in SQL; the plans aren't checked (an administrators' list without a user or seat filter reads the table, §18) |

- **No query decides a conflict.** A query sees committed rows only, so between a query and an
  insert another transaction can commit (§7.1). The overlap queries exist to show and explain
  conflicts.
- **The overlap queries are native SQL**, because JPQL has no range operator. They repeat the
  constraints' expression exactly and name the statuses as literals. The planner uses a partial
  index only if it can prove that the query's condition implies the index's predicate, which a
  parameter, or a different but equivalent expression, prevents.
- **"Not ended" is an overlap with `[now, ∞)`** (Step 13): `tstzrange(start_time, end_time, '[)') &&
  tstzrange(:now, NULL, '[)')`, which means `end_time > now`, written so that the partial GiST
  indexes serve it. A plain `end_time > :now` would have to read the B-tree indexes, which hold
  every status, history included.
- **Ordering.** Ties on the start time go to the higher id, so pages are stable. Paged methods take
  an unsorted `Pageable`.

**Indexes: two beyond the constraints'**

| Query pattern | Served by | Why |
|---|---|---|
| Active reservations of a seat or a user in a period: conflict checks, the overlap queries, the quota count, the deactivation checks, availability | The exclusion constraints' partial GiST indexes | They exist anyway, and they hold active rows only, so they stay small as history grows |
| A user's reservations of every status by start time: their list and history; the FK check when an account is deleted | **`reservation_user_start_idx (user_id, start_time)`** | The GiST indexes can't answer anything that includes history |
| A seat's reservations of every status by start time; the FK check when a seat is deleted | **`reservation_seat_start_idx (seat_id, start_time)`** | The same |
| Reservations by status alone | None | Five distinct values. The lifecycle job (Step 15) needed no index of its own: its conditions are served by the GiST indexes (§8.2, `ReservationQueryPlansIT`). |
| Reservations by who cancelled them | None | No query reads by `cancelled_by`, and accounts are never deleted |

A B-tree is read in either direction, so the two serve oldest-first and newest-first alike;
PostgreSQL adds an incremental sort for the id tie-break.

**Checked, not assumed.** `ReservationQueryPlansIT` reads each query's plan (`EXPLAIN`, with
sequential scans switched off) on a realistic shape: 2,000 completed reservations of history and a
fully booked 14-day horizon of 3,360 active ones, with fresh statistics. Each query uses the index
named above, and the two overlap queries put both their conditions, the id and the range, in the
index condition. With only 80 active rows, the planner served a seat's overlap query from the user
index just as readily, since the two cost the same; that's harmless at that size, and the reason
the test builds a realistic one. Step 13's queries are checked the same way: the quota count uses
the student's index; a seat's deactivation check the seat's; a room's check and its taken seats
walk the room's seats (`seat_room_label_unique`) and probe the seat's index once per seat, with both
the id and the range in the index condition, never reading history. The same test shows that a
reservation ending exactly at "now" counts as ended. These are plans, not timings: no performance
figure is claimed.

**Tests** are listed in §13: `ReservationTableIT` proves every rule above with plain SQL,
`ReservationRepositoryIT` the mapping and the queries, `ReservationQueryPlansIT` the plans, and
`ReservationConcurrencyIT` the guarantees under competing transactions (§7.7).

## 7. Reservation correctness and concurrency control

Step 12 built the database's part: the constraints, and tests that prove them under competing
transactions. Step 13 built the booking workflow on it: the lock order (§7.3, §7.9), the retry
(§7.4), cancellation (§7.5) and reservation-aware deactivation (§7.8), with an API-level concurrency
suite of its own (§7.7). Step 14 added bursts of up to 100 requests and mixed races (§7.7),
opening-hours changes that respect reservations (§7.10), bounded lock waits and the answers to
exhausted resources (§7.11), and measurements (§7.12).

### 7.1 The race, and why `@Transactional` alone can't prevent it

PostgreSQL's default isolation level is READ COMMITTED: each statement sees what was committed
before it started, plus its own transaction's changes, and never another transaction's uncommitted
rows. Suppose two transactions each run "check for an overlapping reservation, then insert":

```text
T1: SELECT overlapping reservations of seat 7, 10:00-12:00  -> none
T2: SELECT overlapping reservations of seat 7, 10:00-12:00  -> none (T1's row isn't committed)
T1: INSERT seat 7, 10:00-12:00
T2: INSERT seat 7, 10:00-12:00
T1: COMMIT
T2: COMMIT                                                  -> a double booking, without a constraint
```

`@Transactional` makes each transaction's check and insert succeed or fail together. It doesn't
isolate them from other transactions, so it can't stop two of them from interleaving like this.
Nor can a stricter isolation level on its own. REPEATABLE READ gives each transaction a snapshot,
and both snapshots show the seat free; the two inserts write different rows, so there's no
write-write conflict to detect. SERIALIZABLE would detect the pattern and abort one transaction,
but only if every transaction that writes reservations runs SERIALIZABLE and retries (§7.6). So the
guarantee has to live where every write passes: in the table's constraints.

An exclusion constraint closes the gap because it's checked against every row in its index,
including rows of transactions that haven't committed. T2's insert finds T1's row, waits for T1 to
finish, and fails with SQLSTATE `23P01` when T1 commits, or goes ahead if T1 rolls back.
`ReservationConcurrencyIT` stages exactly this interleaving: both transactions' checks find the seat
free, and only the constraint refuses the second insert.

### 7.2 Invariants and how each is enforced

| | Invariant | Enforced by | Status |
|---|---|---|---|
| I1 | A seat never has two overlapping active reservations | Exclusion constraint `reservation_seat_no_overlap`. It's checked atomically in the index, applies to every writer (API, admin tools, raw SQL), and needs no application locks. | Implemented (Step 12) |
| I2 | A student never holds two overlapping active reservations | Exclusion constraint `reservation_user_no_overlap` | Implemented (Step 12) |
| I3 | No ongoing or upcoming active reservation is left on a deactivated seat or room | A booking locks the room `FOR SHARE` and the seat `FOR NO KEY UPDATE`, reading `active` with each lock; a deactivation locks its row `FOR NO KEY UPDATE`, then refuses while blocking reservations remain (§7.8). No constraint can express this write skew. | Implemented (Step 13) |
| I4 | A student holds at most N reservations that haven't ended | A booking locks the student's own `app_user` row `FOR NO KEY UPDATE`, then counts. A count can't be a constraint, and the lock only contends with the same student. | Implemented (Step 13) |
| I5 | Check-in, cancellation, no-show and completion never overwrite each other | `@Version` optimistic locking; the losing request gets 409 `OPTIMISTIC_LOCK_CONFLICT`. The lifecycle job's batches lock their rows `FOR UPDATE SKIP LOCKED`, change only the status they name (`WHERE status = ...`) and bump `version` (§8.2). | Implemented: `@Version` (Step 12), cancellation (Step 13), check-in and the job (Step 15, races in §8.4) |

### 7.3 The booking transaction (implemented in Step 13)

```text
POST /api/v1/reservations                        ReservationController (the caller from the token)
  BookingService.book()                          not @Transactional: the retry loop (§7.4)
  +-- BookingAttempt.book()                      @Transactional, READ COMMITTED; one "now" from the Clock
        0. BookingPolicy.checkInterval            grid, duration, past, horizon -> 400, before any lock
        1. UserService.lockAccount                app_user  FOR NO KEY UPDATE  -> disabled since? 401
                                                  (the same statement sets lock_timeout first, §7.11)
        2. BookableSeats.lockForBooking           room      FOR SHARE          -> inactive? 404
                                                  seat      FOR NO KEY UPDATE  -> retired?  404
        3. BookingPolicy.checkOpeningHours        -> 400 OUTSIDE_OPENING_HOURS
           countNotEndedOfUser (GiST)             -> 409 RESERVATION_LIMIT_REACHED                (I4)
        4. INSERT reservation, flush              -> the exclusion constraints decide             (I1, I2)
                                                     23P01 -> 409 SEAT_ALREADY_RESERVED / OVERLAPPING_RESERVATION
        5. commit                                 -> 201 Created, Location: /api/v1/reservations/{id}
```

`ReservationStatementsIT` records the statements a booking sends, and pins exactly this order:
the account's row (with the bound on lock waits, since Step 14), the room, the seat, the count, the
insert. A booking that breaks a rule needing no data sends no statement at all.

- **The locks don't make bookings correct; the constraints do.** A booking that skipped them still
  couldn't commit an overlap. Nothing in Java checks for an overlap before inserting. The locks do
  three other jobs.
- **They queue conflicting bookings instead of letting them deadlock.** Without them, bookings that
  insert at the same moment wait for each other's uncommitted rows, and PostgreSQL's deadlock
  detector settles it by aborting one transaction after another (§7.4). With them, each booking of
  the same seat, or by the same student, inserts after the previous one has committed, and the
  constraint refuses it at once. `ReservationConcurrencyIT` measured both at the database, with 8
  transactions released together; the times are from several runs on one development laptop:

  | Free race at the database, 8 transactions | Losers refused with | Time from start to last outcome |
  |---|---|---|
  | One seat and slot, no lock | `40P01` × 7, the deadlock detector, in every run | about 7 s |
  | The same, the seat row locked first | `23P01 reservation_seat_no_overlap` × 7 | 32–54 ms |
  | One student on 8 seats, no lock | `40P01` × 7 in most runs; in one, the inserts didn't meet and all 7 got `23P01` | about 7 s (5 ms in that run) |
  | The same, the student row locked first | `23P01 reservation_user_no_overlap` × 7 | 13–20 ms |

  The seconds come from PostgreSQL's `deadlock_timeout` of 1 s, the wait before its deadlock
  detector runs: it settled these races at roughly one aborted transaction per second. Without the
  locks, the outcome depends on how the inserts happen to meet; with them, it's the same every run.
  Through the API, with the booking's locks (`BookingConcurrencyIT`, 8 requests released together;
  the counts are asserted, the times are the range of three or four runs on the same laptop):

  | Free race through the API, 8 requests | Result | Time |
  |---|---|---|
  | 8 students, one seat and slot | 1 × 201, 7 × 409 `SEAT_ALREADY_RESERVED` | 51–79 ms |
  | 1 student, 8 seats, one slot | 1 × 201, 7 × 409 `OVERLAPPING_RESERVATION` | 185–270 ms |
  | 1 student, 8 slots that don't overlap | 3 × 201, 5 × 409 `RESERVATION_LIMIT_REACHED` | 68–85 ms |

  No API race produced a deadlock, a retry or a 5xx.
- **They coordinate with deactivation** (§7.8) and with the quota count (I4).
- **The account is read again under its lock.** The per-request authorization lookup (§10.6) is a
  plain read, committed before the controller runs. An account disabled in between is caught here:
  if it's no longer enabled, or gone, the booking throws `AccountNoLongerActiveException`, answered
  like any token of an account no longer active, 401 `INVALID_ACCESS_TOKEN`. `ReservationAccessIT`
  stages both orders: a disable committed while the booking waits for the account's lock is
  honored, and one that arrives while the booking holds it waits until the booking has committed.
- **Rules that need no data come first, before any lock,** so an invalid request holds nothing. The
  opening hours and the quota need the room and the user's reservations, so they're read under the
  locks, which makes their answer final for this booking.
- **Lock modes, chosen deliberately.** The locks are native SQL, so each mode is the one written,
  whatever Hibernate's dialect maps a JPA lock mode to:

  | Row | Mode | Conflicts with | Leaves alone |
  |---|---|---|---|
  | The caller's `app_user` | `FOR NO KEY UPDATE` | another booking by the same account; any update of the row (disabling it, a role change) | plain reads (the per-request lookup); the `FOR KEY SHARE` of foreign-key checks, so reservations that refer to the account don't wait |
  | The room | `FOR SHARE` | a deactivation's `FOR NO KEY UPDATE`, and any update of the room | every other booking in the room, which shares it; new seats' foreign-key checks |
  | The seat | `FOR NO KEY UPDATE` | another booking of the seat; a retirement; any update of the seat | the `FOR KEY SHARE` that the new reservation's own foreign-key check takes |

  `FOR UPDATE` would also conflict with `FOR KEY SHARE`, and so with every foreign-key check that
  refers to the row, for no benefit.
- **Lock order** is always the student, then the room, then the seat, one row of each, so bookings
  can't deadlock each other over the locks (§7.9). Only bookings of the same seat, or by the same
  student, wait for each other: `BookingConcurrencyIT` holds two bookings of different seats inside
  the same room's lock at once.
- **Isolation.** READ COMMITTED, PostgreSQL's default, on which this relies: every statement after a
  lock sees everything committed before the lock was granted, so the count after the student's lock
  sees the previous booking.

### 7.4 Error translation and retries

- **Exclusion violation (SQLSTATE `23P01`) → HTTP 409.** The constraint name selects the code:
  `reservation_seat_no_overlap` → `SEAT_ALREADY_RESERVED` ("The seat is already reserved for an
  overlapping time."), `reservation_user_no_overlap` → `OVERLAPPING_RESERVATION` ("You already have
  a reservation for an overlapping time."). `DatabaseErrorTranslator` matches the SQLSTATE and the
  constraint name, never the message (§11.2). When one row breaks both constraints, the same
  student reserving the same seat twice, PostgreSQL checks the seat's first (its index is older), so
  the answer is `SEAT_ALREADY_RESERVED`; `ReservationTableIT` pins this.
- **Deadlock (SQLSTATE `40P01`).** When conflicting rows are inserted at the same moment, each insert
  can find and wait for the other's uncommitted row, and PostgreSQL's deadlock detector aborts one of
  the transactions after `deadlock_timeout` (1 s by default). This is known PostgreSQL behavior,
  described in the comments of its executor source, and Step 12 measured how common it is without
  locks: in a simultaneous race of 8 transactions for one seat, all 7 losers were aborted this way
  (§7.3). Data stays correct either way. Since Step 13:
  1. **The locks remove the cause among bookings** (§7.3, §7.9). A deadlock still happens with a
     writer that takes locks in another order, such as raw SQL.
  2. **The booking is retried** (`BookingService`, `TransientFailureRetry`) when PostgreSQL aborted
     its transaction with `40P01` or `40001` (a serialization failure), read from the driver's
     SQLSTATE wherever it sits in the cause chain. Each attempt is a new call to the
     `@Transactional` `BookingAttempt.book`, so its transaction is completely rolled back before the
     next begins; the retry refuses to run inside a transaction, where it would reuse the aborted
     one. At most 3 attempts (`studyroom.booking.retry.max-attempts`); the waits double from 50 ms
     to at most 500 ms, each shortened at random by up to half, so that colliding requests don't
     collide again in step.
  3. **When the attempts run out: 503 `TEMPORARILY_UNAVAILABLE`, with `Retry-After: 1`.** Never a
     409: the request wasn't decided, and nothing was saved.
  4. **Never retried:** a conflict (`23P01`, a definite "the seat is taken"), a broken rule, a missing
     seat, a stale version: each would fail the same way again. Nor a lock wait over the booking's
     bound (`55P03`, §7.11): whatever held the lock that long is likely to hold it a little longer,
     and the request has waited its share. Nor a connection the pool couldn't provide (§7.11).
  5. **Anything else that PostgreSQL aborts for a transient reason** and nothing retried (a
     `PessimisticLockingFailureException`: `40P01`, `40001`, `55P03`) is answered with the same 503
     by `GlobalExceptionHandler`, instead of the generic 500 it got before Step 13.

  6. **Counted** (Step 14): every transient failure increments the Micrometer counter
     `studyroom.transient.failures`, tagged with the SQLSTATE and the outcome (`retried`, or
     `exhausted` for the last attempt), so the deadlocks a workload causes are read, not guessed
     (§7.12).

  `BookingConcurrencyIT` stages a real deadlock: a writer locks the seat, the booking locks the
  student and waits for the seat, the writer then asks for the student's row. The writer's own
  `deadlock_timeout` is set far above the booking's, so PostgreSQL's detector runs in the booking's
  session and aborts it; the retry waits for the writer, which then ends, and the client gets a
  single 201. `TransientFailureRetryTest` covers the backoff, the exhaustion and what isn't retried.
- **No pre-check.** Nothing in Java looks for an overlap before inserting. The insert is the check.

### 7.5 Cancellation (implemented in Step 13)

Cancelling sets `status = 'CANCELLED'`, with `cancelled_at` from the clock and `cancelled_by` the
account that cancelled, and keeps the row for history. Cancelled rows fall outside the constraints'
`WHERE` predicate, so the slot can be rebooked immediately. While a cancellation is still
uncommitted, its row's old version stays in the constraint's index: a booking of the same slot waits
for it, then goes through if the cancellation commits, and is refused if it rolls back. It's never
let through early (`ReservationConcurrencyIT` at the database, `BookingConcurrencyIT` through the
API).

| Who | Endpoint | Allowed for | Refused with |
|---|---|---|---|
| The owner | `DELETE /api/v1/reservations/{id}` | a `CONFIRMED` reservation, while now is before its start minus `studyroom.booking.cancellation-cutoff` (15 minutes) | 409 `RESERVATION_NOT_CANCELLABLE` for any other status, 409 `CANCELLATION_DEADLINE_PASSED` from the cutoff on; 404 for anyone else's reservation |
| An administrator | `DELETE /api/v1/admin/reservations/{id}?reason=...` | a `CONFIRMED` reservation that hasn't ended, even after the cutoff or once it has started, with an optional reason the owner sees | 409 `RESERVATION_NOT_CANCELLABLE` for any other status, or once it has ended (it's history) |

- **The lifecycle trigger stays the final word.** The services check the status first for a clear
  409; `reservation_status_transition_allowed` would refuse any change the lifecycle doesn't allow,
  whoever writes it.
- **Concurrent changes of one reservation** are settled by its `@Version`: the second
  `UPDATE ... WHERE version = ?` matches no row, and its request gets 409
  `OPTIMISTIC_LOCK_CONFLICT`. Of 8 cancellations of one reservation released together, exactly one
  succeeds; `BookingConcurrencyIT` also stages an administrator's uncommitted cancellation ahead of
  the owner's.
- **No other lock.** A cancellation updates one reservation row. Its foreign-key check on the
  canceller takes `FOR KEY SHARE`, which no booking lock conflicts with.
- **The owner learns who cancelled only as "an administrator"** (`cancelledBy: ADMINISTRATOR`) and
  the reason; administrators see the account id.

### 7.6 Alternatives considered

| Approach | Why it wasn't chosen |
|---|---|
| Check-then-insert in Java | Both racing transactions pass the check at READ COMMITTED |
| `SELECT ... FOR UPDATE` on the seat, instead of a constraint | Correct only if every current and future write path remembers to lock. Kept, but in front of the constraint: it queues conflicting bookings, while the constraint stays the guarantee (§7.3). |
| SERIALIZABLE isolation | Correct, but every booking path needs retry logic, and safety depends on every transaction's isolation level |
| Redis distributed lock | A lock that can expire or vanish on failover isn't a correctness guarantee |
| PostgreSQL 18 `WITHOUT OVERLAPS` keys | A temporal unique key can't carry a `WHERE status ...` predicate, so cancelled bookings would keep blocking their slot |
| Locking every seat of the room | It would serialize every booking in the room; the shared room lock plus one seat lock serializes only what conflicts |

### 7.7 How it's verified

All of these run against real PostgreSQL 18 through Testcontainers.

**At the database (Step 12).** These prove the constraints, not a booking API:

- **`ReservationTableIT`, plain SQL that bypasses Java.**
  - Overlapping reservations of one seat are refused in eight shapes: the same interval, either end,
    inside, around, and a single shared microsecond at either end. Adjacent and other times are
    accepted. The same holds for one student on two seats.
  - Only `CONFIRMED` and `CHECKED_IN` block, existing or new. Cancellation and no-show free the
    interval, and a checked-in reservation keeps blocking.
  - An update is checked like an insert.
  - All 20 status changes agree with the Java lifecycle.
  - Also covered: the foreign keys and deletions, and every column rule.
- **`ReservationRepositoryIT`, through JPA.** Valid Java objects that overlap are still refused by
  PostgreSQL, and translate to `SEAT_ALREADY_RESERVED` or `OVERLAPPING_RESERVATION`.
- **`ReservationConcurrencyIT`, committed and competing transactions:**
  - **Staged.** A conflicting insert waits for the uncommitted one ahead of it: it's refused when
    that one commits, and goes through when it rolls back. Both transactions' pre-checks find the
    seat free (§7.1). A booking racing an uncommitted cancellation waits for its outcome (§7.5).
  - **Free races of 8 transactions:** one seat and slot; one student on 8 seats; staggered,
    overlapping slots. There's exactly one winner, or a set that doesn't overlap. Every loser is
    refused by PostgreSQL with `23P01` or `40P01`, and every `23P01` overlaps a committed
    reservation. With the contested row locked first, every loser gets `23P01` (§7.3).
  - **Optimistic locking:** a stale copy, a stale detached copy, and a check-in racing a no-show.

**At the API (Step 13).** Real HTTP against the complete application, a context of its own with a
test clock (`BookingApiTest`):

- **`BookingConcurrencyIT`.** Free races of 8 requests: one seat (exactly one 201, seven 409s), one
  student on 8 seats (one 201), one student past the quota (exactly three 201s), 8 cancellations of
  one reservation (one 200); no 5xx anywhere. Staged races, fixed by a lock the test holds on a
  connection of its own and observed through `pg_stat_activity`:
  - a real deadlock, retried into a single 201 (§7.4);
  - a booking against a room deactivation, and against a seat retirement, in both orders. To stop a
    request just after it took its row locks, the test locks the whole `reservation` table
    (`ACCESS EXCLUSIVE`): the request then waits at its first statement that reads reservations,
    holding everything it locked before. Booking first: the deactivation waits, then gets 409.
    Deactivation first: the booking waits, then finds no seat (404). Nothing commits on a room or seat
    out of service;
  - two bookings of different seats inside the same room's shared lock at once;
  - a writer that inserts a conflicting row without any lock: the booking gets every lock, waits at
    its insert, and the constraint decides (409 if the writer commits, 201 if not);
  - a booking of a slot whose cancellation is uncommitted; an administrator's cancellation ahead of
    the owner's (409 from the version).
- **`BookingRulesIT`, `BookingTimeZoneIT`, `CancellationIT`, `ReservationListsIT`, `AvailabilityIT`,
  `ReservationAccessIT`, `ReservationAwareDeactivationIT`, `ReservationStatementsIT`:** every rule
  with its boundary, daylight saving, cancellation, isolation between students, availability,
  authorization, the deactivation policy, and the SQL (§13).
- **A refused booking leaves no trace.** Every row of the reservations, rooms, seats and accounts,
  with its row version (`xmin`), is the same after refusals as before, and the same student, room
  and seat book at once afterwards: no lock outlived its transaction.

**At the API under load (Step 14).** Two suites, with assertions on outcomes only, never on
timings; each race logs its tally and duration:

- **`HighConcurrencyBookingIT`, the application's own resources** (20 connections, a 5-second wait for
  one, a 2-second bound on lock waits). Every burst stays within them, so every request is decided:
  - 20, 50 and 100 students for one seat and slot: exactly one 201, every other a 409
    `SEAT_ALREADY_RESERVED`;
  - one student's 20 simultaneous bookings: of 20 seats for one slot (one 201, 19 409
    `OVERLAPPING_RESERVATION`), of 20 slots that don't overlap (three 201, 17 409
    `RESERVATION_LIMIT_REACHED`), of 20 slots that overlap in a chain (at most three succeed, none of
    them overlapping another, and each refusal's reason checked against them);
  - 50 students on 50 seats of one room: all 201; and 8 bookings of different seats seen holding the
    room's shared lock at the same moment (stopped at their first look at reservations), which shows
    that a room serializes nothing but deactivations and hours changes;
  - ten rounds of a cancellation racing 11 bookings of its slot, the canceller's own new booking among
    them: the freed slot goes to exactly one, every time;
  - ten rounds each of a room deactivation, and of a seat retirement, racing 10 bookings: either it
    comes first and alone (every booking 404), or it's refused (409) and the bookings stand. Both
    outcomes occurred in the recorded runs;
  - a shuffled burst of 100 mixed requests (bookings that collide, cancellations, availability,
    lists): no 5xx, each kind only its own answers;
  - a deadlock victim's retry: the first attempt's transaction id, read from `pg_stat_activity`
    while it waits, isn't the one that wrote the reservation (`xmin`), and PostgreSQL reports it
    aborted (`pg_xact_status`).

  After every race, `ReservationInvariants` checks the table independently of the application: no
  overlap on a seat or for a user (a self-join, not trusting the constraints), no user over the quota,
  nothing active on a retired seat, in an inactive room, or outside its room's opening hours (by
  `BookingPolicy` itself, in Java), and exactly the rows the 201s announced, so a refused request left
  nothing behind. And the application's counter of transient failures didn't move: these workloads
  caused no deadlock, which says nothing of a workload they don't cover.
- **`ConstrainedResourcesIT`, resources made scarce on purpose** (a pool of 3, a 500 ms wait, a
  5-second lock bound, one booking attempt), a context of its own (§7.11):
  - while three bookings blocked behind a held lock take every connection, the account lookup (in the
    security filters), a login and a booking each get 503 `SERVER_BUSY` with `Retry-After: 2`; the
    liveness probe stays UP; once the lock is released the blocked bookings are decided (one 201, two
    409), and the pool serves requests again;
  - a burst of 20 bookings of one seat: exactly 1 × 201, 2 × 409, 17 × 503 `SERVER_BUSY`;
  - bookings waiting for a lock held too long, on the seat or on the student's own row, give up at
    the lock bound with 503 `TEMPORARILY_UNAVAILABLE` (`55P03`, not retried), and their connections
    serve other requests while the lock is still held;
  - a deadlock victim with no attempt left: 503 `TEMPORARILY_UNAVAILABLE`, nothing written, the
    failure counted as `exhausted`.

### 7.8 Deactivating a room or seat (implemented in Step 13)

**The policy** (decided in Step 12):

- **Refuse; don't cancel.** While a room or seat has *blocking* reservations, ordinary deactivation
  is refused with a 409 business conflict and changes nothing: `ROOM_HAS_ACTIVE_RESERVATIONS` or
  `SEAT_HAS_ACTIVE_RESERVATIONS`.
  - Blocking means `CONFIRMED` or `CHECKED_IN` with `end_time > now`: ongoing or upcoming. A
    reservation stops blocking at the very instant it ends.
  - History (completed, cancelled, no-show) doesn't block.
  - Nor do stale active rows whose time has passed, before the lifecycle job settles them (§8.2).
  - For a room, the reservations of every one of its seats count, retired seats included.
- **Students' reservations are never cancelled silently.** An administrator cancels them on purpose
  first, each one visibly (`cancelled_by` and a reason), through `/api/v1/admin/reservations`. A
  separate "close and cancel" operation could do this in one step later; ordinary deactivation never
  does.
- **Reactivating**, and every other change of a room or seat, needs no check.

**The implementation.** `RoomAdministrationService.changeRoomStatus` (to inactive) and `updateSeat`
(with `active: false`):

1. lock the row `FOR NO KEY UPDATE` (`RoomRepository.lockForUpdate`, `SeatRepository.lockForUpdate`,
   native SQL), instead of a plain read;
2. check the request's version, as for every administrative update (a stale one is reported
   first);
3. ask `ActiveReservations.existForRoom(roomId, now)` or `existForSeat(seatId, now)`, and refuse with
   409 if a reservation blocks;
4. change the row, flush, commit.

`AdminQueriesIT` pins the statements in that order. A deactivation of a room that's already
inactive changes nothing and looks at nothing.

**Coordination.** A booking and a deactivation are a write skew: each reads what the other writes.
The booking reads `active`, and the deactivation reads the reservations. So neither a constraint
nor optimistic locking can catch the conflict, and at READ COMMITTED both could commit. Row locks
make the two meet:

| Who locks first | What happens |
|---|---|
| The booking (room `FOR SHARE`, seat `FOR NO KEY UPDATE`, §7.3) | The deactivation's lock waits until the booking commits. Its next query runs on a new snapshot, sees the new reservation, and the deactivation is refused with 409. |
| The deactivation (`FOR NO KEY UPDATE` on the room or the seat) | The booking's lock waits until the deactivation commits, then reads the row as committed: `active = false`, so the booking finds no bookable seat (404). If the deactivation was refused and rolled back instead, the booking goes ahead. |

- **Lock first, then look.** The deactivation takes its lock *before* it looks for reservations. If
  it checked first and locked or updated afterwards, a booking could commit in between.
- **Why `FOR NO KEY UPDATE` and not `FOR UPDATE`:** it conflicts with the booking's `FOR SHARE` and
  `FOR NO KEY UPDATE`, which is all that's needed, and it's the lock the deactivation's own `UPDATE`
  takes anyway.
- **Bookings don't block each other.** Bookings of different seats share the room row's lock, so
  they don't wait for one another.
- **No module cycle.** The room module declares `ActiveReservations`; the reservation module
  implements it (`ActiveReservationsQuery`), from the exclusion constraints' GiST indexes: one probe
  for a seat, one per seat for a room. It's `MANDATORY`: it answers only inside the deactivation's
  transaction, after the lock.

### 7.9 Lock order across operations (Step 13)

| Operation | Rows it locks, in this order | Then |
|---|---|---|
| Booking | the caller's `app_user` `FOR NO KEY UPDATE` → the room `FOR SHARE` → the seat `FOR NO KEY UPDATE` | reads reservations (the quota), inserts one |
| Room deactivation | the room `FOR NO KEY UPDATE` | reads reservations, updates the room |
| Seat retirement | the seat `FOR NO KEY UPDATE` | reads reservations, updates the seat |
| Opening-hours change (Step 14) | the room `FOR NO KEY UPDATE` | counts the reservations the new hours would leave out, updates the room |
| Any other change of a room or seat | the row, by its own `UPDATE` | nothing else locked |
| Cancellation (owner or administrator) | the reservation, by its own `UPDATE` | the canceller's `app_user` `FOR KEY SHARE` (the foreign key), which nothing here conflicts with |
| Check-in (Step 15) | the reservation, by its own `UPDATE` | nothing else locked |
| A lifecycle batch (Step 15) | up to `batch-size` reservations, `FOR UPDATE SKIP LOCKED`: it never waits for a lock, it passes over the row | updates them; nothing else locked |
| Disabling an account, changing its role | the `app_user` row, by its own `UPDATE` | nothing else locked |

**Why no two of these deadlock.** A booking takes one row of each kind, always in the order account,
room, seat; every other operation locks a single row and then only reads, or locks nothing more. So
whatever a waiting operation holds, the one it waits for never needs (the lifecycle job never waits
at all): a cycle would need some
operation to wait for a lock of an earlier kind than one it holds, and none does. The one remaining
wait is the exclusion constraint's own, an insert waiting for an uncommitted conflicting row. A
conflicting booking would need the same seat or the same student's lock, which the inserting booking
holds, so that wait can only be on a writer outside this protocol (such as raw SQL). A deadlock is
therefore possible only with such a writer, and then the booking is retried (§7.4).

**Bounded waits** (Step 14). A booking's waits for any of these locks, or at the exclusion constraint,
end after `studyroom.booking.lock-timeout` (2 s) with `55P03` and a 503 (§7.11). The other operations'
waits aren't bounded: they're short, administrative and rare, and the bookings they wait for are
bounded themselves.

### 7.10 Opening-hours changes (implemented in Step 14)

**The rule.** New opening hours must still hold every *blocking* reservation of the room (confirmed or
checked in, not ended, §7.8), by the rule a booking is checked with (`BookingPolicy.checkOpeningHours`):
start and end on one local date of the library's time zone, the start at or after the opening time,
the end at or before the closing time, both inclusive. Otherwise the whole request is refused with 409
`OPENING_HOURS_CONFLICT`, saying how many reservations are in the way, and nothing changes: neither the
hours nor any other field sent with them. Reservations are never cancelled or moved to make room.

- **A reservation under way counts whole.** One from 08:00 to 10:00, at 09:00, keeps an opening time of
  08:30 from taking effect until it ends, although its first half is past. The simple reading,
  "after the change, every blocking reservation fits the hours", is easier to state and to check than
  one that splits a reservation at "now".
- **History doesn't block**, nor does a stale `CONFIRMED` row whose end has passed, exactly as for
  deactivation. Every seat of the room counts, retired ones included.
- **Unchanged hours check nothing**, and any change that keeps the reservations is applied, longer
  hours included.

**The implementation.** `RoomAdministrationService.updateRoom`, when the request carries opening hours:

1. lock the room `FOR NO KEY UPDATE` (`RoomRepository.lockForUpdate`), *before* loading it, which also
   loads it: an entity loaded earlier would keep the state it was read with;
2. check the request's version;
3. if the hours differ, ask `ActiveReservations.countOutsideOpeningHours(roomId, opensAt, closesAt,
   now)`, the room module's port, and refuse with 409 if the count isn't zero;
4. apply every field, flush, commit.

A request without opening hours takes no lock and reads no reservation, as before (`AdminQueriesIT`
pins both statement sequences). The count is one native query (`ReservationRepository
.NOT_ENDED_IN_ROOM_OUTSIDE_HOURS`): the room's seats, the seat GiST index of
`reservation_seat_no_overlap` for each, then the booking rule in SQL with `AT TIME ZONE` and the zone's
name, which applies its daylight-saving rules. `ReservationQueryPlansIT` checks that the index serves
it and that the zone decides the answer.

**Coordination with bookings** is the deactivation's (§7.8): the hours are read by the booking from the
room's row under its `FOR SHARE` lock, and the change takes `FOR NO KEY UPDATE` on the same row before
it counts. A booking that holds the room first commits before the count runs, on a new snapshot, and
is counted; a booking that comes later waits, then reads the row as committed, with the new hours, and
is checked against them (400 `OUTSIDE_OPENING_HOURS`). `OpeningHoursChangeIT` stages both orders, and
races the change against 10 bookings in ten rounds: either the change came first and every booking was
refused, or a booking came first and the change was refused; both happened.

**Daylight saving.** The rule reads local times, never instants or a fixed offset. On the night the
clocks go forward, a reservation from 01:00 to 03:00 lasts one hour and fits hours of 01:00 to 03:00
exactly; a fixed offset of -08:00 would read its end as 02:00, one of -07:00 its start as 02:00. On the
night they go back, a reservation from the second 01:00 (-08:00) starts at local 01:00, so an opening at
01:30 leaves it out, which a comparison of instants (01:30 at -07:00 is earlier) would miss.
`OpeningHoursChangeIT` covers both nights, found from the zone's rules. The JVM and PostgreSQL apply
the zone from their own time-zone databases, which must agree (§18).

### 7.11 Resource limits: the connection pool, lock waits, and 409 versus 503 (Step 14)

**What a request can run out of.** A database connection from the pool (HikariCP, 20 connections, a
5-second wait), and patience for a lock. Neither is a business outcome, so neither may ever become a
409, which claims a decision; and the client must be able to tell "try again shortly" from "the server
is broken".

| Situation | Answer | Retried by the server | Why |
|---|---|---|---|
| The seat or the student is taken; a rule refuses | 409, or 400 | No | Decided: the same request fails the same way again |
| A deadlock or serialization failure (`40P01`, `40001`) | the booking is retried in a new transaction (§7.4); 503 `TEMPORARILY_UNAVAILABLE` once 3 attempts have failed | Yes, bookings | Not decided; PostgreSQL rolled everything back |
| A lock waited for longer than the booking's bound (`55P03`) | 503 `TEMPORARILY_UNAVAILABLE`, `Retry-After: 1` | No | Whatever holds the lock may hold it longer; the connection goes back to the pool |
| No connection free within the pool's wait | 503 `SERVER_BUSY`, `Retry-After: 2` | No | Waiting again at once would prolong the overload |
| The database can't be reached | 500 `INTERNAL_SERVER_ERROR` | No | The server is broken, not busy; the readiness probe reports it |

**Pool exhaustion, recognized precisely.** When its wait times out, HikariCP throws
`SQLTransientConnectionException`, whether the pool was busy or the database was down; the difference
is what it carries. An exhausted pool had no failure to report: no cause, no next exception, no
SQLSTATE. A pool that couldn't open connections attaches its last failure (the driver's
`PSQLException`, `08001` for a refused connection) as both. `ConnectionPoolExhaustion` reads exactly
that, wherever the exception sits in the cause chain (Spring wraps it in a
`CannotCreateTransactionException` or `CannotGetJdbcConnectionException`, Hibernate in a
`JDBCConnectionException`, Spring Security in an `InternalAuthenticationServiceException`), never the
message, which names the pool and its counts. In this application only HikariCP creates that exception
type (checked against the jars of the driver, Hibernate and Spring). `ConnectionPoolExhaustionTest`
proves both shapes on real pools: one of a single connection that's borrowed, and one whose database
refuses every connection.

It's answered in the two places a request can ask for a connection:

- **in the security filters**, by the account lookup of every authenticated request (§10.6):
  `ProblemAuthenticationFailureHandler` writes the 503, no `WWW-Authenticate` challenge (the token is
  fine), where an outage still gets the 500 of Step 6.1 (`DatabaseOutageIT`, unchanged);
- **anywhere after them**: `GlobalExceptionHandler`'s catch-all checks for it before treating an
  exception as unexpected, logs one line at WARN without a stack trace (the pool's own metrics tell
  the rest), and answers 503.

Nothing was changed when it's answered: the connection is what every write needs first, and no
endpoint writes in one transaction and then opens another. A database that hangs instead of refusing
looks like an exhausted pool until the driver's own connect timeout fails (10 s): its first requests
get the 503, later ones the 500.

**Bounded lock waits.** Without a bound, a lock held for long (a stalled transaction, someone's open
`psql` session holding a seat's row) holds one pooled connection per booking waiting behind it, until
none is left for any request, and every endpoint fails with 503 while the lock lasts.
`studyroom.booking.lock-timeout` (2 s) is PostgreSQL's `lock_timeout` for the booking's transaction:
every wait for a row lock, or at the exclusion constraint, that lasts longer fails with `55P03`, and the
connection goes back to the pool while the lock is still held (`ConstrainedResourcesIT`).

- **Where it's set.** In the booking's first statement, the student's row lock:
  `... WHERE id = :id AND set_config('lock_timeout', :bound, true) IS NOT NULL FOR NO KEY UPDATE`
  (`UserRepository.lockStatusByIdBoundingLockWaits`). `set_config(..., true)` is `SET LOCAL`: it ends
  with the transaction, so a pooled connection never carries it into another. It's in the `WHERE`
  clause because PostgreSQL evaluates that before it locks a row (it locks only rows that pass), so the
  bound applies to this lock's wait too, which `ConstrainedResourcesIT` checks by holding the student's
  row. A separate `SET` statement did the same at the cost of a round trip, measured at about 5% of
  the booking's throughput (§7.12), so it was folded in.
- **Why only bookings.** A connection-wide setting (the driver's `options`) would bound Flyway's
  migrations and the database-level race tests of Step 12 as well, which wait for seconds on purpose.
  Bookings are where contention is expected; administrative operations wait only behind bookings,
  which are bounded.
- **The value.** Above PostgreSQL's `deadlock_timeout` (1 s), so a deadlock is detected, and retried,
  before the wait times out; below the pool's wait (5 s), so requests waiting for a connection get one
  back before they give up themselves. Under load, the longest average lock wait measured, 100 students
  on one seat, was about 50 ms (§7.12). `0` removes the bound and its cost, which the benchmarks use
  for the comparison.

**The pool's size** became 20, from 10, by measurement (§7.12): on the reference machine, 20
connections served about 29% more uncontended bookings and cancellations per second than 10, with
shorter tails, and decided a contended seat at the same rate; 40 gained only on uncontended bookings,
while the contended seat got 11% slower and the tails longer. A connection spends most of its time waiting for the application between
statements, so more connections overlap more transactions, until most of them wait for each other's
locks. The size is per application instance: across instances, the sum must stay well below
PostgreSQL's `max_connections` (100 by default).

### 7.12 Measured behavior (Step 14)

Measured on one development laptop, the same way for every configuration: these numbers compare
configurations and show where the time goes. None of them is a production capacity figure.

**Method** (`benchmarks/README.md`). k6 1.8.2 workloads against the packaged application (the `dev`
profile, default JVM settings, Java 21.0.13) and the development PostgreSQL 18.6, with PostgreSQL's
defaults (`synchronous_commit` on, `fdatasync`, `shared_buffers` 128 MB, `max_connections` 100). One
machine runs everything: an AMD Ryzen 7 5800U (8 cores, 16 threads), 15.3 GB, an NVMe SSD, Windows 10
on the High performance plan, and Docker Desktop's WSL2 VM (16 vCPUs, 7.4 GiB) for PostgreSQL, so every
round trip crosses into the VM. Each configuration: a 15-second warm-up run, then three 30-second runs
11 seconds apart; medians, the range in brackets. The data is temporary, created through the API and
deleted afterwards, every other row verified unchanged. **In every measured run** of every workload,
pool size and variant (126 runs): no 5xx, no network error, no unexpected 4xx, no transient
database failure, no pool timeout; and PostgreSQL's deadlock counter for the database stayed at 0.

**The workloads with the default pool of 20** (`benchmarks/results/2026-11-12-full-pool20`;
latencies of every measured request, in ms):

| Workload | VUs | Requests/s | 2xx and 409 per run | p50 | p95 | p99 |
|---|---|---|---|---|---|---|
| Single seat: every VU books one seat; whoever gets it cancels at once | 20 | 301.6 [284.5-306.4] | 4,654 and 4,394 | 82.5 | 102.3 | 124.4 |
| | 50 | 320.7 [298.4-331.5] | 582 and 9,040 | 155.0 | 189.9 | 210.9 |
| | 100 | 326.2 [326.0-334.2] | 244 and 9,541 | 305.0 | 354.4 | 395.5 |
| Independent seats: each VU books its own seat, then cancels | 10 | 593.5 [569.7-614.3] | 17,806 and 0 | 16.0 | 23.0 | 29.0 |
| | 50 | 854.9 [796.9-883.1] | 25,648 and 0 | 57.0 | 80.0 | 97.0 |
| | 100 | 855.3 [810.4-867.7] | 25,658 and 0 | 114.2 | 170.8 | 209.0 |
| Booking and cancellation: 10 seats, 6 slots, random | 50 | 796.4 [710.0-809.2] | 17,392 and 6,485 | 42.0 | 66.0 | 81.0 |
| Availability: 100 seats, random intervals | 50 | 1,050.8 [1,034.4-1,079.0] | 31,525 and 0 | 46.0 | 65.9 | 82.0 |
| Moderate traffic: sessions with 0.5-1.5 s of think time | 30 | 32.1 [31.5-32.2] | 959 and 3 | 8.4 | 12.4 | 27.0 |

- **Uncontended bookings saturate at about 850 requests per second** from 50 VUs on; beyond that,
  only the wait for a connection grows (46 ms at 100 VUs). Below saturation a request takes about
  16 ms, and with think time 8 ms.
- **A contended seat is decided at a nearly constant rate** whatever the crowd (300 to 330 requests
  per second, nearly all 409s): every attempt passes the one seat's row lock in turn.
- **Where a connection's time goes** (`pg_stat_activity`, sampled every 100 ms). Independent seats at
  100 VUs: of 16 busy connections, 64% of the time waiting for the application between statements
  (`idle in transaction`: the JVM's work and the round trip into the VM), 23% writing and flushing the
  WAL (commit durability), 9% on the CPU. PostgreSQL itself isn't the limit; the time between
  statements is. Single seat at 100 VUs: 87% waiting for the seat's lock, by design. By Little's law,
  16.7 waiting connections at about 320 bookings per second is an average lock wait of about 50 ms
  (about 20 ms with the pool of 10), forty times shorter than the lock bound of 2 s.

**The pool's size** (`benchmarks/results/2026-11-12-pools`, one session, so the comparison isn't
blurred by drift between sessions; requests per second, p95 in ms):

| Workload | Pool 5 | Pool 10 | Pool 20 | Pool 40 |
|---|---|---|---|---|
| Independent seats, 100 VUs | 463.6 [451.1-474.9], 255 | 675.5 [639.7-708.3], 185 | 874.3 [840.3-940.1], 172 | 1,021.9 [925.3-1,097.7], 155 |
| Booking and cancellation, 50 VUs | 429.4 [428.9-444.6], 122 | 672.0 [660.6-678.4], 74 | 865.9 [830.9-866.3], 60 | 870.5 [842.2-890.9], 77 |
| Single seat, 100 VUs | 352.6 [344.5-355.3], 326 | 353.4 [322.2-355.8], 321 | 354.3 [337.0-356.2], 322 | 314.7 [291.4-318.7], 377 |
| the same: successful bookings per run | 109 | 116 | 133 | 161 |

- **20 instead of 10: +29%** on uncontended and mixed work, ranges apart, with shorter tails there,
  and the contended seat decided at the same rate and handed on more often. Connections spend most of
  their time waiting for the application, so more of them overlap more transactions; the WAL's group
  commit shares each flush among more of them.
- **40 instead of 20** gains only on uncontended bookings (+17%, with the widest ranges), not on the
  mixed workload, whose p99 rose from 73 to 103 ms; and the contended seat got 11% slower with a p95 of
  377 ms: 37 of the 40 connections waited for its lock. The failed booking's own work between its
  refused insert and its rollback is part of the seat's critical section, and it slows when the
  application runs more requests at once.
- So the default became **20** (it was 10). Across separate sessions, the full runs at 10 and at 20
  agree on uncontended bookings (+20% to +23%; availability +11%); their contended runs differ by 6%
  to 9% the other way,
  as much as independent seats at 10 VUs differ (6.5%), where the pool can't matter at all: the spread
  between sessions, not an effect. The same session showed none.

**The lock-wait bound's cost** (`benchmarks/results/2026-11-12-lock-timeout`: two sessions, each
comparing two builds back to back; independent seats at 100 VUs, pool 10):

| Session | The bound | Requests/s | Connection held, mean |
|---|---|---|---|
| 1 | set by a statement of its own | 651.3 [649.3-660.5] | 7.16 ms |
| 1 | none | 684.5 [680.3-698.9] | 6.78 ms |
| 2 | set by the account lock's statement (committed) | 676.3 [664.4-676.9] | 6.88 ms |
| 2 | none | 678.7 [677.7-692.9] | 6.85 ms |

A statement of its own cost a round trip, 0.38 ms of every booking's connection, and about 5% of the
throughput while the pool was saturated; folded into the first lock's statement (§7.11), the bound
costs nothing measurable. The contended and mixed workloads vary between sessions by more than this
effect, so nothing is read from them.

**Changed because of these measurements:** the pool's size (10 to 20), and where the lock bound is set.
**Considered and left as it is:**

- **The commit's flush to disk** (a quarter of a busy connection's time): that's durability, not
  waste, and group commit already spreads it as concurrency rises.
- **The per-request account lookup,** one of the two connection checkouts of every authenticated
  request: a primary-key read that makes authorization follow the database (§10.6).
- **The booking's statements:** five round trips, each needed. Merging the room's and the seat's locks
  into one statement would leave their order to the join's plan (§7.9).
- **Failing faster at a taken seat** with a look before the insert: the same number of round trips
  under the seat's lock, and the constraint must stay the only judge (§7.3).
- **Slow queries:** every query of these workloads is served by its index (`ReservationQueryPlansIT`),
  and none showed up slow. A connection's whole hold, every statement and the application's work
  between them, averaged 3 to 15 ms per run with the pool of 10 (up to 34 ms with 20, for bookings
  queuing at the contended seat).
- **Retries:** none was needed in any run.

**What these numbers don't say.** One machine runs the load, the application and the database's VM,
so they compete for its CPU, and the VM boundary lengthens every round trip. A database on a host of
its own, several application instances, or a real network between them would change the throughput
and the best pool size; `run-benchmarks.ps1 -Plan pool` repeats the comparison anywhere. Contended
workloads vary by 5% to 8% between sessions, and no effect smaller than a workload's spread is
claimed.

## 8. Reservation lifecycle

A booking creates a `CONFIRMED` reservation (Step 13). Four changes follow from there, and the
database allows no others (Step 12, §6.4): its owner checks in; its owner or an administrator cancels
it (§7.5); or, once its check-in window has closed, the lifecycle job records it as a no-show. A
checked-in reservation is completed by the job when it ends. Check-in and the job are Step 15.

```text
CONFIRMED ──check-in by the owner, 15 min before to 15 min after the start──▶ CHECKED_IN ──its end (job)──▶ COMPLETED
    │
    ├──not checked in to by 15 min after the start (job)──▶ NO_SHOW
    │
    └──cancel: by the owner before the cutoff, or an administrator before the end──▶ CANCELLED
```

| Status | Meaning | Blocks its seat and its owner's time |
|---|---|---|
| `CONFIRMED` | Reserved, not checked in: upcoming, or begun without a check-in yet | Yes |
| `CHECKED_IN` | The owner checked in and is using the seat | Yes |
| `COMPLETED` | A checked-in reservation that has ended. History. | No |
| `CANCELLED` | Cancelled before check-in. History; its interval is free again at once. | No |
| `NO_SHOW` | Not checked in in time. History; what's left of its interval is free again at once, for anyone, its former owner included. | No |

- **Exactly four changes, and the last three statuses are final.** `ReservationStatus.canChangeTo`
  and the trigger `reservation_status_transition_allowed` agree on all 20 possible changes
  (`ReservationTableIT`). No writer can revive a cancelled or no-show reservation or rewrite history.
- **A checked-in reservation isn't cancelled.** Ending one early is completing it, which the lifecycle
  allows. An earlier draft let administrators cancel checked-in reservations; the lifecycle of
  Step 12 doesn't, and allowing it would take a migration of the trigger and the CHECK constraints.
- **When is a booking rule** (`BookingPolicy`, `studyroom.booking.*`, checked at startup): the
  library's time zone, 30-minute slots, a 4-hour maximum, a 7-day horizon, at most 3 reservations that
  haven't ended per user, a 15-minute cancellation cutoff, the check-in window (15 minutes either side
  of the start) and the retry settings (§11.10). None of them is in the schema, so they change without
  a migration. How the job runs is a setting of its own, `studyroom.lifecycle.*` (§8.2).

### 8.1 Check-in (implemented in Step 15)

`POST /api/v1/reservations/{id}/check-in`, without a body, for the owner only
(`ReservationService.checkInOwn`).

- **When.** From the start minus `check-in.opens-before` to the start plus `check-in.closes-after`,
  both instants included, and only before the end. With the defaults, a reservation from 10:00 to
  12:00 can be checked in to from 09:45:00 to 10:15:00 exactly. A microsecond earlier is 409
  `CHECK_IN_TOO_EARLY`, a microsecond later 409 `CHECK_IN_TOO_LATE`, and so is any instant from the
  end on, with a detail of its own ("The reservation ended at ..."). A detail gives the boundary in
  the library's local time with its offset, `2026-11-11 09:45 -08:00 (America/Los_Angeles)`, because
  on the night the clocks go back a local time happens twice.
- **Elapsed time, compared as instants.** The window is arithmetic on the start instant, never on the
  wall clock. On the night the clocks go forward, a reservation at 03:00 PDT opens for check-in at
  01:45 PST, fifteen real minutes earlier; on the night they go back, one at the second 01:00 (PST)
  opens at the first 01:45 (PDT) (`BookingPolicyTest`, `CheckInIT`). The library's zone only formats
  the details. "Now" is the injected `Clock`; the server's default zone is never consulted (the tests
  run in America/New_York).
- **Only a `CONFIRMED` reservation,** checked before the window: a second check-in, or a check-in of
  a cancelled, completed or no-show reservation, is 409 `INVALID_STATUS_TRANSITION` ("Reservation 42
  is CHECKED_IN: only a confirmed reservation can be checked in to."), even at an instant its window
  would have allowed. Another user's reservation, or an unknown id, is 404, and a disabled account's
  token 401, as everywhere (§10.6).
- **What changes:** `status`, `checked_in_at` (the clock's instant, in microseconds), `updated_at` and
  `version`; nothing else. The owner, the seat and the interval stay, and the reservation goes on
  blocking its seat and its owner's time until it ends. The response is the `ReservationResponse`,
  with the new `version`.
- **One read-write transaction, optimistic locking,** as for a cancellation: the reservation is read
  (scoped to the caller), checked, changed and flushed, so its `UPDATE ... WHERE id = ? AND
  version = ?` runs before the response is built. If anything changed the row since it was read, the
  job's no-show, an administrator's cancellation or a second check-in, that `UPDATE` matches nothing:
  409 `OPTIMISTIC_LOCK_CONFLICT`, and nothing changed. Asked again, the client gets the precise answer,
  such as `INVALID_STATUS_TRANSITION` for a reservation that has become a no-show. No lock is taken
  before the update, so a check-in waits only behind a transaction changing the same reservation.
- **The owner's cancellation and check-in never overlap:** with the defaults, cancellations close and
  check-in opens at the same instant, 15 minutes before the start (`CheckInIT`). Only an
  administrator's cancellation can race a check-in, and the version settles it (§8.4).
- Logged at debug level only: a check-in is the normal course of a reservation.

### 8.2 The lifecycle job (implemented in Step 15)

`ReservationLifecycle`, run by `ReservationLifecycleScheduler` (Spring's `@Scheduled`, with a fixed
delay). At the run's instant, now:

| Change | Due when | Boundary |
|---|---|---|
| `CONFIRMED` → `NO_SHOW` | its check-in window has closed: start + `check-in.closes-after` < now | exclusive: at 10:15:00 exactly the owner may still check in; from 10:15:00.000001 it's a no-show |
| `CHECKED_IN` → `COMPLETED` | it has ended: end ≤ now | inclusive: at its end, which the interval excludes |

Both are conditions on instants, whatever happened before. A reservation that became due while the
application was down is due at the first run after it, a no-show even if it ended days ago, so a run
after downtime catches up at once, with no state of its own to recover.

**A batch is one statement in a short transaction of its own.** For the no-shows:

```sql
WITH due AS MATERIALIZED (
    SELECT id FROM reservation
    WHERE status = 'CONFIRMED'
      AND tstzrange(start_time, end_time, '[)') && tstzrange(NULL, :cutoff, '[)')   -- start < now - closes-after
      AND NOT (id = ANY (:excluded))
    LIMIT :limit                                                                     -- the batch size, 100
    FOR UPDATE SKIP LOCKED)
UPDATE reservation AS r
SET status = 'NO_SHOW', updated_at = :now, version = r.version + 1
FROM due
WHERE r.id = due.id AND r.status = 'CONFIRMED'
RETURNING (SELECT seat.room_id FROM seat WHERE seat.id = r.seat_id) AS room_id   -- Step 16
```

The completions' batch is the same with `CHECKED_IN`, `COMPLETED`, and
`tstzrange(start_time, end_time, '[)') << tstzrange(:now, NULL, '[)')`: the reservation lies wholly
before now, so its end is at or before now. A run records the no-shows, then the completions, batch
after batch while one comes back full.

- **Nothing in memory, nothing held between batches.** PostgreSQL selects, locks and changes the rows,
  and returns one row per change, with the room of its seat (Step 16; a seat never changes rooms); no
  entity is loaded. The batch announces those rooms once, as `SeatOccupancyChanged`, inside its
  transaction, and the availability cache invalidates them after the batch has committed (§9.2); a
  batch that rolls back announces nothing, and Redis is never needed for a change to commit. Each batch
  commits on its own (`REQUIRES_NEW`, with a
  30-second timeout no batch comes near), so a backlog of thousands is many short transactions, each
  holding at most 100 row locks for a few milliseconds, and no connection is held between batches or
  between runs. In `ReservationLifecycleIT`, a backlog of 250 of each kind is committed by three
  transactions each (the rows' `xmin`).
- **Exactly once, whoever else runs.** `FOR UPDATE SKIP LOCKED` locks the batch's rows and passes over
  every row another transaction holds, without waiting: another instance's batch, a check-in or a
  cancellation in progress. Instances share the work and never take the same row, and a run can't
  wait or deadlock. A row changed and committed after the statement's snapshot is read again in its
  latest version before it's locked (READ COMMITTED's re-check), so a reservation checked in a moment
  earlier is no longer `CONFIRMED` and drops out. The `UPDATE` names the status again, and the trigger
  would refuse any other change anyway. `MATERIALIZED` makes the locking subquery run exactly once.
- **Consistent with optimistic locking and auditing.** Every change increments `version` and sets
  `updated_at` to the run's instant (in microseconds, as JPA auditing writes it), exactly as a change
  through JPA would, so a request that read the reservation before gets 409 `OPTIMISTIC_LOCK_CONFLICT`
  (§8.1). `checked_in_at`, the owner, the seat and the interval are never touched: a completion keeps
  its check-in time.
- **Idempotent.** A settled reservation has a final status, which no condition selects again: another
  run at the same instant, or at any later one, changes nothing.
- **One refused row doesn't hold up the rest.** A batch the database refuses is rolled back whole, and
  the job changes the rows it would have taken one by one, each in a transaction of its own, by
  primary key, under the same conditions and with `SKIP LOCKED`. A row refused again is logged at WARN
  with its id, the SQLSTATE and the constraint (never its values), counted as failed, left as it was,
  and excluded for the rest of the run (`:excluded`); the next run tries it again. What could refuse
  one: a rule a later migration adds, or `updated_at >= created_at` for a row another instance created
  with a clock ahead of this one's (`ReservationLifecycleIT` stages exactly that). A failure that isn't
  about a row, such as no connection, ends that run's transition and is logged once.

**No index of its own,** the question V3 left to this step. The conditions are written for the
exclusion constraints' partial GiST indexes: the statuses as literals, so PostgreSQL can prove the rows
lie in the indexes (`WHERE status IN ('CONFIRMED', 'CHECKED_IN')`), and the constraints' own range
expression with a range operator. `ReservationQueryPlansIT` reads the plan of every statement on 2,000
rows of history and 3,360 active reservations: each one is served by a GiST index, never by a
sequential scan or a B-tree (the one-by-one fallback, by the primary key). Those indexes hold active
reservations only, so a run reads at most what the booking horizon holds however long history grows,
while a new index would cost every booking and every change its upkeep. The condition is on the
indexes' second column, so a run reads the active part of an index rather than a narrow range of it:
at a library's scale (120 seats, 7 days ahead), a few thousand entries at most. If active reservations
ever numbered hundreds of thousands, a partial B-tree index on `start_time WHERE status = 'CONFIRMED'`,
in a new migration, would make the no-show scan proportional to what's due.

**Scheduling.** `@Scheduled(fixedDelayString = "${studyroom.lifecycle.interval}")` counts from the end
of one run to the start of the next, so one instance's runs never overlap, and a long run delays the
next instead of piling up. The first run starts with the application. Every instance with
`studyroom.lifecycle.enabled` runs the job, and they share the work; switching it off on all but one
instance is just as correct. Off, nothing is scheduled at all, because `@EnableScheduling` sits in a
configuration that exists only when it's on (`LifecycleConfigTest`). The tests switch it off
(`src/test/resources/config/application.yml`) and call `ReservationLifecycle.run(Instant)` at the
instants they choose. On shutdown, a run in progress gets 10 seconds to finish
(`spring.task.scheduling.shutdown`), and a batch cut short is rolled back whole.

| Setting | Default | Range |
|---|---|---|
| `studyroom.booking.check-in.opens-before` | `15m` | whole minutes, 0 to a day |
| `studyroom.booking.check-in.closes-after` | `15m` | whole minutes, 0 to one slot, so the window never outlasts the shortest reservation; the two can't both be 0 |
| `studyroom.lifecycle.enabled` | `true` | |
| `studyroom.lifecycle.interval` | `1m` | 1 second to 1 hour: how long a seat nobody checked in to can stay blocked after its window has closed, and how long a reservation that has ended still shows as `CHECKED_IN` |
| `studyroom.lifecycle.batch-size` | `100` | 1 to 1,000 |

**Observability.** One INFO line per run that recorded, skipped or failed anything, never one per
reservation: `Reservation lifecycle at 2026-11-11T20:00:00Z: no-shows recorded 1, completions recorded
1, skipped 0 (held by another transaction), failed 0, in 5 ms`. A run with nothing to do logs at debug
level only. "Skipped" counts the reservations still due when the run ended: another transaction held
them as the run passed, and that transaction, or the next run, settles them. The counts also go to the
Micrometer counter `studyroom.lifecycle.reservations` (tags `transition`, `no-show` or `completion`, and
`outcome`, `processed`, `skipped` or `failed`), and each run's duration to the timer
`studyroom.lifecycle.runs`. The INFO line names no reservation, account or value.

No notifications, and no penalties: a no-show is recorded, and that's all.

### 8.3 What the changes mean for the booking rules

- **`NO_SHOW` and `COMPLETED` block nothing.** The exclusion constraints, the quota, availability, the
  deactivation checks and the opening-hours check count only `CONFIRMED` and `CHECKED_IN`. What's left
  of a no-show's time is free for anyone, its former owner included, and its owner's quota is back
  (`ReservationLifecycleIT`).
- **Until the job has run, PostgreSQL still decides.** A confirmed reservation whose window has closed
  keeps its seat and counts toward its owner's quota until the job records it, at most one interval
  later: the exclusion constraint counts it, and nothing in Java second-guesses the constraint.
- **`CHECKED_IN` counts until it ends,** even before the job completes it: a reservation that has ended
  never counts toward the quota or blocks a deactivation, whatever its status (Step 13).
- **History stays.** Completed and no-show reservations appear in their owner's list and history and in
  the administrators' search, with their status, `updatedAt` (the job's instant) and `version`; a
  completion keeps its `checkedInAt`.

### 8.4 Races (Step 15)

`LifecycleConcurrencyIT` stages each race first: a transaction of the test's own holds the reservation,
and `pg_stat_activity` shows the request under test blocked exactly there. Then free rounds, released
by a latch. No sleeps.

| Race | Outcome |
|---|---|
| A. A check-in against the no-show | The job's batch holds the row: the check-in's `UPDATE` waits for it, then matches nothing (409 `OPTIMISTIC_LOCK_CONFLICT`), and asked again it's `INVALID_STATUS_TRANSITION`. The check-in holds the row: the job passes over it at once (skipped), and the check-in stands. Free rounds, a check-in at the window's last instant against the job a microsecond later: never both, the version always 1. |
| B. Two check-ins at once | Both blocked at the row, then released: one 200, one 409 `OPTIMISTIC_LOCK_CONFLICT`. Eight at once, five rounds: exactly one 200 each time. |
| C. Two instances on the same reservations | One instance's uncommitted batch holds 4 of 10: the other records the 6 others and reports 4 skipped, and all 10 change once. Four instances at once on 300: they split them, the counts add up to 300, every version is 1. |
| D. A completion while another transaction holds the row | Passed over and reported skipped; the next run completes it, once: version 2, never 3. |
| E. A cancellation against a check-in | The owner's can't race their own (§8.1). An administrator's and the owner's, both blocked at the row: one 200, one 409 `OPTIMISTIC_LOCK_CONFLICT`, and the row has exactly the winner's columns. Free rounds: one winner each time, the loser 409 `OPTIMISTIC_LOCK_CONFLICT`, `RESERVATION_NOT_CANCELLABLE` or `INVALID_STATUS_TRANSITION`. |
| F. A restart after missed runs | Two days of reservations and no run until two days later: one run, in batches of 3, records 10 no-shows and 2 completions, each changed once, at the run's instant (`ReservationLifecycleIT`). |
| G. A batch of due and other rows | Due no-shows and completions change. Confirmed reservations inside or before their window, a checked-in one under way or ending a microsecond later, and every final status stay exactly as they were (`ReservationLifecycleIT`, batches of 2). |

In the free rounds of A, the job, running in-process, reached the row before the check-in's HTTP request
every time; the staged races are what prove the other orders.

## 9. Availability and caching

### 9.1 Free seats for an interval (implemented in Step 13)

- **The query:** `GET /api/v1/rooms/{id}/availability` with `startTime` and `endTime`. The
  `availability` module composes the room module's view of the room (`BookableSeats.findBookableRoom`:
  the active room, then its active seats) with the reservation module's (`SeatOccupancy`: the ids of
  the room's seats with an active reservation overlapping `[startTime, endTime)`). Three queries
  however many seats or reservations, in `AvailabilityQuery`'s read-only transaction; the last probes
  the seat GiST index once per seat of the room, and only ids leave the database. The subtraction
  happens in Java, over one room's seats.
  - **The interval must be bookable:** the same rules as a booking (grid, duration, past, horizon,
    opening hours), so a seat listed is one the caller could book for exactly that interval, quota
    permitting. An inactive room is 404, like an unknown one; retired seats never appear.
  - **Informational only.** A listed seat can be taken a moment later; the booking's exclusion
    constraints decide (`AvailabilityScenarios` shows a stale view answered with 409).
- **Planned:** a room-day timeline (each seat with its booked intervals), served from the same GiST
  index.

### 9.2 The Redis cache (implemented in Step 16)

An optional cache-aside layer over 9.1, in Redis 8, for repeated looks at the same interval. **Off by
default** (`studyroom.cache.enabled=false`): then no cache bean exists, nothing connects to Redis
(`CacheDisabledIT` points Redis's address at a socket that counts connections, and runs the whole
application through it without one), and every request reads PostgreSQL exactly as before. **On**,
PostgreSQL still decides every booking: no write path reads the cache.

| | Where |
|---|---|
| Lookups, keys, generations, shared misses, fallback, deferred invalidations | `availability.AvailabilityCache` |
| Invalidation after commit | `availability.AvailabilityInvalidation` (`@TransactionalEventListener`) |
| ... run once the connection is back in the pool | `common.persistence.AfterConnectionRelease`, `ReleaseAwareJpaTransactionManager` (the application's transaction manager, `config.TransactionManagerConfig`) |
| The PostgreSQL query a miss runs | `availability.AvailabilityQuery` |
| What changed, announced inside the change's transaction | `reservation.SeatOccupancyChanged`, `room.RoomChanged` |
| Settings, the Redis client's adjustments, the circuit breaker | `cache.CacheSettings`, `cache.CacheConfig`, `cache.RedisCircuitBreaker` |

**A request, in order:**

1. **Authentication and authorization**, by the security filter chain, before any of this: an
   anonymous request, an invalid token or a disabled account gets 401 and never reaches the cache
   (§10.6).
2. **The interval's rules** (grid, duration, past, horizon), checked with the clock's current time. A
   refused interval never reaches the cache, and an interval that has passed since it was cached is
   refused like any other.
3. **One `MGET`**: the room's generation and the interval's entry. A room without a generation (the
   first lookup ever, or one after its key expired or was evicted) gets one, with `SET ... NX GET`, so
   two instances starting one at once agree on it.
4. **A hit**: the entry exists, belongs to the current generation, and names this room and interval.
   Its opening hours are checked against the request, as a fresh answer's are, and it's answered.
5. **A miss**: `AvailabilityQuery` answers, and the answer is stored for the TTL (one `SET` with its
   expiry) under the generation read in step 3.
6. **Nothing invalid is cached:** an unknown or inactive room (404) and an interval outside the room's
   hours (400) are thrown before any store.

**Keys and values.**

```text
studyroom:availability:v1:{room:42}:generation             the room's generation: 16 random hex digits
studyroom:availability:v1:{room:42}:1795197600:1795204800  one interval's answer, as JSON
```

- **An interval is named by its instants** as epoch seconds (with nine digits of nanoseconds after a
  dot, should an instant ever have any; on the slot grid it never does). Equal instants share an
  entry whatever offsets the request wrote them with (`10:00-08:00`, `18:00Z` and `23:30+05:30`
  alike); different intervals never do. A key holds the room's id and the two instants, nothing a
  client could vary to reach anything else, and stays under 120 characters.
- **The braces are a Redis Cluster hash tag:** all of a room's keys share a slot, so one `MGET` reads
  two of them on a cluster too. Every other command touches one key.
- **`v1` is the stored format's version.** A value is JSON, `{"generation", "availability":
  {"response", "opensAt", "closesAt"}}`, read strictly: an unknown or missing member makes it
  unreadable, which is a miss, counted and replaced. `AvailabilityCacheFormatTest` pins the format, so
  a change to it (to `RoomAvailabilityResponse`, say) fails the build until `v1` is raised with it,
  and instances of different versions never read each other's entries.
- **Only public room and seat details:** the room's id, code and name, the interval, the number of
  active seats, the free seats' id, label and features, and the opening hours. What every signed-in
  user is shown anyway: no user, no reservation, no token, nothing personal (`AvailabilityCacheIT`
  reads what's stored).

**The TTL: 15 seconds** (`studyroom.cache.availability-ttl`, 1 s to 5 min). Redis enforces it: every
entry is written together with its expiry, in one `SET`. Invalidation, not expiry, is what keeps
answers current; the TTL bounds
only how stale an answer can get when an invalidation is lost (below). 15 seconds keeps that bound
short for a view whose only purpose is to show what can be booked now, and still lets Redis answer a
burst of identical looks (a popular room, people refreshing). Generations live a day after they were
last set, far longer than any entry: nothing in Redis lives without an expiry.

**Concurrent misses share one query, per instance.** A miss registers its query, keyed by the entry
and the generation; concurrent misses of the same entry wait for its answer instead of each taking a
database connection (`AvailabilityCacheRaceIT`: 8 at once, one query, seen waiting through
`pg_stat_activity`). Worth it here because a booking invalidates every interval of its room at once,
and a popular interval would otherwise send a burst of identical queries to a pool whose exhaustion
answers 503 (§7.11). Nothing is shared across instances (no distributed lock): at most one query per
instance. A failed query isn't shared: each waiting request then queries on its own, as without a
cache.

#### Invalidation

**Who announces what.** The modules that own the data publish an event inside the change's
transaction, after its write; neither knows who listens:

| Change | Published by | Event |
|---|---|---|
| A booking | `BookingAttempt.book` | `SeatOccupancyChanged(BOOKING)` |
| A cancellation, by its owner or an administrator | `ReservationService.cancelOwn`, `ReservationAdministrationService.cancel` | `SeatOccupancyChanged(CANCELLATION)` |
| A no-show, a completion | each lifecycle batch, once, with every room it touched (§8.2) | `SeatOccupancyChanged(NO_SHOW)`, `(COMPLETION)` |
| Any change to a room (its details, opening hours, activation, deactivation) | `RoomAdministrationService` | `RoomChanged(ROOM)` |
| New seats, a seat's label, features or status | `RoomAdministrationService` | `RoomChanged(SEATS)` |
| A check-in | (nothing) | A checked-in reservation takes its seat as the confirmed one did |
| A new room, demo seeding | (nothing) | Nothing can have been cached for an id that didn't exist |

A completion can't change any answer that's still valid (an interval that can be asked about starts at
or after now, so after the completed reservation ended), but it's announced like the rest: one rule,
and one `SET` per batch, is simpler than an argument. A request that turns out to change nothing still announces it: invalidating once too often
costs a miss, missing a change would show stale seats.

**After the commit, never before, never instead.** `AvailabilityInvalidation` listens in the
transaction's `AFTER_COMMIT` phase: a change that's refused or rolled back invalidates nothing
(`AvailabilityCacheIT` checks a refused booking, a stale version, a blocked deactivation, and events
in a rolled-back transaction), and one that commits invalidates on the thread that committed it,
before the request is answered. So the client that made a change, and anyone it tells, then reads the
new state, on any instance. It's kept short: one `SET` per room, bounded by the command timeout, and
skipped at once while the circuit breaker is open.

**After the connection is back in the pool (Step 17).** Spring runs the `AFTER_COMMIT` phase before it
releases the transaction's connection: a commit runs `doCommit`, then the completion callbacks, then
the cleanup that closes the `EntityManager` and returns the connection. So in Step 16 every
invalidation's Redis round trip held a pooled connection that had nothing left to do, and Step 17
measured what that costs once the pool is saturated (50 VUs of bookings against a pool of 20): 8.5 %
of the throughput with Redis normal, 40 % with Redis 20 ms slower, which the circuit breaker can't
help since nothing fails. Now the listener hands the invalidation to
`common.persistence.AfterConnectionRelease`, and the application's transaction manager,
`ReleaseAwareJpaTransactionManager` (Spring's `JpaTransactionManager` with two overrides, built by
`config.TransactionManagerConfig` as Spring Boot builds its own), runs it right after the cleanup: on
the same thread, in order, before the transactional call returns and so before the response. Nothing
moves to another thread, nothing can be lost or reordered against the response, and the time between
the commit and the invalidation is what it was. Work handed over outside a commit (an event without a
transaction, a rollback's callbacks, a test slice with Boot's own manager) runs at once, as before; a
transaction committed from another's callbacks keeps its work apart; a failure is logged and the rest
still runs. `AfterConnectionReleaseIT` checks all of that against the transaction's own connection
(closed, back in the pool, when the work runs); `AvailabilityCacheIT`, that the invalidation isn't done
during the commit's callbacks but is by the time the commit returns (a test that fails on Step 16's
code).

**Generations: one `SET` hides every interval of a room.** A room's entries record the generation
they were computed in, and count only while it's current. Invalidating a room replaces its generation
with a new random value; the old entries are never read again, and are overwritten or expire. No
`KEYS`, no `SCAN`, no list of a room's intervals to maintain, however many are cached, and no other
room is touched.

**The late write can't bring stale data back.** A miss queries PostgreSQL and then writes. If a
booking commits after the query read the database, and its invalidation reaches Redis before the
write, a cache keyed by the interval alone would keep the stale answer as current. Here the reader
read the generation before it queried, and its entry carries that generation, which the invalidation
has replaced: the entry never counts. Conversely, a current entry was computed by a query that started
after every invalidation applied so far. Generations are random, so none ever comes back, not even
after its key was evicted or expired. `AvailabilityCacheRaceIT` stages both orders (the commit between
the query and the write: the late write lands, and is never served; the commit between the generation
and the query: the answer is fresh, its entry wasted), and `MultiInstanceCacheIT` the first with the
booking on another instance.

#### Several instances

Every instance shares PostgreSQL and Redis, and nothing else: the generations and the entries are in
Redis, so no instance needs to know the others exist. An answer one instance cached is a hit on
another; a booking, a cancellation, an administrator's change or a lifecycle batch on one invalidates
the room for all, before its response (`MultiInstanceCacheIT` runs a second, complete application on
the same containers). What each instance keeps to itself: its shared misses, its circuit breaker, its
deferred invalidations. The lifecycle job is unchanged under several instances: its batches still lock
with `SKIP LOCKED`, the announcement adds no lock and no transaction, and the invalidation happens
after the batch's commit, once its locks are gone.

#### When Redis fails

- **Bounded waits.** A command fails after 250 ms (`spring.data.redis.timeout`), a connection attempt
  after 500 ms (`connect-timeout`). Locally Redis answers well within a millisecond.
- **Fail fast while disconnected.** Lettuce rejects a command at once while its connection is down,
  instead of queueing it until a reconnection or the timeout (`REJECT_COMMANDS`). It reconnects in the
  background, at most `failure-backoff` apart (instead of up to 30 s).
- **The circuit breaker.** After a failed call, the cache leaves Redis alone for
  `studyroom.cache.failure-backoff` (1 s) and answers from PostgreSQL; then one request tries again,
  and its outcome decides. A hung Redis therefore costs one request per backoff the command timeout,
  not every request.
- **Reads fall back to PostgreSQL**, with nothing stored. Never a failed request because of Redis:
  its errors are caught in the cache and never reach a client, so no 500 and no false conflict.
  Bookings, cancellations, check-ins and the lifecycle job never need Redis.
- **Invalidations are deferred, not dropped.** A room whose invalidation fails is kept (one entry per
  room, so the list is bounded by the number of rooms), and invalidated as soon as Redis answers this
  instance again: before its next read from Redis, or with its next invalidation. A room deferred
  again meanwhile keeps its newer deferral.
- **Health stays UP.** A cache outage isn't an application outage, so the Redis health indicator is
  off: a load balancer never takes a healthy instance out because of Redis.
- **Verified** in `RedisOutageIT`, through a TCP proxy the test cuts (Redis gone), stalls (Redis
  hanging) and restores: every request answered with the right seats, bookings, cancellations,
  check-ins and lifecycle changes as without a cache, PostgreSQL refusing a taken seat and nothing
  else; the deferred invalidations applied before any cached answer is served again, then caching
  resumed.

#### Guarantees and limits

**Guaranteed:** PostgreSQL decides every booking; every request is authenticated, authorized and
validated, hit or miss; nothing personal is cached; an answer is never served from a generation older
than the last invalidation Redis received; once a change's response has been sent and its invalidation
reached Redis, every later lookup on every instance reflects it.

**Not guaranteed, and bounded:**

| What | How stale, at most |
|---|---|
| A lookup that runs while a change is between its commit and its invalidation (normally a millisecond) | The answer from just before the change, as a database read that started a moment earlier would return |
| A lost invalidation: Redis unreachable from this instance when it was due while other instances still reach it, an instance that dies between its commit and its invalidation, a change made outside the application (`psql`, a restore) | The TTL (15 s) after the stale entry was written, which is at most a request's duration after the change. A deferred invalidation, applied when Redis answers again, ends it sooner if the instance lives on. |
| A Redis restored from a snapshot, which could bring back an old generation with its entries | Not possible with the development configuration, which persists nothing. A production Redis for this cache shouldn't persist either. |

Availability is informational in every case: a stale answer can at worst show a taken seat as free,
and the booking then gets 409 (`AvailabilityCacheIT` stales the cache on purpose and books), or show a
freed seat as taken for at most the bounds above. "Real-time" means reads reflect committed changes as
soon as they're invalidated; clients refetch, and nothing is pushed.

#### Observability

| Metric | Tags | Counts |
|---|---|---|
| `studyroom.cache.availability.lookups` | `result`: `hit`, `miss`, `coalesced` (a miss that waited for another's query), `fallback` (PostgreSQL without Redis) | Every lookup that reached the cache |
| `studyroom.cache.availability.invalidations` | `cause` (`booking`, `cancellation`, `no-show`, `completion`, `room`, `seat`), `outcome` (`done`, `deferred`, `retried`) | Rooms invalidated |
| `studyroom.cache.availability.deferred` (gauge) | | Rooms whose invalidation is still due |
| `studyroom.cache.errors` | `operation`: `lookup`, `store`, `invalidation`, `decode` | Failed Redis calls, unreadable entries |
| `studyroom.cache.availability.after-commit` (timer) | | Each after-commit invalidation's duration, run after the connection's release (Step 17) |
| `studyroom.availability.queries` (timer) | | Availability lookups that reached PostgreSQL (three statements each), caching on or off (Step 17) |

No tag holds a room, a seat, a user or a time. The log says once per outage that Redis is unavailable
(WARN, with the failure's type and first line, never a stack trace or a value), and once that it's
back (INFO), with the deferred invalidations it then applied; Lettuce reports its reconnection attempts
itself, at most once every 5 seconds. Hits and misses aren't logged.

#### Switching it on

- **Settings:** `studyroom.cache.enabled` (false), `availability-ttl` (15s), `failure-backoff` (1s);
  where Redis is: Spring Boot's `spring.data.redis.*` (`SPRING_DATA_REDIS_HOST`, `..._PORT`,
  `..._PASSWORD`, or `SPRING_DATA_REDIS_URL`; `spring.data.redis.ssl.enabled` for TLS).
- **Locally:** `docker compose up -d --wait redis`, then the dev profile with
  `STUDYROOM_CACHE_ENABLED=true` in `.env` or `--studyroom.cache.enabled=true`. The dev profile reads
  the Redis port and password from `.env`, with defaults that let it start without them while caching
  is off.
- **Tests and CI:** no Redis is needed but for the cache tests, which start their own container.

#### Performance (measured in Step 17)

Caching off against caching on, on one laptop, three rounds of 30 s per configuration, the median
(the analysis, the method and every figure: `docs/performance/redis-benchmark.md`):

| Workload | req/s off → on | p99 off → on | Availability queries per request |
|---|---|---|---|
| One question, over and over: 1 VU, 50 VUs, 100 VUs | 168 → 310, 1,050 → 2,577, 1,126 → 2,709 | 9.3 → 5.1, 80 → 33, 167 → 76 ms | −100 % |
| About 4,950 questions at random: 10 VUs, 50 VUs | 983 → 1,364, 1,318 → 2,330 | 14 → 16 (higher), 60 → 50 ms | −77 %, −86 % |
| Reads among constant bookings and cancellations (83 % reads), 50 VUs | 1,112 → 1,632 | 74 → 54 ms | −86 % |
| One seat everyone books, 50 VUs | 351 → 356 (within the noise) | 179.5 → 180.5 ms | - |
| Own seats booked and cancelled, 50 VUs (Step 16's invalidation) | 947 → 883 | 86 → 89 ms | - |

- **A hit costs one Redis round trip and skips the three availability statements and their
  transaction**; the account lookup that authorizes every request (§10.6) still reads PostgreSQL, so
  a request's PostgreSQL transactions fall from two to one, its rows read by scans from about 490 to
  one, and PostgreSQL's CPU per request by up to 72 %.
- **A miss costs two round trips more than no cache** (about 2 ms here): diverse questions at moderate
  traffic have a slower tail (p99 +14 % at 10 VUs), and a cold pass over 440 questions is 2.1 ms
  slower per question, a warm one 4.4 ms faster.
- **Under constant writes the hit rate collapses (2.7 %), the savings don't**: concurrent misses share
  one query, which is what cuts the queries by 86 %.
- **Writes pay for the invalidation**: with Step 16's after-commit timing, a write-only load lost 8.5 %
  of its throughput with Redis normal and 40 % with Redis 20 ms slower, all of it connection time. With
  the invalidation after the connection's release, measured back to back with Step 16's build in a later session, a write-only load's throughput rose 64 % with Redis 20 ms slower (keeping 87 % to 91 % of caching off's instead of 52 % to 55 %), and with Redis normal its cost fell from 10 % to 21 % to 5 % to 9 %; a mixed load gained 6 %.
- **Redis stopped or hung**: every request answered (0 failures in 711,215 requests through six
  outages), at the throughput of caching off; caching back 1.4 to 3 s after Redis.

## 10. Security

Implemented in Phase 1, Step 6 (packages `security`, `auth` and `user`), hardened in Step 6.1;
student registration added in Step 7 (§10.4). Spring Security 7.1 and its OAuth2 resource server
validate the tokens. There's no hand-written token filter and no separate JWT library: encoding and
decoding use Spring Security's own support (`spring-security-oauth2-jose`).

**The token proves who the caller is; the database decides what the caller may do.** Every request
with a valid token reads the account's current role and enabled flag from PostgreSQL (§10.6), so
disabling an account, deleting it or changing its role applies to the very next request.

### 10.1 Authentication flow

```text
POST /api/v1/auth/register  {email, password, fullName}
  @Valid RegistrationRequest: email normalized, then checked; name trimmed; password untouched
  AuthController ─▶ RegistrationService: PasswordPolicy, BCrypt hash (no transaction yet)
                ─▶ UserService.registerStudent  @Transactional: one INSERT, role STUDENT, enabled
                     unique constraint app_user_email_unique ─▶ 409 DUPLICATE_EMAIL
                ─▶ 201 {id, email, fullName, role}          (no token: the client logs in next)

POST /api/v1/auth/login  {email, password}
  AuthController ─▶ AuthService ─▶ DaoAuthenticationProvider ─▶ UserService.findCredentials(email)
                                       │ BCrypt comparison
                                       ▼
                                   TokenService ─▶ NimbusJwtEncoder (HS256) ─▶ {accessToken, tokenType, expiresIn}

Any other request, with "Authorization: Bearer <token>"
  BearerTokenAuthenticationFilter ─▶ NimbusJwtDecoder: signature and algorithm, then the claim checks
      ─▶ JwtAuthenticationConverter ─▶ AccountPrincipalConverter ─▶ UserService.findAccountStatus(sub)
            one primary-key read of (id, role, enabled)
              deleted or disabled ─▶ 401 INVALID_ACCESS_TOKEN
              no free connection  ─▶ 503 SERVER_BUSY, with Retry-After (§7.11)
              any other failure   ─▶ 500 INTERNAL_SERVER_ERROR (fail closed)
      ─▶ JwtAuthenticationToken: principal AccountPrincipal, authority ROLE_<current role>
      ─▶ URL rules ─▶ controller ─▶ @PreAuthorize on services
```

### 10.2 Access tokens

**Format.** One HS256 key signs and verifies; the issuer and the verifier are the same application,
so a symmetric key is the simplest sound choice. If another service ever has to verify tokens,
switch to an asymmetric key (RS256 or ES256), so it never needs the signing secret.

- **Header:** `alg: HS256`, `typ: JWT`, and `kid`. Spring Security sets `kid` to the key's RFC 7638
  thumbprint, a SHA-256 hash that identifies the key without revealing it. It's what key rotation
  can build on later.
- **Claims:**

  | Claim | Value |
  |---|---|
  | `iss` | `studyroom.security.jwt.issuer` (`study-room-reservation`) |
  | `sub` | The account id, from the database |
  | `role` | `STUDENT` or `ADMIN`, from the database at login. Informational, for clients: authorization never reads it (§10.6). |
  | `iat`, `exp` | From the injected `Clock`, in whole seconds. The lifetime is `studyroom.security.jwt.access-token-lifetime`: 60 minutes by default, 1 minute to 24 hours allowed. |
  | `jti` | A random UUID per token |

- **Server-derived.** The login request has no role field, and a member it doesn't have (a `role`, say)
  is refused with 400 `MALFORMED_REQUEST` (§11.1). Editing a token's role breaks its signature.
- **No refresh tokens yet.** A client logs in again when its token expires.

**Validation.** Any failure is 401 `INVALID_ACCESS_TOKEN` (§10.8).

- **Before any claim is read, the decoder rejects:**
  - signatures made with another key
  - every algorithm but HS256: unsigned tokens (`alg: none`), HS384 or HS512 (even with the right
    key) and RSA
  - malformed tokens
- **The claim checks** are Spring Security's default validators, made stricter:
  - `typ` must be `JWT`. The default also accepts a token without one.
  - `exp` and `iat` are required; the defaults accept tokens without them. `exp` mustn't have passed
    and `iat` mustn't be in the future, both against the application clock with no leeway, because
    the service only verifies tokens it issued itself.
  - `iss` must be the configured issuer, `sub` a positive id, `jti` present, and `role` exactly one
    of the roles. `role` is checked for form only, as part of the token format; it grants nothing.
- **Claims of an unexpected JSON type** (a number for `role`, say) are invalid, never exceptions.
- **Not Spring Security's `JwtIssuedAtValidator`.** It accepts only tokens issued within its clock
  skew of now. That check is made for DPoP proofs, and it would reject an access token seconds after
  issue.
- **Tests:** `AccessTokenValidationTest` covers every case.

**The signing key** is `studyroom.security.jwt.secret`, set through `STUDYROOM_JWT_SECRET`: Base64
of at least 32 random bytes (256 bits).

- **No default exists in any source file or profile.**
  - Development reads the key from the git-ignored `.env`.
  - Automated tests use a dedicated, public test-only key in
    `src/test/resources/config/application.yml`.
- **The application refuses to start** when the key is missing, blank, not Base64 or shorter than
  256 bits. `JwtPropertiesTest` covers each case.
- **The error message says how to generate a key and never quotes the secret.**
  - The Base64 decoder's message is dropped, because it can quote characters of the secret.
  - The length check runs outside Spring Boot's binding validation, whose failure report prints the
    rejected value.
- **`JwtProperties.toString()` redacts the secret.**
- **Changing the key invalidates every issued token**, so all users log in again.

### 10.3 Login hardening

- **One answer for every failure.** An unknown email, a wrong password and a disabled account all
  get 401 `INVALID_CREDENTIALS` with the same detail and headers. The response never reveals whether
  an account exists.
- **The same cost for every failure.** With Spring Security 7.1's defaults, `DaoAuthenticationProvider`:
  - compares the password against a dummy hash when the email is unknown
  - checks the password of a disabled account before rejecting it

  The response time therefore doesn't reveal which case applied. `AuthServiceTest` pins both
  behaviors, in case a default changes.
- **Emails are normalized like stored emails** (`User.normalizeEmail`: trimmed, lower-cased). Their
  format isn't validated at login: an address that matches no account is just another failed login.
- **Passwords over 72 bytes are rejected without a lookup.** BCrypt reads only the first 72 bytes,
  and Spring Security refuses to hash longer passwords, so a longer one can't belong to anyone.
- **So are passwords that aren't well-formed Unicode (Step 7).** An unpaired surrogate would be
  encoded as `?`, so BCrypt would compare other bytes than those sent. Registration never accepts
  such a password. Both rules come from `PasswordPolicy`, which registration shares.
- **A failed account lookup is a server error.** If the database is down, the login answers 500,
  never "invalid credentials". `DatabaseOutageIT` checks this against a stopped database.
- **The response forbids caching:** `Cache-Control: no-store` and `Pragma: no-cache`, as RFC 6749
  requires for token responses.
- **A stale `Authorization` header doesn't block the login.** The login endpoint ignores bearer
  tokens altogether.
- **Nothing secret is logged.**
  - The service logs the outcome and, on success, the user id.
  - Never the email, password, hash or token: the DTOs' `toString()` methods redact them.
  - `AuthenticationIT` checks the captured log output.
- **Passwords are BCrypt hashes,** with Spring Security's default cost (10). Registration enforces
  8 to 72 bytes (§10.4).

### 10.4 Registration (Step 7)

`POST /api/v1/auth/register` creates an enabled `STUDENT` account and answers 201 Created with it:
`{id, email, fullName, role}`, the same fields as `/users/me`, built from a DTO. It's public, it
ignores bearer tokens like the login does, and it doesn't log the user in: the client calls
`/login` next.

**Validation** is Bean Validation on `RegistrationRequest`. Every message is spelled out, so it's
the same English text whatever the JVM's locale.

| Field | Normalized first | Then checked |
|---|---|---|
| `email` | Trimmed and lower-cased with `Locale.ROOT`: `User.normalizeEmail`, the stored form | Not blank; at most 254 characters; `@Email`, plus a pattern requiring ASCII, exactly one `@` and a dot in the domain |
| `password` | Never: not trimmed, not Unicode-normalized | Not blank; `@ValidPassword`: 8 to 72 bytes in UTF-8, well-formed Unicode, no control characters |
| `fullName` | Trimmed | Not blank; at most 100 characters; no control characters |
| `role`, `enabled` | Not applicable | Must be absent (`@Null`), whatever the value |

- **Lengths and limits apply to what will be stored.** Normalizing in the record's constructor, before
  validation, means a padded 254-character address passes and a 255-character one fails.
- **Why ASCII-only emails.** Java's `toLowerCase(Locale.ROOT)` and PostgreSQL's `lower()` agree
  exactly on ASCII, so the normalized form and the uniqueness check can't diverge. It also rules
  out look-alike letters from other scripts. Internationalized addresses can come later, with a
  deliberate normalization rule.
- **Why bytes, not characters.** BCrypt hashes the UTF-8 bytes and reads at most 72 of them. So 4
  Chinese characters (12 bytes) pass the minimum, and 25 (75 bytes) exceed the maximum.
- **Why well-formed Unicode and no control characters.** An unpaired surrogate can't be encoded
  without loss. Control characters can't be typed into a password field, so they usually mean a
  copy-paste mistake, and NUL ends the input of BCrypt implementations written in C.
- **Why no normalization.** Silently changing a password would surprise its owner. The cost is that
  the same visible text typed with a different composition (`é` as one code point, or `e` plus an
  accent) is a different password.
- **Messages never quote a value,** and `RegistrationRequest.toString()` redacts the password, email
  and name.

**Role security.**
- **The server assigns the role.** `UserService.registerStudent` has no role parameter: an account
  created there can only be a `STUDENT`, enabled. The only other writer of accounts is the
  development-only demo seeder (§6.3), which never changes the role of an existing account.
- **`role` and `enabled` are rejected, not ignored.** A request that tries to choose either gets 400
  `VALIDATION_FAILED`, with that field in `fieldErrors`. Both members are hidden from the OpenAPI
  schema: they exist only to be refused.
- **Other unknown members are refused** (since Step 11), as in every request body of this API
  (§11.1): 400 `MALFORMED_REQUEST`, naming the member, and no account is created. `RegistrationIT`
  sends variations such as `Role`, `ROLE`, `roles`, `authorities` and `isAdmin`, one at a time. Until
  Step 11 they were ignored, which was safe, since none of them could reach the account.

**Hashing and transactions.**
- **Same encoder as the login.** `RegistrationService` hashes with the application's
  `BCryptPasswordEncoder` bean, the one `DaoAuthenticationProvider` verifies with, and checks the
  `PasswordPolicy` again before hashing. The user module receives only the hash.
- **The hash comes first, outside any transaction.** BCrypt is slow on purpose (tens of
  milliseconds). `UserService.registerStudent`'s transaction then covers a single, flushed INSERT,
  so no connection waits on the hashing.
- **A failed registration leaves nothing behind.** The transaction rolls back.

**Duplicates and concurrency.**
- **The database decides.** The unique constraint `app_user_email_unique` on the normalized email
  admits exactly one of any number of competing inserts. PostgreSQL makes concurrent inserters of
  the same key wait for the first transaction, then fail with `23505`.
- **The existing translation answers.** `DatabaseErrorTranslator` maps that constraint to 409
  `DUPLICATE_EMAIL`, with a fixed message and no SQL or values.
- **No `existsByEmail` pre-check.** It couldn't close the race, and it would cost a round trip.
- **Tests:** `RegistrationIT` sends 12 simultaneous registrations of one email, spelled four
  different ways. Exactly one gets 201 and eleven get 409, and the only row is the winner's.
  Identity values show that all 12 INSERTs reached PostgreSQL: even a rejected one uses up a value.

**Account enumeration, a deliberate trade-off.** The login hides whether an email is registered;
registration's 409 reveals it.
- **Why accept it.** A sign-up form has to say that an address is taken, and without email delivery
  there's no other channel to say it.
- **The alternative.** Answer every registration alike ("check your inbox") and email the owner of
  a taken address instead. That needs email infrastructure, which arrives with email verification.
- **Until then.** Probing costs one request per address, and nothing limits the rate: the application
  has no rate limiting, which a deployment beyond one machine needs (§15.8).

**Not implemented:** email ownership verification (anyone can register any free address), and rate
limiting of the endpoint.

**Tests:** `RegistrationRequestTest` (every rule), `RegistrationServiceTest` (hashing order and
exactness), `UserServiceTest` (enabled student, no pre-check), `AuthControllerTest` (HTTP contract,
409 translation, no passwords in debug logs) and `RegistrationIT` (real HTTP and PostgreSQL,
end to end).

### 10.5 Authorization rules

| Requests | Rule |
|---|---|
| Error dispatches (Spring Boot's `/error` page rendering another request's error) | Permitted, so the fallback keeps its real status instead of answering 401 |
| `POST /api/v1/auth/login`, `POST /api/v1/auth/register` | Public. Other methods on these paths need a token. |
| `GET /actuator/health`, `/actuator/health/**` | Public. The status only, never component details. |
| `GET /v3/api-docs/**`, `/swagger-ui.html`, `/swagger-ui/**` | Public only while springdoc enables them, which the dev profile does. Otherwise the paths don't exist. |
| `/actuator`, `/actuator/**` (everything else there) | `ADMIN`. Nothing else is exposed today, so even admins get 404. |
| `/api/v1/admin/**`, the reservation administration included | `ADMIN` |
| Everything else, including unknown paths, `/api/v1/reservations/**` and availability | Any authenticated user |
| `GET /.well-known/oauth-protected-resource` | Public, outside these rules: Spring Security's own filter answers it first (§10.10) |

- **Deny by default.** A new endpoint needs a token until a rule says otherwise.
- **Role authorities.** The account's current role, read from the database for each request
  (§10.6), maps to one authority, `ROLE_STUDENT` or `ROLE_ADMIN`. The token's `role` claim maps to
  nothing.
- **Method security** is enabled for finer rules, such as `@PreAuthorize("hasRole('ADMIN')")` on
  admin services. A denial thrown inside a controller call is declined by
  `GlobalExceptionHandler`'s catch-all and reaches Spring Security's exception translation. That
  answers 401 for anonymous requests and 403 for authenticated ones (§11.5).
- **There's no role hierarchy or permission table:** two roles in one column (§6). Each endpoint
  states which roles it allows.
- **Ownership is checked in SQL** (Step 13). A user's own reservations are read with queries scoped
  to the caller (`findOwnedById(id, userId)`, and `user_id = ?` in every list), so another user's
  reservation is never loaded at all, and asking for it answers 404, exactly like an id that doesn't
  exist. The caller comes from the token (`CurrentUser`), never from the request: a body naming a
  `userId` is refused (400). Administrators see others' reservations only through
  `/api/v1/admin/reservations`, whose service also checks the role itself (`@PreAuthorize`).
- **Role and status changes apply to the very next request** (§10.6), whatever tokens the account
  already holds.

### 10.6 Authorization from the database (Step 6.1)

A token proves who the caller is. It doesn't freeze what the caller may do: every request with a
valid token reads the account from PostgreSQL before any rule is checked.

- **Where.** Spring Security 7.1's `JwtAuthenticationConverter` takes its principal from a principal
  converter. `SecurityConfig` sets that converter to `AccountPrincipalConverter`, which runs once
  the decoder has verified the signature and the claims. It's part of the resource server's normal
  flow: no custom filter and no custom authentication provider.
- **What it reads.** `UserService.findAccountStatus(id)`, a single primary-key query
  (`select new AccountStatus(u.id, u.role, u.enabled) from User u where u.id = ?1`). It loads no
  entity, so neither the password hash nor the email leaves the database.
- **What it decides:**

  | The account in the database | Result |
  |---|---|
  | Enabled | Authenticated, with one authority from the stored role: `ROLE_STUDENT` or `ROLE_ADMIN` |
  | Disabled | 401 `INVALID_ACCESS_TOKEN`, `WWW-Authenticate: Bearer error="invalid_token"` |
  | Deleted (no row) | The same 401: the response doesn't reveal which of the two applied |
  | Can't be read because no pooled connection became free in time | 503 `SERVER_BUSY` with `Retry-After` (Step 14, §7.11). Access is denied. |
  | Can't be read for any other reason (database down, any lookup error) | 500 `INTERNAL_SERVER_ERROR`, no challenge. Access is denied. |

- **The token's claims grant nothing.** The authorities converter returns none, so neither `role`
  nor any scope claim becomes an authority. Spring Security adds its own `FACTOR_BEARER` factor
  authority, which no rule uses. An outdated `ADMIN` claim can't outlive a demotion, and a
  promotion applies to tokens issued before it.
- **`CurrentUser` reads the same principal** (`AccountPrincipal`), so code and rules always agree on
  the caller's role. The principal deliberately exposes no token claims as attributes.
- **Fail closed, but not with a 401.** A failed lookup becomes an
  `InternalAuthenticationServiceException`. Spring Security's default failure handler would rethrow
  it out of the filter chain, leaving Spring Boot's fallback error page to answer.
  - Instead, `ProblemAuthenticationFailureHandler` answers with the same 500 problem as
    `GlobalExceptionHandler`'s catch-all, and logs the cause.
  - It's installed on `BearerTokenAuthenticationFilter` through an `ObjectPostProcessor`, because
    the resource-server DSL has no setting for it.
  - A 401 would be wrong: the token may well be valid, and the client would throw it away.
- **Cost.**
  - One indexed lookup in a short read-only transaction per authenticated request. The connection
    goes back to the pool before the controller runs.
  - Anonymous requests and invalid tokens never reach the database, so a forged token costs a
    signature check and nothing more.
  - There's deliberately no cache: any cache would bring back the staleness this removes (§18).
- **Consistency.** The lookup commits before the controller starts its own transaction. A change
  committed in between, a window of milliseconds, applies from the next request, with one exception
  where it matters most: a booking reads the account again under its row lock (Step 13, §7.3), so it
  never relies on that earlier read. An account disabled while its booking waits for the lock is
  refused with the same 401 (`ReservationAccessIT`).
- **Audit.** Each rejection is logged at info level with the account id and the reason ("is
  disabled", "no longer exists"), never with the token.
- **Tests:**
  - `AccountPrincipalConverterTest`: the converter, and its composition with Spring Security's.
  - `BearerTokenAuthenticationTest`: a web slice with the real filter chain. One lookup per request,
    none for anonymous or invalid tokens, and the 500.
  - `DatabaseBackedAuthorizationIT`: real PostgreSQL. Disable, re-enable, delete, demote and promote
    an account, a stale `ADMIN` claim, an account that doesn't exist.
  - `DatabaseOutageIT`: PostgreSQL stopped mid-test. Every authenticated request, and the login,
    answer 500.

### 10.7 Statelessness, CSRF and headers

- **No sessions.**
  - The session policy is `STATELESS`, the request cache is off, and form login, HTTP Basic and
    logout are disabled.
  - Nothing sets a cookie: `SecurityRulesIT` checks for the absence of `Set-Cookie`.
- **Tokens come only from the `Authorization: Bearer` header.** Query-parameter and form-body
  tokens are ignored, because URLs end up in logs, browser history and `Referer` headers.
- **CSRF protection is off, deliberately.**
  - CSRF abuses credentials that browsers attach to requests automatically: session cookies and HTTP
    Basic. This API has neither.
  - Its only credential is a header the client sets explicitly, which a cross-site request can't
    add.
  - If a cookie ever carries a credential (a refresh token in Phase 4, say), CSRF protection must
    return for those endpoints.
- **Spring Security's default headers are kept:** `X-Content-Type-Options: nosniff`,
  `X-Frame-Options: DENY`, `Cache-Control: no-cache, no-store`, and HSTS over HTTPS. In the Docker
  deployment, Nginx sends the first two itself on every response (the backend's copies hidden, so each
  appears once), with a Content-Security-Policy and the other headers of §15.3.
- **CORS isn't configured,** so browsers refuse cross-origin calls, and the frontend needs none: it
  calls the API on its own origin, through Vite's proxy in development and Nginx in the Docker
  deployment (§14.1, §15.3). A CORS rule would only be needed for an app served from another origin, and
  then for exactly that origin.

### 10.8 Security errors

Spring Security rejects requests in its filter chain, where `GlobalExceptionHandler` can't see them.
`ProblemAuthenticationEntryPoint`, `ProblemAccessDeniedHandler` and
`ProblemAuthenticationFailureHandler` answer instead. All three write through
`SecurityProblemWriter`, which uses `ProblemDetailFactory` and a JSON converter built from Spring
Boot's `JsonMapper`, so the documents match the rest of the API exactly.

| Case | Status and `code` | `WWW-Authenticate` (RFC 6750) |
|---|---|---|
| No token, or not a Bearer token | 401 `AUTHENTICATION_REQUIRED` | `Bearer` |
| Malformed, expired, forged or otherwise invalid token | 401 `INVALID_ACCESS_TOKEN` | `Bearer error="invalid_token"` |
| A valid token whose account has since been disabled or deleted | 401 `INVALID_ACCESS_TOKEN`, the same document | `Bearer error="invalid_token"` |
| A valid token whose account can't be read (database unavailable) | 500 `INTERNAL_SERVER_ERROR`, "An unexpected error occurred." | None: the token isn't at fault |
| More than one token | 400 `INVALID_REQUEST` | `Bearer error="invalid_request"` |
| Authenticated, but the role doesn't allow it | 403 `ACCESS_DENIED` | `Bearer error="insufficient_scope"` |
| Rejected login | 401 `INVALID_CREDENTIALS` (from `GlobalExceptionHandler`) | None: the login doesn't use HTTP authentication |
| Invalid registration; a taken email | 400 `VALIDATION_FAILED`; 409 `DUPLICATE_EMAIL` (both from `GlobalExceptionHandler`) | None |

- **The response never says why a token failed.** The reason (expired, bad signature and so on) is
  logged at debug level.
- **Denied access is logged at info level,** with the user id and role, as an audit trail.

### 10.9 The current user

`CurrentUser` is the authenticated identity in code: the id from the validated token, and the role
the database holds during this request (§10.6), never the token's claim.

- **Controllers** declare it as a method parameter, which `CurrentUserArgumentResolver` fills in.
- **Services** receive it as an argument instead of reading the security context, so the identity a
  service acts for is always explicit.
- **Where none exists,** for example on a public endpoint without a token, the request gets a 401.

### 10.10 Operations and discovery endpoints

- **Actuator.** Only `health` is exposed, with liveness and readiness probes. It shows no component
  details. Every other actuator path needs `ADMIN`, so exposing a sensitive endpoint by mistake
  still wouldn't make it public.
- **OAuth 2.0 protected-resource metadata (RFC 9728).** Spring Security 7.1's resource server always
  serves `GET /.well-known/oauth-protected-resource`, from a filter that answers before the
  authorization rules and can't be switched off.
  - It's public by design: clients read it before they have a token.
  - It holds `resource` (this server's base URL, derived from the request), `bearer_methods_supported:
    ["header"]` and `tls_client_certificate_bound_access_tokens: false`.
  - The default claimed `true` for that last member, but this API offers no certificate-bound tokens
    (RFC 8705). `SecurityConfig` corrects it.
  - `SecurityRulesIT` pins the exact document, so anything a future version adds gets reviewed.

### 10.11 Phase 1 security review (Step 11)

Before Phase 2, the API was reviewed as a whole against the rules above. Nothing had regressed. Two
gaps were closed: request bodies are now read strictly (§11.1), and the OpenAPI document no longer
asks clients for the caller (§11.9). Every point below is covered by tests that run in CI.

| Area | State | Checked by |
|---|---|---|
| Public endpoints | `POST` login and registration, `GET` health and its probes, the RFC 9728 metadata, and the API docs only while a profile enables them. Every other path needs a token, unknown paths included. | `SecurityRulesIT` |
| Roles | Students reach browsing and their own account. `/api/v1/admin/**`, and `RoomAdministrationService` itself, need `ADMIN`. | `AdminAccessIT`, `AdminRoomControllerTest`, `SecurityRulesIT` |
| Authorization from the database | Every request reads the account's role and enabled flag. A disabled account gets 401 and a demoted administrator 403 at once, with the token already issued. | `DatabaseBackedAuthorizationIT`, `AdminAccessIT`, `BearerTokenAuthenticationTest` |
| JWT validation | HS256 with the configured key only. `typ`, `exp`, `iat`, `iss`, `sub`, `jti` and `role` are checked, with no leeway. Tokens come from the `Authorization` header only. | `AccessTokenValidationTest`, `SecurityRulesIT` |
| Secrets | No password, hash, token or key is logged or returned, even with Spring MVC's debug logging on or in a body refused for an unknown member. Request DTOs redact `toString()`. | `AuthControllerTest`, `AuthenticationIT`, `RegistrationIT` |
| Actuator | Only `health`, without details; any other actuator path needs `ADMIN` and doesn't exist | `ApplicationSmokeIT`, `SecurityRulesIT` |
| API docs | Off by default (401 anonymous, 404 signed in); public while the `dev` profile enables them | `SecurityRulesIT`, `ApplicationSmokeIT` |
| Request bodies | An unknown member is refused, so it can neither be dropped silently nor smuggle a privilege (`Role`, `isAdmin`) | `AdminRoomControllerTest`, `AuthControllerTest`, `RegistrationIT` |
| CI | No secrets, a read-only token, actions pinned to commit SHAs (§13.1) | actionlint, review |

Not implemented: rate limiting of login and registration. Phase 3 used Redis for the availability cache
only (§9.2); a deployment beyond one machine needs rate limits (§15.8).

## 11. API conventions and errors

- **Paths and formats.** REST over JSON under `/api/v1`. Timestamps are ISO-8601 with an explicit
  offset.
- **Pagination** uses a stable page DTO (`PageResponse`: `content`, `page`, `size`, `totalElements`,
  `totalPages`), zero-based pages, a maximum page size and an allow-list of sort fields with the id
  as the final tie-breaker. The database pages, never Java (§11.7).

### 11.1 Error responses (implemented in Step 5, package `com.studyroom.common.error`)

**Format.** Every error is an RFC 9457 problem document served as `application/problem+json`,
whatever the client's `Accept` header:

- the standard members `type` (`about:blank`), `title` (the reason phrase), `status`, `detail`, and
  `instance` (the request path, without the query string)
- the extensions `code` (an `ErrorCode`) and `timestamp` (UTC, ISO-8601, milliseconds, from the
  injected `Clock`)
- for validation failures, `fieldErrors`: a sorted list of `{field, message}`

Spring Framework 7 leaves `ProblemDetail.type` unset by default, which RFC 9457 reads as
`about:blank`. `ProblemDetailFactory` sets it explicitly, so it always appears.

**Status codes and error codes.** Each `ErrorCode` has one status, except the two fallbacks,
which keep the status Spring MVC chose (413 or 503, for example):

| Status | Codes | Meaning |
|---|---|---|
| 400 | `VALIDATION_FAILED` | Bean Validation failed on a body or parameter; see `fieldErrors` |
| 400 | `MALFORMED_REQUEST` | Body missing, not JSON, the wrong structure, or a member the request doesn't have |
| 400 | `INVALID_PARAMETER` | A query, path or header parameter is missing or has the wrong type |
| 400 | `BUSINESS_RULE_VIOLATION` | A well-formed request breaks a business rule |
| 400 | `DATA_INTEGRITY_VIOLATION` | The database rejected the data with an unmapped rule (check, not-null, invalid value) |
| 400 | `INVALID_TIME_RANGE`, `RESERVATION_TOO_LONG`, `START_TIME_IN_PAST`, `BEYOND_BOOKING_HORIZON`, `OUTSIDE_OPENING_HOURS` | A booking's or availability query's times break a booking rule (Step 13, §11.10); `INVALID_TIME_RANGE` also for a list filter whose `to` isn't after its `from` |
| 401 | `AUTHENTICATION_REQUIRED` | No access token, or credentials that aren't a Bearer token |
| 401 | `INVALID_ACCESS_TOKEN` | A malformed, expired, forged or otherwise invalid token, or one whose account has since been disabled or deleted |
| 401 | `INVALID_CREDENTIALS` | A rejected login: unknown email, wrong password or disabled account, indistinguishably |
| 403 | `ACCESS_DENIED` | The account's role doesn't allow the request |
| 404 | `RESOURCE_NOT_FOUND` | No such resource or URL. Another user's reservation returns 404 too, and so do a retired seat and an inactive room for a booking. |
| 405, 406, 415 | `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `UNSUPPORTED_MEDIA_TYPE` | Protocol-level errors from Spring MVC |
| 409 | `RESOURCE_CONFLICT` | A conflict with the current data, including unmapped unique, foreign-key, restrict and exclusion violations |
| 409 | `DUPLICATE_EMAIL`, `DUPLICATE_ROOM_CODE`, `DUPLICATE_SEAT_LABEL` | Known unique constraints |
| 409 | `OPTIMISTIC_LOCK_CONFLICT` | A stale version |
| 409 | `SEAT_ALREADY_RESERVED`, `OVERLAPPING_RESERVATION` | The reservation exclusion constraints: the seat is taken for part of the time, or the student already holds a reservation then (Step 12, §7.4) |
| 409 | `RESERVATION_LIMIT_REACHED` | The user already holds as many reservations that haven't ended as allowed (Step 13) |
| 409 | `RESERVATION_NOT_CANCELLABLE`, `CANCELLATION_DEADLINE_PASSED` | A reservation that isn't `CONFIRMED`, or has ended, can't be cancelled; too close to its start for its owner to cancel (Step 13, §7.5) |
| 409 | `ROOM_HAS_ACTIVE_RESERVATIONS`, `SEAT_HAS_ACTIVE_RESERVATIONS` | A room or seat with a confirmed or checked-in reservation that hasn't ended can't be taken out of service (Step 13, §7.8) |
| 409 | `OPENING_HOURS_CONFLICT` | New opening hours would leave out such a reservation (Step 14, §7.10) |
| 409 | `CHECK_IN_TOO_EARLY`, `CHECK_IN_TOO_LATE` | Before the reservation's check-in window opens; after it has closed, or once the reservation has ended (Step 15, §8.1) |
| 409 | `INVALID_STATUS_TRANSITION` | The reservation's status doesn't allow the change: only a `CONFIRMED` reservation can be checked in to (Step 15, §8.1) |
| 500, other 5xx | `INTERNAL_SERVER_ERROR` | Anything unexpected; the detail is generic |
| 503 | `TEMPORARILY_UNAVAILABLE` | PostgreSQL aborted the transaction for a transient reason and nothing was changed: a booking's retries ran out, a deadlock nothing retried, or a lock waited for longer than the booking's bound. With `Retry-After` (Step 13, §7.4; Step 14, §7.11). |
| 503 | `SERVER_BUSY` | No database connection became free within the pool's wait; nothing was changed. With `Retry-After` (Step 14, §7.11). |
| other 4xx | `INVALID_REQUEST` | Fallback for rarer client errors |

Codes are part of the API contract. `ErrorCodeTest` pins every name and status, so a code can be
added but never silently renamed or re-mapped.

**How errors flow**

```text
application code ──throws──▶ ResourceNotFoundException        (404, RESOURCE_NOT_FOUND)
                             BusinessRuleViolationException   (400 or another 4xx code)
                             ResourceConflictException        (409, a conflict code)
                               all extend ApplicationException(ErrorCode, client-safe detail)
Spring Data / Hibernate ───▶ DataIntegrityViolationException → DatabaseErrorTranslator
                             OptimisticLockingFailureException → OPTIMISTIC_LOCK_CONFLICT
                             PessimisticLockingFailureException (40P01, 40001, 55P03)
                               → TEMPORARILY_UNAVAILABLE, 503 with Retry-After
                               (a booking retries 40P01 and 40001 first, §7.4)
HikariCP, any wrapping ────▶ the pool's timeout with no connection failure attached
                               → SERVER_BUSY, 503 with Retry-After (§7.11)
Spring MVC ────────────────▶ validation, malformed JSON, type mismatch, 404/405/406/415
                               (ResponseEntityExceptionHandler, with refined messages)
anything else ─────────────▶ INTERNAL_SERVER_ERROR (logged with stack trace)
                                         │
                                         ▼
               GlobalExceptionHandler ── ProblemDetailFactory ──▶ application/problem+json

Spring Security filters (401, 403, and 500 when an account can't be read)
                           ──▶ SecurityProblemWriter ── ProblemDetailFactory ──▶ (§10.8)
Errors (OutOfMemoryError, ...) ──▶ declined ──▶ servlet container ──▶ Spring Boot's fallback 500
```

`GlobalExceptionHandler` extends Spring's `ResponseEntityExceptionHandler`, so Spring's own MVC
errors keep their correct statuses and headers (`Allow` on 405, for example). The handler then:

- **Rewrites three of Spring's default messages** for API clients:
  - malformed JSON: Spring says only "Failed to read request". When the body is JSON but a member
    has the wrong type, the detail names the member from Jackson's path and says what it must be,
    such as "Field 'openingHours.opensAt' must be a time (HH:mm)." (Step 10). Arrays and objects are
    described by their JSON shape, never by a Java class, and the value is never echoed. A member
    the request doesn't have is named the same way: "Field 'seats[1].lable' isn't recognized."
    (Step 11).
  - a parameter of the wrong type: Spring echoes the rejected value, and the API names the
    expected type instead
  - an unknown URL: Spring says "No static resource ..."
- **Reads request bodies strictly** (`spring.jackson.deserialization` in `application.yml`):
  - **Unknown members are refused** (Step 11, `fail-on-unknown-properties`). Spring Boot ignores
    them by default, so a misspelled `"nam"` used to be dropped while the rest of the change went
    through, and the client believed the name had changed. Now it's a 400 `MALFORMED_REQUEST` that
    names the member with its path. The name comes from the client, so it's quoted only if it's an
    ordinary member name (letters, digits and underscores, at most 64 characters); otherwise the
    detail is generic. The value is never echoed.
  - **Decimals are refused for integers** (Step 10, `accept-float-as-int=false`). Jackson would
    truncate `1.5` sent for an integer to `1` without a word.
  - The settings are global, but request bodies are the only JSON the application reads: the
    tests parse responses with mappers of their own, and swagger-core has its own too. Partial
    updates work as before: an optional member may be left out or sent as `null`, and both mean
    "keep the current value".
- **Adds the API's members** to every response in `handleExceptionInternal`.
- **Declines fatal errors.** Spring MVC wraps an `Error` thrown by a controller
  (`OutOfMemoryError`, `StackOverflowError` and so on) in a `ServletException`. The `Exception`
  catch-all would otherwise turn it into an ordinary 500. Instead, the catch-all rethrows anything
  caused by an `Error`, which tells Spring the handler doesn't apply. The error reaches the servlet
  container, which logs it, and Spring Boot's fallback 500 answers the client.

### 11.2 PostgreSQL error translation

`DatabaseErrorTranslator` finds the driver's `PSQLException` anywhere in the cause chain. It
follows `getCause()` and chained `SQLException`s, and guards against cycles. JPA, JDBC and batch
inserts each wrap the error differently. It reads two structured fields, the SQLSTATE and the
violated constraint's name, and never parses the message. The message varies with server version
and locale, and it can contain the offending values. Classification:

1. **Known constraints** (matched on name and SQLSTATE) get specific codes:
   - `app_user_email_unique` → `DUPLICATE_EMAIL`
   - `room_code_unique` → `DUPLICATE_ROOM_CODE`
   - `seat_room_label_unique` → `DUPLICATE_SEAT_LABEL`
   - `reservation_seat_no_overlap` (`23P01`) → `SEAT_ALREADY_RESERVED` (Step 12)
   - `reservation_user_no_overlap` (`23P01`) → `OVERLAPPING_RESERVATION` (Step 12)

   A name counts only with its SQLSTATE: the reservation constraints' names with any other SQLSTATE
   fall through to the generic rules below (`DatabaseErrorTranslatorTest`).
2. **Conflicts with existing data** that aren't mapped (`23505` unique, `23503` foreign key, `23001`
   restrict, `23P01` exclusion) become 409 `RESOURCE_CONFLICT`. A foreign-key violation counts as
   a conflict because services look a parent row up first and answer 404 if it's missing. A
   violation on insert then means the parent was deleted concurrently.
3. **Other integrity errors** (`23514` check, `23502` not-null, and class `22` data errors such as
   `22001`, a value too long for its column) mean invalid data reached the database. They become 400 `DATA_INTEGRITY_VIOLATION` and are logged at WARN, so
   the missing validation can be added. Not every integrity violation is a 409.
4. **Transient failures** aren't integrity errors either, and don't reach this class: a transaction
   PostgreSQL aborted as a deadlock victim (`40P01`), for a serialization failure (`40001`) or for a
   lock it couldn't get (`55P03`) becomes 503 `TEMPORARILY_UNAVAILABLE` (Step 13, §7.4). The
   class's `sqlStateOf` reads the SQLSTATE for the booking retry.
5. **No free connection in the pool** isn't a database error at all: it becomes 503 `SERVER_BUSY`
   (Step 14, §7.11).
6. **Other database failures** (bad SQL, lost connections, a database that refuses connections)
   become a generic 500.

The client always receives a fixed, safe sentence. Constraint names, SQL and values stay on the
server.

### 11.3 Optimistic-locking conflicts

Optimistic locking prevents **lost updates**. Without it, when two clients load the same room and
both save changes, the second save silently overwrites the first. With `@Version`, the second
`UPDATE ... WHERE version = ?` matches no row. Spring raises `OptimisticLockingFailureException`
(the raw JPA `OptimisticLockException` is handled too), and the client gets 409
`OPTIMISTIC_LOCK_CONFLICT` and reloads. No locks are held while a user edits.
`RoomOptimisticLockingIT` and `DatabaseErrorHandlingIT` exercise this against real committed
transactions.

**Over HTTP** (Step 10, §11.8), an update can only be stale if the client says what it's based on.
So every update request carries a required `version`, the one the client last read, and every
response that describes a room or seat carries the current one. The service checks it in two layers:

1. **Before changing anything**, the request's `version` must equal the stored one. A mismatch is a
   `ResourceConflictException` with `OPTIMISTIC_LOCK_CONFLICT`, whose detail names both versions.
   This catches a stale copy even when the change itself would write nothing.
2. **In the write itself**, `UPDATE ... WHERE id = ? AND version = ?` catches an update committed
   between that check and this transaction's flush. That's the generic conflict above.

`AdminOptimisticLockingIT` proves the second layer on its own: a row lock held by the test makes two
requests pass the first layer together, and the database still lets only one write through.

The version travels in the body, not in an `If-Match` header with an ETag. HTTP's precondition
mechanism answers 412 and 428, while this API answers a stale update with 409, like every other
conflict, and clients already read versions from the JSON they edit.

### 11.4 Security, logging and locale

- **Responses never contain** stack traces, SQL, constraint or class names, rejected values, or
  exception messages of unexpected errors.
- **Field errors are curated.** `fieldErrors` carry the field name and the validation message
  only. Binding failures get a generic message instead of the converter's.
- **Logging:**
  - unexpected errors: ERROR, with stack trace
  - unmapped database violations: WARN, with SQLSTATE and constraint name but never the values
  - expected client errors: DEBUG
  - Hibernate's own SQL-error log (`org.hibernate.orm.jdbc.error`) is limited to ERROR: it would
    log every expected duplicate at WARN, including values such as emails.
  - Spring MVC's `ExceptionHandlerExceptionResolver` is pinned to INFO (Step 7). At DEBUG it logs
    every resolved exception in full, and for a failed validation that includes the rejected
    values: a password, for instance. The pin holds even with `org.springframework.web` at DEBUG,
    and `AuthControllerTest` checks it. The request DTOs redact their `toString()` too, because
    Spring logs a read request body at DEBUG with it.
  - Raw-request logging of the servlet container (`org.apache.coyote` at DEBUG) still shows
    request bodies and `Authorization` headers. It must never be enabled outside a developer's own
    machine.
- **Locale is fixed.** `spring.web.locale-resolver=fixed` with `en` keeps validation messages in
  English whatever the client's `Accept-Language` or the server's default locale.
- **Boot's fallback `/error` response** answers errors raised outside Spring MVC, and fatal
  errors. It's configured never to include messages, exception names, stack traces or binding
  errors. `FatalErrorHandlingIT` checks it over real HTTP.

### 11.5 Security errors (implemented in Step 6, extended in Step 6.1)

Spring Security rejects requests in its filter chain, before any controller runs, so the
`@RestControllerAdvice` can't see those errors. They use the same format all the same:

- **401 and 403 problem documents.** `ProblemAuthenticationEntryPoint` and
  `ProblemAccessDeniedHandler` write them, with the RFC 6750 `WWW-Authenticate` challenges
  (§10.8).
- **A 500 when a token's account can't be read** (§10.6). `ProblemAuthenticationFailureHandler`
  writes exactly the problem of `GlobalExceptionHandler`'s catch-all: the same code, the same
  generic detail (`GlobalExceptionHandler.UNEXPECTED_DETAIL`), no challenge. It logs the cause with
  its stack trace. Without it, Spring Security would rethrow the failure past the filter chain, and
  only Spring Boot's fallback error page would answer.
- **Method-security denials** (`@PreAuthorize`) are thrown inside the controller call, so they
  reach `GlobalExceptionHandler`. Its catch-all declines `AccessDeniedException` and
  `AuthenticationException`, like fatal errors. They propagate to Spring Security's
  `ExceptionTranslationFilter`, which answers 401 for anonymous requests and 403 otherwise. A
  denial can't become a 500: `GlobalExceptionHandlerTest` and `SecurityRulesIT` check this.
- **The error dispatch to `/error` is permitted,** so Spring Boot's fallback keeps the real status
  (`FatalErrorHandlingIT` still gets its 500) instead of answering 401.

### 11.6 Writing endpoints

- **Throw an `ApplicationException` subclass** and never build error responses by hand. The
  exception message is the `detail` the client sees, so write it for API users.
- **Use `@Valid` request bodies and constraint annotations** on `@RequestParam`/`@PathVariable`;
  they produce `VALIDATION_FAILED` without extra code.
- **Let duplicates and stale versions surface** from the repository; they're translated centrally.
  A pre-check (`existsBy...`) never replaces the constraint, because two requests can pass it at
  the same time.
- **Validate input before it reaches an entity.** Entities guard their own invariants with
  `IllegalArgumentException`, which the API treats as a bug and answers with a 500.
- **When a constraint deserves its own code**, add an `ErrorCode` and one `KnownConstraint` entry.
- **Take the caller as a `CurrentUser` parameter,** never from a request field. Pass it on to the
  service.
- **Put administrative endpoints under `/api/v1/admin/**`,** which requires `ADMIN`. Guard
  administrative services with `@PreAuthorize("hasRole('ADMIN')")` as well.
- **Updates are partial (`PATCH`) and name their version** (Step 10). A field left out, or
  `null`, keeps its value; required text is validated with `@Size(min = 1, ...)`, which lets the
  missing field through but not a blank one. Every update carries a required `version` (§11.3).
- **Reject, don't ignore, what a client could expect to work.** Unknown members are refused
  everywhere (§11.1). A member that the API has, but that this request can't set, gets a field that
  exists only to be refused, with a message that says why or where to go instead, hidden from the
  API docs: `role` and `enabled` at registration, `active` on a room update (which has its own
  endpoint), `roomId` on a seat update (seats never move).
- **Document the endpoint as it's written** (§11.9): the controller's `@Tag`; an `@Operation` with
  a summary; an `@ApiResponse` for the success and for each error the operation can answer, with
  `application/problem+json` and `ProblemSchema.REF`; and an entry in
  `ApplicationSmokeIT.OPERATIONS`, which fails the build until the new operation is listed.
- **Flush inside the service** when a write can be refused by the database, so the violation surfaces
  in the transaction it belongs to, and so the response carries the version the flush assigned.

### 11.7 Room browsing API (Step 9)

Three read-only endpoints in the `room` module, for every signed-in user: `RoomController` →
`RoomBrowsingService` (`@Transactional(readOnly = true)`) → `RoomRepository` and `SeatRepository`.

| Endpoint | Returns | Queries |
|---|---|---|
| `GET /api/v1/rooms` | `PageResponse<RoomSummaryResponse>`: one page of active rooms | At most 4 |
| `GET /api/v1/rooms/{id}` | `RoomDetailsResponse`: an active room with `totalSeats` and `activeSeats` | 2 |
| `GET /api/v1/rooms/{id}/seats` | `List<SeatResponse>`: the room's active seats | 1, or 2 when there are none |

Every request also reads the caller's account once, for authorization (§10.6).

**Visibility.** Only active rooms exist here, for students and administrators alike. An inactive
room is never listed, and `/{id}` and `/{id}/seats` answer 404 `RESOURCE_NOT_FOUND` for it, exactly
as for an unknown id, so the response doesn't reveal that it exists. Retired seats are never listed
and never counted in `activeSeats`. Administrators will see everything through the admin API
(Step 10).

**Filters.** All are optional and combined with AND. Each is a JPA Criteria predicate
(`RoomSpecifications`), so PostgreSQL does the filtering:

| Parameter | Semantics | SQL |
|---|---|---|
| (always) | Active rooms only | `r.active` |
| `floor` | The exact floor; -32768 to 32767, the range of the `SMALLINT` column | `r.floor = ?` |
| `type` | `QUIET`, `GROUP` or `COMPUTER` | `r.room_type = ?` |
| `amenity` | The room has the amenity. Repeated, or comma-separated, the room has all of them. | `EXISTS (SELECT ... FROM room_amenity a WHERE a.room_id = r.id AND a.amenity = ?)`, one per amenity |
| `minSeats` | At least this many active seats. A count of seats in service, not of seats free at some time (that's availability, §9). 0 means no minimum. | `(SELECT count(...) FROM seat s WHERE s.room_id = r.id AND s.active) >= ?` |

**No duplicates, exact totals.** Amenities and seats are checked in correlated subqueries, never
joined into the outer query. Each room is therefore one row of the result however many amenities
or seats it has: no room appears twice on a page, and the `COUNT` behind `totalElements` counts
rooms. A join would need `DISTINCT`, and would complicate both the count and the ordering.

**Pagination.** `page` (from 0, at most 10,000) and `size` (1 to 50, default 10) become a
`PageRequest`. Spring Data renders it as `OFFSET ? ROWS FETCH FIRST ? ROWS ONLY`, and runs the
`COUNT` with the same predicates unless the page itself shows the total: a first page that isn't
full, or a later page that's only partly filled. A page past the last one is empty but keeps the
totals. The page cap keeps `OFFSET` small enough, at most 500,000 rows skipped, and well inside
`int`.

**Sorting.** `sort` is one of `name`, `code`, `floor` or `type`, optionally followed by `,asc` (the
default) or `,desc`; the default is `code`.

- **Allow-list, twice.** The controller validates the value against a fixed pattern, so anything
  else is a 400 before any query runs. `RoomSort` then maps it to a `Field` constant naming an
  entity attribute. Client text never becomes part of a query; Spring Data builds the
  `ORDER BY` from those attribute names, which it resolves against the entity.
- **Total order.** Every sort ends with `id` ascending, so pages are stable even on fields with many
  ties, such as `floor` and `type`.
- **Text order.** `type` sorts by the type's name, alphabetically. Names sort by code point, as the
  database's `C.UTF-8` collation compares them, so upper-case letters come before lower-case ones.

**Validation.** It happens before the service is called, and reuses §11.1 unchanged. A value of
the wrong type is 400 `INVALID_PARAMETER`, naming the expected type or values; for a list parameter
such as `amenity`, the element's (Step 9 taught the handler that). A value out of range, or an
unsupported sort, is 400 `VALIDATION_FAILED`, with every invalid parameter in `fieldErrors`. Unknown
parameters are ignored, and no response echoes a rejected value.

**The queries a page of rooms runs** (as Hibernate 7.4 renders them, column lists shortened):

```sql
-- 1. The page: filters, sort and paging in one statement
select r1_0.id, ..., r1_0.version from room r1_0
where r1_0.active and r1_0.floor=? and r1_0.room_type=?
  and exists(select a1_0.amenity from room_amenity a1_0 where a1_0.amenity=? and r1_0.id=a1_0.room_id)
  and (select count(s1_0.id) from seat s1_0 where s1_0.room_id=r1_0.id and s1_0.active)>=?
order by r1_0.name desc, r1_0.id offset ? rows fetch first ? rows only
-- 2. The total, only when the page can't show it: the same WHERE, no ORDER BY
select count(r1_0.id) from room r1_0 where r1_0.active and ...
-- 3. and 4. The amenities and active-seat counts of exactly this page's rooms
select r1_0.id, a1_0.amenity from room r1_0 join room_amenity a1_0 on r1_0.id=a1_0.room_id where r1_0.id in (?,?,?)
select s1_0.room_id, count(*) from seat s1_0 where s1_0.room_id in (?,?,?) and s1_0.active=true group by s1_0.room_id
```

**No N+1.** The number of statements doesn't depend on the number of rooms, amenities or seats.

- **Amenities are loaded per page, not per room.** `Room.amenities` is a lazy element collection,
  so touching it room by room would cost one query each. The search never touches it. It loads the
  amenities of the whole page in one `IN` query, and the active-seat counts in one grouped query.
  An empty page needs neither.
- **No collection fetch join with pagination.** Fetching the amenities in the page query would make
  the rows per room vary, so the database couldn't page rooms correctly.
  - Hibernate 7.4 pages most such queries in SQL itself: it pages the rooms in a derived table, then
    joins the collection.
  - When it can't, for example when the `ORDER BY` uses the fetched collection, it pages in memory
    after loading every matching row, with only a warning (HHH90003004).
  - `hibernate.query.fail_on_pagination_over_collection_fetch=true` (`application.yml`) turns that
    case into an error.
- **Details** fetch-join the amenities. That's safe there, because the query isn't paginated and
  returns at most one room. Both seat counts come from one aggregate:
  `count(*), count(case when s.active then 1 end)`.
- **Seats** are one query, joined with `room` so that the room's own `active` flag is checked in the
  same statement. Only an empty result costs a second query, which tells an active room without
  active seats (`[]`) from a missing or inactive one (404).

**Indexes.** None added; the existing ones serve these queries (§6.2).

- The amenity `EXISTS` is a lookup in `room_amenity_pkey (room_id, amenity)`.
- The seat-count subquery and the batch count use the `room_id` leading column of
  `seat_active_room_idx (room_id) WHERE active` or of `seat_room_label_unique`.
- The room table holds one row per physical room, which PostgreSQL scans faster than it could use
  an index for `floor`, `room_type` or `active`. Revisit with `EXPLAIN` if that ever changes. No
  performance figures are claimed; they come with the Phase 3 benchmarks.

**Representation.** Records built field by field from the entities, so `version`, the audit
timestamps and future internal fields never reach a client.

- `RoomSummaryResponse`: `id`, `code`, `name`, `floor`, `roomType`, `openingHours` (`opensAt`,
  `closesAt`, as ISO-8601 local times `HH:mm:ss`), `amenities` (always in the enum's order) and
  `activeSeats`.
- `RoomDetailsResponse`: the same, plus `description` (`null` when empty) and `totalSeats`.
- `SeatResponse`: `id`, `label`, `hasPowerOutlet`, `nearWindow`, `active` (always `true` in seat
  browsing). Seats are listed in natural label order (`SeatLabels`): digit runs compare by value, so
  `A2` precedes `A10`, which the database's text order would reverse. Sorting a room's seats in Java
  is fine, because the list isn't paginated.

**OpenAPI.** springdoc documents the parameters from the same annotations that validate them
(limits, defaults, allowed values, the sort pattern). It also documents the success schemas, and
400, 401 and 404 responses as `application/problem+json` with a `Problem` schema, defined once in
`OpenApiConfig`. `ApplicationSmokeIT` checks the generated document.

**Tests.**

| Test | Covers |
|---|---|
| `RoomSortTest`, `SeatLabelsTest`, `RoomSearchCriteriaTest`, `PageResponseTest` | Units |
| `RoomControllerTest` | Web slice with the real security configuration: binding, defaults, every rejection before the service is called, JSON, 404 and 405 |
| `RoomBrowsingIT` | Real HTTP and PostgreSQL on a fixture built for the edge cases (`TestRooms`): an inactive room that matches many filters, retired seats, an active room without active seats, two rooms with the same name, a room with three amenities, labels up to `A12`. Every filter, page, total and sort; details; seats; access. |
| `RoomQueriesIT` | The SQL itself, recorded by a test-only Hibernate `StatementInspector` (`SqlStatementRecorder`): statement counts and shapes, the same statements for 1 room or 7, no joins in the page query, and the in-memory pagination guard |

### 11.8 Room administration API (Step 10)

Seven endpoints in the `room` module, the module they administer (§4): `AdminRoomController`
(`/api/v1/admin/rooms`) and `AdminSeatController` (`/api/v1/admin/seats`), both over
`RoomAdministrationService`.

| Endpoint | Does | Answers | SQL statements |
|---|---|---|---|
| `GET /api/v1/admin/rooms` | Lists rooms of any status: the browsing filters, paging and sorting, plus `active` | 200 `PageResponse<AdminRoomSummaryResponse>` | At most 4 |
| `GET /api/v1/admin/rooms/{id}` | One room, active or not, with every seat | 200 `AdminRoomDetailsResponse` | 2 |
| `POST /api/v1/admin/rooms` | Creates a room, active unless `active` is `false` | 201 + `Location` | 1, plus 1 per amenity |
| `PATCH /api/v1/admin/rooms/{id}` | Changes the fields given; new opening hours must hold the room's blocking reservations (Step 14, §7.10) | 200 `AdminRoomDetailsResponse` | Read, versioned `UPDATE`, seats; plus 1 per amenity added or removed. With opening hours: the row locked first, then one count of the reservations they'd leave out if they differ |
| `PATCH /api/v1/admin/rooms/{id}/status` | Activates or deactivates | 200 `AdminRoomDetailsResponse` | Activating: read, versioned `UPDATE`, seats. Deactivating: the row locked `FOR NO KEY UPDATE` first, then the blocking reservations counted (§7.8), versioned `UPDATE`, seats |
| `POST /api/v1/admin/rooms/{id}/seats` | Adds 1 to 200 seats, all or none | 201 `List<AdminSeatResponse>`, in request order | Room, taken labels, 1 `INSERT` per seat |
| `PATCH /api/v1/admin/seats/{id}` | Relabels, changes features, retires or restores a seat | 200 `AdminSeatResponse` | Read, versioned `UPDATE`; a retirement locks the row `FOR NO KEY UPDATE` first and checks for blocking reservations (§7.8) |

Every request also reads the caller's account once, for authorization (§10.6). A change that
changes nothing writes nothing: no `UPDATE`, the same version.

**Access.** The URL rule `/api/v1/admin/**` → `ADMIN` (§10.5) turns away students (403) and
anonymous callers (401) before any controller runs, so a student learns nothing about validation
either. `RoomAdministrationService` carries `@PreAuthorize("hasRole('ADMIN')")`, which Spring
Security checks before the transaction opens: the service is closed to every other caller, whatever
the URL rules. Since the role comes from the database on every request (§10.6), a disabled
administrator gets 401 and a demoted one 403 from the very next request, with the token they hold.

**Nothing is deleted.** There's no `DELETE`, and Spring MVC answers 405 for one. Reservations refer
to seats (Step 12), and history must survive, so rooms are deactivated and seats retired. What
deactivation will do about reservations is decided in §7.8:

- **Deactivating a room** hides it from the browsing API completely (§11.7: listed nowhere, 404 by
  id), seats and all, because those queries check the room's own `active` flag. Its seats keep their
  own status, so reactivating restores exactly the previous state. Seats can be added to an inactive
  room, and a room can be created inactive, so a room is set up before students see it.
- **Retiring a seat** removes it from students' seat lists and `activeSeats`. It keeps its id and its
  label, which stays taken in the room.
- **A seat never moves.** The seat update has no room field, and a `roomId` member is rejected (400)
  rather than ignored. `Seat.room` is `updatable = false`, and the `seat_room_id_immutable`
  trigger rejects any change of `seat.room_id` from any writer (§6.2).

**Transactions and rollback.** `RoomAdministrationService` is `@Transactional`, read operations
`readOnly`; each request is one transaction. Every write is flushed inside the service method
(`saveAndFlush`, `flush`), so a constraint violation or a stale version surfaces inside the
transaction, which rolls back completely, and the response is built from the flushed state, with the
new version.

- **A batch of seats is atomic.** Labels already taken in the room are refused up front with 409
  `DUPLICATE_SEAT_LABEL`, naming them, in one `label IN (...)` query. That check can't see a seat that
  another transaction is inserting at the same moment, so `seat_room_label_unique` remains the
  authority (§11.6): when it rejects the n-th insert, the exception rolls back the inserts before it.
  `AdminSeatManagementIT` forces exactly that. A competing transaction holds an uncommitted insert of
  one label, the batch passes the check, inserts two seats and waits on the third. When the other
  transaction commits, the constraint rejects the third, and neither of the first two remains.
- **A duplicate code** surfaces from the `INSERT` (or the `UPDATE`) as `room_code_unique` → 409
  `DUPLICATE_ROOM_CODE`. The rest of the request, the room's amenities or its other changes, rolls
  back with it.
- **Concurrent requests**: of eight updates from the same version exactly one succeeds, and of six
  batches with the same labels exactly one creates its seats (`AdminOptimisticLockingIT`).

**Optimistic locking.** Every update names its version and is checked in two layers, before any
change and in the `UPDATE` itself (§11.3). Room updates, status changes and amenity changes each
increment the room's version once. Seat changes increment the seat's version, never the room's.

**Validation.** It happens before the service is called (§11.6), on values already normalized the
way the entities store them (codes and labels trimmed and upper-cased, text trimmed), so the rules
check exactly what will be stored and an entity never sees input it would reject:

| Field | Rule | Matches |
|---|---|---|
| `code` | 1 to 20 letters and digits, single hyphens between them; unique | `room_code_format`, `room_code_unique` |
| `name` | 1 to 100 characters, no control characters | `room_name_not_blank`, the column length |
| `floor` | -10 to 200 | Narrower than the `SMALLINT` column on purpose: anything else is far more likely a typing error |
| `description` | Up to 500 characters; line breaks allowed; blank means none | `room_description_not_blank`, the column length |
| `openingHours` | Both times; whole minutes; closing after opening | `room_hours_valid`; `LocalTime` can't express `24:00` |
| `label` | 1 to 10 letters and digits, single hyphens between them; distinct within a batch | `seat_label_format`, `seat_room_label_unique` |
| `version` | Required on every update, not negative | — |

- Room code, name, description and seat label are composed constraints (`@RoomCode`, `@RoomName`,
  `@RoomDescription`, `@SeatLabel`), so creating and changing share one definition. A partial
  update leaves them out by sending nothing; `@Size(min = 1, ...)` still refuses a blank value.
- Cross-field rules are class-level constraints that report on the field concerned:
  `@ValidOpeningHours` (`openingHours.closesAt`, `openingHours.opensAt`) and `@DistinctSeatLabels`
  (`seats[3].label`, naming the earlier entry it repeats, never the label).
- The identifier pattern is case-insensitive. On the normalized value that makes no difference, but
  the API documentation shows the same pattern, and clients may send codes in any case.

**Representation.** Records built field by field, like the browsing DTOs, but with what
administrators need: `active`, both seat counts and `version` on every room;
`createdAt` and `updatedAt` (`updatedAt` in the list too); every seat, retired ones included, in
natural label order, each with its own `version` and `roomId`. A summary has no seats. `PATCH`
answers carry the new version, so a client can chain updates without reloading.

**No N+1.** The list reuses the browsing search's structure (§11.7): one page query with the filters
as correlated subqueries, its `COUNT` only when needed, then the amenities
(`RoomRepository.findAmenitiesByRoomId`, shared with browsing) and the seat counts, total and
active, of exactly that page's rooms in one grouped query each. Details fetch-join the amenities
(one room, not paginated) and read the seats in one query; the counts are computed from that list.
Amenity changes are applied as differences (`Room.replaceAmenities`), so Hibernate deletes and
inserts only the rows that changed, and setting the same set writes nothing. New seats are one
`INSERT` each: identity keys (`GENERATED BY DEFAULT AS IDENTITY`) keep Hibernate from batching
inserts, because it must read each generated id back. At most 200 per request, all in one
transaction. No performance figures are claimed. `AdminQueriesIT` pins every statement count.

**Indexes.** None added (§6.2). The taken-labels check and the seat counts use the `room_id`
leading column of `seat_room_label_unique`, and the list's predicates run on the small `room` table.

**Audit trail.** Every change is logged at INFO with the administrator's account id and the version
transition, such as `Admin 1 updated room 11 (version 1 -> 2)`, or "nothing to change". The log is
the only record of who changed what (§18).

**OpenAPI.** Both controllers declare 401 and 403 for every operation, and each operation its 400,
404 and 409 as `application/problem+json`. `CurrentUser` arguments are left out of the document
for every operation (§11.9), and the members that exist only to be rejected (`active`, `roomId`)
are `@Schema(hidden = true)`. The request schemas show the validation limits (`minLength`,
`maxLength`, `pattern`, `minimum`, `maximum`, `minItems`, `maxItems`) from the same annotations
that enforce them. `ApplicationSmokeIT` checks the generated document.

**Tests.**

| Test | Covers |
|---|---|
| `RoomTest` | The new entity methods: code, floor and type changes, amenities replaced by difference |
| `RoomAdministrationRequestsTest` | Every request rule with its exact message, with a plain Bean Validation `Validator` |
| `AdminRoomControllerTest` | Web slice with the real security configuration: 401 and 403 first, every rejection before the service is called, wrong JSON types named, 201 and `Location`, 409, 405, JSON |
| `AdminRoomManagementIT`, `AdminSeatManagementIT` | Real HTTP and PostgreSQL on the `TestRooms` fixture: every operation checked in the database and through the student API, rollback of duplicates and of a batch rejected halfway |
| `AdminOptimisticLockingIT` | Versions, stale and unknown versions, concurrent writers, and the lost update caught by the versioned `UPDATE` |
| `AdminAccessIT` | Anonymous, student, administrator, disabled and demoted administrator on every endpoint; method security on the service |
| `AdminQueriesIT` | Recorded SQL of every operation (`SqlStatementRecorder`) |

### 11.9 API documentation (Step 11)

springdoc generates the OpenAPI 3.1 document from the controllers and DTOs. Nothing is written by
hand but `OpenApiConfig` and the annotations next to the code they describe. The dev profile serves
it with Swagger UI ([development guide, "API documentation"](development.md#api-documentation-swagger-ui)).

- **The caller is never a parameter.** A `CurrentUser` argument comes from the access token
  (§10.9). springdoc took it for a required query parameter `currentUser` of
  `GET /api/v1/users/me` (since Step 6), published the internal `CurrentUser` type as a schema, and
  Swagger UI's "Try it out" demanded a value. `OpenApiConfig` now registers the type with springdoc
  as one to ignore, like `HttpServletRequest`, so no operation can show it, present or future. The
  per-parameter `@Parameter(hidden = true)` of Step 10 is gone.
- **Every operation documents its errors** as `application/problem+json` with the `Problem`
  schema: 401 unless it's public, 403 for administration, 400 when it takes input, 404 when it
  addresses an id, and 409 when it writes (the login excepted). Successful responses are documented
  as `application/json` (`springdoc.default-produces-media-type`) rather than `*/*`.
- **Authentication and the account,** undocumented before, now have summaries and their responses:
  the login's 200 (with `Cache-Control: no-store`), 400 and 401 `INVALID_CREDENTIALS`; the
  registration's 201, 400 and 409 `DUPLICATE_EMAIL`; `/users/me`'s 200 and 401. Their DTOs carry
  descriptions and examples, and passwords are `format: password`.
- **Tags group the operations:** Authentication, Account, Rooms, Room administration, and since
  Step 13 Reservations and Reservation administration. Availability is documented under Rooms,
  whose path it extends.
- **`@NotBlank` text is documented as never empty.** swagger-core turns `@NotBlank` into
  `minLength: 1`, but a `@Size(max = ...)` on the same property then overwrites the minimum with
  `0`, which told clients an empty email was fine. A `ModelConverter` in `OpenApiConfig` restores
  the `1` once swagger-core has resolved a record and applied its Bean Validation annotations. A
  springdoc `PropertyCustomizer` runs too early for that.
- **The `Problem` schema** marks the members every problem has as required (`type`, `title`,
  `status`, `detail`, `code`, `timestamp`), with `type` and `instance` as URI references.
- **Bearer JWT.** One `bearerAuth` scheme (HTTP, `bearer`, `JWT`) is required by the whole document.
  Registration and login override it with an empty requirement. Swagger UI's "Authorize" button
  takes the token and sends it with every request.

**The document is tested as a contract** (`ApplicationSmokeIT`):

- every operation, and exactly its parameters, with where each is sent. A new endpoint fails the
  test until it's listed: 20 operations since Step 13.
- the error responses each kind of operation must document, and their media types.
- the complete list of schemas: request and response records only, no entity, no `CurrentUser`.
- a real 400, 401 and 404 against the documented `Problem` schema: every required member present,
  nothing undocumented.
- tags, summaries, request limits (`minLength`, `maxLength`, `format`) and the security scheme.

### 11.10 Reservation API (Step 13)

Packages `reservation` and `availability`; the rules are §7 and §8, the security §10.5.

| Operation | Who | Request | Success | Errors (beyond 401, and 403 for administration) |
|---|---|---|---|---|
| `POST /api/v1/reservations` | any signed-in user, for themselves | `CreateReservationRequest`: `seatId`, `startTime`, `endTime` | 201 `ReservationResponse`, `Location` | 400 (validation, malformed body, the time rules), 404 (no bookable seat), 409 (`SEAT_ALREADY_RESERVED`, `OVERLAPPING_RESERVATION`, `RESERVATION_LIMIT_REACHED`), 503 |
| `GET /api/v1/reservations/my` | the caller | `status` (repeatable), `from`, `to`, `page`, `size`, `sort` | 200 `PageResponse<ReservationResponse>` | 400 |
| `GET /api/v1/reservations/{id}` | the owner | | 200 `ReservationResponse` | 400, 404 (unknown, or someone else's) |
| `DELETE /api/v1/reservations/{id}` | the owner | | 200 `ReservationResponse`, `CANCELLED` | 400, 404, 409 (`RESERVATION_NOT_CANCELLABLE`, `CANCELLATION_DEADLINE_PASSED`, `OPTIMISTIC_LOCK_CONFLICT`) |
| `POST /api/v1/reservations/{id}/check-in` (Step 15) | the owner | no body | 200 `ReservationResponse`, `CHECKED_IN` | 400, 404, 409 (`CHECK_IN_TOO_EARLY`, `CHECK_IN_TOO_LATE`, `INVALID_STATUS_TRANSITION`, `OPTIMISTIC_LOCK_CONFLICT`) |
| `GET /api/v1/rooms/{id}/availability` | any signed-in user | `startTime`, `endTime` (required) | 200 `RoomAvailabilityResponse` | 400 (missing or malformed times, the time rules), 404 (unknown or inactive room) |
| `GET /api/v1/admin/reservations` | `ADMIN` | `userId`, `roomId`, `seatId`, `status`, `from`, `to`, `page`, `size`, `sort` | 200 `PageResponse<AdminReservationResponse>` | 400 |
| `DELETE /api/v1/admin/reservations/{id}` | `ADMIN` | `reason` (optional: one line, at most 255 characters) | 200 `AdminReservationResponse`, `CANCELLED` | 400, 404, 409 (`RESERVATION_NOT_CANCELLABLE`, `OPTIMISTIC_LOCK_CONFLICT`) |

**The booking rules** (`BookingPolicy`, bound from `studyroom.booking.*` and checked at startup; a
setting that makes no sense, such as slots that don't divide a day, stops the application):

| Setting | Default | Rule | Boundary |
|---|---|---|---|
| `time-zone` | `America/Los_Angeles` | The zone of opening hours, the slot grid and the horizon's calendar days | |
| `slot` | `30m` | Start and end are whole multiples of it after local midnight, without seconds | |
| `max-duration` | `4h` | The elapsed time from start to end | inclusive |
| (none) | | The start isn't before now | a start at "now" is allowed |
| `horizon` | `7d` | The start is no later than the same local time that many calendar days ahead | inclusive |
| (the room's hours) | | Start at or after opening, end at or before closing, on the same local date | inclusive both ends |
| `max-active-reservations` | `3` | `CONFIRMED` or `CHECKED_IN` reservations whose end is after now, the new one included | ended ones don't count |
| `cancellation-cutoff` | `15m` | The owner cancels while now is before start minus the cutoff | exclusive |
| `check-in.opens-before`, `check-in.closes-after` | `15m`, `15m` | The owner checks in from start minus the first to start plus the second, and before the end (§8.1) | inclusive both ends |
| (the job) | | A confirmed reservation is a no-show once start plus `closes-after` is before now; a checked-in one is completed once its end is at or before now (§8.2) | the no-show exclusive, the completion inclusive |
| `retry.max-attempts`, `retry.initial-backoff`, `retry.max-backoff` | `3`, `50ms`, `500ms` | §7.4 | |

**Times.** Requests carry ISO-8601 timestamps with an explicit offset. Any offset is accepted, and
only the instant counts: `10:00:00-08:00` and `18:00:00Z` are the same booking. A booking body's
times are read by `IsoOffsetDateTimeDeserializer`, which, unlike Jackson's own, refuses a JSON number
(epoch seconds say nothing of the client's offset, and milliseconds read as seconds land millennia
ahead) and a string without an offset: 400 `MALFORMED_REQUEST`, naming the member. Query parameters
are parsed as ISO date-times with an offset (`@DateTimeFormat`); without one they're 400
`INVALID_PARAMETER`. Responses carry UTC instants. The test JVMs run in America/New_York, the library
in America/Los_Angeles, and tests evaluate both daylight-saving nights (§12).

**Responses.** `ReservationResponse` holds the id, status, interval, the room (`ReservedRoom`: id,
code, name, floor) and seat (`ReservedSeat`: id, label), when it was made, checked in and cancelled,
who cancelled it (`OWNER` or `ADMINISTRATOR`, derived from the foreign keys), the reason, and its
`version` (Step 15): 0 when booked, one more with each change, so a client can tell which of two copies
is newer, though no owner's request sends it back. It has no user id. `AdminReservationResponse` adds
the owner (`ReservationOwner`: id, full name, email), the canceller's account id and the update time.
The owners are read for a whole page in one query (`UserService.findSummaries`), as a projection, so
no account entity, and no password hash, is loaded. `RoomAvailabilityResponse` holds the room, the
interval, its number of active seats, and the free ones (`AvailableSeatResponse`) in natural label
order.

**Lists** are paged like rooms (`page` from 0 to 10,000, `size` 1 to 50, 10 by default) and sorted by
an allow-listed field (`startTime` or `createdAt`, `,asc` or `,desc`; `startTime,desc` by default),
ties broken by id in the same direction. `status` repeats; `from` and `to` keep the reservations that
overlap `[from, to)`: ending after `from`, starting before `to`, and `to` must be after `from` (400
`INVALID_TIME_RANGE`). Filters are JPA Criteria (`ReservationSpecifications`); the page query fetches
each reservation's seat and room with inner joins, the count query fetches nothing, and a room filter
is a subquery on its seats rather than a join. A page is therefore one query, plus its total unless
the page shows it, plus one for the owners in the administrators' search (`ReservationStatementsIT`).

**Transactions.** A booking: one transaction per attempt, around nothing but the attempt
(`BookingAttempt`, §7.3), the retry outside it. A cancellation: one read-write transaction, flushed
inside it, so a stale version surfaces as 409 before the response is built. A check-in: the same
(Step 15, §8.1). The lifecycle job: one transaction per batch (§8.2). Reads: one read-only transaction
each.

## 12. Time handling

- Instants are stored as `timestamptz` (UTC) and handled as `Instant` in Java.
- **Reservation intervals** are half-open, `[start_time, end_time)`, of `timestamptz` instants
  (Step 12). The entity refuses a start or end more precise than a microsecond, which
  `timestamptz` would round; event times such as a check-in are truncated to microseconds, like the
  audit timestamps.
- **Verified across a daylight-saving change.** On 2026-11-01, 01:30 happened twice in New York, the
  test JVMs' zone. A reservation from the first 01:30 to the second is stored and read back with both
  instants exact, and PostgreSQL computes its length as 3,600 s (`ReservationRepositoryIT`). The JDBC
  session runs in the JVM's zone too, so a conversion through local time anywhere would show.
- **The library's time zone** (`studyroom.booking.time-zone`, America/Los_Angeles by default, Step
  13) decides everything local: opening hours and the slot grid are wall-clock times there, and the
  booking horizon counts its calendar days. Everything else compares instants.
  - **Durations are elapsed time.** On the night the clocks go back, local 00:00 to 04:00 is five
    hours, longer than the 4-hour maximum; on the night they go forward, local 00:00 to 04:30 is
    three and a half.
  - **The repeated hour is told apart by its offset:** `01:30-07:00` and `01:30-08:00` are an hour
    apart, and both are on the grid.
  - **The horizon is calendar days:** seven days ahead is 169 hours across the autumn change, 167
    across the spring one, always the same local time.
  - **Opening hours are the wall clock on either side of a change:** the same UTC hour is 08:00 the
    day before the clocks go back, and 07:00, before opening, the day they do.
  - A zone whose offset isn't whole hours keeps its own grid: in Asia/Kathmandu (UTC+05:45), 10:00
    local is 04:15 UTC, on the grid (`BookingPolicyTest`).
- **Clients send any offset.** Booking times and query parameters need an explicit offset; only the
  instant counts. Responses are UTC.
- **Instants beyond the calendar.** A timestamp may name any year up to ±999,999,999, yet an instant
  near those ends has no local date in the library's zone: converting it threw `DateTimeException`,
  so a booking or an availability request with such times got a 500 and an error in the log. Such an
  instant is now off the slot grid, a 400 `INVALID_TIME_RANGE` like any other off-grid time (Step 21,
  from the final review; `BookingPolicyTest`, `BookingRulesIT`, the availability scenarios).
- An injected `java.time.Clock` is the only source of "now": a booking reads it once per attempt
  for all its rules, a check-in once, and the lifecycle job passes its run's instant to SQL as
  parameters (§8.2). Tests pin the clock, and call the job with the instants they choose. The
  booking tests derive their daylight-saving dates from the configured zone's rules, relative to the
  clock, rather than fixing dates (`BookingTimeZoneIT`); the policy's unit test uses the known 2026
  changes of America/Los_Angeles (`BookingPolicyTest`).

## 13. Testing strategy

| Level | Tooling | Runs in | Examples |
|---|---|---|---|
| Unit | JUnit Jupiter, Mockito, AssertJ | Surefire (`*Test`) | `UserTest`, `RoomTest`, `SeatTest`, `ErrorCodeTest`, `ApplicationExceptionsTest`, `DatabaseErrorTranslatorTest`; JWT configuration, issuing and validation (`JwtPropertiesTest`, `TokenServiceTest`, `AccessTokenValidationTest`); login rules (`AuthServiceTest`); authorities from the stored account (`AccountPrincipalConverterTest`); registration rules and hashing (`RegistrationRequestTest` with a plain Bean Validation `Validator`, `RegistrationServiceTest`); `UserServiceTest`; the reservation lifecycle and entity (`ReservationStatusTest`, `ReservationTest`); the booking rules with a fixed "now", daylight saving and the settings' binding and validation (`BookingPolicyTest`, with `ApplicationContextRunner`); the retry with a recording sleeper (`TransientFailureRetryTest`); `ReservationSortTest`, `ReservationSearchCriteriaTest` **(implemented)** |
| Web slice | `@WebMvcTest`, with a test-only controller nested in the test class where no real one exists | Surefire (`*Test`) | `GlobalExceptionHandlerTest`: every error category over HTTP, security filters left out. `AuthControllerTest`: login and registration with the real security configuration, including passwords kept out of debug logs. `BearerTokenAuthenticationTest`: the real filter chain with a mocked account lookup, including a failing one. `ReservationControllerTest`: the reservation endpoints with the real security configuration and mocked services: the caller from the token, strict bodies and timestamps, every parameter. **(implemented)** |
| Error handling over real HTTP | `@SpringBootTest(RANDOM_PORT)` + Testcontainers + nested test-only controllers (and a `@Repository` probe) | Failsafe (`*IT`) | `DatabaseErrorHandlingIT`: real constraint violations (overlapping reservations included), stale updates and SQL errors, translated. `FatalErrorHandlingIT`: a fatal JVM error reaches the client as a generic 500. **(implemented)** |
| JPA slice | `@PostgresJpaTest` (`@DataJpaTest` + Testcontainers) | Failsafe (`*IT`) | `UserRepositoryIT`, `RoomRepositoryIT`, `SeatRepositoryIT`, `ReservationRepositoryIT`, `AppUserTableIT`, `RoomTablesIT`, `ReservationTableIT`, `DatabaseMigrationIT` **(implemented)** |
| Optimistic locking | `@PostgresJpaTest` with the test transaction switched off; explicit `TransactionTemplate` boundaries | Failsafe (`*IT`) | `RoomOptimisticLockingIT`: interleaved, committed transactions **(implemented)** |
| Reservations (Step 12) | Unit tests; `@PostgresJpaTest` with plain SQL, with JPA, and with `EXPLAIN` on a realistic data shape (plus `SqlStatementRecorder`); committed, competing transactions with staged locks and a start latch | Surefire (`*Test`), Failsafe (`*IT`) | `ReservationStatusTest`, `ReservationTest`: the lifecycle and what each change records. `ReservationTableIT`: every database rule with plain SQL. `ReservationRepositoryIT`: the mapping, exact instants across a DST change, lazy associations, versions, every query, and overlaps PostgreSQL refuses though Java accepts them. `ReservationQueryPlansIT`: the index each query uses. `ReservationConcurrencyIT`: staged and free races, and optimistic locking (§7.7) **(implemented)** |
| Database role | Testcontainers + Flyway API, no Spring | Failsafe (`*IT`) | `DatabaseRoleIT`: the role script, and all migrations run as the non-superuser role, which installs `btree_gist` itself but can't create an untrusted extension **(implemented)** |
| Security over real HTTP | `@SpringBootTest(RANDOM_PORT)` + Testcontainers; fixture accounts (`TestUsers`), changed with plain SQL behind their tokens' back; hand-built tokens (`TestJwts`); test-only probes (`SecurityProbes`) | Failsafe (`*IT`) | `AuthenticationIT`: login, token claims, `/users/me`, indistinguishable rejections, nothing secret logged. `SecurityRulesIT`: public and protected paths, invalid tokens, roles, method security, actuator, docs and discovery exposure, no sessions. `DatabaseBackedAuthorizationIT`: disabled, re-enabled, deleted, demoted and promoted accounts with tokens issued before the change. `DatabaseOutageIT`: the database stopped mid-test. `RegistrationIT`: register, then log in, then `/users/me`; duplicates, including 12 concurrent registrations of one email; rejected input and roles; nothing secret leaked. **(implemented)** |
| Demo data | `ApplicationContextRunner` with stand-in beans; `@SpringBootTest(RANDOM_PORT)` + Testcontainers | Surefire (`*Test`), Failsafe (`*IT`) | `DemoCatalogTest`: the dataset. `DemoDataSeederGateTest`: the profile-and-setting gate and the password checks. `DemoDataSeederIT`: seeding real PostgreSQL, the seeded accounts logging in, repeated and concurrent runs, partial and conflicting data, the administrator address never promoted **(implemented)** |
| Room browsing | Unit tests; a `@WebMvcTest` slice with the real security configuration; `@SpringBootTest(RANDOM_PORT)` + Testcontainers with a fixture of rooms (`TestRooms`) and a SQL recorder (`SqlStatementRecorder`, a Hibernate `StatementInspector`) | Surefire (`*Test`), Failsafe (`*IT`) | `RoomSortTest`, `SeatLabelsTest`, `RoomSearchCriteriaTest`, `PageResponseTest`. `RoomControllerTest`: parameters, rejections, JSON. `RoomBrowsingIT`: filters, pages, sorts, details, seats and access over HTTP. `RoomQueriesIT`: the SQL, statement counts, no N+1 (§11.7) **(implemented)** |
| Room administration | Unit tests with a plain Bean Validation `Validator`; a `@WebMvcTest` slice with the real security configuration; the room tests' context (`TestRooms`, `SqlStatementRecorder`) with real HTTP (`ApiClient`), committed transactions, and plain JDBC for competing transactions and row locks | Surefire (`*Test`), Failsafe (`*IT`) | `RoomAdministrationRequestsTest`: every rule. `AdminRoomControllerTest`: access, binding, rejections, JSON. `AdminRoomManagementIT`, `AdminSeatManagementIT`: every operation in the database and through the student API, rollback. `AdminOptimisticLockingIT`: versions, stale updates, concurrent writers, the lost update. `AdminAccessIT`: roles, disabled and demoted administrators, method security. `AdminQueriesIT`: the SQL (§11.8) **(implemented)** |
| Booking API (Step 13) | `@BookingApiTest`: `@SpringBootTest(RANDOM_PORT)` + Testcontainers, a context of its own with a `MutableClock` in place of the system clock everywhere, fixture accounts, the booking catalog (`BookingFixture`) and the SQL recorder; real HTTP (`ApiClient`, `BookingApi`); held transactions on connections of their own (`HeldTransaction`) and `pg_stat_activity` (`LockWaits`) for staged races | Failsafe (`*IT`) | `BookingRulesIT`, `BookingTimeZoneIT`: every rule and boundary, daylight saving. `CancellationIT`, `ReservationListsIT`, `AvailabilityIT`, `ReservationAccessIT`, `ReservationAwareDeactivationIT`. `BookingConcurrencyIT`: free and staged races (§7.7). `ReservationStatementsIT`: the booking's lock order in SQL, no N+1 **(implemented)** |
| Concurrency | Thread pool + start latch against real PostgreSQL | Failsafe (`*IT`) | Many simultaneous bookings for one seat: exactly one succeeds. Applied to registration (12 at once), demo seeding (3 seeders at once), room updates (8 at once), seat batches (6 at once), reservations at the database level (8 transactions at once, Step 12) and through the booking API (8 requests at once, Step 13; up to 100 at once, Step 14) **(implemented)** |
| Check-in and the lifecycle (Step 15) | `@BookingApiTest` with the job called directly at chosen instants (its schedule is off in every test context); held transactions running the job's own statements as another instance's batch in progress; log capture; an `ApplicationContextRunner` for the schedule | Surefire (`*Test`), Failsafe (`*IT`) | `CheckInIT`: the window to the microsecond on both sides, the end, every status, others' reservations, a disabled account, daylight saving. `ReservationLifecycleIT`: both changes at their boundaries, repeated runs, downtime, batches and their transactions, a refused row, the trigger, the quota, availability, history, deactivation, logs and metrics. `LifecycleConcurrencyIT`: the races of §8.4. `LifecycleConfigTest`: the schedule and its settings. `ReservationQueryPlansIT`: the job's plans **(implemented)** |
| The availability cache (Step 16) | Unit tests with a clock the test moves and an `ApplicationContextRunner` with Boot's Redis auto-configuration (no Redis); `@CachedBookingApiTest`, the booking tests' context with caching on and a Redis 8.10.3 container of its own (`RedisContainerConfiguration`); a second, complete application on the same containers; a TCP proxy the test cuts, stalls and restores (`TcpProxy`); a listening socket that counts connections | Surefire (`*Test`), Failsafe (`*IT`) | `RedisCircuitBreakerTest`, `CacheConfigTest`: the breaker, the settings, the Redis client's adjustments. `AvailabilityCacheFormatTest`: keys and the pinned format. `AvailabilityServiceTest`: where each rule is checked. `AvailabilityCacheIT`: hits without SQL, the TTL, offsets, every invalidation, rollback, PostgreSQL deciding, security, what's stored. `AvailabilityCacheRaceIT`: the late write in both orders, 8 concurrent misses on one query, readers racing bookings. `MultiInstanceCacheIT`, `RedisOutageIT`, `CacheDisabledIT`. And every `AvailabilityScenarios` test twice, as `AvailabilityIT` (caching off) and `CachedAvailabilityIT` (on) (§9.2) **(implemented)** |
| Load and resource limits (Step 14) | `@BookingApiTest` with `Race` (dedicated threads, one start latch, tallies and durations) and `ReservationInvariants` (the table checked on its own terms after each race); a constrained context of its own (a pool of 3, a 500 ms wait); real HikariCP pools in a unit test; k6 outside the build | Surefire (`*Test`), Failsafe (`*IT`); benchmarks by hand | `HighConcurrencyBookingIT`, `ConstrainedResourcesIT`, `OpeningHoursChangeIT` (§7.7, §7.10, §7.11). `ConnectionPoolExhaustionTest`, `ProblemAuthenticationFailureHandlerTest`. The k6 benchmarks (`benchmarks/`, §7.12) aren't in the build: a load test on a shared CI runner measures the runner. **(implemented)** |
| Smoke | `@SpringBootTest(RANDOM_PORT)` + `RestTestClient` + Testcontainers, API docs enabled as in the dev profile | Failsafe (`*IT`) | Health, probes, Swagger UI, protected actuator paths, and the OpenAPI document as a contract (§11.9): operations and their parameters, documented errors, schemas, the `Problem` schema against real problems, Bearer authentication **(implemented)** |
| Strict request bodies | Web slices; real HTTP and PostgreSQL | Surefire (`*Test`), Failsafe (`*IT`) | `GlobalExceptionHandlerTest`, `AuthControllerTest`, `AdminRoomControllerTest`: unknown members named with their path, unusual names not quoted, values never echoed, explicit nulls still "keep". `AdminRoomManagementIT`, `AdminSeatManagementIT`, `RegistrationIT`, `AuthenticationIT`: a refused request changes nothing in the database **(implemented)** |

- **`./mvnw test`** runs only the fast unit and slice tests, with no Docker needed.
- **`./mvnw verify`** runs everything.
- **One PostgreSQL 18.6 container per Spring test context.** `TestcontainersConfiguration` declares
  it as a `@ServiceConnection` bean, so Spring starts and stops it with the context. Every class
  annotated `@PostgresJpaTest` has the same configuration, so they share one cached context and one
  container. The container uses the same image and `initdb` settings as `docker-compose.yml`. Tests
  never connect to the development database.
- **Constraint tests make the SQL actually run.** JPA tests `saveAndFlush` inside the test
  transaction, which is rolled back afterwards. Then they assert the PostgreSQL error itself: its
  SQLSTATE and the violated constraint or column, read from the driver's `PSQLException`.
  `AppUserTableIT` uses plain SQL, so the rules are proven independent of the Java code.
- **Time is controlled.** JPA tests run on a `MutableClock`, so audit timestamps are exact and
  advancing time is deterministic. The test JVMs also run in `America/New_York`, so accidental
  time-zone conversions fail on every machine, including UTC build servers.
- **Tests that must commit clean up after themselves.** Real concurrency needs committed
  transactions, which can't be rolled back. `RoomOptimisticLockingIT` creates only rows it can
  recognize (room codes starting with `LOCK-`) and deletes them after each test.
  `ReservationConcurrencyIT` does the same with `RACE-` rooms and `race-` accounts. It deletes their
  reservations first, since the restrictive foreign keys would otherwise keep the seats and accounts.
  The shared container therefore stays clean for the rolled-back tests.
- **Mockito is loaded as a Java agent** at JVM startup instead of self-attaching at runtime, which
  current JDKs warn about.
- **Tests sign tokens with their own key.** `src/test/resources/config/application.yml` holds a
  dedicated, public test-only key. Spring Boot reads that file after `application.yml`, on the test
  classpath only. Integration tests send real tokens from `TokenService` or a real login, as clients
  do, and always for committed fixture accounts: every request is authorized with its account as
  stored, so a token for an account that doesn't exist gets a 401.
- **The outage test has a database of its own.** `DatabaseOutageIT` stops its PostgreSQL container
  halfway through. A unique property gives it a context, and so a container, no other class shares,
  and `@DirtiesContext` closes that context afterwards.
- **So does the demo-data test.** `DemoDataSeederIT` commits what it seeds. Its unique property
  (`app.demo.seed-enabled=true`) gives it its own context and container, and each test removes the
  demo rows first, so every test starts from the same state.
- **And the room tests.** `RoomBrowsingIT`, `RoomQueriesIT` and the `Admin*IT` classes import
  `TestRooms` and the SQL recorder, which no other class does, so they share a context and container
  of their own. `TestRooms.reset()` replaces every room with the same committed fixture before each
  test, whatever the previous test changed.
- **And the booking tests** (Step 13). Every class annotated `@BookingApiTest` shares one context
  and one container, which nothing else uses, so `BookingFixture.reset()` may delete every
  reservation, room and seat before each test. The context's clock is a `MutableClock`, made
  `@Primary` over the system clock by `TestClockConfiguration`, so tokens, auditing, error timestamps
  and the booking rules all read the same controlled time; tokens are issued per request, after the
  clock is set. Times are built from the clock and the configured zone, never fixed.
- **And the cache tests** (Step 16). Every class annotated `@CachedBookingApiTest` shares one context,
  with its own PostgreSQL and Redis containers; `BookingFixture.reset()` creates each test's rooms with
  new ids, so whatever earlier tests cached never belongs to a later test's rooms. `RedisOutageIT`
  (Redis behind a proxy) and `CacheDisabledIT` (Redis's address on a counting socket) have contexts of
  their own. Only these tests start Redis: the rest of the suite, CI included, needs none, and a
  context with caching off never connects to it.
- **Races are staged, not hoped for.** Where a test needs two transactions interleaved in one exact
  order, it holds the database lock itself, over a separate JDBC connection. That lock is an
  uncommitted insert of a seat label, a reservation or a cancellation, or a `SELECT ... FOR UPDATE`
  on a room or a reservation. It waits, through `pg_stat_activity`, until the requests under test
  are blocked on that lock, then commits or rolls back. The outcome is then the same on every run.
  - The booking tests hold their transactions on connections outside the application's pool
    (`HeldTransaction`), so the requests under test never wait for a connection.
  - **To stop a request right after it took its row locks,** a test locks the whole `reservation`
    table (`LOCK TABLE ... IN ACCESS EXCLUSIVE MODE`). The request then waits at its first statement
    that reads reservations (a booking's quota count, a deactivation's check), still holding every
    row lock it took before, while the test sends the competing request.
  - **To choose a deadlock's victim,** the test's own transaction sets a long `deadlock_timeout`
    (as the container's superuser), so PostgreSQL's detector runs, and aborts, in the booking's
    session.
- **Free races assert what must hold, and report what happened.** When 8 transactions are released
  at once, the interleaving differs from run to run, and so does the way losers are refused
  (`23P01` or `40P01`). The test asserts the invariants: one winner, no committed overlap, and every
  refusal comes from PostgreSQL. It logs the tally and the time taken (§7.3).
- **Plans are checked, not assumed.** `ReservationQueryPlansIT` runs `EXPLAIN` on the exact SQL each
  repository query sends, on a realistic shape of data with fresh statistics, and fails if a query
  stops using the index its documentation names. With only a few rows, any plan would do, so it
  wouldn't tell.
- **Query counts are measured, not assumed.** `SqlStatementRecorder` records, per thread, the SQL
  Hibernate sends. Tests that call a service on the test thread see exactly its statements, so a
  lazy-loading regression (N+1) or a filter moved into Java fails the build.
- **The suite is self-contained.** It reads no `.env`, needs no running database and no IDE, and
  embeds no machine-specific path; Docker is the only prerequisite. CI runs it on Linux unchanged
  (§13.1).
- **The frontend has tests of its own** (Step 18): component tests against a fake of the API's
  contract, and browser smoke tests against the real backend (§14.8).

### 13.1 Continuous integration (Step 11)

`.github/workflows/backend-ci.yml` runs the build a developer runs, on a GitHub-hosted Linux runner.

| Aspect | Choice | Why |
|---|---|---|
| Triggers | Pushes to `main`, pull requests targeting `main`, manual dispatch | Every change to `main` is verified before and after it lands |
| Runner | `ubuntu-24.04`, not `ubuntu-latest` | The image, and with it Docker, `unzip` and the preinstalled JDKs, changes only when the workflow does. `ubuntu-latest` moves to Ubuntu 26.04 in November 2026. |
| JDK | Temurin 21 through `actions/setup-java` with `cache: maven` | The project's JDK. The cache holds `~/.m2/repository` and the wrapper's Maven distribution, keyed on `pom.xml` and `maven-wrapper.properties`. |
| Command | `./mvnw -B -ntp clean verify` in `backend/` | The local build exactly: no CI-only profile, flag or skipped test. `-B` keeps the log plain, `-ntp` leaves out download progress. |
| Databases | Testcontainers on the runner's Docker | Every test context gets a disposable PostgreSQL 18.6, as on a laptop. No service container, no shared database, no H2. |
| Secrets | None | Testcontainers makes throwaway credentials, tokens are signed with the public test-only key, and `.env` is never read |
| Token | `permissions: contents: read`; checkout with `persist-credentials: false` | Least privilege: the job only reads the repository and leaves no credential in `.git/config` |
| Supply chain | Actions pinned to full commit SHAs, with the release in a comment; Maven's download checked against its SHA-256 by the wrapper | A tag can be moved to other code; a SHA can't. Releases younger than about two weeks weren't picked. |
| Time limits | 25 minutes for the build step, 30 for the job | A hung test or container can't hold a runner for GitHub's default six hours |
| Concurrency | A pull request's superseded runs are cancelled; runs on `main` always finish | Saves runner time without losing the result of any commit on `main` |
| Diagnostics | `docker version` before the build; Surefire and Failsafe reports uploaded on failure, for 7 days | A failed run can be examined without running it again |

**Checked before the first push.** actionlint 1.7.12 finds no problems in the workflow. The build
command also ran on a Linux export of the commit (`git archive`, so LF line endings and file modes as
a checkout gets them) in an Ubuntu 24.04 container with Temurin 21 and the host's Docker. That run
showed that the wrapper needs `unzip` on Linux: without it, it downloads Maven's `.tar.gz`, whose
SHA-256 isn't the configured one, and stops. GitHub's runner image has `unzip`; the
[development guide's troubleshooting table](development.md#troubleshooting) covers other machines.

Step 20 added two workflows on the same rules: `frontend-ci.yml` (the web app's checks and tests) and
`containers-ci.yml` (both images built, the stack started and smoke-tested), described in §15.7.

## 14. Frontend

Step 18 added the student-facing web app in `frontend/`: React 19 and TypeScript (strict) on Vite.
Students sign in or register, browse rooms, choose a time, see the free seats, book, check in, cancel
and read their history. It's a client of the API in §11 and nothing more. **The backend decides**
every booking, cancellation and check-in; the app offers the choices the rules allow and explains the
server's answers. Step 19 added the administrators' area to the same app (§14.9). Neither step
changed the backend.

### 14.1 One origin

```text
  browser ── http://localhost:5173 ──> Vite dev server ──┬─ /            the app (index.html, modules)
                                                          └─ /api/...    proxied to http://localhost:8080
```

- The app calls `/api/v1/...` on its own origin. In development, Vite's proxy forwards `/api` to
  Spring Boot (`STUDYROOM_API_PROXY_TARGET`, read by Vite's configuration only, never shipped to the
  browser); `vite preview` does the same for the production build.
- So the backend needs no CORS rule (§10.7), and the bearer token is only ever sent to the origin that
  served the app. Requests carry no cookies (`credentials: 'omit'`) and bypass the HTTP cache.
- A deployment must keep this shape: a reverse proxy serving the built files, forwarding `/api` to the
  backend, and answering every other path with `index.html`. The Docker deployment does, with Nginx
  (§15.3).

### 14.2 Structure

| Directory | Contents |
|---|---|
| `src/api/` | The typed client (`client.ts`), the DTOs as the Java records define them (`types.ts`, and `admin.ts` for the admin API), `ApiError` and the messages for each error code, one function per endpoint, and the TanStack Query hooks and keys (`queries.ts`, `adminQueries.ts`) |
| `src/auth/` | The in-memory session store, its React provider, the route guards (signed in; administrators), the account as `/users/me` reports it, the client's session hooks |
| `src/time/` | Library time with `Temporal`: the slot grid, intervals, the booking rules in the server's order, the check-in and cancellation windows, formatting |
| `src/components/` | `ui/`: buttons, fields, alerts and empty states, the confirmation dialog, pagination, icons. `layout/`: the signed-in layout and the sign-in layout |
| `src/features/` | `rooms/` (labels, cards, the search in the URL), `booking/` (the time choice, the seat map, the booking panel), `reservations/` (status, summaries, check-in and cancellation), `auth/` (form validation), `admin/` (the room form and its rules, seat labels in batches, the seat and status controls, the reservation filters and the cancellation) |
| `src/pages/` | One component per route, and the component tests; `admin/` holds the admin area, loaded on demand |
| `src/test/` | The fake API (MSW handlers), the test setup, render helpers |
| `e2e/` | Playwright's browser tests against the real backend |

- **Server state lives in TanStack Query**, nowhere else. Keys are hierarchical, `['rooms', 'list',
  search]`, `['rooms', 'availability', roomId, start, end]`, `['reservations', 'detail', id]`, so a change
  invalidates exactly what it affects. After a booking, cancellation or check-in, the reservation
  returned replaces its cached copy (its `version` is the newer one), and the reservation lists and that
  room's availability are fetched again. A 409 or 404 from a change refetches the reservation and the
  lists. Lists keep the previous page on screen while the next loads. Queries are retried once, only for
  a network error or a 503; changes are never retried automatically, since a retried booking could
  succeed twice in the student's eyes.
- **The session** is a small external store read with `useSyncExternalStore`; everything else is local
  component state or the URL. The rooms search (filters, sort, page, size), the reservation views and
  the chosen date, start and length are URL parameters, validated when read: values the backend would
  refuse are dropped, not sent.

### 14.3 Authentication

- Signing in posts to `POST /api/v1/auth/login`, then reads the account from `GET /api/v1/users/me`
  with the new token. Registration (`POST /api/v1/auth/register`, exactly its three members) creates
  the account, then signs in with it. There's no other authentication: no refresh endpoint, no cookie.
- **The token is kept in memory only.** Not in `localStorage` or `sessionStorage`, where any script
  running in the page could read it, and not in a cookie, which the backend doesn't use and which would
  need CSRF protection (§10.7). The cost is that a reload or a new tab needs a new sign-in; the sign-in
  page says so.
- **The session ends** at the token's expiry (`expiresIn` from the login, 60 minutes by default) by a
  timer, and at the first 401 the API gives for that token. The client calls back with the token it
  sent, so a late 401 for an older token can't end a newer session. Ending a session clears every cached
  response, and the sign-in page says why it's shown.
- **A 403 reads the account again** (Step 19): the role in the session is the one `/users/me` last
  reported, and a refusal may mean it has changed since (§14.9).
- **The guards** send a visitor without a session to `/login`, remembering the page, and a signed-in
  account away from the sign-in pages, back to that page or to its home (`/admin` for an administrator,
  `/` otherwise). Only paths of this app are accepted as a
  return address (a `/` followed by neither `/` nor a backslash, which browsers read as `//`), so a
  crafted link can't redirect elsewhere.
- **Nothing here authorizes.** The guards are for navigation; the API checks every request. A student's
  token on an administrators' endpoint gets 403 `ACCESS_DENIED`, which the verification of Step 18
  checked through the proxy.
- **Alternatives considered.** Web storage survives reloads but exposes the token to any injected
  script. A refresh token in an `HttpOnly`, `SameSite=Strict` cookie scoped to a refresh endpoint would
  restore sessions safely, but it's a backend change with CSRF protection for that endpoint, left for
  later in Phase 4 (§18).

### 14.4 Errors

- `apiRequest` turns every failed response into an `ApiError`: its HTTP status, the problem document's
  `code`, `detail` and `fieldErrors`, and `Retry-After`. A response without a problem body falls back on
  its status; a failed connection is `NETWORK_ERROR` (status 0); an aborted request (a page left) is
  not an error.
- Pages show a message written for each code (`errorMessages.ts`): `SEAT_ALREADY_RESERVED`,
  `RESERVATION_LIMIT_REACHED`, `OVERLAPPING_RESERVATION`, the five time rules, the cancellation and
  check-in refusals, `OPTIMISTIC_LOCK_CONFLICT`, `TEMPORARILY_UNAVAILABLE` and `SERVER_BUSY` (with the
  wait from `Retry-After`), 401, 403, 404. The server's `detail` is shown only where it names exact
  times (`BEYOND_BOOKING_HORIZON`, `CHECK_IN_TOO_EARLY`, `CHECK_IN_TOO_LATE`); a 5xx never shows any
  detail. Field errors are shown next to their fields.
- **An unknown outcome is never reported as a refusal** (Step 21, from the final review). A change whose
  answer never came (`NETWORK_ERROR`), or failed with a 5xx other than 503 (among them Nginx's
  `502 BACKEND_UNAVAILABLE` and `504 BACKEND_TIMEOUT`, which have messages of their own), may still have
  been made: the message asks the user to check before trying again, never says that nothing changed,
  and the data the change affects is read again (`outcomeUnknown`). Only a 503 says that nothing was
  changed, because the backend answers it only then (§7.11).
- Loading, empty and failed states are explicit on every page, each failure with a way to try again.

### 14.5 Booking, check-in and cancellation

- **The time choice** (`chooseInterval`) offers today and the horizon's days; on the chosen day, the
  grid times within the opening hours that haven't passed, aren't beyond the horizon and exist on that
  day (a grid time skipped by the spring change isn't offered); and the lengths that pass the rules,
  checked in the server's order (§7.3): `INVALID_TIME_RANGE`, `RESERVATION_TOO_LONG`,
  `START_TIME_IN_PAST`, `BEYOND_BOOKING_HORIZON`, `OUTSIDE_OPENING_HOURS`. A date without times left is
  shown and disabled.
- **Availability** is fetched for the chosen interval, cached for 10 seconds under the room and the two
  instants, and said to be a snapshot: only the booking decides (§9).
- **Booking** takes a confirmation in a dialog. The confirm button is disabled while the request runs,
  and a guard set at the first click ignores a second one before React re-renders, so a double click
  books once (tested, and the test fails without the guard). A refusal is explained in place; a seat
  taken in the meantime clears the choice and reloads the seat map.
- **The confirmation books exactly what it shows** (Step 21, from the final review). It holds the seat
  and interval as they were reviewed. When the page's choice moves on before the student confirms (the
  clock ticks past the chosen start, which `chooseInterval` then replaces with the next one, or fresh
  availability no longer lists the seat), the confirmation closes and says so, and nothing is booked.
  Before, it closed while the new interval's seats loaded and then reopened by itself on the new time,
  with the confirm button focused: a test against the old page showed it.
- **Check-in and cancellation** are offered only when the mirrored rules say they could succeed:
  cancellation while the reservation is `CONFIRMED` and the start is more than the cutoff away;
  check-in from `opens-before` before the start to `closes-after` after it, both included, and never
  once it has ended (§8.1). Otherwise the page says when the window opens or when it closed. Cancelling
  asks first, with the safe button focused. **Nothing happens on its own:** the app never checks in
  automatically. The page's clock ticks every 15 to 30 seconds, so windows open and close on screen;
  the lower bound of "upcoming" lists is fixed when a page opens, so the ticking doesn't refetch them.
- **Stale state.** If the reservation changed elsewhere (the library cancelled it, the lifecycle job
  recorded a no-show), the server's 409 is shown together with the reservation as it now is. The
  actions panel stays mounted across that reload, so neither an outcome nor a refusal disappears with
  the old status (a bug the component tests found during Step 18).
- **The rules are mirrored, not fetched.** No endpoint publishes them, so the app is configured with the
  same values (`VITE_LIBRARY_TIME_ZONE`, `VITE_BOOKING_*`, `VITE_CHECK_IN_*`, defaults equal to
  `studyroom.booking.*`), validated when it starts. They guide only; the server's checks decide (§18).

### 14.6 Time

- Times are chosen and shown in the library's time zone, whatever the browser's: a reservation happens
  at the library. The display adds the zone's abbreviation (PST, PDT).
- The app uses the `Temporal` API through `temporal-polyfill`. JavaScript's `Date` has no arithmetic in
  a named time zone. `Temporal` has, and its semantics match `java.time`: a date and wall-clock time
  become a `ZonedDateTime` with the "compatible" disambiguation, which moves a time skipped in spring
  forward by the gap and gives a repeated autumn time its earlier offset, as Java's
  `ZonedDateTime.of` does; lengths are elapsed time; the horizon adds calendar days.
- Requests carry instants with explicit offsets (`2026-11-20T10:00:00-08:00`), encoded in query strings
  (`+` as `%2B`); responses (UTC) are converted back to library time.
- The browser's time-zone data decides library time in the app, the JVM's on the server. Both follow
  the IANA database; since every request names its instants, a disagreement around a rule change could
  only make the server refuse a time, never book a wrong one (§18).

### 14.7 Accessibility and design

- Semantic structure: landmarks, one `h1` per page and headings in order, real links and buttons,
  labelled fields with their hints and errors announced (`aria-describedby`, `aria-invalid`), groups
  with legends, the seat map as labelled groups of toggle buttons (`aria-pressed`) whose names say free,
  taken or unknown, and power outlet or window, not only as colours.
- Focus: a skip link; after navigating, the new page starts at its top with the focus on its content,
  without scrolling it under the sticky header (found in the browser while taking the screenshots);
  the dialog takes the focus, traps Tab, closes on Escape unless a request is running, and gives the
  focus back.
- Results, counts and outcomes are announced (`role="status"`, `role="alert"`); visible focus rings;
  `prefers-reduced-motion` respected. `eslint-plugin-jsx-a11y` runs with the lint.
- A light theme in navy and teal from design tokens (`styles/tokens.css`) through CSS Modules, no UI
  framework. Layouts adapt from phone width up: the navigation folds into a menu, and the browser test
  checks at 390 pixels that the dashboard, the rooms, a room and the reservations don't scroll sideways.

### 14.8 Testing

| Level | Tooling | Runs with | What it covers |
|---|---|---|---|
| Unit | Vitest | `npm test` | Library time across both daylight-saving changes and the horizon's edges; the check-in and cancellation windows at their boundaries; seat rows; form validation as the backend's rules; the API client (bearer token, `%2B` encoding, problem parsing, `Retry-After`, network errors, a 401 ending only the session whose token it refused) |
| Component | Vitest, React Testing Library, user-event, MSW | `npm test` | Every page, rendered with its routes, guards and layout against a fake of the API (`src/test/fakeApi.ts`): the backend's paths, parameters, status codes and problem documents, bearer tokens looked up to their accounts and roles on every request. The tests assert what the app sent (exact query strings, exact bodies) and what the user sees. Students: sign-in and registration, expired and refused tokens, filters, sorting and paging in the URL, availability and the seat map, every booking refusal, a double click, cancellation and check-in at their edges with stale 409s, the history views. Administrators: the guards, a promotion and a demotion while signed in, the overview's counts and an unreadable one, the room list's filters and pages, creating and editing rooms (partial bodies with the version, a conflict and its reload, unsaved changes), status changes refused for reservations, seats in batches and their checks, seat edits and conflicts, retiring and reinstating, the reservation filters, details, cancellation with a reason and a stale 409. Empty, loading and error states, focus and keyboard behaviour throughout |
| Browser | Playwright, Microsoft Edge | `npm run e2e` | The real stack, nothing mocked. Students: sign-in, rooms filtered by the server, a booking for tomorrow, the dashboard, the reservation, its cancellation, the history, sign-out, a reload asking to sign in again, phone width, and a check-in when given a reservation inside its window. Administrators: a temporary room created, listed among the inactive rooms, edited, given seats, one seat edited, activated; deactivation refused while a student's reservation is in effect, that reservation cancelled with a reason, the room deactivated and reactivated; a real version conflict; a student refused the admin pages and API; a temporary administrator demoted while signed in; the admin pages at phone width |

- 220 unit and component tests in 22 files. Time is frozen (`Date`, which `Temporal.Now` reads) while
  timers run, so the network and user events work, and the process runs in Asia/Tokyo so nothing passes
  because the machine shares the library's zone.
- The fake API is a test double, not a second backend: business rules stay the server's, and a test that
  needs a specific refusal sets it up explicitly.
- The browser tests read the accounts from the environment (`E2E_EMAIL` and `E2E_PASSWORD`, and
  `E2E_ADMIN_EMAIL` and `E2E_ADMIN_PASSWORD` for the admin tests), never from the code, and record no
  traces or videos, which would contain the passwords and the tokens. They book and cancel real
  reservations and create a temporary room, which nothing in the API can delete, so they run against a
  development database only, and the caller deletes what they made.
- **Verified in Step 18** against the development backend and its PostgreSQL, caching off. The browser
  booked and cancelled a seat, and the pages fit a phone-sized screen. No room was open at the time of
  the run, so check-in was verified on a fixture row: a `CONFIRMED` reservation inside its window,
  inserted for the test student and checked in through the app. The run then deleted exactly the
  reservations it had created, and the demo data's fingerprint was unchanged. The password and tokens
  appeared in none of the logs.
- **Verified in Step 19** against the same stack, end to end:
  - Through the proxy, the admin API refused a visitor (401) and a student (403, a change included, and
    nothing was created), and answered the demo administrator.
  - In Edge, the administrator created a temporary room, found it among the inactive rooms, edited it,
    added four seats, edited one, and activated it.
  - A student booked one of its seats through the API, and the deactivation was refused. The
    administrator cancelled that reservation with a reason; the room was then deactivated and activated
    again.
  - A real version conflict was provoked with a second, API-side change, and explained without
    overwriting anything.
  - A temporary administrator, registered and promoted in SQL, was demoted in the database while signed
    in, and left the admin area at the server's first 403.

  PostgreSQL then showed exactly what the browser did. The run deleted the temporary room, its seats, the
  temporary account and the reservations it had made, and the demo data's fingerprint was unchanged. No
  password or token appeared in the logs.

### 14.9 The admin area (Step 19)

Step 19 added the administrators' area to the same app, under `/admin`. It uses the administrators' API
(§11.8, §11.10) and nothing else.

| Path | Page | API |
|---|---|---|
| `/admin` | Overview: rooms (active, inactive), seats (in service, retired, bookable), reservations in effect and today, every reservation by status | `GET /admin/rooms` (one-row searches, and every page for the seat totals), `GET /admin/reservations` (one-row searches) |
| `/admin/rooms` | Every room, inactive ones included, with the backend's filters (status, type, floor, amenities, capacity), sorting and paging in the URL | `GET /admin/rooms` |
| `/admin/rooms/new` | A new room: code, name, floor, type, description, opening hours, amenities, and whether it starts active | `POST /admin/rooms` |
| `/admin/rooms/:id` | One room: its details; its status (activate, or deactivate after a confirmation); its seats (add in batches, edit, retire, reinstate) | `GET /admin/rooms/{id}`, `PATCH /admin/rooms/{id}/status`, `POST /admin/rooms/{id}/seats`, `PATCH /admin/seats/{id}` |
| `/admin/rooms/:id/edit` | A room's details, never its status | `PATCH /admin/rooms/{id}` |
| `/admin/reservations` | Every student's reservations, filtered by status, room, seat, student and time window, sorted and paged. Each row expands to everything the list returned. A confirmed reservation that hasn't ended can be cancelled with a reason | `GET /admin/reservations`, `DELETE /admin/reservations/{id}?reason=` |

There's no page for a single reservation: no admin endpoint returns one, and the student's
`GET /reservations/{id}` answers its owner only.

- **The role comes from the server.** The session's account is read from `GET /api/v1/users/me` at sign-in.
  The admin area's guard reads it again whenever the area is entered, and any 403 for the session's token
  makes the app read it again (`onSessionForbidden`, §14.3). So an administrator demoted while signed in
  leaves the area at the server's first refusal: the backend checks the role in the database on every
  request (§10.6). A student promoted since signing in gets the area on entering it. The token's claims
  are never read. Administrators start at `/admin`, students at `/`. A student who opens an admin page
  lands in the student app with a notice. Cached admin data is dropped as soon as the account isn't an
  administrator. Students never download the admin area: it's a chunk of its own, loaded on demand.
- **One request per change, built field by field.** Request bodies are built from the documented members
  only (`api/admin.ts`), so nothing the backend doesn't know, and would refuse with 400, is ever sent.
  A room's edit sends only the fields that changed, as the backend stores them, with the version the
  form was loaded at:
  - the code trimmed and upper-case, and the floor as a number;
  - both opening times if one of them changed;
  - the complete amenity set if any amenity changed;
  - `""` to remove a description.

  A seat's edit works the same way. A request that would change nothing isn't sent.
- **Optimistic locking in the UI.** Every change carries the version on screen. When the server answers
  409 `OPTIMISTIC_LOCK_CONFLICT`, nothing was changed, and nothing is overwritten:
  - The room is read again, and the page names the fields someone else changed since the form's version.
  - The form keeps the administrator's input until they choose "Load the latest version". Saving is
    disabled meanwhile, since it could only be refused again.
  - Status changes and seat changes show the latest version after a conflict.

  A form with unsaved changes asks before any navigation away, and before the tab closes or reloads.
  That's `useBlocker`, which is why the app runs in a data router since Step 19.
- **Reservation-aware refusals.** `ROOM_HAS_ACTIVE_RESERVATIONS` and `SEAT_HAS_ACTIVE_RESERVATIONS` are
  explained as they are: nothing was changed and no reservation was cancelled. The page links to exactly
  the reservations that block the change: that room or seat, confirmed or checked in, not ended, as the
  API documents for this question. `OPENING_HOURS_CONFLICT` shows the server's own explanation, which
  says how many reservations the new hours would leave out.
- **Seats in batches.** New seats are named as a numbered row (a prefix, the first and last number,
  optional zero-padding) or as a list. Before anything is sent, the page shows what the server would
  refuse: a label it doesn't accept, one listed twice, one the room already uses (retired seats included),
  more than 200 seats. The server checks again, and creates all or none.
- **Cancelling.** Offered only for a confirmed reservation that hasn't ended. The reason is optional, one
  line of at most 255 characters, checked before sending, and sent as the `reason` query parameter, as the
  backend takes it. Every other status says why it can't be cancelled: checked in, completed, already
  cancelled, or a no-show.
- **The overview's numbers are real.**
  - Room counts are the totals of two one-row searches, active and inactive.
  - Seat totals sum every room's counts, paged through 50 rooms at a time up to 20 pages. Beyond 1,000
    rooms the page says it can't total them, rather than total a part.
  - Reservation counts are one-row searches by status and time window.

  Each count is read when the page shows it, so together they aren't one transactional snapshot (§18).
  A number that can't be read says "Unavailable".
- **Notifications.** A success is announced in a polite live region, at most two at once, and fades after
  five seconds. A notification never takes a click from the page under it; only its close button is
  clickable. Failures stay on the page, next to what failed, until the next attempt. A message that
  appears at the top of a long form, the error summary or a conflict, is scrolled into view and focused,
  since the button that caused it is at the bottom.

### 14.10 Limitations

- The session doesn't survive a reload and ends after 60 minutes (§14.3).
- The booking rules are configured twice (§14.5).
- Availability isn't pushed: the seat map is a snapshot until the time changes or the page reloads it.
- English only; times only in the library's zone.
- The admin area has no page for a single reservation, since no admin endpoint returns one, and its
  overview's counts aren't one snapshot (§14.9, §18).
- The browser tests don't run in CI: they need the whole stack and real accounts (§15.7). The
  other checks do (`frontend-ci.yml`).
- Found in the final review and left as they are, being rare and harmless to the data (the server
  decides every change):
  - After the computer sleeps past the token's expiry, the expiry timer can fire late. Meanwhile requests
    go out without the expired token, and their 401s don't end the session, so pages ask the user to sign
    in again (signing out and in works) until the timer fires.
  - The dashboard's and the history's "upcoming" bound is fixed when the page opens (above), so a
    reservation that ends while it stays open moves to the wrong group until the page is opened again.
  - A time range names one zone abbreviation, the start's: a range across a daylight-saving change (only
    in a room open around 1 to 3 AM) shows the end with the wrong abbreviation.
  - A change whose answer arrives after its session has ended still writes its result into the emptied
    cache: in the same tab, an account signed in within the following 30 seconds could see that one
    reservation until it's read again.

## 15. Deployment

Step 20 packaged the system for a reproducible, production-like deployment on one machine: two images
built from the repository, and one Compose file that runs them with PostgreSQL and, optionally, Redis
(`deploy/compose.yaml`; the commands are in the [deployment guide](deployment.md)). Nothing in
the application changed for it: no endpoint, no booking rule, no security rule. Everything here is
configuration, verified against running containers. It's deliberately **local**: plain HTTP on the
loopback interface. §15.8 lists what an Internet deployment would add.

### 15.1 Shape

```text
  host 127.0.0.1:8088
        │
  ┌─────┴──────────────── edge ───────┐
  │ frontend    Nginx 1.30, UID 101   │  /assets/  the build, cached for a year
  │             read-only root fs     │  /api      proxied, unchanged
  └─────┬──────────────── app (internal) ───────────┐   anything else: index.html
        │                                           │
        │ backend      Spring Boot, JRE 21, UID 10001, read-only root fs, 1 GB
        │                                           │
  ┌─────┴──────────────── data (internal) ──────────┴──┐
  │ db       PostgreSQL 18.6, volume postgres-data      │
  │ redis    Redis 8.10, profile "cache", no disk       │
  └─────────────────────────────────────────────────────┘
```

- **One origin.** As in development (§14.1), the browser calls `/api/v1` on the page's own origin: Nginx
  plays the role Vite's proxy plays in development. No CORS rule exists anywhere, and the token is never
  sent elsewhere.
- **One published port.** Only Nginx publishes a port, and only on `127.0.0.1`. The backend, PostgreSQL
  and Redis publish none.
- **Internal networks.** `app` joins Nginx and the backend; `data` joins the backend, PostgreSQL and Redis.
  Both are `internal`: no route out of Docker (checked: `Network unreachable` from the backend and the
  database), and Nginx isn't on `data`, so it can't even resolve the database's name.
- **Separate from development.** The Compose project is `studyroom-deploy`, so its containers, networks
  and volume (`studyroom-deploy_postgres-data`) never collide with the development project's
  (`studyroom`, §5), and both can run at once. It uses the same PostgreSQL image and settings and the same
  init script for the application role.

### 15.2 Images

| | Backend | Frontend |
|---|---|---|
| Build stage | `eclipse-temurin:21.0.13_9-jdk-alpine-3.24`: the Maven Wrapper (Maven 3.10 checked against its SHA-256; Alpine's BusyBox provides the `unzip` it needs), `package` with `-Dmaven.test.skip=true`, then `java -Djarmode=tools extract --layers` | `node:24.22.3-alpine3.24`: `npm ci --ignore-scripts` from `package-lock.json`, then `npm run build` (`tsc -b` and Vite) |
| Runtime stage | `eclipse-temurin:21.0.13_9-jre-alpine-3.24`: four layers (dependencies, loader, snapshot dependencies, application), run as `java -jar /app/application.jar` | `nginxinc/nginx-unprivileged:1.30.6-alpine3.24-slim`: `dist/` and the two configuration files |
| User | `studyroom` (10001:10001), no shell, no home; the application's files are root's, so read-only for it | `nginx` (101), the base image's |
| Entry point | The JVM itself, in exec form: `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError` | The base image's: `nginx -g 'daemon off;'`, stop signal `SIGQUIT` |
| Size | 144 MB compressed; `/app` holds 75 MB (the application jar and 125 dependency jars) | 8.4 MB compressed |

- **Pinned.** Every base image is named by version *and* digest (a multi-platform index), so a rebuild
  uses the same bytes until the line changes; the comment above each says how to look up a new digest.
  The development Compose file still names its images by tag only.
- **Allowlisted build contexts.** Both `.dockerignore` files exclude everything and then admit what the
  build reads, so `target/`, `node_modules/`, IDE files or a `.env` can never reach a build.
- **Caches outside the images.** Maven's repository and npm's cache are BuildKit cache mounts: a second
  build reuses them, no image contains them.
- **No tests in the image builds.** The backend's integration tests need Docker (Testcontainers), which a
  build stage hasn't, and CI runs every test anyway (§13.1, §15.7). The frontend's build stage does
  type-check everything (`tsc -b`).
- **No secret, ever.** Neither Dockerfile has an `ARG` or `ENV` with a credential. Checked on the built
  images: no secret value in their configuration or `docker history`, and none in any file Nginx serves.

### 15.3 The reverse proxy

`frontend/nginx/default.conf`, included in the base image's `http` block:

| Location | Behaviour |
|---|---|
| `~ ^/api(/\|$)` | Proxied to the backend, whatever the path, so an unknown API path gets the backend's own 401 or 404 problem, never `index.html`. HTTP/1.1 with keep-alive connections; method, body and `Authorization` unchanged; `Host` as the browser sent it, port included, since the backend builds `Location` headers from it (checked: `http://127.0.0.1:8088/api/v1/reservations/{id}`). `X-Forwarded-For` is set to the client's address, replacing any the client sent; `X-Forwarded-Host`, `-Port`, `-Prefix` and `Forwarded` from clients are dropped. No compression (BREACH). Timeouts: connect 3 s, send and read 30 s. |
| `/assets/` | Vite's hashed files: `Cache-Control: public, max-age=31536000, immutable`; a missing file is a 404, not the app |
| `/` | A file that exists, or else `index.html`: deep links and reloads work. `Cache-Control: no-cache` |

- **Security headers** on every response, the API's included (`security-headers.conf`, included in every
  location, since a location with its own `add_header` inherits none): `Content-Security-Policy:
  default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; connect-src
  'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'`, which the
  production build satisfies (its `index.html` loads one script and one stylesheet; no inline code, no
  `data:` URI; the browser tests watch the console for violations), `X-Frame-Options: DENY`,
  `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, a `Permissions-Policy` denying
  camera, microphone, location, payment and USB, and same-origin `Cross-Origin-Opener-Policy` and
  `-Resource-Policy`. The backend's own copies of the first two are hidden, so each header appears once.
  `server_tokens off`. No HSTS over plain HTTP.
- **Caching of the API:** responses keep the backend's `Cache-Control` (Spring Security's
  `no-cache, no-store, max-age=0, must-revalidate`, and `no-store` on the token response); a response
  without one gets `no-store`. Nginx caches nothing itself.
- **Nginx's own failures are problem documents** (`application/problem+json`, the backend's shape:
  `type`, `title`, `status`, `detail`, `code`), never an HTML error page for an API request:

  | Status and code | When |
  |---|---|
  | `413 REQUEST_TOO_LARGE` | A body over 256 kB (the largest legitimate one, 200 new seats, is about 20 kB) |
  | `502 BACKEND_UNAVAILABLE` | No connection to the backend: it's stopped, starting or restarting. The request never reached it. |
  | `504 BACKEND_TIMEOUT` | Connected, but no answer within 30 s. Whether the request took effect is unknown, and the answer says so. |

  The verification found one case the first version got wrong: right after the backend stops, Nginx still
  holds its old address until the next DNS lookup, and connecting to an address nobody answers on *times
  out*, which Nginx reports as a 504. That 504 would have said "may or may not have taken effect" about a
  request that never left Nginx. The timeout handler now checks `$upstream_connect_time`: no connection
  means 502, as above. The connect timeout went from 5 to 3 s, and the DNS answer's lifetime from 10 to
  5 s, so that window is short (two requests in it waited 3 s each, then 502s came at once).
- **The backend's address is looked up while Nginx runs** (`server backend:8080 resolve` with Docker's DNS
  at `127.0.0.11`), so Nginx starts without the backend and finds a recreated backend container at its new
  address. Checked by forcing a new address: the API answered through the same Nginx 0.2 s after the new
  backend was healthy.
- **Not reachable through it:** the actuator (health is checked inside the container), the API
  documentation and Swagger UI (also disabled by the default profile). Those paths, and traversal attempts
  such as `/api/v1/%2e%2e/%2e%2e/actuator/health`, get the app's page; `..;` reaches the backend, whose
  firewall refuses it with a 400.

### 15.4 Containers

| | Health check | Starts after | Stop |
|---|---|---|---|
| `db` | `pg_isready` over TCP (the init phase's temporary server listens on the socket only) | | SIGINT, 30 s |
| `redis` | `PING` with the password from its environment (profile `cache` only) | | 10 s (Compose's default) |
| `backend` | `wget` of `/actuator/health/readiness` inside the container; `start_period` 120 s | `db` healthy, and `redis` healthy when it's enabled (`required: false`) | SIGTERM, 45 s: Spring Boot's graceful shutdown (requests in progress, up to 30 s per phase; the lifecycle job, up to 10 s) |
| `frontend` | `wget` of `/` | `backend` healthy | SIGQUIT, 15 s |

- **Restart policy** `unless-stopped`: a crash, an `OutOfMemoryError` (which ends the JVM) or a Docker
  restart brings a container back.
- **Hardening:** the backend and Nginx run with a read-only root file system (a `tmpfs` at `/tmp` for
  Tomcat's work directory, the JVM's performance data and Nginx's temporary files), `cap_drop: [ALL]` and
  `no-new-privileges` (checked: `CapEff` 0 and `NoNewPrivs` 1 for both main processes). PostgreSQL and
  Redis get `no-new-privileges`; their entrypoints need root's capabilities to drop to their own users,
  which they do.
- **Resources:** the backend is capped at 1 GB, and the JVM sizes its heap from the cap. Redis is capped at
  128 MB by its own configuration.
- **Logs:** json-file, rotated at 10 MB, three files per container.

### 15.5 Configuration and secrets

`deploy/.env` (git-ignored, template `deploy/.env.example`) is the only input. `deploy/init-env.sh` and
`deploy/init-env.ps1` create it with fresh values from the operating system's generator: 32 random bytes as
64 hex digits for each password (hex because the Redis password travels in a line of configuration), and
48 bytes in Base64 for the JWT key. They print no value, refuse to overwrite an existing file (a database
keeps the passwords it was created with), write without a byte-order mark and with LF endings, and the
shell version creates the file readable by its owner only.

| Container | Receives |
|---|---|
| `db` | The superuser's password; the application role's name and password (for the init script) |
| `backend` | The datasource URL, the application role's name and password, the JWT key, the cache switch, Redis's host and password |
| `redis` | Its password |
| `frontend` | Nothing |

- Required values are checked by Compose before anything starts (`${VAR:?message}`). Redis's password can't
  be required that way, since it's needed only with the cache profile; its entrypoint refuses to start
  without one instead, as in development.
- The values are environment variables, visible to anyone who may run `docker inspect`, which on this
  machine is anyone who controls Docker. Compose's file-based secrets would keep them out of `inspect`,
  at the cost of the files' ownership and permissions having to suit each container's non-root user on a
  Linux host; for a public deployment, the platform's secret store is the answer (§15.8).
- Development (`.env`, `infra/postgres/superuser.env`), tests (Testcontainers' throwaway credentials, the
  test-only key in `backend/src/test/resources`) and deployment (`deploy/.env`) never share a file or a
  value.

### 15.6 Security review

| Area | State, as verified on the running containers |
|---|---|
| Container users | Backend UID 10001, Nginx UID 101 (every process); PostgreSQL's server runs as `postgres`, Redis's as `redis` |
| Privileges | Backend and Nginx: no capabilities, `no-new-privileges`, read-only root file system |
| Exposed ports | `127.0.0.1:8088` only; the database, Redis and the backend publish none |
| Networks | Internal networks for the backend and the data stores, with no egress; Nginx can't reach the database |
| Secrets | Generated per deployment, git-ignored, absent from images, image history, bundle and logs |
| JWT | HS256 with a 48-byte key from the generator; 60-minute tokens; the key never leaves the backend's environment |
| Proxy headers | Forwarding headers from clients dropped or overwritten; the backend doesn't trust any (no `forward-headers-strategy`) |
| API authorization | Unchanged and enforced by the backend behind the proxy: anonymous 401, a student 403 on every admin endpoint tried, a tampered token 401 `INVALID_ACCESS_TOKEN` |
| CORS | None configured, none needed: one origin; other origins can't read API responses (`Cross-Origin-Resource-Policy: same-origin`) |
| Caching | API responses `no-store`; only content-hashed files are cacheable |
| Database credentials | The backend connects as `studyroom_app`: not a superuser, can't create roles or databases; it owns the schema |
| Redis | Password required (`NOAUTH` without it), not published, no persistence |
| Logging | No password, key or token in any container's log after the whole verification. Nginx's access log (the base image's `main` format) records each request line, query string included (an administrator's filters, say), the status, the referrer and the user agent; never the `Authorization` header |

One finding predates this step and is left as it is: a request that Spring Security's firewall refuses
(`;` or an encoded `/` in the path, for example) is answered by Spring Boot's default error JSON with status
400, not a problem document. It reveals nothing (`timestamp`, `status`, `error`, `path`), and changing it
means changing the backend.

### 15.7 Verification and CI

The deployment was verified in a disposable Compose project (`studyroom-s20-verify`, on another port, with
its own generated settings and volume), from an empty volume, then removed: its containers and networks by
`docker compose down` (never `-v`), its volume and images after their `com.docker.compose.project` label
confirmed whose they were. The development containers, their volume and the demo data's fingerprint were
compared before and after: unchanged.

| Phase | What ran | Checks |
|---|---|---|
| Containers | health, users, capabilities, read-only file systems, ports, networks, egress | all passed |
| The app | headers, deep links (9 paths), assets and gzip, the 404 for a missing chunk, methods, what isn't exposed, traversal attempts | all passed |
| The API | problem details; registration, sign-in, `/users/me`; roles (401, 403); rooms, seats, optimistic locking (409); availability; booking, double booking (409), overlap (409), cancellation, history; `Location` headers; the 413 | all passed |
| The database | Flyway V1–V3 with the development database's checksums; the application role; table ownership; the exclusion constraints; encoding and locale | all passed |
| Redis | the cache profile; password, user, memory, no persistence; hits; invalidation at once on a booking and a cancellation | all passed |
| Restarts | each service restarted; a new backend container at a new address; the backend stopped (502), frozen (504 after 30 s); PostgreSQL restarted (no recovery needed); Redis restarted (empty cache); the whole stack stopped and started, then taken down and brought up on the same volume | all passed; the data, the tokens, Flyway's history and the constraints survived each |
| Browser | every Playwright spec in Edge against the containers: 9 tests (admin flows, a demotion, the student's booking, cancellation, history and check-in, phone width, deep-link reload, headers, no CSP violation) | 9 passed |

Two workflows joined `backend-ci.yml`:

| Workflow | Runs |
|---|---|
| `frontend-ci.yml` | `npm ci --ignore-scripts`, `typecheck`, `lint`, `format:check`, `test` (220 tests), `build`, with the Node.js version of `frontend/.nvmrc` (24); npm's download cache keyed on the lockfile |
| `containers-ci.yml` | Generates throwaway settings with `init-env.sh`, validates the Compose file, builds both images, checks that they run as unprivileged users, starts the stack and waits for health, runs `deploy/smoke-test.sh --register`, then again with the cache profile on; the logs on failure |

Both follow §13.1's rules: `ubuntu-24.04`, `contents: read`, no persisted credentials, actions pinned to
commit SHAs (`actions/setup-node` v7.1.0 is new), no repository secrets, cancelled when superseded on a pull
request. **Neither has run on GitHub**: the repository has no remote yet. actionlint 1.7.12 finds no
problem in the three workflows, and shellcheck none in the deploy scripts. The frontend job's steps ran in a
Linux container with Node 24.22.3, also limited to 2 CPUs like the smallest GitHub runner: 216 tests passed (and all 220 in Step 21's final run).
With 16 workers in a VM already running the whole stack, 11 tests exceeded Vitest's 5-second limit; with the
stack stopped, or with 2 workers, none did, so CI's runners are on the safe side. The container job's steps
ran verbatim on a copy of the working tree without any ignored file (as a fresh clone has it): healthy in
17 s from cached layers, and both smoke tests passed. Benchmarks don't run in CI.

### 15.8 On the Internet

Not done in this step, and needed before the system leaves the loopback interface:

- **TLS** terminated in front of Nginx, with a certificate for a real domain; HTTP redirected to HTTPS; HSTS.
  The backend would then trust the terminating proxy's forwarded headers (`server.forward-headers-strategy`)
  for `https` in `Location` headers; Nginx's `X-Forwarded-Proto` would come from that proxy.
- **Hosting** with only 443 open; the database private, or a managed PostgreSQL with backups.
- **Secrets** from the platform's secret store, not a file on the server; rotation procedures; per-environment
  credentials.
- **Images** built by CI, scanned, pushed to a registry, and rebuilt when their base images get security
  fixes.
- **Operations:** monitoring and alerting on the health endpoints and logs, log retention, tested restores.
- **Abuse:** rate limits on sign-in and registration (the application has none), perhaps a web application
  firewall.

### 15.9 Limitations

- One container per service: recreating the backend means about 10 to 15 seconds of 502s (the app itself
  keeps loading). No rolling or blue-green deployment.
- Plain HTTP; the secrets are environment variables; backups are manual (`pg_dump`, in the
  [deployment guide](deployment.md#everyday-deployment-commands)).
- The first administrator is promoted in SQL: registration creates students only, and no endpoint promotes.
  A local demo can load the demo dataset instead, administrator included, with the development seeder in a
  one-off container (Step 21, [deployment guide](deployment.md#demo-data)).
- The bundle's booking rules are compiled in with the defaults; a deployment that changes the backend's
  rules must build the frontend with the same `VITE_*` values (§14.5).
- Nginx's resolver address (`127.0.0.11`) is Docker's: the configuration assumes Docker networking.
- The base images' digests must be bumped by hand to get their security fixes.

## 16. Repository layout

```text
.
├── README.md
├── docker-compose.yml                  local PostgreSQL 18 (Step 2) and Redis 8, the optional cache (Step 16)
├── .env.example                        template for the git-ignored .env
├── .github/workflows/
│   ├── backend-ci.yml                  CI: the backend's build and every test (Step 11)
│   ├── frontend-ci.yml                 CI: the web app's checks, tests and build (Step 20)
│   └── containers-ci.yml               CI: both images built, the stack started and smoke-tested (Step 20)
├── deploy/                             the full-stack deployment (Step 20, §15)
│   ├── compose.yaml                    Nginx, backend, PostgreSQL, optional Redis; internal networks
│   ├── .env.example                    template for the git-ignored deploy/.env
│   ├── init-env.sh  init-env.ps1       create deploy/.env with fresh random secrets
│   └── smoke-test.sh                   checks a running deployment through its published address
├── docs/
│   ├── architecture.md                 this document
│   ├── api.md                          the REST API by topic, with examples (Step 21, from the README)
│   ├── development.md                  local setup, settings, tests, CI, Swagger UI, demo data, migrations (Step 21)
│   ├── deployment.md                   the Docker deployment: commands, demo data, secrets, troubleshooting (Step 21)
│   ├── demo.md                         a demonstration script for the student and admin features (Step 21)
│   ├── resume-project.md               the project summarized as a resume entry, from the recorded results (Step 21)
│   ├── performance/                    the cache benchmarks' analysis (Step 17)
│   └── screenshots/                    the web app, from the running development stack (Step 18)
├── infra/postgres/
│   ├── initdb/                         database init scripts: 10-create-app-role.sql (Step 3)
│   └── superuser.env.example           template for the git-ignored superuser password file (Step 6.1)
├── backend/
│   ├── pom.xml  mvnw  mvnw.cmd  .mvn/   (wrapper settings, maven.config)
│   ├── Dockerfile  .dockerignore        the backend's image: JDK build stage, JRE runtime (Step 20)
│   └── src/
│       ├── main/java/com/studyroom/
│       │   ├── StudyRoomApplication.java
│       │   ├── auth/                    login (Step 6), registration and password rules (Step 7)
│       │   ├── user/  room/  reservation/  availability/
│       │   ├── cache/                   the Redis cache's settings, client adjustments, circuit breaker (Step 16)
│       │   ├── security/                Spring Security, JWT issuing and validation, CurrentUser
│       │   ├── config/                  Clock, JPA auditing, OpenAPI, the transaction manager (Step 17)
│       │   ├── common/                  persistence base class, work after a commit's connection release
│       │   │                            (Step 17); error handling, shared web types
│       │   └── demo/                    demo dataset and its opt-in seeder, dev profile only (Step 8)
│       ├── main/resources/
│       │   ├── application.yml          shared defaults; no credentials
│       │   ├── application-dev.yml      local development database; demo-data settings (off)
│       │   └── db/migration/            Flyway migrations (V1__create_app_user.sql, ...)
│       ├── test/java/com/studyroom/     *Test = unit/slice, *IT = integration;
│       │                                support/ = Testcontainers config, test clock, token helpers,
│       │                                HTTP client, the booking tests' context and fixture, held
│       │                                transactions and lock waits for staged races, the race runner
│       │                                and the reservation invariants (Step 14), the Redis container,
│       │                                the cache tests' context and the TCP proxy (Step 16)
│       └── test/resources/config/       test-only settings, such as the test signing key
├── frontend/                            the web app (Steps 18 and 19, §14): Vite + React + TypeScript
│   ├── src/                             api/ auth/ time/ components/ features/ pages/ (admin/) hooks/ styles/ test/
│   ├── e2e/                             Playwright tests against the running backend, or a deployment
│   ├── nginx/                           the reverse proxy's configuration and security headers (Step 20)
│   ├── Dockerfile  .dockerignore        the web app's image: Node build stage, Nginx runtime (Step 20)
│   └── package.json  vite.config.ts  playwright.config.ts  .env.example  .nvmrc
└── benchmarks/                          k6 workloads, their runners and recorded results (Step 14;
                                         the cache comparisons, run-cache-benchmarks.ps1, Step 17)
```

## 17. Roadmap

| Phase | Scope |
|---|---|
| 1 | Project foundation, database schema, authentication, basic REST APIs |
| 2 | The concurrent reservation engine: exclusion constraints, reservation workflows, transactional consistency, concurrency tests, scheduled status changes |
| 3 | Redis caching and invalidation, measured benchmarks |
| 4 | React frontend, admin dashboard, comprehensive tests, Docker, CI/CD, documentation |

**Phase 1 steps**

| Step | Scope | Status |
|---|---|---|
| 1 | Repository and backend skeleton: build, health endpoint, OpenAPI/Swagger UI, smoke test | Done |
| 2 | PostgreSQL via Docker Compose | Done |
| 3 | Persistence foundation (JPA, Flyway, Testcontainers) and the users table | Done |
| 4 | Rooms and seats schema | Done |
| 5 | Error handling (RFC 9457 problem details) | Done |
| 6 | JWT security: login and `/users/me` | Done |
| 6.1 | Security hardening: authorization from the database on every request; the superuser password kept out of the backend | Done |
| 7 | Student registration | Done |
| 8 | Demo data for the development profile: an opt-in, idempotent seeder | Done |
| 9 | Room browsing API: search with filters, pagination and sorting; room details; seats | Done |
| 10 | Admin room and seat management: rooms of any status, created, changed, activated and deactivated; seats added in atomic batches and changed; optimistic locking on every update; nothing ever deleted | Done |
| 11 | GitHub Actions CI; API documentation (the caller no longer a parameter, every error documented, Swagger UI with JWT); strict request bodies; the Phase 1 security review | Done |

**Phase 2 steps**

| Step | Scope | Status |
|---|---|---|
| 12 | Reservation schema and persistence foundation: the `reservation` table (V3) with its exclusion constraints, half-open ranges and lifecycle rules; the `Reservation` entity, `ReservationStatus` and the repository; error codes for booking conflicts; database-level integrity and concurrency tests; the deactivation policy (§7.8) | Done |
| 13 | The booking workflow: configurable rules in the library's time zone, the lock order (student, room, seat), bounded retries with a 503 when they run out (§7.3, §7.4, §7.9); cancellation by owners and administrators (§7.5); the owner's and administrators' reservation APIs (§11.10); availability for an interval (§9); reservation-aware deactivation (§7.8); API-level concurrency tests | Done |
| 14 | Concurrency at scale and reliability: bursts of 20 to 100 requests and mixed races with independent invariant checks (§7.7); opening-hours changes that respect reservations (§7.10); bounded lock waits, 503 for an exhausted pool, retries counted (§7.11); reproducible k6 benchmarks with measured results, the pool size and the lock bound's cost decided by them (§7.12) | Done |
| 15 | Check-in with a configurable window in elapsed time (§8.1); the scheduled lifecycle job: no-shows and completions in batched, `SKIP LOCKED` statements served by the existing GiST indexes, safe on any number of instances, catching up after downtime, a refused row isolated, counts logged and measured (§8.2); the version in reservation responses; the races of §8.4 | Done |

**Phase 3 steps**

| Step | Scope | Status |
|---|---|---|
| 16 | The optional Redis cache of seat availability (§9.2): Redis 8 in Docker Compose, off by default; cache-aside with every rule checked on every request; keys by room and instants; a 15-second TTL; invalidation after every committed change by room generations, so a late write can't bring stale data back and no key is ever scanned; concurrent misses sharing one query; several instances; fallback to PostgreSQL, bounded timeouts, a circuit breaker and deferred invalidations when Redis fails; metrics | Done |
| 17 | Benchmarks of the cache, caching off against on (`docs/performance/redis-benchmark.md`): repeated, diverse and mixed reads, contended and independent bookings, two instances, Redis slow, stopped and hung, cold and warm passes, with PostgreSQL's load per request; the invalidation moved after the connection's release, which they called for (§9.2); Redis optional in Docker Compose, and stopped cleanly (§5) | Done |

**Phase 4 steps**

| Step | Scope | Status |
|---|---|---|
| 18 | The student web app (§14): sign-in and registration; rooms with filters, sorting and paging in the URL; availability and the seat map in library time; booking with a confirmation; check-in and cancellation within their windows; the dashboard and the history. One origin through a proxy, the token in memory, every error code explained. Component tests against a fake of the API's contract; browser smoke tests against the real backend | Done |
| 19 | The admin area (§14.9): an overview from real counts; rooms created, edited, activated and deactivated; seats added in batches, edited, retired and reinstated; every reservation searched, and cancelled with a reason. Requests built from the documented members, with versions; 409 conflicts explained and never overwritten; reservation-aware refusals explained; unsaved changes guarded. Routing by the role the server reports, a demotion taking effect at the first 403; the admin area loaded on demand. Component tests against the fake API; browser tests against the real backend, a demotion included | Done |
| 20 | Reproducible full-stack deployment (§15): multi-stage images for the backend (JDK build, JRE runtime, layered jar) and the web app (Node build, unprivileged Nginx), base images pinned by digest, no secrets in images; Nginx as the one origin (history fallback, security headers, caching, problem details for its own failures, the backend found again after a restart); Compose with health checks, start order, graceful shutdown, read-only and capability-free containers, internal networks, one loopback port, a persistent volume, Redis optional; generated secrets; frontend and container CI. Verified on disposable deployments: every restart, failure and persistence case, and every browser test against the containers | Done |
| 21 | Final review: the repository and its whole history audited for secrets and stray files; two independent code reviews, whose three real defects were fixed, each with tests that fail without the fix (a 500 for timestamps beyond the calendar, now a 400, §12; a booking confirmation that could reopen on a time never reviewed, §14.5; messages that said nothing changed when a change's outcome was unknown, §14.4), and whose rare cases are documented (§14.10); the admin overview's status bars, which never showed their fill (inline spans ignore a width; found while retaking its screenshot); doc statements that contradicted the code corrected; the README rewritten for readers new to the project, with its reference sections moved to `docs/development.md`, `docs/deployment.md` and `docs/api.md`; a demo guide (`docs/demo.md`) and the demo dataset for a local deployment, from the existing seeder in a one-off container; every performance claim checked against the recorded results; the full verification run again | Done |

## 18. Risks and trade-offs

| Risk | Mitigation |
|---|---|
| The deployment's secrets are environment variables in a file on the host | `deploy/.env` is git-ignored and generated per deployment, readable by its owner only when the shell script creates it; only the container that needs a value receives it; no value is in an image, the bundle or a log (§15.5). A public deployment needs a secret store (§15.8). |
| One container per service: replacing the backend interrupts the API | Health-gated start order, graceful shutdown, `restart: unless-stopped`; while the backend is away the app keeps loading and the API answers `502 BACKEND_UNAVAILABLE` problems, which the app explains (§15.3). Zero-downtime updates would need a second backend instance behind Nginx. |
| Simultaneous conflicting inserts deadlock (`40P01`), and the resulting `CannotAcquireLockException` would become HTTP 500 | Measured in Step 12 (§7.3): in a simultaneous race of 8 transactions for one seat, all 7 losers were aborted by the deadlock detector, about a second apart, and none got `23P01`. Resolved in Step 13: bookings lock the student, the room and the seat in that order first, so they queue and get a `23P01` at once (8 requests at once through the API: no deadlock, no 5xx); a booking that's aborted anyway, by a writer outside the lock order, is retried in a new transaction, at most 3 attempts, then answered 503 (`BookingConcurrencyIT` stages a real deadlock); and any `PessimisticLockingFailureException` nothing retried is a 503, not a 500. |
| A booking request's retries add latency, and its 503 when they run out isn't a decision | Retries happen only for `40P01` and `40001`, which the lock order makes rare: none occurred in the API races. The waits are short (at most 500 ms each, jittered) and bounded (3 attempts). A 503 says nothing was saved; the client sends the request again. |
| Concurrency tests that end up measuring the connection pool instead of the database | Assert outcomes, never timings. The suite on the application's own resources keeps every burst within them (100 requests drain in well under the pool's 5-second wait), and the pool's limits are tested on purpose, in a context of their own with a pool of 3 (`ConstrainedResourcesIT`, §7.7) |
| Benchmark noise on a developer laptop, where k6, the application and the database's VM share one CPU; small datasets understate cache benefits | Step 14: warm-up runs, three measured runs per configuration with medians and ranges, comparisons made back to back in one session, the hardware and settings recorded, raw output committed (§7.12). Effects smaller than a workload's run-to-run spread aren't claimed. The cache benchmarks (Step 17) follow the same method, with caching off and on alternating in ABBA order within each session, and record free memory and the timer resolution with every run (`docs/performance/redis-benchmark.md`). They add no synthetic history: cancelled and past reservations are outside the partial index the availability query reads, and while a session churned the table to 509,158 rows, the query's mean time at 10 VUs stayed at 4 to 5 ms. A campus with many more rooms than the benchmark's 11 would spread questions over more keys, so lower hit rates at a given request rate. |
| A token issued before a role change or a disabled account kept its old rights for up to 60 minutes | Resolved in Step 6.1: every authenticated request reads the account's role and enabled flag from PostgreSQL, so changes apply to the very next request (§10.6) |
| A single token can't be revoked before it expires, for example after a logout or when one device's token is stolen. Disabling the account stops all its tokens, but nothing narrower exists. | Short lifetime (60 minutes). Logout, refresh tokens and per-token revocation (a `jti` deny list, or a per-account token version checked in the same lookup) are decided in Phase 4. |
| Every authenticated request costs one database query, and while PostgreSQL is unavailable every authenticated request fails (500) and logs an error with its stack trace | A single primary-key lookup in a short read-only transaction; anonymous and invalid tokens cost none. Failing closed is the intent. No cache, because a cache would reintroduce staleness; Step 17 measured the cost: it's what remains of PostgreSQL's work on an availability cache hit, one transaction and one row read by primary key per request (transactions per request fall from 2 to 1, not to 0). The health check reports the outage (503). A lookup that only found the pool exhausted answers 503 `SERVER_BUSY` instead (Step 14, §7.11). |
| Spring Security 7.1 serves RFC 9728 metadata (`/.well-known/oauth-protected-resource`) publicly, before the authorization rules, and it can't be switched off | It reveals only the base URL and the accepted token transport. Its incorrect certificate-binding claim is corrected, and `SecurityRulesIT` pins the exact document. |
| `.env` is imported whole by the backend's dev profile, so any secret in it reaches the backend's `Environment` | Resolved in Step 6.1 for the superuser password, which moved to `infra/postgres/superuser.env`, read by the database container only. `.env` must only ever hold what the backend may see. |
| Login has no rate limiting, so passwords can be guessed online, at BCrypt speed | The response never reveals whether an account exists, and BCrypt cost 10 slows every attempt. There's no rate limiting: a deployment beyond one machine needs it, per client and per account (§15.8). |
| Registration's 409 `DUPLICATE_EMAIL` reveals whether an email is registered, which the login never does | A deliberate trade-off (§10.4): without email delivery, a clear "address taken" answer is the only way to tell users. Rate limiting (Phase 3) slows probing. With email delivery, registration can answer every request alike and notify the owner instead. |
| Registration doesn't verify that the registrant owns the email address | New accounts get only the `STUDENT` role, which is enabled but unprivileged. An ownership check (a link sent by email) needs email delivery, so it's planned together with it. |
| Public registration costs one BCrypt computation per valid request, and nothing limits the rate yet | Invalid requests are rejected before hashing, and the hash runs outside any transaction, so it holds no database connection. No rate limiting is implemented (§15.8). |
| Passwords aren't Unicode-normalized, so the same visible text typed with a different composition (`é` precomposed or decomposed) is a different password | Deliberate: a password is never silently changed. Most input methods produce the precomposed form. If it causes trouble, NFC normalization can be applied at both registration and login, for new passwords. |
| Email addresses are limited to ASCII | Keeps Java's and PostgreSQL's lower-casing, and so uniqueness, exactly in step, and rules out look-alike letters. Internationalized addresses can be added later with an explicit normalization rule. |
| All demo accounts share one password, and one of them is an administrator | Development only: the seeder exists only with the `dev` profile and an explicit setting. The password is never in the repository: each developer chooses it in the git-ignored `.env`, and it must pass the registration rules. The addresses use the reserved `.test` domain. Never seed a database that other people can reach. |
| Someone could register a demo address, such as `admin@example.test`, before the first seeding, hoping the seeder promotes it | It never changes an existing account: the account stays a student, and the seeder logs the conflict (`DemoDataSeederIT`) |
| The seeder runs after the web server has started, so for the second or so that seeding takes on an empty database, requests can see part of the dataset | Development only. Each room appears together with its seats and amenities, in one transaction. |
| Spring MVC's debug logging would print rejected field values, passwords included | Resolved in Step 7: `ExceptionHandlerExceptionResolver` is pinned to INFO and request DTOs redact `toString()`; `AuthControllerTest` checks this with `org.springframework.web` at DEBUG. The servlet container's own debug logging still prints raw requests. |
| One shared HS256 secret: whoever holds it can mint tokens for any role | Never in source or logs, at least 256 bits, checked at startup. Rotating it logs everyone out. Switch to an asymmetric key if another service must verify tokens. |
| A rejected login's 401 carries no `WWW-Authenticate` challenge, which RFC 9110 asks of every 401 | The login doesn't use HTTP authentication, so no challenge applies; clients switch on `INVALID_CREDENTIALS`. Protected endpoints send RFC 6750 challenges. |
| CORS isn't configured, so browsers refuse cross-origin calls | Resolved in Step 18 without a CORS rule: the frontend calls the API on its own origin, through a proxy (§14.1). A deployment must keep one origin, or allow exactly the app's. |
| The admin overview's counts come from separate requests, so together they aren't one snapshot | Each count is exact when read, the page says when it counted them, and Refresh counts again. Nothing is estimated or extrapolated; a count that can't be read says so. A single statistics endpoint, answering in one transaction, would remove the gap. |
| No admin endpoint returns a single reservation, so the admin area has no reservation page | Each row of the list expands to every field the list returns, and the filters (room, seat, student, status, time window) find any reservation. |
| An administrator demoted while signed in still sees an admin page until the app's next request to the server | The server refuses every admin request at once: it reads the role from the database on every request (§10.6). The app follows at the first 403, or when the admin area is entered, by reading `/users/me` again. |
| The web app's session is lost on a reload and ends after 60 minutes, because the token is kept in memory and the API has no refresh token | Deliberate (§14.3): storage that survives a reload is readable by any script injected into the page. The sign-in page says so, and the next sign-in returns to the page. A refresh token in an `HttpOnly`, `SameSite=Strict` cookie, with CSRF protection for its endpoint (§10.7), would restore sessions safely; it's a backend change for later in Phase 4. |
| The booking rules are configured twice, the backend's settings and the web app's `VITE_*` copies, and could drift apart | The copies only guide which choices are offered; the server checks every request, and the app shows its refusal (tested for every code). The defaults are equal, and the app validates its copies when it starts. An endpoint publishing the rules would remove the copy. |
| The browser's time-zone data decides library time in the web app, the JVM's on the server; around a rule change they could disagree | Both follow the IANA database. Every request names its instants with offsets, so a disagreement can only make the server refuse a time, never book a wrong one. |
| Daylight-saving transitions break slot arithmetic | UTC storage, rules in the library's `ZoneId` (Step 13): durations in elapsed time, the horizon in calendar days, the grid and opening hours on the wall clock. Tests on both transition nights, found from the zone's rules, in a JVM running in another zone (§12). |
| A client sends local times without an offset, or epoch numbers, and the server guesses | Refused: booking bodies need an ISO-8601 string with an offset (`IsoOffsetDateTimeDeserializer`), query parameters too; 400 names the member |
| Line endings: CRLF breaks shell scripts in Linux containers and CI | `.gitattributes` enforces LF (CRLF only for `*.cmd`), and `mvnw` is stored executable. Checked in Step 11 on a Linux export of the commit: `mvnw` has LF endings and mode 755, `mvnw.cmd` CRLF. |
| Building on the wrong JDK | The Maven Enforcer fails the build with a clear message below JDK 21 |
| Spring Boot 4 is newer than most published examples (modular starters, Jackson 3, Testcontainers 2, JUnit 6) | Follow Boot 4 conventions from the start; verify APIs against the actual jars |
| Most tests connect as the container's superuser, so a migration needing superuser rights would pass the tests but fail in development | `DatabaseRoleIT` runs every migration as the non-superuser application role on a fresh database initialized by the real role script |
| Hibernate logs every constraint violation at WARN, values included, even ones the application expects and turns into HTTP 409 | Resolved in Step 5: `org.hibernate.orm.jdbc.error` is limited to ERROR, and `GlobalExceptionHandler` logs translated errors itself, without values |
| Errors raised outside Spring MVC (servlet filters, the container), and fatal JVM errors (which `GlobalExceptionHandler` declines), get Boot's `/error` JSON instead of a problem document | That fallback is configured never to reveal internals, and `FatalErrorHandlingIT` checks it. Security errors (401, 403) are written as problem documents by the security handlers. |
| `AccessDeniedException` from method security would hit the catch-all handler and become HTTP 500 | Resolved in Step 6: the catch-all declines Spring Security's exceptions, and `SecurityRulesIT` shows that a `@PreAuthorize` denial answers 403 |
| Unmapped integrity violations return a generic 400 or 409, which is less helpful to clients | Each one is logged at WARN with its SQLSTATE and constraint, so a specific code or input validation can be added |
| Time-zone conversions can silently shift local times (`LocalTime` opening hours) | No `hibernate.jdbc.time_zone`; test JVMs run outside UTC; a regression test checks that hours are stored as wall-clock times |
| Spring Data derives query paths from getters, so a convenience getter such as `Seat.getRoomId()` can hijack a method name | Explicit traversal (`findByRoom_Id…`); the repository tests run every query against PostgreSQL |
| Seat labels sort as text (`A10` before `A2`) | Resolved in Step 9: the API lists seats in natural label order (`SeatLabels`), in Java, because a room's seat list isn't paginated. A paginated seat list would need the order in SQL, for example an ICU collation with numeric ordering. |
| `OFFSET` pagination gets slower the deeper the page, and rows inserted or deleted between two requests shift the pages | Bounded: at most 50 rooms per page and page 10,000, and a library has tens or hundreds of rooms. Keyset (seek) pagination on the sort key and id would be the remedy for large, fast-changing lists. |
| A page and its total come from separate statements, so under concurrent changes they can disagree for a moment (READ COMMITTED gives each statement its own snapshot) | Harmless for browsing: the next request is consistent again. A `REPEATABLE READ` transaction would make them agree, at a cost not worth paying here. |
| Room names sort by code point (`C.UTF-8` collation), not by language rules: upper-case letters before lower-case, accented letters after `z` | Deterministic on every machine, which tests rely on. Language-aware ordering would need an ICU collation for the column, which a migration can add if names in other languages need it. |
| Hibernate pages a collection fetch join in memory when it can't do it in SQL, warning only | `hibernate.query.fail_on_pagination_over_collection_fetch=true` makes it an error, and `RoomQueriesIT` checks the setting with a query Hibernate can't page in SQL. The browsing queries never fetch a collection in a paginated query. |
| The OpenAPI document showed a `currentUser` query parameter for `GET /api/v1/users/me`, which springdoc mistook the `CurrentUser` argument for (since Step 6) | Resolved in Step 11: springdoc ignores the type everywhere, and `ApplicationSmokeIT` pins every operation's parameters (§11.9) |
| Deactivating a room or retiring a seat ignored reservations (Step 10's behavior) | Resolved in Step 13, before any booking endpoint existed (§7.8): refused with 409 while a confirmed or checked-in reservation hasn't ended, never cancelling it; the deactivation locks its row before it looks, so a booking and a deactivation can't both commit (`BookingConcurrencyIT`, both orders, rooms and seats). |
| Changing a room's opening hours didn't look at its reservations (Step 10's behavior), so a reservation could end up outside its room's hours | Resolved in Step 14 (§7.10): hours that would leave out a confirmed or checked-in reservation that hasn't ended are refused with 409 `OPENING_HOURS_CONFLICT`, changing nothing, after the room's row is locked, so a booking and an hours change can't both commit (`OpeningHoursChangeIT`, both orders and ten free rounds). |
| The opening-hours rule runs in Java for bookings and in SQL for hours changes, each with its own copy of the time-zone rules (the JVM's and PostgreSQL's tz databases) | The SQL repeats `BookingPolicy.checkOpeningHours` term by term in local time (`AT TIME ZONE` with the zone's name), and `OpeningHoursChangeIT` checks both daylight-saving nights through the API. The two copies agree for America/Los_Angeles; a change of a zone's rules must reach both (a JDK update and PostgreSQL's tzdata), or bookings and hours changes could disagree near a changed transition. |
| The bound on a booking's lock waits is set by a function call in a `WHERE` clause, which relies on PostgreSQL evaluating the clause before it locks the row | Documented on the query. `ConstrainedResourcesIT` holds the student's own row and sees the booking give up at the bound, so a change of that behavior fails the test. A separate `SET` statement would do the same, measured at about 5% of the booking's throughput (§7.12). |
| A booking whose lock wait exceeds the bound (2 s) gets 503, even if the lock would have been released a moment later, under a commit stalled by the disk, for example | Lock waits under load are far shorter (§7.12); the bound is a setting (`studyroom.booking.lock-timeout`, `0` for none). The client is told to try again (`Retry-After: 1`), and nothing was changed. |
| Administrative waits aren't bounded: a deactivation or an hours change waits for the room's bookings under way, and rows locked `FOR SHARE` by a continuous stream of bookings can keep it waiting, since new share lockers don't queue behind it | Bookings hold the room's lock for milliseconds and are bounded themselves, and a room rarely sees bookings without a gap. Binding the administrative operations too would need the same statement-level bound; nothing so far needs it. |
| Pool exhaustion is recognized by the structure of HikariCP's timeout exception (no cause, no next exception), an implementation detail | `ConnectionPoolExhaustionTest` checks both shapes on real pools of the HikariCP version in use, so an upgrade that changes them fails the build. Until the driver's connect timeout (10 s) fails, a database that hangs instead of refusing connections looks like an exhausted pool, and its first requests get 503 rather than 500. |
| A confirmed reservation whose end has passed stayed `CONFIRMED`, as nothing recorded no-shows | Resolved in Step 15 (§8.2): the lifecycle job records it as `NO_SHOW` at its first run after the window has closed, however long ago that was. |
| A no-show's seat, and its owner's quota, stay taken from the window's close until the job runs: up to one interval (1 minute by default) plus the run itself | The exclusion constraint counts the row until its status changes, by design: nothing in Java second-guesses it. The interval is a setting (`studyroom.lifecycle.interval`, down to 1 second). Recording the no-show on demand, at the next booking of the seat, would remove the wait at the cost of a second writer of the change. |
| Instances decide by their own clocks: the check-in window and what's due are read from each instance's clock | Whatever the clocks say, the version lets only one change win (§8.4, race A), and every change is one the lifecycle allows. A clock behind another's could record an update time before the creation time, which the table refuses: that row is reported as failed and tried again by the next run (`ReservationLifecycleIT`). Clocks should still be synchronized (NTP). |
| Every instance runs the job by default, so the due queries repeat on every instance each interval | Each is a few index reads, and `SKIP LOCKED` keeps the instances from waiting for each other. `studyroom.lifecycle.enabled=false` on all but one instance removes the repetition. |
| A row the database refuses to change is logged at WARN at every run until someone fixes it | Deliberately visible: it's a data problem nothing else reports. The line names the id, the SQLSTATE and the constraint, nothing else, and the counter `studyroom.lifecycle.reservations{outcome=failed}` counts it. |
| The job's due conditions read the active part of a GiST index, whose first column is the seat or the user: proportional to the active reservations (bounded by the horizon), not to what's due | No index to maintain on every booking. At a library's scale that's a few thousand entries per run; a partial B-tree index on `start_time` for confirmed rows (a new migration) would make it proportional to what's due, if active reservations ever reach hundreds of thousands (§8.2). |
| A check-in by an account disabled after its request was authenticated, but before the update, goes through | As for a cancellation: authorization reads the account at the start of every request (§10.6). A booking re-reads it under the account's lock because of the quota; a check-in changes only its own reservation and takes no such lock. |
| In the free races of a check-in against the job, the in-process job always reached the row first | The staged races force each order (§8.4); the free rounds show that whatever the timing, never both win. |
| The administrators' search without a user or seat filter reads the whole `reservation` table, and paging deep into it costs `OFFSET` | Bounded pages (at most 50, page 10,000), and administrators normally filter. An index on `start_time` (a new migration) can follow if `EXPLAIN` on real volumes asks for it; no figure is claimed. |
| A burst of requests larger than the connection pool (10 at the time) waits for connections, up to 5 seconds, and a request that got none failed with a 500 | Resolved in Step 14 (§7.11): it gets 503 `SERVER_BUSY` with `Retry-After`, never a 409 or a 500, and the pool recovers by itself (`ConstrainedResourcesIT`). Bookings hold a connection for milliseconds (§7.12), so the benchmarks' bursts of 100 queued for connections without one timeout; a burst that outlasts the 5-second wait gets the 503 by design. |
| The pool's size (20) was chosen from measurements on one laptop, where k6, the application and the database's VM share the CPU and every round trip crosses into the VM | It's a setting (`spring.datasource.hikari.maximum-pool-size`, or `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`), per instance, and `run-benchmarks.ps1 -Plan pool` repeats the comparison on other hardware. What the measurements show holds beyond this machine: past the point where connections mostly wait for each other's locks (one contended seat), more connections only lengthen the queue (§7.12). |
| A cached availability answer can be stale when its invalidation is lost: Redis unreachable from one instance while others still read it, an instance dying between its commit and its invalidation, a change made outside the application | Bounded by the TTL (15 s) after the entry was written; a deferred invalidation ends it sooner when the instance lives on (§9.2). Availability is informational: PostgreSQL decides every booking, so the worst case is a 409, or a freed seat shown as taken for those seconds. |
| Invalidation ran in the transaction's after-commit phase, while its database connection was still checked out, so a slow Redis held pooled connections: measured in Step 17 at 8.5 % of a write-only load's throughput with Redis normal and 40 % with Redis 20 ms slower, on a saturated pool | Resolved in Step 17 (§9.2): the invalidation runs once the connection is back in the pool, on the same thread, before the response; measured back to back with Step 16's build in a later session, a write-only load's throughput rose 64 % with Redis 20 ms slower (keeping 87 % to 91 % of caching off's instead of 52 % to 55 %), and with Redis normal its cost fell from 10 % to 21 % to 5 % to 9 %; a mixed load gained 6 %. Deferring it to another thread would have answered requests before their change was visible; it isn't done. |
| A slow Redis (slower than normal but under the 250 ms command timeout) still slows every booking and cancellation by its round trip, and every hit and miss by one or two | Bounded by the command timeout, and no longer holding a database connection (Step 17). Nothing fails, so the circuit breaker doesn't open; a latency-based breaker could skip a slow Redis, at the price of answering from PostgreSQL while it's merely slow. |
| A miss costs two Redis round trips more than no cache, so with diverse questions at moderate traffic the tail is slower (B at 10 VUs: p95 +9 %, p99 +14 %, while the median falls 40 % and throughput rises 39 %) | Measured and accepted: about 1 ms per round trip here, 0.1 to 0.3 ms on a data-center network; at higher traffic the hits outweigh it at every percentile (B at 50 VUs). |
| The release-first invalidation depends on the application's transaction manager (`ReleaseAwareJpaTransactionManager`) | A transaction run through another manager (a test slice with Spring Boot's own, a second data source added later) invalidates at once, in its callback, holding its connection as before Step 17: slower, never wrong. `AfterConnectionReleaseIT` checks that the application runs with this manager. |
| Concurrent misses are shared per instance only, so N instances can still send N identical queries when a room's answers are invalidated | No distributed lock, on purpose: it would add a failure mode for a few queries. Each instance sends at most one per interval and generation. |
| Every booking in a room invalidates every cached interval of that room, so a busy room's answers are often misses | Generations make the invalidation one `SET` whatever the number of intervals, which correctness needs more than precision. Finer invalidation (by interval or day) would need to know which entries a change touches. Step 17 measured a room under constant bookings and cancellations (2.7 % hits): concurrent misses sharing one query still cut its availability queries by 86 % and raised throughput by 47 %, so finer invalidation isn't worth its complexity. |
| A Redis that persists snapshots and is restored could bring back an old generation with its entries | The development Redis persists nothing; a Redis for this cache shouldn't either. Generations are random, so a lost or expired generation key never revives old entries. |
| During an outage, Lettuce logs its reconnection attempts itself: an INFO line, and a WARN with a stack trace when an attempt fails, at most once every 5 seconds (the rest at DEBUG) | Left as is: it's the client's own view of the outage, next to the cache's single WARN line, and bounded. |
| Administrators can book seats for themselves | Deliberate: they book under the same rules and quota as students, for their own account only; acting on someone else's reservation needs `/api/v1/admin/reservations`. |
| The `OVERLAPPING_RESERVATION` detail says "You already have ...", wrong if an administrator ever books on a student's behalf | No such operation exists: every booking is the caller's own. A booking on behalf would need its own wording. |
| Who changed a room is recorded only in the application log (`Admin 1 updated room 11 (version 1 -> 2)`), not in the database | Enough while one team runs the system. An audit table, written in the same transaction, would make it queryable and tamper-evident. A reservation's cancellation records who and when on the row itself (Step 12). |
| New seats are inserted one statement each: identity keys keep Hibernate from batching inserts | Bounded at 200 seats per request, in one transaction. A sequence with a pooled allocation size, or a multi-row `INSERT ... RETURNING`, would batch them if bulk imports ever need it. No figures are claimed until measured. |
| The labels-already-taken check can't see a seat another transaction is inserting | The unique constraint decides, and the whole batch rolls back (`AdminSeatManagementIT` stages exactly this race). The check only gives the common case a better message. |
| Versions travel in the JSON body rather than as ETags with `If-Match`, so HTTP caches and conditional requests can't use them | Deliberate (§11.3): a stale update answers 409 like every other conflict. ETags can be added alongside if a client needs conditional `GET`s. |
| Unknown members of a request body were ignored, so a misspelled optional field was silently dropped | Resolved in Step 11: every request body is read strictly, and an unknown member gets 400 `MALFORMED_REQUEST` naming it (§11.1) |
| Strict request bodies refuse a client that sends a member the API doesn't have, such as an older or newer client, instead of serving it | Deliberate: a silently dropped member is worse. The detail names the member. Adding an optional member to a request stays backward compatible; removing one isn't, and needs a deprecation period. |
| Actions pinned to commit SHAs don't update themselves | Update the SHA and its release comment together. Dependabot's `github-actions` ecosystem can propose updates; it isn't configured yet, so that nothing opens pull requests before the repository is published. |
| The Maven Wrapper needs `unzip` on Linux and macOS to verify Maven's checksum; without it, it downloads the `.tar.gz` and stops with a checksum error | GitHub's runner image has `unzip`; the [development guide's troubleshooting table](development.md#troubleshooting) names the fix. Removing the checksum would hide the problem instead. |
| CI has only been verified locally until the repository is pushed | actionlint, and the exact build command in an Ubuntu 24.04 container on a Linux export of the commit (§13.1). The first push runs the real workflow. |
| The floor range (-10 to 200) and whole-minute opening hours are product assumptions, not database rules | Both are request validation only, in `RoomInputRules`, so they can change without a migration. Slot alignment for bookings is a setting (`studyroom.booking.slot`, 30 minutes, Step 13); a room opening off the grid (07:45, say) simply has its first slot at the next grid time. |
| The reservation lifecycle is fixed in the schema (a trigger and CHECK constraints), so a new status or transition needs a migration | Deliberate: no writer can rewrite history or revive a released reservation. `ReservationStatus` and the trigger must change together; `ReservationTableIT` compares them on all 20 changes. |
| A partial GiST index serves a query only if the query repeats its range expression exactly and names the statuses as literals, so a refactoring (a status parameter, or `start_time < ? AND end_time > ?`) could silently lose the index | `ReservationQueryPlansIT` reads the plans and fails when a query no longer uses its index |
| The two exclusion constraints' indexes share their predicate and range column, so with few active rows the planner may serve a seat's query from the student index (seen with 80 active rows) | Harmless at that size. On a realistic shape, 3,360 active rows, every query uses its own index (checked). The shape is synthetic; revisit the plans with production statistics. No timing is claimed. |
| Nothing forbids `DELETE` on `reservation`; the application simply has no delete path | Deliberate, for test cleanup and a future erasure request. The restrictive foreign keys still protect everything a reservation refers to. A trigger can forbid deletes if history must become append-only. |
| `cancelled_by` may be `NULL` on a cancelled row | Kept for a cancellation that no person made, of which there's none yet; `Reservation.cancel` always records the canceller |
| Deactivation needs to know about reservations without the room module depending on the reservation module | Built in Step 13: `ActiveReservations`, declared by the room module, implemented by the reservation module (`ActiveReservationsQuery`), and `MANDATORY`, so it only answers under the caller's lock (§7.8) |
