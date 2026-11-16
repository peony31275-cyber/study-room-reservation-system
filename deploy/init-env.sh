#!/bin/sh
# Creates deploy/.env for deploy/compose.yaml from deploy/.env.example, with new random secrets: the two
# PostgreSQL passwords, the JWT signing key and the Redis password. Prints none of them, and never puts one
# on a command line.
#
#   ./deploy/init-env.sh [file]        (default: deploy/.env)
#
# Never overwrites an existing file: a database keeps the passwords it was created with, so new ones would
# lock the backend out of an existing deployment (docs/deployment.md explains how to start over).
set -eu

here=$(cd "$(dirname "$0")" && pwd)
target=${1:-"$here/.env"}

if [ -e "$target" ]; then
    echo "init-env: $target exists already and was left unchanged." >&2
    exit 1
fi

# Random bytes from the operating system, as hex digits or Base64: openssl if it's installed, otherwise
# /dev/urandom through od and base64. Line breaks are removed, CR included (Git for Windows' openssl
# ends Base64 lines with CRLF).
random_hex() {
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -hex "$1" | tr -d '\r\n'
    else
        od -An -vtx1 -N "$1" /dev/urandom | tr -d ' \r\n'
    fi
}
random_base64() {
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -base64 "$1" | tr -d '\r\n'
    else
        head -c "$1" /dev/urandom | base64 | tr -d '\r\n'
    fi
}

INIT_POSTGRES_PASSWORD=$(random_hex 32)
INIT_DB_PASSWORD=$(random_hex 32)
INIT_JWT_SECRET=$(random_base64 48)
INIT_REDIS_PASSWORD=$(random_hex 32)
export INIT_POSTGRES_PASSWORD INIT_DB_PASSWORD INIT_JWT_SECRET INIT_REDIS_PASSWORD

umask 077   # the new file is readable and writable by its owner only
trap 'rm -f "$target"' EXIT   # no half-written file if anything below fails
awk '
    /^POSTGRES_PASSWORD=$/        { print $0 ENVIRON["INIT_POSTGRES_PASSWORD"]; next }
    /^STUDYROOM_DB_PASSWORD=$/    { print $0 ENVIRON["INIT_DB_PASSWORD"]; next }
    /^STUDYROOM_JWT_SECRET=$/     { print $0 ENVIRON["INIT_JWT_SECRET"]; next }
    /^STUDYROOM_REDIS_PASSWORD=$/ { print $0 ENVIRON["INIT_REDIS_PASSWORD"]; next }
    { print }
' "$here/.env.example" > "$target"

for name in POSTGRES_PASSWORD STUDYROOM_DB_PASSWORD STUDYROOM_JWT_SECRET STUDYROOM_REDIS_PASSWORD; do
    if ! grep -q "^$name=..*" "$target"; then
        echo "init-env: no value for $name; is deploy/.env.example intact?" >&2
        exit 1
    fi
done
trap - EXIT

echo "init-env: created $target with new random secrets (not shown)."
