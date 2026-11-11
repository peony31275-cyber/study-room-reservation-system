# Architecture

This is the living design document for the Study Room Reservation System. It describes the target
design and notes which phase implements each part. **Current status:** Phase 1, Steps 1–5 are
implemented: the project skeleton, the local PostgreSQL database, the persistence layer, the
`app_user`, `room`, `seat` and `room_amenity` tables, and RFC 9457 error handling. Everything else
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

**Demo dataset** (development profile only): 10 study rooms, 120 seats, one administrator, several
students and realistic sample reservations.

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
| Security filter chain: JWT validation, role rules                        |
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
| `auth` | Registration, login, issuing JWT access tokens | 1 |
| `user` | Student and administrator accounts: `User` entity, `Role`, `UserRepository` (Step 3) | 1 |
| `room` | Rooms, seats and amenities: `Room`, `Seat`, `RoomType`, `Amenity` and their repositories (Step 4); browsing for students and management for admins later | 1 |
| `reservation` | Booking, cancellation, check-in, no-show detection, completion; admin reservation management | 2–3 |
| `availability` | Availability queries (Phase 2) and cache-aside caching (Phase 3) | 2–3 |
| `security` | Spring Security configuration, JWT validation, access rules | 1 |
| `common` | Shared building blocks: `AuditableEntity` (Step 3), error handling (RFC 9457), web types | 1 |
| `config` | Application-wide configuration: `Clock`, JPA auditing, OpenAPI metadata | 1 |

**Layering rules**

- Every module follows controller → service → repository → entity, with DTOs (Java records) at the
  edges.
- Controllers are thin: they validate input, call one service and map the result. They never touch
  repositories or entities.
- Services own transactions and return DTOs. `spring.jpa.open-in-view` is disabled, so lazy
  loading can't leak into the web layer.
- Modules call each other only through services, never through another module's repositories.
  Repositories are package-private, so the compiler enforces this.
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
| Database | PostgreSQL 18.6 (`postgres:18.6-alpine`) | Local instance via Docker Compose (Step 2). Testcontainers uses the same image tag, and CI will too. |
| Persistence | Spring Data JPA 4.1, Hibernate 7.4, Flyway 12.4, HikariCP 7, PostgreSQL JDBC 42.7 | All versions from Spring Boot's dependency management (Step 3) |
| Security *(Phase 1, Step 6+)* | Spring Security; HS256 JWTs via its built-in resource-server support | No hand-written token filter |
| Integration tests | Testcontainers 2.0.5 | Real PostgreSQL 18.6 (Step 3); Redis joins in Phase 3. No H2. |
| Cache *(Phase 3)* | Redis 8, Spring Data Redis (Lettuce) | |
| Load testing *(Phase 3)* | k6 | |
| Frontend *(Phase 4)* | React, TypeScript, Vite | |
| CI *(Phase 1, Step 11)* | GitHub Actions | |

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
- **Application role (Step 3).** The backend connects as `studyroom_app`, a non-superuser role
  created by [`infra/postgres/initdb/10-create-app-role.sql`](../infra/postgres/initdb/10-create-app-role.sql).
  The script is mounted at `/docker-entrypoint-initdb.d`, so it runs automatically on an empty
  volume. It's idempotent, so it can be re-run by hand on an existing volume. It takes the role
  name and password from the container's environment, so the file holds no credentials.
  - **Has:** `LOGIN`; `CONNECT` and `CREATE` on the database (`CREATE` covers schemas and trusted
    extensions such as `btree_gist`, needed in Phase 2); `USAGE` and `CREATE` on schema `public`.
    It therefore owns the tables Flyway creates.
  - **Lacks:** superuser, `CREATEDB`, `CREATEROLE`, replication and `BYPASSRLS`.
  - **Others:** PUBLIC's default `CONNECT` and `TEMPORARY` on the database are revoked.
  - **Production** should split this role in two. A migration role owns the schema and runs Flyway.
    A runtime role gets only `CONNECT`, schema `USAGE`, `SELECT`/`INSERT`/`UPDATE`/`DELETE` and
    sequence `USAGE` (via `ALTER DEFAULT PRIVILEGES`), so the running application can't change the
    schema.

## 6. Data model

Phase 1 creates `app_user` (Step 3, migration `V1__create_app_user.sql`), and `room`, `seat` and
`room_amenity` (Step 4, migration `V2__create_room_and_seat.sql`). Phase 2 adds `reservation`.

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

