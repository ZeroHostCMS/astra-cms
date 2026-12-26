#!/usr/bin/env bash
# Benchmark of the point of sale over HTTP on the packaged server, with a real Keycloak and synthetic data: sales per
# second into one warehouse, loading the price book, and closing a shift. pos-bench.mjs says what is measured and how.
#
#   scripts/bench/pos/run.sh          about 10 minutes after the build; SKIP_BUILD=1 uses the last build
#   SENDERS="1 4 8" MENUS="30 300" SHIFTS="1000 5000" REPEATS=3 SECONDS_EACH=20   what to measure (these are the defaults)
#   BENCH_LABEL=<name>                the folder under results/ (default: the date and time)
#
# Results: machine.txt (machine, load and swap before and after, versions), report.md (the tables), raw.json (every repeat).
#
# Everything it starts is its own, on free ports, and is removed at the end: PostgreSQL, Redis and Keycloak containers and
# the server. A running demo or development stack is not touched, but it takes its share of the machine.
#
# Requirements: Docker, JDK 25, jq, Bash 5, Node 22 or newer.
if (( BASH_VERSINFO[0] < 5 )); then
  for b in /opt/homebrew/bin/bash /usr/local/bin/bash; do [[ -x $b ]] && exec "$b" "$0" "$@"; done
  echo "Bash 5+ is required: brew install bash" >&2; exit 1
fi
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE/../../.."
for tool in docker jq node java curl; do command -v "$tool" >/dev/null || { echo "$tool is required" >&2; exit 1; }; done
SENDERS="${SENDERS:-1 4 8}" MENUS="${MENUS:-30 300}" SHIFTS="${SHIFTS:-1000 5000}" REPEATS="${REPEATS:-3}" SECONDS_EACH="${SECONDS_EACH:-20}"
OUT="$HERE/results/${BENCH_LABEL:-$(date +%Y%m%d-%H%M)}"

[[ -n ${SKIP_BUILD:-} ]] || ./mvnw -q -DskipTests package
[[ -f astra-server/target/quarkus-app/quarkus-run.jar ]] || { echo "No build: run without SKIP_BUILD" >&2; exit 1; }

