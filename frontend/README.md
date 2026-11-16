# Frontend: the web app

The web app of the Study Room Reservation System, built with React, TypeScript (strict) and Vite.
Students sign in, browse the library's rooms, see which seats are free for a time, book a seat, check
in, cancel, and look back at their history (Step 18). Administrators manage rooms, seats and every
student's reservations in an admin area of the same app (Step 19, [Administration](#administration)).

The app is a client of the Spring Boot API and nothing more. **The backend decides everything:** the
app shows what the API returns, offers the choices the rules allow, and explains the server's answers.
It never decides on its own that a booking, a cancellation, a check-in or an administrative change
succeeded, and it never decides who is an administrator.

![The dashboard](../docs/screenshots/dashboard.png)

More screenshots, all taken from the real app against the development backend, are in
[`docs/screenshots/`](../docs/screenshots/).

## Pages

| Path | Page | API |
|---|---|---|
| `/login`, `/register` | Sign in; create a student account (then signed in) | `POST /auth/login`, `POST /auth/register`, `GET /users/me` |
| `/` | Dashboard: a greeting, what's happening now, the next reservations, how many of the allowed reservations are in use, quick links | `GET /reservations/my` |
| `/rooms` | Rooms, filtered by type, floor, amenities and capacity, sorted and paged by the server; the search lives in the URL | `GET /rooms` |
| `/rooms/:id` | A room: details, amenities, opening hours, the seat map; a date, start and length; the seats free then; booking with a confirmation | `GET /rooms/{id}`, `/rooms/{id}/seats`, `/rooms/{id}/availability`, `POST /reservations` |
| `/reservations` | The student's reservations: upcoming, past and cancelled, or all with a status filter and an order; paged | `GET /reservations/my` |
| `/reservations/:id` | One reservation: its details, check-in and cancellation, each explained when it isn't possible | `GET /reservations/{id}`, `POST /reservations/{id}/check-in`, `DELETE /reservations/{id}` |
| `/profile` | The account as the server has it, and when the session ends; sign out | `GET /users/me` |
| `/admin` | Administrators: an overview of rooms, seats and reservations, from real counts | `GET /admin/rooms`, `GET /admin/reservations` |
| `/admin/rooms` | Every room, inactive ones included, with filters (status, type, floor, amenities, capacity), sorting and paging in the URL | `GET /admin/rooms` |
| `/admin/rooms/new` | A new room | `POST /admin/rooms` |
| `/admin/rooms/:id` | A room: details, status (activate, deactivate), seats (add in batches, edit, retire, reinstate) | `GET /admin/rooms/{id}`, `PATCH /admin/rooms/{id}/status`, `POST /admin/rooms/{id}/seats`, `PATCH /admin/seats/{id}` |
| `/admin/rooms/:id/edit` | A room's details | `PATCH /admin/rooms/{id}` |
| `/admin/reservations` | Every student's reservations: filters (status, room, seat, student, time window), sorting, paging, details; cancellation with a reason | `GET /admin/reservations`, `DELETE /admin/reservations/{id}` |

Every path but `/login` and `/register` needs a session; without one, the app asks to sign in and then
returns to the page that was asked for. The `/admin` pages also need the server to report the account as
an administrator. There's no admin page for a single reservation: no admin endpoint returns one.

## Running it