reservation                                              (Phase 2)
  id                       bigint identity PK
  user_id                  bigint        NOT NULL        FK -> app_user
  seat_id                  bigint        NOT NULL        FK -> seat
  start_time, end_time     timestamptz   NOT NULL        CHECK end_time > start_time
  status                   varchar(16)   NOT NULL        CHECK: CONFIRMED | CHECKED_IN |
                                                           COMPLETED | CANCELLED | NO_SHOW
  checked_in_at, cancelled_at   timestamptz
  cancelled_by             bigint        FK -> app_user
  cancellation_reason      varchar(255)
  created_at, updated_at, version
  INDEX (user_id, start_time DESC)                       for "my reservations" and history
```

The two constraints that make double booking impossible (design sketch; the migration lands in
Phase 2):

```sql
CREATE EXTENSION IF NOT EXISTS btree_gist;  -- lets one GiST index combine "=" on ids with "overlaps"

ALTER TABLE reservation ADD CONSTRAINT reservation_seat_no_overlap
  EXCLUDE USING gist (seat_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&)
  WHERE (status IN ('CONFIRMED', 'CHECKED_IN'));

ALTER TABLE reservation ADD CONSTRAINT reservation_user_no_overlap
  EXCLUDE USING gist (user_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&)
  WHERE (status IN ('CONFIRMED', 'CHECKED_IN'));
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
- **A seat never changes rooms.** Reservations will refer to seats, so moving a seat would rewrite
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
  matches no row and fails with `ObjectOptimisticLockingFailureException`; the API will map that to
  HTTP 409. No locks are held between reading and writing.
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
| Active seats of a room, capacity count | **`seat_active_room_idx (room_id) WHERE active`** | Partial, so retired seats don't take up space, and the count can be answered from the index. Also serves the candidate seats for Phase 2 availability queries. |
| Amenities of a room, FK check on room delete | `room_amenity_pkey (room_id, amenity)` | `room_id` leads the primary key |
| Rooms by floor, type or active flag | sequential scan | The table holds one row per physical room (tens or hundreds), which PostgreSQL reads faster than any index. Revisit with `EXPLAIN` if that changes. |

**Repositories** (package-private, in `com.studyroom.room`):

- `RoomRepository`: `findByCode`, `existsByCode`, plus `findById`/`save` inherited.
- `SeatRepository`: `findByRoom_IdOrderByLabel`, `findByRoom_IdAndActiveTrueOrderByLabel`,
  `findByRoom_IdAndLabel`, `countByRoom_IdAndActiveTrue`. The `_` marks an explicit traversal
  (seat → room → id). Without it, Spring Data would resolve `RoomId` to the unmapped
  `Seat.getRoomId()` getter.

## 7. Reservation correctness and concurrency control

### 7.1 The race

PostgreSQL's default isolation level is READ COMMITTED. Suppose two transactions each run "check for
an overlapping reservation, then insert". Both checks can see no conflict, and both inserts succeed:
a double booking. Checks in application code therefore can't be the guarantee. The invariant has to
live in the database.

### 7.2 Invariants and how each is enforced

| | Invariant | Enforced by |
|---|---|---|
| I1 | A seat never has two overlapping active reservations | Exclusion constraint `reservation_seat_no_overlap`. It is checked atomically in the index, applies to every writer (API, admin tools, raw SQL), and needs no application locks. |
| I2 | A student never holds two overlapping active reservations | Exclusion constraint `reservation_user_no_overlap` |
| I3 | Nobody books a seat or room while it is being deactivated | Booking reads the seat and room rows `FOR SHARE`. Deactivation updates the row and cancels future bookings in the same transaction, so the two serialize. No constraint can express this write skew. |
| I4 | A student has at most N upcoming reservations | Booking locks the student's own `app_user` row, then counts. A count can't be a constraint, and the lock only contends with the same student. |
| I5 | Cancel, check-in, no-show and complete never overwrite each other | `@Version` optimistic locking. The scheduled job's bulk updates are conditional (`WHERE status = ...`) and bump `version`. The losing request gets 409. |

### 7.3 The booking transaction

