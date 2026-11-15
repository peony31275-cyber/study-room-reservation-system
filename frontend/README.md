# Frontend: the student web app

The student-facing web app of the Study Room Reservation System, built with React, TypeScript (strict)
and Vite. Students sign in, browse the library's rooms, see which seats are free for a time, book a
seat, check in, cancel, and look back at their history.

The app is a client of the Spring Boot API and nothing more. **The backend decides everything:** the
app shows what the API returns, offers the choices the booking rules allow, and explains the server's
answers. It never decides on its own that a booking, a cancellation or a check-in succeeded.
Administrators' screens are not part of it (they come in Phase 4, Step 19).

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

Every path but `/login` and `/register` needs a session; without one, the app asks to sign in and then
returns to the page that was asked for.

## Running it

You need Node.js 20.19 or later (developed with Node 24) and the backend running on port 8080: see
[Starting the backend](../README.md#starting-the-backend). Redis isn't needed.

```powershell
cd frontend
npm ci          # exactly the versions in package-lock.json
npm run dev     # http://localhost:5173
```

Sign in with an account of the backend you started: register a student account, or use a demo account
if you seeded the [demo data](../README.md#demo-data-development-only) (their password is the one you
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
├── api/          the typed API client, the DTOs, problem details as ApiError, the messages for each
│                 error code, and the TanStack Query hooks and keys
├── auth/         the in-memory session, its provider, the route guards, the client's session hooks
├── time/         library time with Temporal: slots, intervals, the booking and check-in rules, formats
├── components/   ui/ (buttons, fields, alerts, the confirmation dialog, pagination, icons) and layout/
├── features/     rooms/, booking/ (time choice, seat map, booking panel), reservations/, auth/ (form
│                 validation)
├── pages/        one component per route, and its tests
├── hooks/        the current time, ticking; the document title
├── styles/       design tokens (colours, type, spacing) and global rules
└── test/         the fake API (MSW), its server, the test setup and render helpers
e2e/              Playwright's browser tests against the real backend
```

- **Same origin, no CORS.** The browser loads the app and calls `/api/v1/...` on the same origin. In
  development, Vite's proxy forwards `/api` to Spring Boot, so the backend needs no CORS rule and the
  token goes to no other origin. A production deployment must keep that shape: a reverse proxy serving
  the built files and forwarding `/api` to the backend.
- **Server state in TanStack Query**, with hierarchical keys. After a booking, cancellation or check-in,
  the changed reservation replaces its cached copy, and the reservation lists and that room's
  availability are fetched again. A 409 or 404 from a change refetches the reservation and the lists,
  so the page shows the current state next to the server's explanation. Lists keep the previous page on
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
3. **Choose a seat, review, confirm.** Nothing is booked until the student confirms in the dialog. The
   confirm button is disabled while the request runs, and a second click before that is ignored, so a
   booking is sent once.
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

- **Unit and component tests** (Vitest, React Testing Library, MSW): 122 tests.
  - Each page is rendered with its routes, guards and layout against a fake API (`src/test/fakeApi.ts`)
    with the backend's paths, parameters, status codes and problem documents. It checks bearer tokens.
    Tests assert what the app sent (exact query parameters and bodies) and what the student sees.
  - Time is frozen at a fixed instant, so the daylight-saving dates, the horizon, the check-in window
    and the cancellation cutoff are tested at exact boundaries.
  - Covered: sign-in and registration (validation, server field errors, a duplicate email), protected
    routes and an expired or refused token, filters, sorting and paging in the URL, the seat map and
    availability with exact ISO offsets, every booking refusal, a double click booking once,
    cancellation (dialog, Escape, deadline, stale 409), check-in (window edges, stale 409), the history
    views, empty, loading and error states, and keyboard and focus behaviour.
- **Browser smoke tests** (Playwright, in Microsoft Edge) against the real stack: this dev server, the
  running backend and its database. Nothing is mocked.
  - A student signs in, filters the rooms, opens one, books a seat for tomorrow, finds it on the
    dashboard, cancels it, finds it in the history, signs out, and is asked to sign in again after a
    reload.
  - The pages fit a phone-sized screen, and its menu works.
  - Optionally, a check-in to a reservation inside its window.

  ```powershell
  # The backend runs on :8080 with a development database. Use a student account of it:
  $env:E2E_EMAIL = 'student01@example.test'
  $env:E2E_PASSWORD = '<that account''s password>'   # from your .env; never commit it
  npm run e2e
  ```

  The test books and cancels a real reservation, so run it against a development database only. It
  records no traces or videos, which would contain the password and the token. Other options:
  - `E2E_CHECK_IN_RESERVATION_ID`: a confirmed reservation inside its check-in window, for the
    check-in test.
  - `E2E_SCREENSHOT_DIR`: saves screenshots of the main pages.
  - `E2E_BROWSER_CHANNEL`: `chrome`, or `chromium` after `npx playwright install chromium`.

## Production build

`npm run build` writes static files to `dist/` (about 140 kB of JavaScript, gzipped). Serve them from the
same origin as the API, with `/api` forwarded to Spring Boot and every other path answered with
`index.html` (the app's routes). Nothing is deployed anywhere yet: there's no public demo.

## Limitations

- **The session doesn't survive a reload**, and ends after 60 minutes: see [Authentication](#authentication).
- **The booking rules are configured twice**: the backend's settings decide, and the app's `VITE_*`
  copies only guide. They must be kept equal.
- **Availability isn't live.** The seat map is a snapshot from when it was loaded or the time last
  changed; there are no push updates.
- English only, and times only in the library's time zone.
- No administrator screens yet (Phase 4, Step 19).