You need Node.js 20.19 or later (developed with Node 24, the version in [`.nvmrc`](.nvmrc) that CI and the
Docker build use) and the backend running on port 8080: see
[Starting the backend](../docs/development.md#starting-the-backend). Redis isn't needed. To run the whole system
without Node or Java on the machine, use the [Docker deployment](../docs/deployment.md)
instead.

```powershell
cd frontend
npm ci          # exactly the versions in package-lock.json
npm run dev     # http://localhost:5173
```

Sign in with an account of the backend you started: register a student account, or use a demo account
if you seeded the [demo data](../docs/development.md#demo-data-development-only) (their password is the one you
chose in your git-ignored `.env`; it's never in this repository).

| Script | What it does |
|---|---|
| `npm run dev` | The development server on port 5173, with `/api` proxied to the backend |
| `npm run build` | Type-checks, then builds the production bundle into `dist/` |
| `npm run preview` | Serves `dist/` on port 4173, with the same `/api` proxy |
| `npm run typecheck` | `tsc -b`: the app, the tests, the configuration and the browser tests |
| `npm run lint` | ESLint: typed `strictTypeChecked` rules, React hooks, accessibility (`jsx-a11y`), no `console` |
| `npm run format` / `format:check` | Prettier |
| `npm test` | Vitest: unit and component tests, once (`npm run test:watch` to keep watching) |
| `npm run e2e` | Playwright: the browser smoke tests against the running backend (below) |

### Configuration

Every setting is optional; the defaults are in [`.env.example`](.env.example). To change one, put it in
`frontend/.env.local`, which git ignores.

| Variable | Default | Meaning |
|---|---|---|
| `STUDYROOM_API_PROXY_TARGET` | `http://localhost:8080` | Where the dev and preview servers send `/api`. Read by Vite's configuration only: without the `VITE_` prefix it never reaches the browser. |
| `VITE_API_BASE_URL` | `/api/v1` | The API's path on the page's own origin |
| `VITE_LIBRARY_TIME_ZONE` | `America/Los_Angeles` | Mirrors `studyroom.booking.time-zone` |
| `VITE_BOOKING_SLOT_MINUTES` | `30` | Mirrors `studyroom.booking.slot` |
| `VITE_BOOKING_MAX_DURATION_MINUTES` | `240` | Mirrors `studyroom.booking.max-duration` |
| `VITE_BOOKING_HORIZON_DAYS` | `7` | Mirrors `studyroom.booking.horizon` |
| `VITE_BOOKING_MAX_ACTIVE_RESERVATIONS` | `3` | Mirrors `studyroom.booking.max-active-reservations` |
| `VITE_BOOKING_CANCELLATION_CUTOFF_MINUTES` | `15` | Mirrors `studyroom.booking.cancellation-cutoff` |
| `VITE_CHECK_IN_OPENS_BEFORE_MINUTES` | `15` | Mirrors `studyroom.booking.check-in.opens-before` |
| `VITE_CHECK_IN_CLOSES_AFTER_MINUTES` | `15` | Mirrors `studyroom.booking.check-in.closes-after` |

The API publishes no endpoint with its booking rules, so the app is configured with the same values to
guide students: which dates, start times and lengths to offer, and when to offer check-in and
cancellation. **They are guidance only.** If they ever differ from the backend's settings, the server
still refuses what its rules don't allow, and the app shows its answer. Keep them equal to the
backend's. The app checks them when it starts (whole numbers, a real time zone, a slot that divides the
day, a maximum length that's a whole number of slots).

## How it works

```text
src/
├── api/          the typed API client, the DTOs (admin.ts for the admin API), problem details as
│                 ApiError, the messages for each error code, the TanStack Query hooks and keys
├── auth/         the in-memory session, its provider, the route guards, the account as /users/me
│                 reports it, the client's session hooks
├── time/         library time with Temporal: slots, intervals, the booking and check-in rules, formats
├── components/   ui/ (buttons, fields, alerts, the confirmation dialog, pagination, icons) and layout/
├── features/     rooms/, booking/ (time choice, seat map, booking panel), reservations/, auth/ (form
│                 validation), admin/ (room form and rules, seat batches, status and seat controls,
│                 reservation filters, cancellation)
├── pages/        one component per route, and its tests; admin/ is the admin area, loaded on demand
├── hooks/        the current time, ticking; the document title
├── styles/       design tokens (colours, type, spacing) and global rules
└── test/         the fake API (MSW), its server, the test setup and render helpers
e2e/              Playwright's browser tests against the real backend
```

- **Same origin, no CORS.** The browser loads the app and calls `/api/v1/...` on the same origin. In
  development, Vite's proxy forwards `/api` to Spring Boot, so the backend needs no CORS rule and the
  token goes to no other origin. A production deployment must keep that shape: a reverse proxy serving
  the built files and forwarding `/api` to the backend. The Docker image does, with Nginx
  ([Production build](#production-build)).
- **Server state in TanStack Query**, with hierarchical keys. After a booking, cancellation or check-in,
  the changed reservation replaces its cached copy, and the reservation lists and that room's
  availability are fetched again. A 409 or 404 from a change refetches the reservation and the lists,
  so the page shows the current state next to the server's explanation. So does a change whose outcome
  is unknown (no answer, or a 5xx other than 503): it may have been made, so the message never says that
  nothing changed, and asks the user to check first. Lists keep the previous page on
  screen while the next one loads. Queries are retried once, and only for a network error or a 503;
  changes are never retried automatically.
- **One API client** (`api/client.ts`): JSON in and out, the bearer token from the session, no cookies
  (`credentials: 'omit'`), no HTTP cache. Every error becomes an `ApiError` with the server's `code`,
  status, field errors and `Retry-After`; a failed connection is `NETWORK_ERROR`. Pages show messages
  written for each code (`api/errorMessages.ts`), never a stack trace, a raw response or a 5xx detail.
- **Routing** with React Router: the guards redirect to sign-in (and back afterwards) or away from it.
  The rooms search, the reservation views and the chosen date, start and length live in the URL, so a
  reload or a shared link (once signed in) shows the same thing.

### Authentication

- Signing in posts the email and password to `POST /api/v1/auth/login`, then reads the account from
  `GET /api/v1/users/me`. Registering creates the account, then signs in with it.
- **The access token is kept in memory only**: never in `localStorage`, `sessionStorage` or a cookie,
  never in a URL, never logged. A script injected into the page can't read it from storage, and it
  disappears with the tab. The cost: **reloading the page or opening a new tab means signing in
  again.** The sign-in page says so. The backend has no refresh token or session cookie to restore a
  session safely, and the app doesn't invent one.
- The session ends at the token's expiry (60 minutes by default), and as soon as the API answers 401 to
  it: the app signs out, says the session has ended, and returns to the page after the next sign-in.
  Signing out clears every cached response.
- The guards are for navigation only. The API checks every request, so a student can't reach an
  administrator's endpoint through the app or around it (403).

### Booking

1. **Choose a time.** The date list covers today and the booking horizon. Start times are on the
   30-minute grid within the room's opening hours, not passed, and not beyond the horizon. Lengths run
   from 30 minutes to 4 hours and end by closing time. Every choice is in the library's time zone, and
   the page says which zone that is.
2. **See the free seats.** `GET /rooms/{id}/availability` for that interval. The seat map shows every
   seat in service, free or taken, with power outlets and window places, as words for screen readers
   and not only as colours. The answer is a snapshot, as the page says: a seat can be taken a moment
   later.
3. **Choose a seat, review, confirm.** Nothing is booked until the student confirms in the dialog, and
   confirming books exactly what the dialog shows. If the page's choice moves on first (the chosen start
   passes while the dialog is open, or the seat is no longer free), the dialog closes, says so, and books
   nothing. The confirm button is disabled while the request runs, and a second click before that is
   ignored, so a booking is sent once.
4. **The server decides.** A 201 shows the booking, with a link to it. A refusal is explained in place:
   the seat taken in the meantime (the choice is cleared and the seat map reloaded), the reservation
   limit, an overlapping reservation of the student's own, a time the rules don't allow, or a busy
   server (503, with its `Retry-After`; nothing was booked, try again).

Check-in and cancellation are offered only when the mirrored rules say they could succeed, and their
windows are explained: cancellation until 15 minutes before the start, check-in from 15 minutes before
to 15 minutes after it. The student checks in by pressing the button: **the app never checks in on its
own.** Cancelling asks for confirmation first. If the reservation changed in the meantime (the library
cancelled it, the lifecycle job recorded a no-show), the server's 409 is shown together with the
reservation as it now is.

### Time zones

Times are shown and chosen in the library's time zone, whatever the browser's. The app uses the
`Temporal` API (through `temporal-polyfill`):

- A date and a wall-clock time become an instant in the library's zone, and requests carry it with its
  explicit offset: `2026-11-20T10:00:00-08:00` in winter, `-07:00` in summer.
- Lengths are elapsed time. The horizon is calendar days, the same local time seven days later, even
  across a daylight-saving change.
- A wall-clock time skipped by the spring change is moved forward by the gap, and a time repeated in
  autumn takes the earlier offset, as Java's `ZonedDateTime` does on the server. Grid times that don't
  exist on such a day aren't offered.
- Times the API returns (UTC instants) are shown in library time, with the zone's abbreviation (PST,
  PDT).

The tests run with the process in Asia/Tokyo, so nothing can pass because the machine happens to be in
the library's zone.

### Administration

The admin area (`/admin`, Step 19) is part of the same app, in the same design, with its own layout: a
top bar with the account, a sidebar (a menu on small screens), breadcrumbs, and success notifications.
It's a chunk of its own, downloaded only when an administrator opens it.

- **The server decides who's an administrator.** The role is the one `GET /api/v1/users/me` reports: at
  sign-in, again whenever the admin area is entered, and again after any 403 for the session's token.
  The token's own claims are never read.
  - An administrator demoted while signed in leaves the admin area at the server's first refusal.
  - After signing in, administrators start at `/admin`, students at `/`.
  - A student who opens an admin page is taken to the student app, which says why.
  - Administrators get a link to the admin area in the student app; students don't.

  All of this is navigation: Spring Security refuses every admin endpoint to everyone but administrators.
- **Requests carry exactly the documented fields.** Bodies are built member by member (`api/admin.ts`),
  never spread from form state. An edit sends only what changed, as the backend stores it, with the
  version the form was loaded at:
  - the code trimmed and upper-case;
  - both opening times if either changed;
  - every amenity if any changed;
  - `""` to remove a description.

  A status change has its own request, separate from the room's details.
- **Optimistic locking, never overwritten.** If someone else saved first, the server answers 409 and
  nothing changes. The page names the fields that changed, keeps what you typed, and loads the latest
  version only when you choose to; saving waits until then. Leaving a form with unsaved changes asks
  first, and so does closing or reloading the tab.
- **Refusals explained.**
  - A room or seat with confirmed or checked-in reservations that haven't ended can't be deactivated or
    retired. The page says that nothing was changed and that no reservation was cancelled, and links to
    the reservations that block it.
  - Duplicate room codes and seat labels are shown at their fields.
  - A reservation that can't be cancelled says why: checked in, completed, already cancelled, a no-show,
    or ended.
- **Seats in batches.** A numbered row (A1 to A10, or PC01 to PC14 with padding) or a list of labels,
  1 to 200 at once. Labels the server would refuse, labels listed twice, and labels the room already
  uses (retired seats included) are shown before anything is sent.
- **Real numbers only.** The overview counts with the admin API: one-row searches read for their
  totals, and every room paged through for the seat totals. A number it can't read says "Unavailable".
  Nothing is estimated.

### Accessibility and design

- Semantic HTML first: landmarks, headings in order, real buttons and links, labelled fields with their
  hints and errors announced (`aria-describedby`, `aria-invalid`), fieldsets with legends.
- A skip link; after navigating, the new page starts at its top with the focus on its content. The
  confirmation dialog takes the focus, keeps Tab inside, closes on Escape and gives the focus back.
  For a cancellation, the safe button has the focus.
- Results, counts and outcomes are announced (`role="status"` and `role="alert"`); every state shown in
  colour is also in words; visible focus everywhere; reduced motion respected.
- A light theme in navy and teal, defined once as design tokens (`styles/tokens.css`) and used through
  CSS Modules; no UI framework. Layouts work from phone width up, without sideways scrolling (checked
  in the browser tests).

## Tests

- **Unit and component tests** (Vitest, React Testing Library, MSW): 220 tests in 22 files.
  - Each page is rendered with its routes, guards and layout against a fake API (`src/test/fakeApi.ts`)
    with the backend's paths, parameters, status codes and problem documents. It looks bearer tokens up
    to their accounts and roles on every request, so a demotion can be tested. Tests assert what the app
    sent (exact query parameters and bodies) and what the user sees.
  - Time is frozen at a fixed instant, so the daylight-saving dates, the horizon, the check-in window
    and the cancellation cutoff are tested at exact boundaries.
  - Covered: sign-in and registration (validation, server field errors, a duplicate email), protected
    routes and an expired or refused token, filters, sorting and paging in the URL, the seat map and
    availability with exact ISO offsets, every booking refusal, a double click booking once,
    cancellation (dialog, Escape, deadline, stale 409), check-in (window edges, stale 409), the history
    views, empty, loading and error states, and keyboard and focus behaviour.
  - The admin area:
    - access and roles: the guards, a promotion and a demotion while signed in;
    - the overview's counts, including one that can't be read;
    - the room list's filters and pages;
    - rooms created and edited: exact bodies, duplicate codes, a version conflict and its reload, unsaved
      changes;
    - status changes refused because of reservations;
    - seats added in batches, with their checks; seats edited, with a conflict; seats retired and
      reinstated;
    - the reservation list's filters, details and pages, and cancellation with a reason, validated, with
      a 409 and a 503.
- **Browser tests** (Playwright, in Microsoft Edge) against the real stack: this dev server, the running
  backend and its database. Nothing is mocked.
  - A student signs in, filters the rooms, opens one, books a seat for tomorrow, finds it on the
    dashboard, cancels it, finds it in the history, signs out, and is asked to sign in again after a
    reload. The pages fit a phone-sized screen, and its menu works. Optionally, a check-in.
  - An administrator creates a temporary room (inactive), finds it among the inactive rooms, edits it,
    adds four seats, edits one, and activates it. A student books one of its seats through the API, and
    the room's deactivation is refused. The administrator cancels that reservation with a reason, then
    deactivates and reactivates the room. A version conflict is provoked through the API while the edit
    form is open.
  - A student is refused the admin pages, and the admin API refuses students and visitors. The admin
    pages fit a phone-sized screen.
  - Optionally, a temporary administrator is demoted in the database while signed in, and leaves the
    admin area at the next refusal.
  - Against a [Docker deployment](../docs/deployment.md) only
    (`e2e/deployment.spec.ts`): a deep link survives a reload, with Nginx's security headers and no
    Content-Security-Policy violation in the browser; API errors are problem details, never the app's
    page; the build files are cached for a year, and a missing one is a 404.

  ```powershell
  # The backend runs on :8080 with a development database. Accounts of it:
  $env:E2E_EMAIL = 'student01@example.test'
  $env:E2E_PASSWORD = '<that account''s password>'        # from your .env; never commit it
  $env:E2E_ADMIN_EMAIL = 'admin@example.test'
  $env:E2E_ADMIN_PASSWORD = '<that account''s password>'
  npm run e2e
  ```

  The tests book and cancel real reservations and create a room (code `TMP-S19-…`) that the API can't
  delete, so run them against a development database only and delete that room afterwards. They record
  no traces or videos, which would contain the passwords and the tokens. Other options:
  - `E2E_CHECK_IN_RESERVATION_ID`: a confirmed reservation inside its check-in window, for the
    check-in test.
  - `E2E_TEMP_ADMIN_EMAIL`, `E2E_TEMP_ADMIN_PASSWORD` and `E2E_DEMOTE_COMMAND`: an administrator that
    may be demoted, and a shell command that demotes it in the database, for the demotion test.
  - `E2E_SCREENSHOT_DIR`: saves screenshots of the main pages.
  - `E2E_BROWSER_CHANNEL`: `chrome`, or `chromium` after `npx playwright install chromium`.
  - `E2E_BASE_URL`: another server instead of the dev server, which then isn't started. With
    `E2E_DEPLOYED=1` as well, `e2e/deployment.spec.ts` runs too. For a Docker deployment:

    ```powershell
    $env:E2E_BASE_URL = 'http://127.0.0.1:8088'
    $env:E2E_DEPLOYED = '1'
    npm run e2e      # with E2E_EMAIL, E2E_PASSWORD and the other accounts as above
    ```

    A new deployment has no rooms or accounts: register the accounts, promote the administrators in its
    database ([the first administrator](../docs/deployment.md#starting-it)), and create one active room of
    type Quiet study with seats; or load the [demo data](../docs/deployment.md#demo-data), which has both.
    Run them against a throwaway deployment: they create rooms and reservations that the API can't delete.
- **Continuous integration** ([`frontend-ci.yml`](../.github/workflows/frontend-ci.yml)): on every push
  and pull request, a clean `npm ci` (no install scripts), then `typecheck`, `lint`, `format:check`,
  `test` and `build`, with the Node.js version from `.nvmrc`. The browser tests need the whole stack and
  real accounts, so they don't run there.

## Production build

`npm run build` writes static files to `dist/`: about 160 kB of JavaScript (gzipped) for everyone, and
the admin area's 22 kB in a chunk of its own, loaded when an administrator opens it. They must be served
from the same origin as the API, with `/api` forwarded to Spring Boot and every other path answered with
`index.html` (the app's routes).

The [Dockerfile](Dockerfile) does exactly that, in two stages:

1. **Build**, in `node:24` (Alpine, pinned by digest): `npm ci --ignore-scripts` from the lockfile, then
   `npm run build`. No `.env` file is copied ([`.dockerignore`](.dockerignore) lets in only what the build
   reads), so the bundle gets the defaults of `src/config.ts`: the API at `/api/v1` on the page's own origin,
   and the backend's default booking rules. It holds no secret and no internal address.
2. **Serve**, in `nginxinc/nginx-unprivileged` 1.30 (Alpine, slim, pinned by digest), as an unprivileged
   user on port 8080: only `dist/` and [`nginx/`](nginx/), no Node, no `node_modules`, no sources. About
   8 MB compressed.

[`nginx/default.conf`](nginx/default.conf) serves the files and forwards `/api` to the backend container:

- **History fallback:** any path that isn't a file gets `index.html`, so deep links and reloads work. But
  never under `/api` (the backend answers there, with its own 401, 404 or problem details) and never
  under `/assets/` (a missing chunk is a 404, so a page from an older deployment fails clearly instead of
  receiving HTML).
- **Caching:** `/assets/` files carry a content hash in their names, so they're cached for a year
  (`immutable`); `index.html` is revalidated on every load (`no-cache`), so a new deployment is picked up
  at the next page load; API responses keep the backend's `no-store`.
- **Security headers** on every response ([`nginx/security-headers.conf`](nginx/security-headers.conf)):
  a Content-Security-Policy that allows scripts, styles, images, fonts and requests from this origin only,
  with no inline code (the production build needs none), `frame-ancestors 'none'`, `X-Frame-Options`,
  `X-Content-Type-Options`, `Referrer-Policy: no-referrer`, a `Permissions-Policy`, and same-origin
  opener and resource policies. No HSTS: the deployment speaks plain HTTP on the loopback interface.
- **The API, unchanged:** methods, bodies, the `Authorization` header and the backend's answers pass
  through as they are. When Nginx itself fails (the backend stopped, too slow, a body over 256 kB), the
  answer is a problem document too: `502 BACKEND_UNAVAILABLE`, `504 BACKEND_TIMEOUT` or
  `413 REQUEST_TOO_LARGE`, which the app explains like any server error.

`npm run preview` still serves `dist/` with the Vite proxy for a quick look, but without these headers
and fallbacks. There's no public deployment: see [On the Internet](../docs/deployment.md#on-the-internet)
for what one would need.

## Limitations

- **The session doesn't survive a reload**, and ends after 60 minutes: see [Authentication](#authentication).
- **The booking rules are configured twice**: the backend's settings decide, and the app's `VITE_*`
  copies only guide. They must be kept equal.
- **Availability isn't live.** The seat map is a snapshot from when it was loaded or the time last
  changed; there are no push updates.
- English only, and times only in the library's time zone.
- The admin area has no page for a single reservation (no admin endpoint returns one); rows of the
  reservation list expand to everything the list returns.
- The admin overview's counts are separate requests, each exact when read, but not one snapshot.
- **The bundle's booking rules are fixed when the image is built.** The Docker image uses the defaults,
  equal to the backend's; a deployment that changes the backend's rules needs a frontend built with the
  same `VITE_*` values.
- The component tests have Vitest's 5-second limit per test. On a machine already busy, with as many
  workers as CPU threads (beside the whole stack in a small VM, say), some can exceed it; with the stack
  stopped, or on 2 CPUs as on a CI runner, all of them pass.
- **Rare cases found in the final review, left as they are** (the server still decides every change;
  details in [architecture §14.10](../docs/architecture.md#1410-limitations)): after the computer sleeps
  past the token's expiry, pages can ask to sign in again before the session visibly ends; an "upcoming"
  list that stays open while a reservation ends groups it wrongly until reopened; a time range across a
  daylight-saving change names only the start's zone; and a change whose answer arrives after its session
  ended can leave that one result in the cache for an account signed in on the same tab within 30
  seconds.
