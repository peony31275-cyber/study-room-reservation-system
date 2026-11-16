#!/bin/sh
# A smoke test of a running deployment of deploy/compose.yaml, through its one published address, the way a
# browser reaches it: the app and its security headers, the history fallback for deep links, caching of the
# build files, and the API behind the proxy (problem details, never the app's page; no actuator outside).
#
#   sh deploy/smoke-test.sh [--register] [base-url]        (default base-url: http://127.0.0.1:8088)
#
# --register also registers a throwaway student account (smoke-<random>@example.test), signs in, and checks
# what the account may and may not do. Meant for a disposable deployment, such as the one CI starts.
# Needs curl. Prints no password and no token, and never puts one on a command line. Exits 1 if a check fails.
set -u

register=false
base=http://127.0.0.1:8088
for argument in "$@"; do
    case "$argument" in
        --register) register=true ;;
        -*) echo "smoke-test: unknown option $argument" >&2; exit 2 ;;
        *) base=${argument%/} ;;
    esac
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work" || exit 2
umask 077
failures=0

# Every check stores its exit status in $passed first (0: passed), then reports it: an expansion in the
# description, such as $(header ...), would otherwise overwrite $?.
verdict() { # description, status
    if [ "$2" -eq 0 ]; then
        echo "ok   $1"
    else
        echo "FAIL $1"
        failures=$((failures + 1))
    fi
}
# A request; the body goes to ./body, the headers to ./headers, and the status code to standard output.
fetch() { # method path [more curl options]
    method=$1
    path=$2
    shift 2
    curl -s -o body -D headers -w '%{http_code}' -X "$method" "$@" "$base$path"
}
header() { grep -i "^$1:" headers | head -n 1 | cut -d ' ' -f 2- | tr -d '\r'; }
body_has() { grep -q -- "$1" body; }
app_page() { body_has '<div id="root"></div>'; }

echo "Smoke test of $base"

status=$(fetch GET /)
[ "$status" = 200 ] && app_page
passed=$?
verdict "GET / -> $status, the app" "$passed"
cp body index.html
if [ "$(header Cache-Control)" = no-cache ]; then passed=0; else passed=1; fi
verdict "  Cache-Control: $(header Cache-Control)" "$passed"
case "$(header Content-Security-Policy)" in *"default-src 'self'"*"frame-ancestors 'none'"*) passed=0 ;; *) passed=1 ;; esac
verdict "  Content-Security-Policy present" "$passed"
if [ "$(header X-Frame-Options)" = DENY ] && [ "$(header X-Content-Type-Options)" = nosniff ] &&
    [ "$(header Referrer-Policy)" = no-referrer ]; then passed=0; else passed=1; fi
verdict "  X-Frame-Options, X-Content-Type-Options, Referrer-Policy" "$passed"

for path in /rooms/1 /reservations /admin/rooms; do
    status=$(fetch GET "$path")
    [ "$status" = 200 ] && app_page
    passed=$?
    verdict "deep link $path -> $status, the app" "$passed"
done

script=$(sed -n 's/.*src="\(\/assets\/[^"]*\.js\)".*/\1/p' index.html | head -n 1)
status=$(fetch GET "$script")
if [ -n "$script" ] && [ "$status" = 200 ] &&
    [ "$(header Cache-Control)" = 'public, max-age=31536000, immutable' ]; then passed=0; else passed=1; fi
verdict "build file $script -> $status, $(header Cache-Control)" "$passed"
status=$(fetch GET /assets/no-such-chunk.js)
[ "$status" = 404 ] && ! app_page
passed=$?
verdict "a missing build file -> $status, not the app" "$passed"

status=$(fetch GET /api/v1/rooms)
[ "$status" = 401 ] && body_has '"code":"AUTHENTICATION_REQUIRED"'
passed=$?
verdict "GET /api/v1/rooms without a token -> $status" "$passed"
case "$(header Content-Type)" in application/problem+json*) passed=0 ;; *) passed=1 ;; esac
verdict "  an RFC 9457 problem: $(header Content-Type)" "$passed"
status=$(fetch GET /api/v1/no-such-path)
[ "$status" = 401 ] && ! app_page
passed=$?
verdict "an unknown API path -> $status, a problem, not the app" "$passed"
status=$(fetch GET /actuator/health)
app_page && ! body_has '"status"'
passed=$?
verdict "the actuator isn't published: /actuator/health -> the app's page" "$passed"

if [ "$register" = true ]; then
    suffix=$(od -An -N 6 -tx1 /dev/urandom | tr -d ' \n')
    email="smoke-$suffix@example.test"
    password="Smoke-$(od -An -N 12 -tx1 /dev/urandom | tr -d ' \n')"
    printf '{"email":"%s","password":"%s","fullName":"Smoke Test"}' "$email" "$password" > registration.json
    printf '{"email":"%s","password":"%s"}' "$email" "$password" > login.json
    json='Content-Type: application/json'

    status=$(fetch POST /api/v1/auth/register -H "$json" --data-binary @registration.json)
    [ "$status" = 201 ] && body_has '"role":"STUDENT"'
    passed=$?
    verdict "registered $email -> $status" "$passed"
    status=$(fetch POST /api/v1/auth/login -H "$json" --data-binary @login.json)
    token=$(sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p' body)
    if [ "$status" = 200 ] && [ -n "$token" ]; then passed=0; else passed=1; fi
    verdict "signed in -> $status" "$passed"
    printf 'Authorization: Bearer %s\n' "$token" > authorization
    token=''

    status=$(fetch GET /api/v1/users/me -H @authorization)
    [ "$status" = 200 ] && body_has "\"email\":\"$email\"" && body_has '"role":"STUDENT"'
    passed=$?
    verdict "GET /api/v1/users/me -> $status, the student" "$passed"
    status=$(fetch GET /api/v1/rooms -H @authorization)
    [ "$status" = 200 ] && body_has '"content"'
    passed=$?
    verdict "GET /api/v1/rooms -> $status" "$passed"
    status=$(fetch GET /api/v1/admin/rooms -H @authorization)
    [ "$status" = 403 ] && body_has '"code":"ACCESS_DENIED"'
    passed=$?
    verdict "the admin API refuses the student -> $status" "$passed"
    status=$(fetch GET /api/v1/no-such-path -H @authorization)
    [ "$status" = 404 ] && body_has '"code":"RESOURCE_NOT_FOUND"'
    passed=$?
    verdict "an unknown API path, signed in -> $status, a problem" "$passed"
fi

if [ "$failures" -eq 0 ]; then
    echo "Smoke test passed."
else
    echo "Smoke test failed: $failures check(s)."
    exit 1
fi
