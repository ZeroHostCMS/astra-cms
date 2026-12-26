#!/usr/bin/env bash
# Taps through the till at /pos/ in a real browser, against a real server and a real Keycloak: signing in, selling without
# a connection, a closed tab, a lost answer, a return, and closing the shift. What the server has afterwards is checked
# through its API. scripts/lib/till-browser-test.mjs says what is done.
#
#   scripts/till-browser-test.sh        about two minutes after the build; SKIP_BUILD=1 uses the last build
#
# Everything it starts is its own, on free ports, and is removed at the end: PostgreSQL, Redis and Keycloak containers and
# the server. A running demo or development stack is not touched.
#
# Requirements: Docker, JDK 25, jq, Bash 5, Node 22.7 or newer, and playwright-core with a Chromium, which are no
# dependency of the build:
#   npm install --prefix ~/.cache/astra-till-test playwright-core && npx --prefix ~/.cache/astra-till-test playwright-core install chromium
# PLAYWRIGHT_DIR names another folder that has node_modules/playwright-core, CHROME the program of another Chromium.
if (( BASH_VERSINFO[0] < 5 )); then
  for b in /opt/homebrew/bin/bash /usr/local/bin/bash; do [[ -x $b ]] && exec "$b" "$0" "$@"; done
  echo "Bash 5+ is required: brew install bash" >&2; exit 1
fi
set -euo pipefail
cd "$(dirname "$0")/.."
export PLAYWRIGHT_DIR="${PLAYWRIGHT_DIR:-$HOME/.cache/astra-till-test}"
[[ -d $PLAYWRIGHT_DIR/node_modules/playwright-core ]] || { sed -n '/^# Requirements/,/^# PLAYWRIGHT_DIR/s/^# //p' "$0" >&2; exit 1; }
for tool in docker jq node java; do command -v "$tool" >/dev/null || { echo "$tool is required" >&2; exit 1; }; done

[[ -n ${SKIP_BUILD:-} ]] || ./mvnw -q -DskipTests package

RUN="astra-till-test-$$"
WORK="$(mktemp -d)"
SERVER_PID=
cleanup() {
  local status=$?
  if (( status )) && [[ -s $WORK/server.log ]]; then grep -E ' (WARN|ERROR) |Exception|^Caused' "$WORK/server.log" | tail -20 >&2 || true; fi
  [[ -z $SERVER_PID ]] || { kill "$SERVER_PID" 2>/dev/null; wait "$SERVER_PID" 2>/dev/null; } || true
  # Limited as well, or a Docker that hangs keeps the script from ending.
  in_time 60 docker rm -f "$RUN-db" "$RUN-redis" "$RUN-keycloak" >/dev/null 2>&1 || true
  in_time 60 docker rmi "$RUN" >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Ports that are free now. Nothing else is asked for them in the seconds until they are used.
read -r HTTP_PORT KEYCLOAK_PORT < <(node -e '
  const net = require("node:net"); const servers = [0, 0].map(() => net.createServer().listen(0));
  setTimeout(() => { console.log(servers.map((s) => s.address().port).join(" ")); servers.forEach((s) => s.close()); }, 100);')
port_of() { docker port "$1" "$2" | head -1 | sed 's/.*://'; }

# Docker can stop answering without an error, and would then be waited for without end.
in_time() { # in_time SECONDS COMMAND...
  local limit=$1 pid; shift
  "$@" & pid=$!
  for (( waited = 0; waited < limit * 2; waited++ )); do
    kill -0 "$pid" 2>/dev/null || { wait "$pid"; return; }
    sleep 0.5
  done
  kill "$pid" 2>/dev/null || true
  echo "Docker did not finish within ${limit} s: ${*:1:3}. Is it overloaded? 'docker ps' tells whether it answers." >&2
  return 1
}

in_time 20 docker info >/dev/null || { echo "Docker does not run" >&2; exit 1; }
echo "PostgreSQL, Redis and Keycloak"
in_time 300 docker run -d --name "$RUN-db" -e POSTGRES_DB=astra -e POSTGRES_USER=astra -e POSTGRES_PASSWORD=astra -p 127.0.0.1::5432 \
  -v "$PWD/deploy/docker/init:/docker-entrypoint-initdb.d:ro" pgvector/pgvector:pg16 postgres -c wal_level=logical >/dev/null
in_time 300 docker run -d --name "$RUN-redis" -p 127.0.0.1::6379 redis:7-alpine >/dev/null
in_time 900 docker build -q -t "$RUN" deploy/keycloak >/dev/null
# The realm of the repository with two changes: the addresses of the browser clients get the free port, and plain HTTP is
# accepted, because Docker Desktop forwards requests of this machine from an address that Keycloak takes for a foreign one.
sed "s#http://localhost:8080/#http://localhost:${HTTP_PORT}/#g" deploy/keycloak/realm/astra-realm.json | jq '.sslRequired = "none"' > "$WORK/astra-realm.json"
chmod -R a+rX "$WORK"
in_time 300 docker run -d --name "$RUN-keycloak" -e KC_DB=dev-file -e KC_HTTP_RELATIVE_PATH=/auth -p "127.0.0.1:${KEYCLOAK_PORT}:8080" \
  -v "$WORK/astra-realm.json:/opt/keycloak/data/import/astra-realm.json:ro" "$RUN" start-dev --import-realm >/dev/null

KEYCLOAK="http://localhost:${KEYCLOAK_PORT}/auth"
wait_for() { # wait_for NAME COMMAND...
  local name=$1; shift
  for _ in $(seq 120); do "$@" >/dev/null 2>&1 && return; sleep 1; done
  echo "$name did not start" >&2; return 1
}
# Over TCP: while its scripts run, the database listens on the socket only.
wait_for PostgreSQL docker exec "$RUN-db" pg_isready -h 127.0.0.1 -U astra -d astra
wait_for Keycloak curl -sf "$KEYCLOAK/realms/astra/.well-known/openid-configuration"

echo "Server on port ${HTTP_PORT}"
QUARKUS_HTTP_PORT=$HTTP_PORT ASTRA_DB_URL="jdbc:postgresql://127.0.0.1:$(port_of "$RUN-db" 5432)/astra" \
  ASTRA_REDIS_URL="redis://127.0.0.1:$(port_of "$RUN-redis" 6379)" ASTRA_KEYCLOAK_URL="$KEYCLOAK" ASTRA_OIDC_URL="$KEYCLOAK/realms/astra" \
  ASTRA_OIDC_ISSUER="$KEYCLOAK/realms/astra" java -jar astra-server/target/quarkus-app/quarkus-run.jar > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
wait_for "The server" curl -sf "http://localhost:${HTTP_PORT}/api/iam/config"

echo "Demo data"
CAFE_DAYS=0 scripts/demo-seed.sh "http://localhost:${HTTP_PORT}" > "$WORK/seed.log" 2>&1 || { tail -20 "$WORK/seed.log" >&2; exit 1; }

node scripts/lib/till-browser-test.mjs "http://localhost:${HTTP_PORT}" "$KEYCLOAK/realms/astra"
