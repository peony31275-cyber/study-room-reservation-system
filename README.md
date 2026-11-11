# Study Room Reservation System

A university library study room and seat reservation platform, built as a production-style Java
backend. Students browse rooms, check seat availability and reserve seats for specific time slots.
Administrators manage rooms, seats and reservations.

The engineering focus is backend correctness. **PostgreSQL is the single source of truth for every
booking decision:** overlapping bookings are rejected by database exclusion constraints, not by
application checks. Redis is only a read cache and is never consulted when deciding whether a booking
is allowed. Concurrency behavior is proven with integration tests against a real PostgreSQL database.

> **Status: early development (Phase 1, foundation).** Step 1, the project skeleton, is complete.
> Items marked *planned* below don't exist yet. See the [roadmap](#roadmap).

## Tech stack

| Area | Technology |
|---|---|
| Language | Java 21 (LTS) |
| Framework | Spring Boot 4.1 (Spring Framework 7, Spring MVC) |
| API documentation | springdoc-openapi 3 (OpenAPI 3.1, Swagger UI) |
| Operations | Spring Boot Actuator (health, liveness and readiness probes) |
| Build | Maven, via the Maven Wrapper |
| Testing | JUnit Jupiter 6, AssertJ, Mockito, Spring Boot Test |
| Database *(planned)* | PostgreSQL 18, Flyway, Spring Data JPA / Hibernate |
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
- **Docker Desktop** is needed from Phase 1, Step 2 onward (PostgreSQL and Testcontainers).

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
└── docs/                   architecture and decision records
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
  - [ ] Step 2: PostgreSQL via Docker Compose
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