```text
POST /api/v1/reservations
  retry wrapper: up to 3 attempts on deadlock / serialization failure (outside the transaction)
  +-- @Transactional ReservationService.create()
        1. lock the student's app_user row -> account enabled? under quota?     (I4)
        2. read seat + room FOR SHARE      -> active? opening hours? slot rules? (I3)
        3. INSERT reservation and flush    -> exclusion constraints decide       (I1, I2)
        4. commit; after-commit event      -> evict availability cache entries   (Phase 3)
  => 201 Created | 400 rule violation (e.g. outside hours) | 409 conflict (seat taken, overlap, quota)
```

### 7.4 Error translation

- **Exclusion violation (SQLSTATE `23P01`) → HTTP 409.** The constraint name selects the error code:
  `SEAT_ALREADY_RESERVED` or `OVERLAPPING_RESERVATION`.
- **Deadlock (SQLSTATE `40P01`).** When two transactions insert conflicting rows at the same moment,
  each can wait on the other's uncommitted row. PostgreSQL's deadlock detector then aborts one of
  them. This is known PostgreSQL behavior, described in the comments of its executor source. Data
  stays correct, but a naive application returns HTTP 500 to that request. Here the request is
  retried in a fresh transaction, and the retry settles to a definite 201 or 409. The retry boundary sits outside
  `@Transactional`, because an aborted transaction can't be reused. Serialization failures
  (`40001`) get the same treatment.
- **Optional pre-check.** A read query may run first to fail fast with a friendlier message. It is
  never relied on for correctness.

### 7.5 Cancellation

Cancelling sets `status = 'CANCELLED'` and keeps the row for history. Cancelled rows fall outside
the constraints' `WHERE` predicate, so the slot can be rebooked immediately.

### 7.6 Alternatives considered

| Approach | Why it wasn't chosen |
|---|---|
| Check-then-insert in Java | Both racing transactions pass the check at READ COMMITTED |
| `SELECT ... FOR UPDATE` on the seat | Correct only if every current and future write path remembers to lock; serializes all bookings per seat |
| SERIALIZABLE isolation | Correct, but every booking path needs retry logic, and safety depends on every transaction's isolation level |
| Redis distributed lock | A lock that can expire or vanish on failover isn't a correctness guarantee |
| PostgreSQL 18 `WITHOUT OVERLAPS` keys | A temporal unique key can't carry a `WHERE status ...` predicate, so cancelled bookings would keep blocking their slot |

### 7.7 How it's verified (Phase 2)

All of these run against real PostgreSQL through Testcontainers:

- 50 threads, each a different student, are released together onto the same seat and slot. Exactly
  one gets 201, 49 get 409, none get 5xx, and exactly one active row exists.
- Partial overlaps and containment return 409. Back-to-back slots both succeed.
- After a cancellation, the same slot can be rebooked.
- One student booking two seats for the same time concurrently: exactly one succeeds.
- A booking racing a seat deactivation never leaves an active reservation on an inactive seat.
- One student firing many concurrent bookings never exceeds the quota.

## 8. Reservation lifecycle

```text
CONFIRMED ──check-in (window around start)──▶ CHECKED_IN ──end time passes (job)──▶ COMPLETED
    │
    ├──no check-in within 15 min of start (job)──▶ NO_SHOW
    │
    └──cancel: owner before start, or admin──▶ CANCELLED      (admins can also cancel CHECKED_IN)
```

- Only `CONFIRMED` and `CHECKED_IN` reservations block a seat. A no-show therefore frees the rest of
  the slot for other students.
- **Lifecycle job (Phase 3).** It runs every minute and applies set-based, conditional `UPDATE`s that
  are idempotent and bump `version`. A PostgreSQL advisory lock (`pg_try_advisory_xact_lock`) ensures
  only one instance runs it at a time. After commit, the job evicts the cache entries it affected.
- Booking rules are configuration (`app.booking.*`): 30-minute slots, a 4-hour maximum, a 7-day
  booking horizon, a per-student quota of upcoming reservations, and a 15-minute check-in grace
  period.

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

- **Stateless JWT authentication.** `POST /api/v1/auth/login` issues a short-lived HS256 access token
  (default 60 minutes). Claims: `sub` (user id), `roles`, `iss`, `iat`, `exp`. Spring Security's
  built-in resource-server JWT support validates it. The signing secret comes from an environment
  variable. Only the development profile has a labeled local default; every other profile refuses to
  start without it.