RUN="astra-pos-bench-$$"
WORK="$(mktemp -d)"
SERVER_PID=
cleanup() {
  local status=$?
  if (( status )) && [[ -s $WORK/server.log ]]; then grep -E ' (WARN|ERROR) |Exception|^Caused' "$WORK/server.log" | tail -20 >&2 || true; fi
  [[ -z $SERVER_PID ]] || { kill "$SERVER_PID" 2>/dev/null; wait "$SERVER_PID" 2>/dev/null; } || true
  docker rm -fv "$RUN-db" "$RUN-redis" "$RUN-keycloak" >/dev/null 2>&1 || true
  docker rmi "$RUN" >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Ports that are free now. Nothing else is asked for them in the seconds until they are used.
read -r HTTP_PORT KEYCLOAK_PORT < <(node -e '
  const net = require("node:net"); const servers = [0, 0].map(() => net.createServer().listen(0));
  setTimeout(() => { console.log(servers.map((s) => s.address().port).join(" ")); servers.forEach((s) => s.close()); }, 100);')
port_of() { docker port "$1" "$2" | head -1 | sed 's/.*://'; }
wait_for() { # wait_for NAME COMMAND...
  local name=$1; shift
  for _ in $(seq 120); do "$@" >/dev/null 2>&1 && return; sleep 1; done
  echo "$name did not start" >&2; return 1
}

echo "PostgreSQL, Redis and Keycloak"
docker run -d --name "$RUN-db" -e POSTGRES_DB=astra -e POSTGRES_USER=astra -e POSTGRES_PASSWORD=astra -p 127.0.0.1::5432 \
  -v "$PWD/deploy/docker/init:/docker-entrypoint-initdb.d:ro" pgvector/pgvector:pg16 postgres -c wal_level=logical >/dev/null
docker run -d --name "$RUN-redis" -p 127.0.0.1::6379 redis:7-alpine >/dev/null
docker build -q -t "$RUN" deploy/keycloak >/dev/null
# Plain HTTP, because Docker Desktop forwards requests of this machine from an address that Keycloak takes for a foreign one.
jq '.sslRequired = "none"' deploy/keycloak/realm/astra-realm.json > "$WORK/astra-realm.json"
chmod -R a+rX "$WORK"
docker run -d --name "$RUN-keycloak" -e KC_DB=dev-file -e KC_HTTP_RELATIVE_PATH=/auth -p "127.0.0.1:${KEYCLOAK_PORT}:8080" \
  -v "$WORK/astra-realm.json:/opt/keycloak/data/import/astra-realm.json:ro" "$RUN" start-dev --import-realm >/dev/null
KEYCLOAK="http://localhost:${KEYCLOAK_PORT}/auth" BASE="http://localhost:${HTTP_PORT}"
# Over TCP: while its scripts run, the database listens on the socket only.
wait_for PostgreSQL docker exec "$RUN-db" pg_isready -h 127.0.0.1 -U astra -d astra
wait_for Keycloak curl -sf "$KEYCLOAK/realms/astra/.well-known/openid-configuration"

echo "Server on port ${HTTP_PORT}"
QUARKUS_HTTP_PORT=$HTTP_PORT ASTRA_DB_URL="jdbc:postgresql://127.0.0.1:$(port_of "$RUN-db" 5432)/astra" \
  ASTRA_REDIS_URL="redis://127.0.0.1:$(port_of "$RUN-redis" 6379)" ASTRA_KEYCLOAK_URL="$KEYCLOAK" ASTRA_OIDC_URL="$KEYCLOAK/realms/astra" \
  ASTRA_OIDC_ISSUER="$KEYCLOAK/realms/astra" java -jar astra-server/target/quarkus-app/quarkus-run.jar > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
wait_for "The server" curl -sf "$BASE/api/iam/config"

mkdir -p "$OUT"
pressure() {
  echo "$1: $(date '+%F %T %z')"
  echo "  $(uptime | sed 's/.*load average/load average/')"
  if [[ $(uname) == Darwin ]]; then echo "  swap: $(sysctl -n vm.swapusage)"; else free -m | sed 's/^/  /'; fi
}
{
  echo "commit: $(git rev-parse --short HEAD)"
  if [[ $(uname) == Darwin ]]; then echo "machine: $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) >> 30 )) GB, macOS $(sw_vers -productVersion)"
  else echo "machine: $(awk -F': ' '/^model name/{print $2; exit}' /proc/cpuinfo), $(nproc) cores, $(awk '/^MemTotal/{print int($2 / 1048576)}' /proc/meminfo) GB, $(uname -sr)"; fi
  echo "docker: $(docker info --format '{{.ServerVersion}}, {{.NCPU}} CPUs, {{.MemTotal}} bytes of memory')"
  echo "other containers running: $(( $(docker ps -q | wc -l) - 3 ))"
  echo "java: $(java -version 2>&1 | sed -n 2p)"
  echo "database: $(docker exec "$RUN-db" postgres --version), settings of the image"
  echo "measured: menus of $MENUS items, $SENDERS senders for $SECONDS_EACH s, shifts of $SHIFTS sales, $REPEATS repeats"
  pressure before
} > "$OUT/machine.txt"
node "$HERE/pos-bench.mjs" "$BASE" "$KEYCLOAK/realms/astra" "$OUT" "$MENUS" "$SENDERS" "$SHIFTS" "$REPEATS" "$SECONDS_EACH"
pressure after >> "$OUT/machine.txt"
echo "log of the server: $(grep -c ' ERROR ' "$WORK/server.log" || true) errors, $(grep -c ' WARN ' "$WORK/server.log" || true) warnings" >> "$OUT/machine.txt"
echo "Results in $OUT"
