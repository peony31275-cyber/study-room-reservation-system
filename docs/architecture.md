# Architecture

This is the living design document for the Study Room Reservation System. It describes the target
design and notes which phase implements each part. **Current status:** Phase 1 is complete:
Steps 1–11 (with the Step 6.1 hardening) are implemented. That's the project skeleton, the local
PostgreSQL database, the persistence layer, the `app_user`, `room`, `seat` and `room_amenity`
tables, RFC 9457 error handling, stateless JWT security (login, `/users/me`, role-based access
authorized against the database on every request), student registration, development demo data,
the room browsing API, room and seat management for administrators, the API documentation, strict
request bodies, and GitHub Actions CI. Phase 2 has begun with Step 12, the reservation persistence
foundation: the `reservation` table with the exclusion constraints that make double booking
impossible, the `Reservation` entity and its lifecycle, the repository, and the error codes for
booking conflicts (§6.4, §7). No booking, cancellation or check-in API exists yet. Everything else
described here is planned.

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
14. [Repository layout](#14-repository-layout)
15. [Roadmap](#15-roadmap)
16. [Risks and trade-offs](#16-risks-and-trade-offs)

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
three floors, one administrator and ten students (Step 8, §6.3). Sample reservations join it once
reservations exist (Phase 2).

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
  React + TypeScript SPA (Vite): student booking UI, admin dashboard
          |  JSON over HTTP, "Authorization: Bearer <JWT>", errors as problem+json
          v
+--------------- Spring Boot 4.1 modular monolith (Java 21) ---------------+
| Security filter chain: JWT validation, account lookup, role rules        |
| Controllers (/api/v1) -> Services (@Transactional) -> Repositories (JPA) |
| Modules: auth, user, room, reservation, availability                     |
| Cross-cutting: error handling, config, OpenAPI, Clock, scheduled jobs    |
+-------------+------------------------------------------+-----------------+
              | JDBC (HikariCP)                          | Lettuce
              v                                          v
  PostgreSQL 18: source of truth              Redis 8: read cache only
  Flyway schema, exclusion constraints        cache-aside, TTL, evict after commit
```

## 4. Modules and layering

| Module | Responsibility | Phase |
|---|---|---|
| `auth` | Login: `AuthController`, `AuthService` (Step 6); student registration: `RegistrationService`, `RegistrationRequest`, and `PasswordPolicy`, which login and the demo seeder share (Step 7) | 1 |
| `user` | Student and administrator accounts: `User` entity, `Role`, package-private `UserRepository` (Step 3); `UserService` for other modules and `GET /api/v1/users/me` (Step 6); `AccountStatus`, the per-request authorization lookup (Step 6.1); `registerStudent`, the only method that creates accounts (Step 7; the development-only demo seeder inserts its own with SQL, §6.3) | 1 |
| `room` | Rooms, seats and amenities: `Room`, `Seat`, `RoomType`, `Amenity` and their repositories (Step 4); browsing for every signed-in user: `RoomController`, `RoomBrowsingService`, `RoomSpecifications` (Step 9, §11.7); management for administrators: `AdminRoomController`, `AdminSeatController`, `RoomAdministrationService`, with the request DTOs and their constraints (Step 10, §11.8) | 1 |
| `reservation` | The persistence foundation (Step 12, §6.4): the `Reservation` entity, `ReservationStatus` with the lifecycle, the package-private `ReservationRepository`. Later: booking, cancellation, check-in, no-show detection, completion; admin reservation management | 2–3 |
| `availability` | Availability queries (Phase 2) and cache-aside caching (Phase 3) | 2–3 |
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
| Integration tests | Testcontainers 2.0.5 | Real PostgreSQL 18.6 (Step 3); Redis joins in Phase 3. No H2. |
| Cache *(Phase 3)* | Redis 8, Spring Data Redis (Lettuce) | |
| Load testing *(Phase 3)* | k6 | |
| Frontend *(Phase 4)* | React, TypeScript, Vite | |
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
- **Connection pool.** HikariCP, named `studyroom-db`: at most 10 connections, and a 5-second wait
  for a free one before failing. The JDBC URL carries `ApplicationName`, so connections are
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
| Active seats of a room, capacity count: `activeSeats` and the `minSeats` filter (Step 9) | **`seat_active_room_idx (room_id) WHERE active`** | Partial, so retired seats don't take up space, and the count can be answered from the index. Also serves the candidate seats for Phase 2 availability queries. |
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

Package `com.studyroom.reservation`, migration `V3__create_reservation.sql`. Step 12 builds the
storage and its guarantees, and nothing that uses them yet: no service, controller or scheduled job
reads or writes reservations, so no request can create one.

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
  (the check-in window, who may cancel, the no-show grace period) is booking logic, for later steps.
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

- **No query decides a conflict.** A query sees committed rows only, so between a query and an
  insert another transaction can commit (§7.1). The overlap queries exist to show and explain
  conflicts.
- **The overlap queries are native SQL**, because JPQL has no range operator. They repeat the
  constraints' expression exactly and name the statuses as literals. The planner uses a partial
  index only if it can prove that the query's condition implies the index's predicate, which a
  parameter, or a different but equivalent expression, prevents.
- **Ordering.** Ties on the start time go to the higher id, so pages are stable. Paged methods take
  an unsorted `Pageable`.

**Indexes: two beyond the constraints'**

| Query pattern | Served by | Why |
|---|---|---|
| Active reservations of a seat or a user in a period: conflict checks, the overlap queries, later availability | The exclusion constraints' partial GiST indexes | They exist anyway, and they hold active rows only, so they stay small as history grows |
| A user's reservations of every status by start time: their list and history; the FK check when an account is deleted | **`reservation_user_start_idx (user_id, start_time)`** | The GiST indexes can't answer anything that includes history |
| A seat's reservations of every status by start time; the FK check when a seat is deleted | **`reservation_seat_start_idx (seat_id, start_time)`** | The same |
| Reservations by status alone | None | Five distinct values. The lifecycle job (Step 15) gets an index shaped like its own query, if `EXPLAIN` shows it needs one. |
| Reservations by who cancelled them | None | No query reads by `cancelled_by`, and accounts are never deleted |

A B-tree is read in either direction, so the two serve oldest-first and newest-first alike;
PostgreSQL adds an incremental sort for the id tie-break.

**Checked, not assumed.** `ReservationQueryPlansIT` reads each query's plan (`EXPLAIN`, with
sequential scans switched off) on a realistic shape: 2,000 completed reservations of history and a
fully booked 14-day horizon of 3,360 active ones, with fresh statistics. Each query uses the index
named above, and the two overlap queries put both their conditions, the id and the range, in the
index condition. With only 80 active rows, the planner served a seat's overlap query from the user
index just as readily, since the two cost the same; that's harmless at that size, and the reason
the test builds a realistic one. These are plans, not timings: no performance figure is claimed.

**Tests** are listed in §13: `ReservationTableIT` proves every rule above with plain SQL,
`ReservationRepositoryIT` the mapping and the queries, `ReservationQueryPlansIT` the plans, and
`ReservationConcurrencyIT` the guarantees under competing transactions (§7.7).

## 7. Reservation correctness and concurrency control

Step 12 implements the database's part: the constraints, and tests that prove them under competing
transactions. The booking workflow on top of it (its service, row locks and retry) and the API-level
concurrency suite (Step 14) come later. Each subsection says which is which.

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
| I3 | No ongoing or upcoming active reservation is left on a deactivated seat or room | Booking locks the seat and room rows. Deactivation locks the row it changes, then refuses while blocking reservations remain (§7.8). No constraint can express this write skew. | Policy decided (Step 12); built with the booking workflow |
| I4 | A student has at most N upcoming reservations | Booking locks the student's own `app_user` row, then counts. A count can't be a constraint, and the lock only contends with the same student. | Planned |
| I5 | Check-in, cancellation, no-show and completion never overwrite each other | `@Version` optimistic locking. The lifecycle job's bulk updates will be conditional (`WHERE status = ...`) and bump `version`. The losing request gets 409. | `@Version` and its races tested (Step 12); the job in Step 15 |

### 7.3 The booking transaction (planned)

```text
POST /api/v1/reservations
  retry wrapper: up to 3 attempts on deadlock (40P01) / serialization failure (40001), outside the transaction
  +-- @Transactional ReservationService.create()
        1. lock the student's app_user row FOR NO KEY UPDATE
                                           -> account enabled? under quota?                (I4)
        2. lock the room row FOR SHARE, then the seat row FOR NO KEY UPDATE
                                           -> both active? opening hours? slot rules?      (I3)
        3. INSERT reservation and flush    -> the exclusion constraints decide             (I1, I2)
        4. commit; after-commit event      -> evict availability cache entries             (Phase 3)
  => 201 Created | 400 rule violation (e.g. outside hours) | 409 conflict (seat taken, overlap, quota)
```

- **The locks don't make bookings correct; the constraints do.** A booking that skipped them still
  couldn't commit an overlap. The locks do three other jobs.
- **They queue conflicting bookings instead of letting them deadlock.** Without them, bookings that
  insert at the same moment wait for each other's uncommitted rows, and PostgreSQL's deadlock
  detector settles it by aborting one transaction after another (§7.4). With them, each booking of
  the same seat, or by the same student, inserts after the previous one has committed, and the
  constraint refuses it at once. `ReservationConcurrencyIT` measured both, at the database, with 8
  transactions released together; the times are from two runs on a development laptop:

  | Free race, 8 transactions | Losers refused with | Time from start to last outcome |
  |---|---|---|
  | One seat and slot, no lock | `40P01` × 7, the deadlock detector | about 7 s |
  | The same, the seat row locked first | `23P01 reservation_seat_no_overlap` × 7 | under 50 ms |
  | One student on 8 seats, no lock | `40P01` × 7 | about 7 s |
  | The same, the student row locked first | `23P01 reservation_user_no_overlap` × 7 | under 50 ms |

  The seconds come from PostgreSQL's `deadlock_timeout` of 1 s, the wait before its deadlock
  detector runs: it settled these races at roughly one aborted transaction per second.
- **They coordinate with deactivation** (§7.8) and with the quota count (I4).
- **Lock order** is always the student, then the room, then the seat, so bookings can't deadlock
  each other over the locks. Only bookings of the same seat, or by the same student, wait for each
  other; every booking in a room shares the room row's lock.

### 7.4 Error translation

- **Exclusion violation (SQLSTATE `23P01`) → HTTP 409** (implemented, Step 12). The constraint name
  selects the code: `reservation_seat_no_overlap` → `SEAT_ALREADY_RESERVED` ("The seat is already
  reserved for an overlapping time."), `reservation_user_no_overlap` → `OVERLAPPING_RESERVATION`
  ("You already have a reservation for an overlapping time."). `DatabaseErrorTranslator` matches
  the SQLSTATE and the constraint name, never the message (§11.2). When one row breaks both
  constraints, the same student reserving the same seat twice, PostgreSQL checks the seat's first
  (its index is older), so the answer is `SEAT_ALREADY_RESERVED`; `ReservationTableIT` pins this.
- **Deadlock (SQLSTATE `40P01`).** When conflicting rows are inserted at the same moment, each insert
  can find and wait for the other's uncommitted row. PostgreSQL's deadlock detector then aborts one
  of the transactions after `deadlock_timeout` (1 s by default). This is known PostgreSQL behavior,
  described in the comments of its executor source, and Step 12 measured how common it is: in a
  simultaneous race of 8 transactions for one seat, all 7 losers were aborted this way, and none was
  refused by the constraint (§7.3). Data stays correct. But `40P01` isn't an integrity error: Spring
  raises `CannotAcquireLockException`, which `GlobalExceptionHandler` answers with a generic 500. No
  endpoint can produce one yet. The booking workflow removes the cause by locking first (§7.3), and
  keeps a bounded retry in a fresh transaction as a safety net, so that a request settles to a
  definite 201 or 409. The retry boundary sits outside `@Transactional`, because an aborted
  transaction can't be reused. Serialization failures (`40001`) get the same treatment.
- **Optional pre-check.** A read query, such as the repository's overlap queries, may run first to
  fail fast with a friendlier message. It's never relied on for correctness.

### 7.5 Cancellation

Cancelling sets `status = 'CANCELLED'` and keeps the row for history. Cancelled rows fall outside
the constraints' `WHERE` predicate, so the slot can be rebooked immediately. While a cancellation is
still uncommitted, its row's old version stays in the constraint's index: a booking of the same slot
waits for it, then goes through if the cancellation commits, and is refused if it rolls back. It's
never let through early (`ReservationConcurrencyIT`).

### 7.6 Alternatives considered

| Approach | Why it wasn't chosen |
|---|---|
| Check-then-insert in Java | Both racing transactions pass the check at READ COMMITTED |
| `SELECT ... FOR UPDATE` on the seat, instead of a constraint | Correct only if every current and future write path remembers to lock. Kept, but in front of the constraint: it queues conflicting bookings, while the constraint stays the guarantee (§7.3). |
| SERIALIZABLE isolation | Correct, but every booking path needs retry logic, and safety depends on every transaction's isolation level |
| Redis distributed lock | A lock that can expire or vanish on failover isn't a correctness guarantee |
| PostgreSQL 18 `WITHOUT OVERLAPS` keys | A temporal unique key can't carry a `WHERE status ...` predicate, so cancelled bookings would keep blocking their slot |

### 7.7 How it's verified

All of these run against real PostgreSQL 18 through Testcontainers.

**At the database (implemented, Step 12).** These prove the constraints, not a booking API:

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
- **`DatabaseErrorHandlingIT`.** Real overlaps are answered over HTTP as 409 problems with the two
  codes.

**At the API (planned, Step 14):**

- **A burst for one slot.** 50 threads, each a different student, are released together onto the
  same seat and slot. Exactly one gets 201, 49 get 409, none gets a 5xx, and exactly one active row
  exists.
- **The slot rules.** Partial overlaps and containment return 409, and back-to-back slots both
  succeed. A cancelled slot can be rebooked.
- **One student.** Booking two seats at once gets exactly one. Many concurrent bookings by the same
  student never exceed the quota.
- **Deactivation.** A booking racing a seat or room deactivation never leaves an active reservation
  on an inactive seat.

### 7.8 Deactivating a room or seat (policy decided in Step 12)

**Today** (Step 10, §11.8), an administrator deactivates a room
(`RoomAdministrationService.changeRoomStatus`) or retires a seat (`updateSeat` with
`active: false`) without looking at reservations, because none can exist yet.

**The policy, from the booking workflow on**

- **Refuse; don't cancel.** While a room or seat has *blocking* reservations, ordinary deactivation
  is refused with a 409 business conflict and changes nothing.
  - Blocking means `CONFIRMED` or `CHECKED_IN` with `end_time > now`: ongoing or upcoming.
  - History (completed, cancelled, no-show) doesn't block.
  - Nor do stale active rows whose time has passed, which the lifecycle job settles (Step 15).
- **Students' reservations are never cancelled silently.** A separate, explicit "close and cancel"
  operation could later cancel them on purpose, in the same transaction and each one visibly:
  `CANCELLED`, with `cancelled_by` set to the administrator and a reason. Ordinary deactivation
  never does.
- **Reactivating** needs no check.
- **Error codes.** One new 409 code each, such as `ROOM_HAS_ACTIVE_RESERVATIONS` and
  `SEAT_HAS_ACTIVE_RESERVATIONS`, added with the workflow (codes are only ever added, §11.1).

**Coordination.** A booking and a deactivation are a write skew: each reads what the other writes.
The booking reads `active`, and the deactivation reads the reservations. So neither a constraint
nor optimistic locking can catch the conflict, and at READ COMMITTED both could commit. Row locks
make the two meet:

| Who locks first | What happens |
|---|---|
| The booking (seat `FOR NO KEY UPDATE`, room `FOR SHARE`, §7.3) | The deactivation's lock waits until the booking commits. Its next query runs on a new snapshot, sees the new reservation, and the deactivation is refused with 409. |
| The deactivation (`SELECT ... FOR UPDATE`, JPA `PESSIMISTIC_WRITE`) | The booking's lock waits until the deactivation commits, then returns the row as committed: `active = false`, and the booking is refused. If the deactivation was refused and rolled back instead, the booking goes ahead. |

- **Lock first, then look.** The deactivation must take its lock *before* it looks for
  reservations. If it checked first and locked or updated afterwards, a booking could commit in
  between.
- **Bookings don't block each other.** Bookings of different seats share the room row's lock, so
  they don't wait for one another.

**Service changes this needs** (with the booking workflow):

- **Lock, check, then change.** `RoomAdministrationService.changeRoomStatus` and `updateSeat`, when
  they deactivate, load the row with a pessimistic write lock instead of a plain `findById`, check
  for blocking reservations, then change the row. The version check stays as it is.
- **No module cycle.** The room module can't depend on the reservation module, which already
  depends on `Seat`.
  - The room module declares a small interface, for example `ActiveReservations` with
    `existsForSeat(seatId, now)` and `existsForRoom(roomId, now)`.
  - The reservation module implements it. Both queries are served by the exclusion constraints'
    indexes; the room's variant joins its seats.
- **Tests (Step 14).** A deactivation racing a booking, staged in both orders, never leaves a
  blocking reservation on an inactive seat or room.

## 8. Reservation lifecycle

The statuses, the allowed changes and the database rules that hold them are implemented (Step 12,
§6.4). What triggers each change is planned: check-in and cancellation come with the booking
workflow, and no-show detection and completion with the scheduled job (Step 15).

```text
CONFIRMED ──check-in (window around start)──▶ CHECKED_IN ──end time passes (job)──▶ COMPLETED
    │
    ├──no check-in within 15 min of start (job)──▶ NO_SHOW
    │
    └──cancel: by the owner, or an administrator──▶ CANCELLED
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
- **Lifecycle job (Step 15).** It runs every minute and applies set-based, conditional `UPDATE`s that
  are idempotent and bump `version`. A PostgreSQL advisory lock (`pg_try_advisory_xact_lock`) ensures
  only one instance runs it at a time. After commit, the job evicts the cache entries it affected
  (once the cache exists, Phase 3). A no-show racing a late check-in is settled by `@Version`: one
  wins, the other fails (`ReservationConcurrencyIT`).
- **Booking rules** will be configuration (`app.booking.*`): 30-minute slots, a 4-hour maximum, a
  7-day booking horizon, a per-student quota of upcoming reservations, and a 15-minute check-in
  grace period. None of them is in the schema, so they can change without a migration.

## 9. Availability and caching

- **Phase 2 queries, served from PostgreSQL:** a room-day timeline (each seat with its booked
  intervals) and the free seats for a given time window.
- **Phase 3 cache-aside in Redis:**
  - Keys are per room and local date.
  - Each key includes a generation number that writers increment after commit. A slow reader that
    loaded data before a change therefore can't re-cache stale data under the current key.
  - Entries have a short TTL, are evicted after commit, and Redis errors fall back to the database.
- **"Real-time" means reads reflect committed state.** Cache entries are evicted after commit, before
  the API responds, so a student sees their own booking on the next read. The UI refetches; push
  updates aren't needed at this scale.
- **The cache never decides a booking.** A stale entry can at worst show a taken seat as free. The
  booking attempt then returns 409, and the next eviction corrects the view.
- **Benchmarks** compare availability latency and throughput with the cache on and off. The data is a
  realistic, larger synthetic reservation history, with warm-up and repeated runs. Results are
  published with their methodology and raw output.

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
              lookup failed       ─▶ 500 INTERNAL_SERVER_ERROR (fail closed)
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

- **Server-derived.** The login request has no role field, and Jackson ignores any extra member a
  client sends. Editing a token's role breaks its signature.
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
- **Until then.** Probing costs one request per address, and rate limiting (Phase 3) will slow it
  down.

**Not yet:** email ownership verification (anyone can register any free address), and rate limiting
of the endpoint (Phase 3).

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
| `/api/v1/admin/**` | `ADMIN` |
| Everything else, including unknown paths | Any authenticated user |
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
- **Ownership checks come with reservations (Phase 2)**, as scoped queries such as
  `findByIdAndUserId`. Another user's reservation returns 404, so its existence isn't revealed.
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
  | Can't be read (database down, pool timeout, any lookup error) | 500 `INTERNAL_SERVER_ERROR`, no challenge. Access is denied. |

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
  - There's deliberately no cache: any cache would bring back the staleness this removes (§16).
- **Consistency.** The lookup commits before the controller starts its own transaction. A change
  committed in between, a window of milliseconds, applies from the next request. Phase 2's booking
  transaction will read the account again under its row lock, so a booking will never rely on that
  earlier read.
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
  `X-Frame-Options: DENY`, `Cache-Control: no-cache, no-store`, and HSTS over HTTPS.
- **CORS isn't configured,** so browsers refuse cross-origin calls. The frontend (Phase 4) will
  allow exactly its own origin.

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

Out of scope until Phase 3: rate limiting of login and registration, and anything else that needs
Redis.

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
| 401 | `AUTHENTICATION_REQUIRED` | No access token, or credentials that aren't a Bearer token |
| 401 | `INVALID_ACCESS_TOKEN` | A malformed, expired, forged or otherwise invalid token, or one whose account has since been disabled or deleted |
| 401 | `INVALID_CREDENTIALS` | A rejected login: unknown email, wrong password or disabled account, indistinguishably |
| 403 | `ACCESS_DENIED` | The account's role doesn't allow the request |
| 404 | `RESOURCE_NOT_FOUND` | No such resource or URL. Another user's reservation will also return 404. |
| 405, 406, 415 | `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `UNSUPPORTED_MEDIA_TYPE` | Protocol-level errors from Spring MVC |
| 409 | `RESOURCE_CONFLICT` | A conflict with the current data, including unmapped unique, foreign-key, restrict and exclusion violations |
| 409 | `DUPLICATE_EMAIL`, `DUPLICATE_ROOM_CODE`, `DUPLICATE_SEAT_LABEL` | Known unique constraints |
| 409 | `OPTIMISTIC_LOCK_CONFLICT` | A stale version |
| 409 | `SEAT_ALREADY_RESERVED`, `OVERLAPPING_RESERVATION` | The reservation exclusion constraints: the seat is taken for part of the time, or the student already holds a reservation then (Step 12, §7.4) |
| 500, other 5xx | `INTERNAL_SERVER_ERROR` | Anything unexpected; the detail is generic |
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
                             (a deadlock, 40P01, is CannotAcquireLockException: "anything else"
                              below, until the booking workflow retries it, §7.4)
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
4. **Other database failures** (bad SQL, lost connections) aren't integrity errors. They become a
   generic 500.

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
| `minSeats` | At least this many active seats. A count of seats in service, not of seats free at some time (availability, Phase 2). 0 means no minimum. | `(SELECT count(...) FROM seat s WHERE s.room_id = r.id AND s.active) >= ?` |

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
| `PATCH /api/v1/admin/rooms/{id}` | Changes the fields given | 200 `AdminRoomDetailsResponse` | Read, versioned `UPDATE`, seats; plus 1 per amenity added or removed |
| `PATCH /api/v1/admin/rooms/{id}/status` | Activates or deactivates | 200 `AdminRoomDetailsResponse` | Read, versioned `UPDATE`, seats |
| `POST /api/v1/admin/rooms/{id}/seats` | Adds 1 to 200 seats, all or none | 201 `List<AdminSeatResponse>`, in request order | Room, taken labels, 1 `INSERT` per seat |
| `PATCH /api/v1/admin/seats/{id}` | Relabels, changes features, retires or restores a seat | 200 `AdminSeatResponse` | Read, versioned `UPDATE` |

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
the only record of who changed what (§16).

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
it with Swagger UI (README, "API documentation").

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
- **Tags group the operations:** Authentication, Account, Rooms, Room administration.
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
  test until it's listed.
- the error responses each kind of operation must document, and their media types.
- the complete list of schemas: request and response records only, no entity, no `CurrentUser`.
- a real 400, 401 and 404 against the documented `Problem` schema: every required member present,
  nothing undocumented.
- tags, summaries, request limits (`minLength`, `maxLength`, `format`) and the security scheme.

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
- Opening hours and slot alignment are evaluated in the library's configured `ZoneId`, which handles
  daylight-saving transitions.
- An injected `java.time.Clock` is the only source of "now", including SQL parameters for the
  lifecycle job. Tests pin the clock, including on DST transition days.

## 13. Testing strategy

| Level | Tooling | Runs in | Examples |
|---|---|---|---|
| Unit | JUnit Jupiter, Mockito, AssertJ | Surefire (`*Test`) | `UserTest`, `RoomTest`, `SeatTest`, `ErrorCodeTest`, `ApplicationExceptionsTest`, `DatabaseErrorTranslatorTest`; JWT configuration, issuing and validation (`JwtPropertiesTest`, `TokenServiceTest`, `AccessTokenValidationTest`); login rules (`AuthServiceTest`); authorities from the stored account (`AccountPrincipalConverterTest`); registration rules and hashing (`RegistrationRequestTest` with a plain Bean Validation `Validator`, `RegistrationServiceTest`); `UserServiceTest`; the reservation lifecycle and entity (`ReservationStatusTest`, `ReservationTest`) **(implemented)**; booking rules with a fixed `Clock` |
| Web slice | `@WebMvcTest`, with a test-only controller nested in the test class where no real one exists | Surefire (`*Test`) | `GlobalExceptionHandlerTest`: every error category over HTTP, security filters left out. `AuthControllerTest`: login and registration with the real security configuration, including passwords kept out of debug logs. `BearerTokenAuthenticationTest`: the real filter chain with a mocked account lookup, including a failing one. **(implemented)** |
| Error handling over real HTTP | `@SpringBootTest(RANDOM_PORT)` + Testcontainers + nested test-only controllers (and a `@Repository` probe) | Failsafe (`*IT`) | `DatabaseErrorHandlingIT`: real constraint violations (overlapping reservations included), stale updates and SQL errors, translated. `FatalErrorHandlingIT`: a fatal JVM error reaches the client as a generic 500. **(implemented)** |
| JPA slice | `@PostgresJpaTest` (`@DataJpaTest` + Testcontainers) | Failsafe (`*IT`) | `UserRepositoryIT`, `RoomRepositoryIT`, `SeatRepositoryIT`, `ReservationRepositoryIT`, `AppUserTableIT`, `RoomTablesIT`, `ReservationTableIT`, `DatabaseMigrationIT` **(implemented)** |
| Optimistic locking | `@PostgresJpaTest` with the test transaction switched off; explicit `TransactionTemplate` boundaries | Failsafe (`*IT`) | `RoomOptimisticLockingIT`: interleaved, committed transactions **(implemented)** |
| Reservations (Step 12) | Unit tests; `@PostgresJpaTest` with plain SQL, with JPA, and with `EXPLAIN` on a realistic data shape (plus `SqlStatementRecorder`); committed, competing transactions with staged locks and a start latch | Surefire (`*Test`), Failsafe (`*IT`) | `ReservationStatusTest`, `ReservationTest`: the lifecycle and what each change records. `ReservationTableIT`: every database rule with plain SQL. `ReservationRepositoryIT`: the mapping, exact instants across a DST change, lazy associations, versions, every query, and overlaps PostgreSQL refuses though Java accepts them. `ReservationQueryPlansIT`: the index each query uses. `ReservationConcurrencyIT`: staged and free races, and optimistic locking (§7.7) **(implemented)** |
| Database role | Testcontainers + Flyway API, no Spring | Failsafe (`*IT`) | `DatabaseRoleIT`: the role script, and all migrations run as the non-superuser role, which installs `btree_gist` itself but can't create an untrusted extension **(implemented)** |
| Security over real HTTP | `@SpringBootTest(RANDOM_PORT)` + Testcontainers; fixture accounts (`TestUsers`), changed with plain SQL behind their tokens' back; hand-built tokens (`TestJwts`); test-only probes (`SecurityProbes`) | Failsafe (`*IT`) | `AuthenticationIT`: login, token claims, `/users/me`, indistinguishable rejections, nothing secret logged. `SecurityRulesIT`: public and protected paths, invalid tokens, roles, method security, actuator, docs and discovery exposure, no sessions. `DatabaseBackedAuthorizationIT`: disabled, re-enabled, deleted, demoted and promoted accounts with tokens issued before the change. `DatabaseOutageIT`: the database stopped mid-test. `RegistrationIT`: register, then log in, then `/users/me`; duplicates, including 12 concurrent registrations of one email; rejected input and roles; nothing secret leaked. **(implemented)** |
| Demo data | `ApplicationContextRunner` with stand-in beans; `@SpringBootTest(RANDOM_PORT)` + Testcontainers | Surefire (`*Test`), Failsafe (`*IT`) | `DemoCatalogTest`: the dataset. `DemoDataSeederGateTest`: the profile-and-setting gate and the password checks. `DemoDataSeederIT`: seeding real PostgreSQL, the seeded accounts logging in, repeated and concurrent runs, partial and conflicting data, the administrator address never promoted **(implemented)** |
| Room browsing | Unit tests; a `@WebMvcTest` slice with the real security configuration; `@SpringBootTest(RANDOM_PORT)` + Testcontainers with a fixture of rooms (`TestRooms`) and a SQL recorder (`SqlStatementRecorder`, a Hibernate `StatementInspector`) | Surefire (`*Test`), Failsafe (`*IT`) | `RoomSortTest`, `SeatLabelsTest`, `RoomSearchCriteriaTest`, `PageResponseTest`. `RoomControllerTest`: parameters, rejections, JSON. `RoomBrowsingIT`: filters, pages, sorts, details, seats and access over HTTP. `RoomQueriesIT`: the SQL, statement counts, no N+1 (§11.7) **(implemented)** |
| Room administration | Unit tests with a plain Bean Validation `Validator`; a `@WebMvcTest` slice with the real security configuration; the room tests' context (`TestRooms`, `SqlStatementRecorder`) with real HTTP (`ApiClient`), committed transactions, and plain JDBC for competing transactions and row locks | Surefire (`*Test`), Failsafe (`*IT`) | `RoomAdministrationRequestsTest`: every rule. `AdminRoomControllerTest`: access, binding, rejections, JSON. `AdminRoomManagementIT`, `AdminSeatManagementIT`: every operation in the database and through the student API, rollback. `AdminOptimisticLockingIT`: versions, stale updates, concurrent writers, the lost update. `AdminAccessIT`: roles, disabled and demoted administrators, method security. `AdminQueriesIT`: the SQL (§11.8) **(implemented)** |
| Concurrency | Thread pool + start latch against real PostgreSQL | Failsafe (`*IT`) | Many simultaneous bookings for one seat: exactly one succeeds. Already applied to registration (12 at once), demo seeding (3 seeders at once), room updates (8 at once), seat batches (6 at once) and reservations at the database level (8 transactions at once, Step 12) **(implemented)**; the booking API's own suite in Step 14. |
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
- **Races are staged, not hoped for.** Where a test needs two transactions interleaved in one exact
  order, it holds the database lock itself, over a separate JDBC connection. That lock is an
  uncommitted insert of a seat label, a reservation or a cancellation, or a `SELECT ... FOR UPDATE`
  on a room or a reservation. It waits, through `pg_stat_activity`, until the requests under test
  are blocked on that lock, then commits or rolls back. The outcome is then the same on every run.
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
SHA-256 isn't the configured one, and stops. GitHub's runner image has `unzip`; the README's
troubleshooting table covers other machines.

## 14. Repository layout

```text
.
├── README.md
├── docker-compose.yml                  local PostgreSQL 18 (Step 2); Redis joins in Phase 3
├── .env.example                        template for the git-ignored .env
├── .github/workflows/backend-ci.yml    CI: build and every test on GitHub Actions (Step 11)
├── docs/
│   ├── architecture.md                 this document
│   └── adr/                            architecture decision records
├── infra/postgres/
│   ├── initdb/                         database init scripts: 10-create-app-role.sql (Step 3)
│   └── superuser.env.example           template for the git-ignored superuser password file (Step 6.1)
├── backend/
│   ├── pom.xml  mvnw  mvnw.cmd  .mvn/   (wrapper settings, maven.config)
│   └── src/
│       ├── main/java/com/studyroom/
│       │   ├── StudyRoomApplication.java
│       │   ├── auth/                    login (Step 6), registration and password rules (Step 7)
│       │   ├── user/  room/  reservation/  availability/
│       │   ├── security/                Spring Security, JWT issuing and validation, CurrentUser
│       │   ├── config/                  Clock, JPA auditing, OpenAPI
│       │   ├── common/                  persistence base class; error handling, shared web types
│       │   └── demo/                    demo dataset and its opt-in seeder, dev profile only (Step 8)
│       ├── main/resources/
│       │   ├── application.yml          shared defaults; no credentials
│       │   ├── application-dev.yml      local development database; demo-data settings (off)
│       │   └── db/migration/            Flyway migrations (V1__create_app_user.sql, ...)
│       ├── test/java/com/studyroom/     *Test = unit/slice, *IT = integration;
│       │                                support/ = Testcontainers config, test clock, token helpers
│       └── test/resources/config/       test-only settings, such as the test signing key
├── frontend/                            (Phase 4) Vite + React + TypeScript
└── benchmarks/                          (Phase 3) k6 scripts, data generator, results
```

## 15. Roadmap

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
| 13 onward | The booking workflow (§7.3), its API-level concurrency suite (Step 14), and the scheduled status changes (Step 15) | Planned |

## 16. Risks and trade-offs

| Risk | Mitigation |
|---|---|
| Simultaneous conflicting inserts deadlock (`40P01`), and the resulting `CannotAcquireLockException` would become HTTP 500 | Measured in Step 12 (§7.3): in a simultaneous race of 8 transactions for one seat, all 7 losers were aborted by the deadlock detector, about a second apart, and none got `23P01`. The data stayed correct. The booking workflow locks the contested rows first, which in the same test turned every loser into a `23P01`, and keeps a bounded retry outside the transaction; the API concurrency suite (Step 14) asserts zero 5xx. No endpoint can produce a deadlock yet. |
| Concurrency tests that end up measuring the connection pool instead of the database | Size the pool explicitly; assert outcomes, not timings |
| Benchmark noise on a developer laptop; small datasets understate cache benefits | Synthetic history at realistic volume, warm-up, repeated runs, recorded hardware, committed raw output. Results are reported as measured, even if the gain is modest. |
| A token issued before a role change or a disabled account kept its old rights for up to 60 minutes | Resolved in Step 6.1: every authenticated request reads the account's role and enabled flag from PostgreSQL, so changes apply to the very next request (§10.6) |
| A single token can't be revoked before it expires, for example after a logout or when one device's token is stolen. Disabling the account stops all its tokens, but nothing narrower exists. | Short lifetime (60 minutes). Logout, refresh tokens and per-token revocation (a `jti` deny list, or a per-account token version checked in the same lookup) are decided in Phase 4. |
| Every authenticated request costs one database query, and while PostgreSQL is unavailable every authenticated request fails (500) and logs an error with its stack trace | A single primary-key lookup in a short read-only transaction; anonymous and invalid tokens cost none. Failing closed is the intent. No cache, because a cache would reintroduce staleness; the cost is measured in Phase 3. The health check reports the outage (503). |
| Spring Security 7.1 serves RFC 9728 metadata (`/.well-known/oauth-protected-resource`) publicly, before the authorization rules, and it can't be switched off | It reveals only the base URL and the accepted token transport. Its incorrect certificate-binding claim is corrected, and `SecurityRulesIT` pins the exact document. |
| `.env` is imported whole by the backend's dev profile, so any secret in it reaches the backend's `Environment` | Resolved in Step 6.1 for the superuser password, which moved to `infra/postgres/superuser.env`, read by the database container only. `.env` must only ever hold what the backend may see. |
| Login has no rate limiting, so passwords can be guessed online, at BCrypt speed | The response never reveals whether an account exists, and BCrypt cost 10 slows every attempt. Rate limiting per client and per account comes with Redis in Phase 3. |
| Registration's 409 `DUPLICATE_EMAIL` reveals whether an email is registered, which the login never does | A deliberate trade-off (§10.4): without email delivery, a clear "address taken" answer is the only way to tell users. Rate limiting (Phase 3) slows probing. With email delivery, registration can answer every request alike and notify the owner instead. |
| Registration doesn't verify that the registrant owns the email address | New accounts get only the `STUDENT` role, which is enabled but unprivileged. An ownership check (a link sent by email) needs email delivery, so it's planned together with it. |
| Public registration costs one BCrypt computation per valid request, and nothing limits the rate yet | Invalid requests are rejected before hashing, and the hash runs outside any transaction, so it holds no database connection. Rate limiting arrives in Phase 3. |
| Passwords aren't Unicode-normalized, so the same visible text typed with a different composition (`é` precomposed or decomposed) is a different password | Deliberate: a password is never silently changed. Most input methods produce the precomposed form. If it causes trouble, NFC normalization can be applied at both registration and login, for new passwords. |
| Email addresses are limited to ASCII | Keeps Java's and PostgreSQL's lower-casing, and so uniqueness, exactly in step, and rules out look-alike letters. Internationalized addresses can be added later with an explicit normalization rule. |
| All demo accounts share one password, and one of them is an administrator | Development only: the seeder exists only with the `dev` profile and an explicit setting. The password is never in the repository: each developer chooses it in the git-ignored `.env`, and it must pass the registration rules. The addresses use the reserved `.test` domain. Never seed a database that other people can reach. |
| Someone could register a demo address, such as `admin@example.test`, before the first seeding, hoping the seeder promotes it | It never changes an existing account: the account stays a student, and the seeder logs the conflict (`DemoDataSeederIT`) |
| The seeder runs after the web server has started, so for the second or so that seeding takes on an empty database, requests can see part of the dataset | Development only. Each room appears together with its seats and amenities, in one transaction. |
| Spring MVC's debug logging would print rejected field values, passwords included | Resolved in Step 7: `ExceptionHandlerExceptionResolver` is pinned to INFO and request DTOs redact `toString()`; `AuthControllerTest` checks this with `org.springframework.web` at DEBUG. The servlet container's own debug logging still prints raw requests. |
| One shared HS256 secret: whoever holds it can mint tokens for any role | Never in source or logs, at least 256 bits, checked at startup. Rotating it logs everyone out. Switch to an asymmetric key if another service must verify tokens. |
| A rejected login's 401 carries no `WWW-Authenticate` challenge, which RFC 9110 asks of every 401 | The login doesn't use HTTP authentication, so no challenge applies; clients switch on `INVALID_CREDENTIALS`. Protected endpoints send RFC 6750 challenges. |
| CORS isn't configured, so browsers refuse cross-origin calls | Deliberate until the frontend (Phase 4) settles its origin; then exactly that origin is allowed |
| Daylight-saving transitions break slot arithmetic | UTC storage, `ZoneId`-based rules, fixed-`Clock` tests on transition days |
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
| Deactivating a room or retiring a seat still ignores reservations (Step 10's behavior) | Harmless while no reservation can be created. The policy is decided (§7.8): refuse with 409 while ongoing or upcoming active reservations remain, never cancel silently, and lock so that a booking and a deactivation can't both commit. It's built with the booking workflow, before any booking endpoint exists. |
| Who changed a room is recorded only in the application log (`Admin 1 updated room 11 (version 1 -> 2)`), not in the database | Enough while one team runs the system. An audit table, written in the same transaction, would make it queryable and tamper-evident. A reservation's cancellation records who and when on the row itself (Step 12). |
| New seats are inserted one statement each: identity keys keep Hibernate from batching inserts | Bounded at 200 seats per request, in one transaction. A sequence with a pooled allocation size, or a multi-row `INSERT ... RETURNING`, would batch them if bulk imports ever need it. No figures are claimed until measured. |
| The labels-already-taken check can't see a seat another transaction is inserting | The unique constraint decides, and the whole batch rolls back (`AdminSeatManagementIT` stages exactly this race). The check only gives the common case a better message. |
| Versions travel in the JSON body rather than as ETags with `If-Match`, so HTTP caches and conditional requests can't use them | Deliberate (§11.3): a stale update answers 409 like every other conflict. ETags can be added alongside if a client needs conditional `GET`s. |
| Unknown members of a request body were ignored, so a misspelled optional field was silently dropped | Resolved in Step 11: every request body is read strictly, and an unknown member gets 400 `MALFORMED_REQUEST` naming it (§11.1) |
| Strict request bodies refuse a client that sends a member the API doesn't have, such as an older or newer client, instead of serving it | Deliberate: a silently dropped member is worse. The detail names the member. Adding an optional member to a request stays backward compatible; removing one isn't, and needs a deprecation period. |
| Actions pinned to commit SHAs don't update themselves | Update the SHA and its release comment together. Dependabot's `github-actions` ecosystem can propose updates; it isn't configured yet, so that nothing opens pull requests before the repository is published. |
| The Maven Wrapper needs `unzip` on Linux and macOS to verify Maven's checksum; without it, it downloads the `.tar.gz` and stops with a checksum error | GitHub's runner image has `unzip`; the README's troubleshooting table names the fix. Removing the checksum would hide the problem instead. |
| CI has only been verified locally until the repository is pushed | actionlint, and the exact build command in an Ubuntu 24.04 container on a Linux export of the commit (§13.1). The first push runs the real workflow. |
| The floor range (-10 to 200) and whole-minute opening hours are product assumptions, not database rules | Both are request validation only, in `RoomInputRules`, so they can change without a migration. Slot alignment for bookings (30-minute slots) is decided in Phase 2. |
| The reservation lifecycle is fixed in the schema (a trigger and CHECK constraints), so a new status or transition needs a migration | Deliberate: no writer can rewrite history or revive a released reservation. `ReservationStatus` and the trigger must change together; `ReservationTableIT` compares them on all 20 changes. |
| A partial GiST index serves a query only if the query repeats its range expression exactly and names the statuses as literals, so a refactoring (a status parameter, or `start_time < ? AND end_time > ?`) could silently lose the index | `ReservationQueryPlansIT` reads the plans and fails when a query no longer uses its index |
| The two exclusion constraints' indexes share their predicate and range column, so with few active rows the planner may serve a seat's query from the student index (seen with 80 active rows) | Harmless at that size. On a realistic shape, 3,360 active rows, every query uses its own index (checked). The shape is synthetic; revisit the plans with production statistics. No timing is claimed. |
| Nothing forbids `DELETE` on `reservation`; the application simply has no delete path | Deliberate, for test cleanup and a future erasure request. The restrictive foreign keys still protect everything a reservation refers to. A trigger can forbid deletes if history must become append-only. |
| `cancelled_by` may be `NULL` on a cancelled row | Kept for a cancellation that no person made, of which there's none yet; `Reservation.cancel` always records the canceller |
| Deactivation needs to know about reservations without the room module depending on the reservation module | An interface declared by the room module and implemented by the reservation module (§7.8) |
