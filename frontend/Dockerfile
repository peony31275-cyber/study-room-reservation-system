# The web app as a container image (Phase 4, Step 20): the production build, served by Nginx, which
# also forwards /api to the Spring Boot backend, so the browser sees a single origin.
#
# Two stages: Node builds the static files (npm ci, then the project's own build: type check and Vite),
# and Nginx serves them. The runtime image holds the built files and the Nginx configuration only: no
# Node, no node_modules, no sources, no development server. Nginx runs as an unprivileged user (UID 101)
# and listens on port 8080.
#
# The base images are pinned by version and by digest, so a rebuild uses exactly the same ones until
# these lines change. To update one, change the tag and look up its digest:
#   docker buildx imagetools inspect node:<tag>
#
# Build from the repository root:  docker build -t studyroom-frontend frontend

FROM node:24.22.3-alpine3.24@sha256:116b800c3754b440ee0aa3ed2f20f5bf3d99a554bfd9adeea09ea8017f6e85f5 AS build
WORKDIR /app

# The dependencies exactly as package-lock.json pins them. No dependency's install script runs: the build
# needs none. The npm cache is a BuildKit cache mount, reused between builds and never in an image.
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm \
    npm ci --ignore-scripts --no-audit --no-fund

# What `npm run build` reads (tsc -b checks the app, the browser tests and the tool configs). No .env file
# is copied: the API's path and the booking rules are the defaults in src/config.ts, which match the
# backend's defaults. The bundle holds no secret and no internal address.
COPY index.html vite.config.ts playwright.config.ts tsconfig.json tsconfig.app.json tsconfig.node.json tsconfig.e2e.json ./
COPY public/ public/
COPY src/ src/
COPY e2e/ e2e/
RUN npm run build


FROM nginxinc/nginx-unprivileged:1.30.6-alpine3.24-slim@sha256:5d8bb9437d74a600ec5dbf90c035451c724dc33eac8d3a71078f6f8612c345f6

LABEL org.opencontainers.image.title="studyroom-frontend" \
      org.opencontainers.image.description="Study Room Reservation System: the web app, and the reverse proxy in front of the API"

# The server configuration replaces the image's default site. Copied files belong to root: Nginx reads
# them but can't change them.
COPY nginx/default.conf /etc/nginx/conf.d/default.conf
COPY nginx/security-headers.conf /etc/nginx/snippets/security-headers.conf
COPY --from=build /app/dist/ /usr/share/nginx/studyroom/

# The base image's unprivileged user (nginx, UID 101); it also sets STOPSIGNAL SIGQUIT, so Nginx finishes
# the requests in progress before it exits.
USER 101
EXPOSE 8080
