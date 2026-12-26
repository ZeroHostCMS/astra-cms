#!/usr/bin/env bash
# Cluster benchmark of the plugin tiers on the k3d cluster (make k3d-up; make demo-seed): real HTTP, real Keycloak
# tokens, two kernel pods behind the ingress. Results go to results/<label>/ next to this script.
#
#   scripts/bench/plugin-tiers/run-cluster.sh [capacity|rollout|all]      (default all)
#   RATES="10 20 40 60" DURATION=60s   capacity: one k6 run per order rate (create + submit per order)
#   ROLLOUT_RATE=10                    rollout: steady orders while rules, a carrier plugin, a bad build and a rolling
#                                      restart of the kernel are rolled out; measures time to Live / Rolled back and
#                                      counts failed orders across the whole run
#   CUSTOMER=C010                      one customer (every order on one credit row) or a comma list, for example the
#                                      40 customers of seed-customers.sh, to spread orders over many credit rows
#   BASE=http://localhost:8080 BENCH_LABEL=<name>
if (( BASH_VERSINFO[0] < 5 )); then
  for b in /opt/homebrew/bin/bash /usr/local/bin/bash; do [[ -x $b ]] && exec "$b" "$0" "$@"; done
  echo "Bash 5+ is required: brew install bash" >&2; exit 1
fi
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE/../../.."
BASE="${BASE:-http://localhost:8080}"
WHAT="${1:-all}"
RATES="${RATES:-10 20 40 60}"
DURATION="${DURATION:-60s}"
ROLLOUT_RATE="${ROLLOUT_RATE:-10}"
T=saigon-express
PLUGINS=astra-apps/express-integrations/plugins
RULES=astra-apps/express/src/main/resources/META-INF/astra/rules
LABEL="${BENCH_LABEL:-$(sysctl -n machdep.cpu.brand_string 2>/dev/null | tr ' ' '-' | tr -cd 'A-Za-z0-9-' || hostname)-k3d-$(date +%Y%m%d)}"
OUT="$HERE/results/$LABEL"
source scripts/lib/k3d-context.sh
require_stack "$BASE"   # it restarts the server and writes to its Redis
mkdir -p "$OUT"
source scripts/lib/demo-common.sh
command -v k6 >/dev/null || { echo "k6 is required: brew install k6" >&2; exit 1; }
[[ -f $PLUGINS/fastship-1.0.0.jar ]] || scripts/build-plugins.sh

log() { printf '%s %s\n' "$(date +%T)" "$*" | tee -a "$OUT/run.log"; }
now() { printf '%s' "$EPOCHREALTIME"; }
since() { awk -v a="$1" -v b="$EPOCHREALTIME" 'BEGIN { printf "%.1f", b - a }'; }
redis_cli() { kube -n astra exec -i deploy/redis -- redis-cli "$@" 2>/dev/null; }
b64() { base64 < "$1" | tr -d '\n'; }

# The courier's daily pickup pool (200 slots) is a real product limit; the benchmark measures the platform,
# so the pool is kept open while it runs, exactly as scripts/demo-tiers.sh does, and restored on exit.
DAY=$(TZ=Asia/Ho_Chi_Minh date +%F)
kubectl --context "$K3D_CONTEXT" -n astra exec -i deploy/redis -- sh -c "while :; do redis-cli MSET astra:$T:pickup:$DAY:reserved 0 astra:$T:pickup:$DAY:booked 0 >/dev/null; sleep 0.2; done" &
POOL_PID=$!
cleanup() {
  kill "$POOL_PID" "${K6_PID:-}" 2>/dev/null
  kube -n astra exec deploy/redis -- sh -c 'pkill -f "while :; do redis-cli" 2>/dev/null; true' >/dev/null 2>&1
  redis_cli MSET "astra:$T:pickup:$DAY:reserved" 0 "astra:$T:pickup:$DAY:booked" 0 >/dev/null
}
trap cleanup EXIT

machine() {
  {
    echo "date:      $(date -Iseconds)"
    echo "git:       $(git rev-parse --short HEAD) $(git diff --quiet || echo '(working tree has changes)')"
    echo "host:      $(sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -m), $(sysctl -n hw.ncpu 2>/dev/null) cpus, $(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1073741824 )) GB"
    echo "docker:    $(docker info --format '{{.ServerVersion}}, {{.NCPU}} cpus, {{.MemTotal}} bytes' 2>/dev/null)"
    echo "k6:        $(k6 version | head -1)"
    echo "pods:"
    kube -n astra get pods -o wide 2>/dev/null | sed 's/^/  /'
    echo "kernel resources:"
    kube -n astra get deploy astra-server -o jsonpath='{.spec.replicas} replicas · requests {.spec.template.spec.containers[0].resources.requests} · limits {.spec.template.spec.containers[0].resources.limits}{"\n"}' 2>/dev/null | sed 's/^/  /'
    echo "image:     $(kube -n astra get pods -l app=astra-server -o jsonpath='{.items[0].status.containerStatuses[0].imageID}' 2>/dev/null)"
  } > "$OUT/machine.txt"
}