- **Roles.** `STUDENT` and `ADMIN`. Self-registration always creates a `STUDENT`.
- **Authorization in three layers:**
  - URL rules, with `/api/v1/admin/**` requiring `ADMIN`
  - `@PreAuthorize` on admin services
  - ownership-scoped queries such as `findByIdAndUserId`. Requesting another user's reservation
    returns 404, so its existence isn't revealed.
- **Passwords** are stored as BCrypt hashes and limited to 8–72 bytes (BCrypt's input limit).
- **Write paths re-check account status.** The booking transaction already locks the user row, which
  partly offsets the lack of server-side token revocation.
- **Operations endpoints.** Only `health` is exposed, and it shows no component details to anonymous
  callers.

## 11. API conventions and errors

- **Paths and formats.** REST over JSON under `/api/v1`. Timestamps are ISO-8601 with an explicit
  offset.
- **Pagination** uses a stable page DTO, a maximum page size and an allow-list of sort fields.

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
| 400 | `MALFORMED_REQUEST` | Body missing, not JSON, or the wrong structure |
| 400 | `INVALID_PARAMETER` | A query, path or header parameter is missing or has the wrong type |
| 400 | `BUSINESS_RULE_VIOLATION` | A well-formed request breaks a business rule |
| 400 | `DATA_INTEGRITY_VIOLATION` | The database rejected the data with an unmapped rule (check, not-null, invalid value) |
| 401, 403 | *(Step 6)* | Missing or invalid token, wrong role |
| 404 | `RESOURCE_NOT_FOUND` | No such resource or URL. Another user's reservation will also return 404. |
| 405, 406, 415 | `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `UNSUPPORTED_MEDIA_TYPE` | Protocol-level errors from Spring MVC |
| 409 | `RESOURCE_CONFLICT` | A conflict with the current data, including unmapped unique, foreign-key, restrict and exclusion violations |
| 409 | `DUPLICATE_EMAIL`, `DUPLICATE_ROOM_CODE`, `DUPLICATE_SEAT_LABEL` | Known unique constraints |
| 409 | `OPTIMISTIC_LOCK_CONFLICT` | A stale version |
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
Spring MVC ────────────────▶ validation, malformed JSON, type mismatch, 404/405/406/415
                               (ResponseEntityExceptionHandler, with refined messages)
anything else ─────────────▶ INTERNAL_SERVER_ERROR (logged with stack trace)
                                         │
                                         ▼
               GlobalExceptionHandler ── ProblemDetailFactory ──▶ application/problem+json

Errors (OutOfMemoryError, ...) ──▶ declined ──▶ servlet container ──▶ Spring Boot's fallback 500
```

`GlobalExceptionHandler` extends Spring's `ResponseEntityExceptionHandler`, so Spring's own MVC
errors keep their correct statuses and headers (`Allow` on 405, for example). The handler then:

- **Rewrites three of Spring's default messages** for API clients:
  - malformed JSON: Spring says only "Failed to read request"
  - a parameter of the wrong type: Spring echoes the rejected value, and the API names the
    expected type instead
  - an unknown URL: Spring says "No static resource ..."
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

   Phase 2 adds the reservation exclusion constraints here (e.g. `SEAT_ALREADY_RESERVED`) as one
   entry each.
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
- **Locale is fixed.** `spring.web.locale-resolver=fixed` with `en` keeps validation messages in
  English whatever the client's `Accept-Language` or the server's default locale.
- **Boot's fallback `/error` response** answers errors raised outside Spring MVC, and fatal
  errors. It's configured never to include messages, exception names, stack traces or binding
  errors. `FatalErrorHandlingIT` checks it over real HTTP.

### 11.5 Security errors (Step 6)

Spring Security rejects requests in its filter chain, before any controller runs, so the
`@RestControllerAdvice` can't see those errors. Step 6 will reuse the same format:

- **An `AuthenticationEntryPoint` (401) and an `AccessDeniedHandler` (403)** will build the
  problem with `ProblemDetailFactory` and the injected `Clock`, using new codes such as
  `UNAUTHORIZED` and `FORBIDDEN`. They'll write it as `application/problem+json`, and the 401 will
  keep the `WWW-Authenticate` header.
- **Method-security denials** (`@PreAuthorize`) are thrown inside controllers, so they reach
  `GlobalExceptionHandler`. Step 6 must map `AccessDeniedException` and `AuthenticationException`
  there to 403 and 401. Otherwise the catch-all would turn them into 500.
- **Spring Security also authorizes the error dispatch to `/error`.** Step 6 must permit it, so
  the fallback response keeps its real status instead of becoming a 401.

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

## 12. Time handling

- Instants are stored as `timestamptz` (UTC) and handled as `Instant` in Java.
- Opening hours and slot alignment are evaluated in the library's configured `ZoneId`, which handles
  daylight-saving transitions.
- An injected `java.time.Clock` is the only source of "now", including SQL parameters for the
  lifecycle job. Tests pin the clock, including on DST transition days.

## 13. Testing strategy

| Level | Tooling | Runs in | Examples |
|---|---|---|---|
| Unit | JUnit Jupiter, Mockito, AssertJ | Surefire (`*Test`) | `UserTest`, `RoomTest`, `SeatTest`, `ErrorCodeTest`, `ApplicationExceptionsTest`, `DatabaseErrorTranslatorTest` **(implemented)**; booking rules with a fixed `Clock` |
| Web slice | `@WebMvcTest` with a test-only controller nested in the test class | Surefire (`*Test`) | `GlobalExceptionHandlerTest`: every error category over HTTP **(implemented)**; later, access rules |
| Error handling over real HTTP | `@SpringBootTest(RANDOM_PORT)` + Testcontainers + nested test-only controllers (and a `@Repository` probe) | Failsafe (`*IT`) | `DatabaseErrorHandlingIT`: real constraint violations, stale updates and SQL errors, translated. `FatalErrorHandlingIT`: a fatal JVM error reaches the client as a generic 500. **(implemented)** |
| JPA slice | `@PostgresJpaTest` (`@DataJpaTest` + Testcontainers) | Failsafe (`*IT`) | `UserRepositoryIT`, `RoomRepositoryIT`, `SeatRepositoryIT`, `AppUserTableIT`, `RoomTablesIT`, `DatabaseMigrationIT` **(implemented)** |
| Optimistic locking | `@PostgresJpaTest` with the test transaction switched off; explicit `TransactionTemplate` boundaries | Failsafe (`*IT`) | `RoomOptimisticLockingIT`: interleaved, committed transactions **(implemented)** |
| Database role | Testcontainers + Flyway API, no Spring | Failsafe (`*IT`) | `DatabaseRoleIT`: the role script, and all migrations run as the non-superuser role **(implemented)** |
| Integration | `@SpringBootTest` + Testcontainers | Failsafe (`*IT`) | Full HTTP flows with JWTs |
| Concurrency | Thread pool + start latch against real PostgreSQL | Failsafe (`*IT`) | Many simultaneous bookings for one seat: exactly one succeeds |
| Smoke | `@SpringBootTest(RANDOM_PORT)` + `RestTestClient` + Testcontainers | Failsafe (`*IT`) | Health, probes, OpenAPI document, Swagger UI **(implemented)** |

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
  recognize (room codes starting with `LOCK-`) and deletes them after each test. The shared
  container therefore stays clean for the rolled-back tests.
- **Mockito is loaded as a Java agent** at JVM startup instead of self-attaching at runtime, which
  current JDKs warn about.

## 14. Repository layout

```text
.
├── README.md
├── docker-compose.yml                  local PostgreSQL 18 (Step 2); Redis joins in Phase 3
├── .env.example                        template for the git-ignored .env
├── .github/workflows/                  (Phase 1, Step 11) CI
├── docs/
│   ├── architecture.md                 this document
│   └── adr/                            architecture decision records
├── infra/postgres/initdb/              database init scripts: 10-create-app-role.sql (Step 3)
├── backend/
│   ├── pom.xml  mvnw  mvnw.cmd  .mvn/   (wrapper settings, maven.config)
│   └── src/
│       ├── main/java/com/studyroom/
│       │   ├── StudyRoomApplication.java
│       │   ├── auth/  user/  room/  reservation/  availability/
│       │   ├── security/                Spring Security and JWT
│       │   ├── config/                  Clock, JPA auditing, OpenAPI
│       │   └── common/                  persistence base class; error handling, shared web types
│       ├── main/resources/
│       │   ├── application.yml          shared defaults; no credentials
│       │   ├── application-dev.yml      local development database
│       │   ├── db/migration/            Flyway migrations (V1__create_app_user.sql, ...)
│       │   └── db/seed/                 demo data, development profile only (Phase 1, Step 8)
│       └── test/java/com/studyroom/     *Test = unit/slice, *IT = integration;
│                                        support/ = Testcontainers config, test clock, helpers
├── frontend/                            (Phase 4) Vite + React + TypeScript
└── benchmarks/                          (Phase 3) k6 scripts, data generator, results
```

## 15. Roadmap

| Phase | Scope |
|---|---|
| 1 | Project foundation, database schema, authentication, basic REST APIs |
| 2 | Reservation workflows, transactional consistency, exclusion constraints, concurrency tests |
| 3 | Redis caching and invalidation, scheduled lifecycle jobs, measured benchmarks |
| 4 | React frontend, admin dashboard, comprehensive tests, Docker, CI/CD, documentation |

**Phase 1 steps**

| Step | Scope | Status |
|---|---|---|
| 1 | Repository and backend skeleton: build, health endpoint, OpenAPI/Swagger UI, smoke test | Done |
| 2 | PostgreSQL via Docker Compose | Done |
| 3 | Persistence foundation (JPA, Flyway, Testcontainers) and the users table | Done |
| 4 | Rooms and seats schema | Done |
| 5 | Error handling (RFC 9457 problem details) | Done |
| 6 | JWT security: login and `/users/me` | Planned |
| 7 | Student registration | Planned |
| 8 | Demo seed data (development profile) | Planned |
| 9 | Room browsing API | Planned |
| 10 | Admin room and seat management | Planned |
| 11 | API docs polish, README, GitHub Actions CI | Planned |

## 16. Risks and trade-offs

| Risk | Mitigation |
|---|---|
| Simultaneous conflicting inserts can deadlock (`40P01`) and surface as HTTP 500 | Bounded retry outside the transaction, plus explicit error mapping. The concurrency test asserts zero 5xx. |
| Concurrency tests that end up measuring the connection pool instead of the database | Size the pool explicitly; assert outcomes, not timings |
| Benchmark noise on a developer laptop; small datasets understate cache benefits | Synthetic history at realistic volume, warm-up, repeated runs, recorded hardware, committed raw output. Results are reported as measured, even if the gain is modest. |
| JWTs can't be revoked before expiry, and the token is stored in the browser | Short TTL; write paths re-check account status; refresh-token strategy decided in Phase 4 |
| Daylight-saving transitions break slot arithmetic | UTC storage, `ZoneId`-based rules, fixed-`Clock` tests on transition days |
| Line endings: CRLF breaks shell scripts in Linux containers and CI | `.gitattributes` enforces LF (CRLF only for `*.cmd`) |
| Building on the wrong JDK | The Maven Enforcer fails the build with a clear message below JDK 21 |
| Spring Boot 4 is newer than most published examples (modular starters, Jackson 3, Testcontainers 2, JUnit 6) | Follow Boot 4 conventions from the start; verify APIs against the actual jars |
| Most tests connect as the container's superuser, so a migration needing superuser rights would pass the tests but fail in development | `DatabaseRoleIT` runs every migration as the non-superuser application role on a fresh database initialized by the real role script |
| Hibernate logs every constraint violation at WARN, values included, even ones the application expects and turns into HTTP 409 | Resolved in Step 5: `org.hibernate.orm.jdbc.error` is limited to ERROR, and `GlobalExceptionHandler` logs translated errors itself, without values |
| Errors raised outside Spring MVC (servlet filters, the container), and fatal JVM errors (which `GlobalExceptionHandler` declines), get Boot's `/error` JSON instead of a problem document | That fallback is configured never to reveal internals, and `FatalErrorHandlingIT` checks it. Step 6 writes security errors as problem documents itself. |
| `AccessDeniedException` from method security would hit the catch-all handler and become HTTP 500 | Step 6 maps authentication and authorization exceptions in `GlobalExceptionHandler` |
| Unmapped integrity violations return a generic 400 or 409, which is less helpful to clients | Each one is logged at WARN with its SQLSTATE and constraint, so a specific code or input validation can be added |
| Time-zone conversions can silently shift local times (`LocalTime` opening hours) | No `hibernate.jdbc.time_zone`; test JVMs run outside UTC; a regression test checks that hours are stored as wall-clock times |
| Spring Data derives query paths from getters, so a convenience getter such as `Seat.getRoomId()` can hijack a method name | Explicit traversal (`findByRoom_Id…`); the repository tests run every query against PostgreSQL |
| Seat labels sort as text (`A10` before `A2`) | Fine for the schema. The browsing API (Step 9) decides on display order, for example natural sorting. |
