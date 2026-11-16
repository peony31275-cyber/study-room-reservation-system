# Docker deployment

The whole system in containers, from one Compose file,
[`deploy/compose.yaml`](../deploy/compose.yaml): the web app's production build served by Nginx, which also
forwards `/api` to the Spring Boot backend, so the browser sees one origin; PostgreSQL; and, optionally,
the Redis cache. It needs **Docker alone**: no JDK, Node.js or PostgreSQL on the machine. It's a **local,
production-like deployment** at `http://127.0.0.1:8088`, separate from the [development setup](development.md) (its
own project, containers, networks and database volume), and not a public one: see
[On the Internet](#on-the-internet).

**Contents:** [Starting it](#starting-it) · [Demo data](#demo-data) ·
[Everyday commands](#everyday-deployment-commands) · [Configuration and secrets](#configuration-and-secrets) ·
[What it's made of](#what-its-made-of) · [Troubleshooting](#troubleshooting-the-deployment) ·
[On the Internet](#on-the-internet)

```text
  browser ── http://127.0.0.1:8088 ──> frontend: Nginx, unprivileged           network edge (the only published port)
                                         ├─ /assets/...   the built files, cached for a year
                                         ├─ /api/...      ──> backend:8080      network app (internal)
                                         │                    Spring Boot, default profile
                                         │                      ├──> db:5432     network data (internal)
                                         │                      │    PostgreSQL 18, volume studyroom-deploy_postgres-data
                                         │                      └──> redis:6379  network data (internal), optional
                                         └─ anything else  index.html (the app's routes)
```

## Starting it

From the repository root, in PowerShell (the bash form in the comment):

```powershell
.\deploy\init-env.ps1                                       # bash: ./deploy/init-env.sh
docker compose -f deploy/compose.yaml up -d --build --wait
```

Then open **http://127.0.0.1:8088**.

- `init-env` writes `deploy/.env` (git-ignored) from [`deploy/.env.example`](../deploy/.env.example), with new
  random database passwords, token-signing key and Redis password. It prints none of them, and it never
  overwrites an existing file.
- `up` builds both images (a few minutes the first time, while Maven and npm download the dependencies
  inside the build), starts PostgreSQL, then the backend, then Nginx, each once the one before reports
  healthy, and returns when all of them do. Flyway creates the schema at the first start.

**The first administrator.** A new deployment is empty, and registration creates students only (no
endpoint creates or promotes an administrator). For a local demo, load the [demo data](#demo-data), which
includes an administrator account. Otherwise register in the app, then promote that account in the database
(the user and database names are `POSTGRES_USER` and `POSTGRES_DB` from `deploy/.env`):

```powershell
docker compose -f deploy/compose.yaml exec db psql -U studyroom -d studyroom -c "UPDATE app_user SET role = 'ADMIN' WHERE email = 'you@example.edu'"
```

Sign in again, and the app opens the admin area, where rooms and seats are created.

## Demo data

For a **local demonstration only**, the deployment can be given the development demo dataset: 10 rooms with
120 seats on three floors, the administrator `admin@example.test` and the students `student01@example.test` to
`student10@example.test`, all with one password that you choose. It adds no reservations: the demo makes
those. The [demo guide](demo.md) walks through it.

It reuses the backend's existing seeder (`com.studyroom.demo`), which exists only with the `dev` profile and
`app.demo.seed-enabled=true`. The long-running backend has neither, and keeps neither: the command below starts
a **separate, one-off container** from the same image, on the deployment's internal network, with no port
published. It seeds, logs a summary, and exits (in about 10 seconds); `--rm` removes it. Run it once the
deployment is up (`up --wait` has returned).

PowerShell, from the repository root:

```powershell
$env:STUDYROOM_DEMO_PASSWORD = Read-Host 'Password for every demo account (8 to 72 bytes)'
docker compose -f deploy/compose.yaml run --rm -e SPRING_PROFILES_ACTIVE=dev -e STUDYROOM_DEMO_PASSWORD backend --app.demo.seed-enabled=true --spring.main.web-application-type=none --studyroom.lifecycle.enabled=false
Remove-Item Env:STUDYROOM_DEMO_PASSWORD
```

bash:

```bash
read -rsp 'Password for every demo account (8 to 72 bytes): ' STUDYROOM_DEMO_PASSWORD; echo; export STUDYROOM_DEMO_PASSWORD
docker compose -f deploy/compose.yaml run --rm -e SPRING_PROFILES_ACTIVE=dev -e STUDYROOM_DEMO_PASSWORD backend --app.demo.seed-enabled=true --spring.main.web-application-type=none --studyroom.lifecycle.enabled=false
unset STUDYROOM_DEMO_PASSWORD
```

Its log shows `Demo data: 10 of 10 rooms created with 120 seats (0 already present); 11 of 11 accounts created
(0 already present)`, and the container stops. Then sign in at http://127.0.0.1:8088 as `admin@example.test` (the admin area) or as a
student.

- **Nothing existing is changed.** Every row is an `INSERT ... ON CONFLICT DO NOTHING`: a room code or an email
  that's already taken is skipped and reported, never overwritten, and no existing account is promoted. Running
  it again creates nothing (`0 of 10 rooms created ... (10 already present)`).
- **The password reaches only that container,** from your shell's environment (`-e` without a value), never a
  command line, a file or the log. Without it the container stops with "Demo seeding is enabled ..., but no demo
  password is set" and exits 1, having written nothing. Your PowerShell session shows what you type; the bash
  form doesn't.
- **What the extra arguments do:** `--spring.main.web-application-type=none` starts no web server, and
  `--studyroom.lifecycle.enabled=false` no scheduler, so the container exits once the seeder is done. With the
  `dev` profile it would otherwise also serve Swagger UI; here it serves nothing.
- **Local demonstrations only.** It creates an administrator whose password you have just chosen and typed. Never
  run it against a deployment that holds real accounts or that anyone else can reach; there, create the first
  administrator as above. Removing the demo data means starting over with an empty volume (see
  [Troubleshooting](#troubleshooting-the-deployment)).

## Everyday deployment commands

All of them from the repository root.

| | |
|---|---|
| Health of each container | `docker compose -f deploy/compose.yaml ps` |
| Logs | `docker compose -f deploy/compose.yaml logs -f backend` (or `frontend`, `db`, `redis`) |
| Stop, and start again | `docker compose -f deploy/compose.yaml stop`, then `... up -d --wait` |
| Remove the containers and networks, keep the data | `docker compose -f deploy/compose.yaml down`, then `... up -d --wait` |
| After a code change | `docker compose -f deploy/compose.yaml up -d --build --wait`: rebuilds what changed; the data stays, and Flyway applies new migrations only |
| Check it | `sh deploy/smoke-test.sh` (Git Bash on Windows): the app, its headers and fallbacks, the API behind the proxy. `--register` also creates a throwaway student account. |
| Back up the database | `docker compose -f deploy/compose.yaml exec db pg_dump -U studyroom -d studyroom --format=custom --file=/tmp/studyroom.dump`, then `docker compose -f deploy/compose.yaml cp db:/tmp/studyroom.dump .` |

**The cache.** Set `COMPOSE_PROFILES=cache` and `STUDYROOM_CACHE_ENABLED=true` in `deploy/.env`, then
`up -d --wait` again: a Redis container starts, and the backend is recreated to use it. To switch it off,
set both lines back and run `up -d --wait` (the backend is recreated without the cache), then remove the
Redis container, which Compose no longer manages once its profile is off (not even `down` removes it):
`docker compose -f deploy/compose.yaml --profile cache rm --stop --force redis`.

**The data** lives in the Docker volume `studyroom-deploy_postgres-data`. It survives restarts, `stop`,
`down` and new images; only `docker compose down -v` or `docker volume rm` deletes it. Never run either
against the development project (`studyroom`), whose volume holds the development database.

## Configuration and secrets

Everything comes from `deploy/.env`. Compose stops before starting anything if a required value is
missing, and names it.

| Setting | Meaning |
|---|---|
| `STUDYROOM_HTTP_ADDRESS`, `STUDYROOM_HTTP_PORT` | Where the app is published: `127.0.0.1:8088`, so only this machine reaches it |
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | The database and its bootstrap superuser, created at the first start. Only the database container gets the password. |
| `STUDYROOM_DB_USERNAME`, `STUDYROOM_DB_PASSWORD` | The role the backend connects as: no superuser rights; it owns the schema and runs Flyway |
| `STUDYROOM_JWT_SECRET` | The key that signs access tokens: Base64 of at least 32 random bytes (`init-env` uses 48) |
| `COMPOSE_PROFILES`, `STUDYROOM_CACHE_ENABLED`, `STUDYROOM_REDIS_PASSWORD` | The optional cache: off, unless the first two say `cache` and `true` |

- **Generated, never committed, never reused.** `init-env` creates 32 random bytes (64 hex digits) per
  password and 48 for the token key, from the operating system's generator. The template documents the
  commands for doing it by hand. Development values from `.env` don't belong here.
- **The database keeps the passwords it was created with.** Changing them in `deploy/.env` later locks the
  backend out (see [Troubleshooting](#troubleshooting-the-deployment)). A new token key signs everyone
  out.
- **Nothing secret is in an image or in the browser.** The images are built without any setting, and the
  bundle holds only the API's path (`/api/v1`) and the default booking rules. Both were checked: no secret
  value in either image's configuration or history, or in any file Nginx serves.
- **Environment variables are visible** to anyone who may run `docker inspect` on this machine (who controls
  Docker anyway). A public deployment keeps them in a secret manager instead.

## What it's made of

| | Backend image ([`backend/Dockerfile`](../backend/Dockerfile)) | Frontend image ([`frontend/Dockerfile`](../frontend/Dockerfile)) |
|---|---|---|
| Build stage | Temurin 21 JDK (Alpine): the Maven Wrapper (checksum-verified Maven), `package` without tests, then Spring Boot's layered extraction | Node 24 (Alpine): `npm ci --ignore-scripts` from the lockfile, then `npm run build` (type check and Vite) |
| Runtime | Temurin 21 **JRE** (Alpine): the application jar and its libraries in four layers; no Maven, JDK, sources or build cache | `nginxinc/nginx-unprivileged` 1.30 (Alpine, slim): the built files and the Nginx configuration; no Node, `node_modules` or sources |
| User | `studyroom`, UID 10001, no shell; the files belong to root, read-only for it | `nginx`, UID 101 |
| Size | 144 MB compressed | 8.4 MB compressed |
| Stops | SIGTERM to the JVM: Spring Boot's graceful shutdown | SIGQUIT: Nginx finishes its requests |

- **Reproducible:** every base image is pinned by version and digest; dependencies come from the lockfile
  and the wrapper's checksum-verified Maven. [`.dockerignore`](../backend/.dockerignore) files admit only what
  each build reads, so no `.env`, `target/` or `node_modules/` can reach a build. The tests don't run inside
  the image builds (the backend's need Docker for Testcontainers): CI runs them.
- **Production-like settings:** the backend runs with its default profile, so no Swagger UI, no API
  documentation and no demo data; Flyway migrates at startup; Hibernate only validates the schema.
- **Nginx** (`frontend/nginx/`): the history fallback for the app's routes, but never for `/api` (the
  backend's own 401, 404 and problem details come back unchanged) and never for `/assets/` (a missing chunk
  is a 404); security headers on every response, among them a Content-Security-Policy without inline code;
  build files cached for a year, `index.html` revalidated, API responses never stored. When Nginx itself
  fails, the answer is a problem document as well: `502 BACKEND_UNAVAILABLE`, `504 BACKEND_TIMEOUT`,
  `413 REQUEST_TOO_LARGE`. It looks the backend up in Docker's DNS every few seconds, so a recreated
  backend container is found at its new address without restarting Nginx. The actuator and the API
  documentation aren't reachable through it. See [`frontend/README.md`](../frontend/README.md#production-build).
- **Containers:** health checks on all of them (the backend's readiness probe, `pg_isready` over TCP,
  Nginx's own page, Redis's `PING` with its password), started in dependency order, restarted unless
  stopped, stopped gracefully, with rotated logs. The backend and Nginx run with a read-only file system,
  no Linux capabilities and `no-new-privileges`; the backend's memory is capped at 1 GB (the heap at 75 %
  of it).
- **Networks:** only Nginx publishes a port. Nginx and the backend share an internal network; the backend,
  PostgreSQL and Redis share another. Internal networks have no route out of Docker, and Nginx can't
  even resolve the database's name.

## Troubleshooting the deployment

| Symptom | Cause, and what to do |
|---|---|
| `required variable POSTGRES_PASSWORD is missing a value` | No `deploy/.env`: run `init-env` first |
| `ports are not available: exposing port TCP 127.0.0.1:8088` (Docker Desktop), `address already in use` or `port is already allocated` | Something else uses the port: set `STUDYROOM_HTTP_PORT` in `deploy/.env` |
| `up --wait` fails with an unhealthy backend | `docker compose -f deploy/compose.yaml logs backend` says why: often a key that isn't Base64 of 32+ bytes, or a password the database doesn't know |
| `password authentication failed for user "studyroom_app"` in the backend's log | `deploy/.env`'s passwords changed after the database was created. Put the old ones back, or start over with an empty database: `docker compose -f deploy/compose.yaml down`, then `docker volume rm studyroom-deploy_postgres-data` (this deployment's data only, never the development database's), then `up` |
| The API answers `502 BACKEND_UNAVAILABLE` for a few seconds | The backend is starting or restarting; the app itself keeps loading |
| Nothing answers after the laptop slept | Docker Desktop stopped: start it, and the containers start again by themselves |
| The build fails while downloading | Docker Hub, Maven Central or the npm registry was unreachable: the first build needs the network |

## On the Internet

Nothing is deployed publicly. This setup serves plain HTTP on the loopback interface; exposing it beyond
this machine needs, at least:

- **HTTPS:** TLS terminated in front of Nginx (a reverse proxy or load balancer with a certificate for the
  domain), HTTP redirected to HTTPS, HSTS. Plain HTTP must never be published beyond the loopback interface.
  The backend would then be told to trust the proxy's forwarded headers (`server.forward-headers-strategy`),
  so that `Location` headers say `https`.
- **A domain and a host:** a VM or a container platform with only port 443 open, and the database
  unreachable from outside.
- **Secret management:** the platform's secret store instead of `deploy/.env`, separate credentials per
  environment, and a rotation procedure.
- **Operations:** automated database backups with tested restores (or a managed PostgreSQL), monitoring and
  alerting, log retention, images built by CI into a registry, and rebuilt when their base images get
  security fixes (the digests pin them until changed).
- **Abuse protection:** rate limits for sign-in and registration (the application has none), and possibly a
  web application firewall.
