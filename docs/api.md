# API guide

The REST API under `/api/v1`, by topic, with examples: its errors, its security, browsing and managing rooms,
reservations and their lifecycle, the availability cache, and the data model. The examples are Windows
PowerShell against a backend started for [local development](development.md) on port 8080 (through a
[Docker deployment](deployment.md), the same paths are under `http://127.0.0.1:8088`). Swagger UI documents
every endpoint and error in the development profile ([Swagger UI](development.md#api-documentation-swagger-ui)).
The design behind it is in [docs/architecture.md](architecture.md).

**Contents:** [Error responses](#error-responses) · [Security](#security) · [Browsing rooms](#browsing-rooms) ·
[Managing rooms](#managing-rooms-administrators) · [Reservations](#reservations) ·
[Availability cache](#availability-cache-redis) · [Data model](#data-model)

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
do,** on every request. The full design is in [docs/architecture.md §10](architecture.md#10-security).
The Docker deployment adds its own layer (unprivileged, read-only containers, internal networks, one
loopback port, generated secrets, security headers from Nginx), reviewed in
[docs/architecture.md §15.6](architecture.md#156-security-review).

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
  [demo data](development.md#demo-data-development-only) instead. Delete accounts you registered yourself when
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
  attacker can therefore probe addresses one registration at a time, and nothing limits the rate: the
  application has no rate limiting, which any deployment beyond one machine needs
  ([On the Internet](deployment.md#on-the-internet)). The alternative, answering every registration
  alike and emailing the owner instead, needs email delivery, which this project doesn't have.
- **Email ownership isn't verified.** Anyone can register any address that isn't taken yet.
  Verification needs email delivery too, and is out of scope.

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
  the development-only [demo](development.md#demo-data-development-only) `admin@example.test`, and only if that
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
  - A single token can't be revoked before it expires (60 minutes): signing out of the web app forgets
    it, but the server has no logout. Disabling the account stops all of its tokens at once.
  - Every authenticated request costs one primary-key query. While the database is down,
    authenticated requests fail with 500 (by design: fail closed).
  - Registration doesn't verify email ownership, and its 409 reveals whether an email is
    registered (see [Duplicate emails](#security)).
  - Login and registration have no rate limiting (Phase 3 used Redis for the availability cache only).
    Every login, and every valid registration, costs one BCrypt computation.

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
[Logging in as a demo account](development.md#demo-data-development-only), so `$login` holds the token):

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
[docs/architecture.md §11.7](architecture.md#117-room-browsing-api-step-9)):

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
[Logging in as a demo account](development.md#demo-data-development-only), so `$login` holds the token):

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
[docs/architecture.md §11.8](architecture.md#118-room-administration-api-step-10)): the list
costs at most four statements whatever the page size, like the student search; a room's details
two; creating a room one `INSERT`, plus one per amenity; a change one read, one version-checked
`UPDATE` and one read of the seats; adding seats one read of the room, one query for taken labels,
and one `INSERT` per seat.

## Reservations

Booking, cancellation, check-in, a student's own reservations, administrators' search and cancellation, and
seat availability for an interval. Below: the endpoints, the rules, how a booking runs, the lifecycle
([Check-in and the lifecycle](#check-in-and-the-lifecycle)) and the behavior under load
([Reservations under load](#reservations-under-load)). The design behind them is in
[architecture §7](architecture.md#7-reservation-correctness-and-concurrency-control) and
[§8](architecture.md#8-reservation-lifecycle).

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

**Trying it** (Windows PowerShell, backend running with the [demo data](development.md#demo-data-development-only),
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
| Times on the slot grid of local time | `slot: 30m` | :00 and :30, no seconds; a time with no local date in the library's zone (near the year ±999,999,999) is off the grid | 400 `INVALID_TIME_RANGE` |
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
stops. See [the design](architecture.md#7-reservation-correctness-and-concurrency-control).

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

The design is in [docs/architecture.md, section 8](architecture.md#8-reservation-lifecycle).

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

**Benchmarks** (k6, [`benchmarks/`](../benchmarks/README.md)). On one development laptop (Ryzen 7 5800U,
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
[docs/architecture.md, section 7.12](architecture.md#712-measured-behavior-step-14).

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
[docs/architecture.md, §9.2](architecture.md#92-the-redis-cache-implemented-in-step-16).

### Switching it on locally

```powershell
docker compose up -d --wait redis        # from the repository root; needs STUDYROOM_REDIS_PASSWORD in .env
cd backend
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=dev" "-Dspring-boot.run.arguments=--studyroom.cache.enabled=true"
```

Or set `STUDYROOM_CACHE_ENABLED=true` in `.env`. The dev profile reads Redis's port and password from
`.env` too. Elsewhere, use Spring Boot's `SPRING_DATA_REDIS_*` variables (see
[Environment configuration](development.md#environment-configuration)).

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
[docs/performance/redis-benchmark.md](performance/redis-benchmark.md); the raw results in
[`benchmarks/results/`](../benchmarks/README.md#the-cache-benchmarks-step-17).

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

See [docs/architecture.md](architecture.md#6-data-model) for the full design.