k6_run() { # NAME RATE DURATION -> results in $OUT/NAME.json and NAME.log
  k6 run --quiet --summary-export "$OUT/$1.json" -e BASE="$BASE" -e TENANT="$T" -e RATE="$2" -e DURATION="$3" \
    -e CUSTOMER="${CUSTOMER:-C010}" "$HERE/orders.js" > "$OUT/$1.log" 2>&1
  scrub "$OUT/$1.json"
}

scrub() { # FILE -> drop setup_data: k6 copies setup()'s return value (the shared access token) into the summary
  [ -f "$1" ] && jq 'del(.setup_data)' "$1" > "$1.tmp" && mv "$1.tmp" "$1"
}

summary() { # NAME -> one Markdown row
  jq -r --arg n "$1" '
    def m(k; f): (.metrics[k][f] // 0);
    [ $n,
      (m("order_ok"; "count") | tostring),
      (m("order_failed"; "count") | tostring),
      (m("dropped_iterations"; "count") | tostring),
      (m("order_ok"; "rate") | . * 10 | round / 10 | tostring),
      (m("http_reqs"; "rate") | . * 10 | round / 10 | tostring),
      (m("step_create_ms"; "med") | . * 10 | round / 10 | tostring),
      (m("step_create_ms"; "p(99)") | . * 10 | round / 10 | tostring),
      (m("step_submit_ms"; "med") | . * 10 | round / 10 | tostring),
      (m("step_submit_ms"; "p(99)") | . * 10 | round / 10 | tostring) ]
    | "| " + join(" | ") + " |"' "$OUT/$1.json"
}

capacity() {
  log "capacity: rates $RATES, $DURATION each"
  {
    echo "| Run | Orders ok | Failed | Dropped | Orders/s | Requests/s | create p50 (ms) | create p99 (ms) | submit p50 (ms) | submit p99 (ms) |"
    echo "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
  } > "$OUT/capacity.md"
  k6_run warmup 5 20s
  for rate in $RATES; do
    log "  rate $rate orders/s"
    k6_run "rate-$rate" "$rate" "$DURATION"
    summary "rate-$rate" >> "$OUT/capacity.md"
    kube top pods -n astra --no-headers 2>/dev/null | sed "s/^/rate-$rate  /" >> "$OUT/top.txt"
  done
  cat "$OUT/capacity.md"
}

# release FILE SLOT TIER [PROMOTE_AFTER] -> RELEASE (draft saved as mai, the tenant admin)
release() {
  http mai "$T" POST /api/doc/AppRelease "{\"slot\":\"$2\",\"tier\":\"$3\",\"promote_after\":${4:-10},\"artifact\":\"$(b64 "$1")\"}"
  [[ $HTTP_CODE == 201 ]] || { log "release $1 failed: $HTTP_CODE $HTTP_BODY"; exit 1; }
  RELEASE=$(jq -r .name <<<"$HTTP_BODY")
}
approve() { http mai "$T" POST "/api/doc/AppRelease/$1/submit"; STAGE=$(jq -r .data.stage <<<"$HTTP_BODY"); }
# wait_stage RELEASE STAGE SECONDS -> seconds it took, or "timeout"
wait_stage() {
  local started; started=$(now)
  for (( i = 0; i < $3 * 2; i++ )); do
    http mai "$T" GET "/api/doc/AppRelease/$1"
    [[ $(jq -r .data.stage <<<"$HTTP_BODY") == "$2" ]] && { since "$started"; return; }
    sleep 0.5
  done
  printf timeout
}
release_row() { # TITLE RELEASE SECONDS
  http mai "$T" GET "/api/doc/AppRelease/$2"
  jq -r --arg t "$1" --arg s "$3" '"| \($t) | \(.data.app_id)@\(.data.version) | \(.data.stage) | \($s) s | \(.data.calls) | \(.data.errors) | \(.data.p99_ms) | \(.data.stage_reason) |"' <<<"$HTTP_BODY"
}

rollout() {
  log "rollout: steady $ROLLOUT_RATE orders/s while releases roll out"
  local rows="$OUT/rollout.md"
  {
    echo "| Change | Release | Final stage | Approve → final | Calls | Errors | p99 (ms) | Why |"
    echo "| --- | --- | --- | ---: | ---: | ---: | ---: | --- |"
  } > "$rows"
  k6 run --quiet --summary-export "$OUT/rollout-traffic.json" -e BASE="$BASE" -e TENANT="$T" -e RATE="$ROLLOUT_RATE" -e DURATION=30m \
    -e CUSTOMER="${CUSTOMER:-C010}" \
    "$HERE/orders.js" > "$OUT/rollout-traffic.log" 2>&1 &
  K6_PID=$!
  sleep 15

  # 1. Tier 0 data: a new rule set (standard tariff + a dated peak surcharge), canary by pod, in the order path
  local peak="$OUT/peak.drl"
  sed -E "s/month == 11, day >= 10, day <= 12/month == $((10#$(date +%m))), day == $((10#$(date +%d)))/" "$RULES/peak-1111.drl" > "$peak"
  cat "$RULES/standard-tariff.drl" "$peak" > "$OUT/ruleset.drl"
  local version="bench.$(date +%H%M%S)"
  http mai "$T" POST /api/doc/PricingRuleset "{\"ruleset_name\":\"standard-tariff\",\"version\":\"$version\",\"rules\":$(jq -Rs . < "$OUT/ruleset.drl")}"
  local rs; rs=$(jq -r .name <<<"$HTTP_BODY")
  http mai "$T" POST "/api/doc/PricingRuleset/$rs/submit"
  local rel; rel=$(jq -r .data.release <<<"$HTTP_BODY")
  log "  rules $version: release $rel"
  local t0; t0=$(now); approve "$rel"
  local took; took=$(wait_stage "$rel" Live 180)
  [[ $STAGE == Live ]] && took=$(since "$t0")
  log "  rules Live after $took s"
  release_row "Rule set (Tier 0 data, order path)" "$rel" "$took" >> "$rows"

  # 2. Tier 1: carrier plugin upgrade while bookings run (booking job, outside the order transaction)
  for v in 1.0.0 1.1.0; do
    release "$PLUGINS/fastship-$v.jar" carrier.booking isolated-jvm 10
    rel=$RELEASE; t0=$(now); approve "$rel"
    took=$(wait_stage "$rel" Live 180)
    [[ $STAGE == Live ]] && took="0 (first release)"
    log "  fastship $v: $took s"
    release_row "Carrier plugin fastship $v (Tier 1)" "$rel" "$took" >> "$rows"
  done

  # 3. Tier 1: a bad build (fails every Remote parcel) must roll back by itself
  release "$PLUGINS/fastship-1.2.0-bad.jar" carrier.booking isolated-jvm 10
  rel=$RELEASE; t0=$(now); approve "$rel"
  took=$(wait_stage "$rel" "Rolled back" 180)
  log "  fastship 1.2.0-bad rolled back after $took s"
  release_row "Bad carrier build 1.2.0-bad (Tier 1)" "$rel" "$took" >> "$rows"

  # 4. Tier 0 code: a rolling restart of every kernel pod (what a new image does)
  t0=$(now)
  kube -n astra rollout restart deploy/astra-server >/dev/null
  kube -n astra rollout status deploy/astra-server --timeout=600s >/dev/null
  took=$(since "$t0")
  log "  rolling restart of the kernel done in $took s"
  echo "| Rolling restart of both kernel pods (Tier 0 code) | astra-server | rolled | $took s | | | | readiness + preStop drain |" >> "$rows"

  sleep 30   # traffic on the new pods, and time for the booking job to retry what the bad build failed
  kill -INT "$K6_PID" 2>/dev/null; wait "$K6_PID" 2>/dev/null; K6_PID=""
  {
    echo
    echo "| Traffic during the whole rollout | Orders ok | Failed | Dropped | Orders/s | Requests/s | create p50 (ms) | create p99 (ms) | submit p50 (ms) | submit p99 (ms) |"
    echo "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
    scrub "$OUT/rollout-traffic.json"
    summary rollout-traffic
  } >> "$rows"
  bookings >> "$rows"
  cat "$rows"
}

# How the carrier bookings of the run ended: who booked them, and whether anything is left failed.
bookings() {
  http mai "$T" GET "/api/doc/Waybill?limit=2000"
  echo
  echo "| Waybills (last 2,000) by carrier status and booking plugin | Count |"
  echo "| --- | ---: |"
  jq -r '[.[] | "\(.data.carrier_status // "-") · \((.data.booked_by // "-") | sub(" on .*"; "") | sub("pending \\(.*failed.*"; "pending after a failed call"))"]
         | group_by(.) | map("| \(.[0]) | \(length) |") | .[]' <<<"$HTTP_BODY"
}

machine
case "$WHAT" in
  capacity) capacity ;;
  rollout) rollout ;;
  all) capacity; rollout ;;
  *) echo "usage: $0 [capacity|rollout|all]" >&2; exit 2 ;;
esac
log "results in $OUT"
