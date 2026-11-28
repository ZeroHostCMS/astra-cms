#!/usr/bin/env bash
# Creates benchmark customers C100..C1NN in saigon-express (credit limit 1 billion each), so order traffic can be spread
# over many customers instead of serialising on one customer's credit row. Idempotent (an existing code answers 409).
#   scripts/bench/plugin-tiers/seed-customers.sh [COUNT]   (default 40)   BASE=http://localhost:8080
if (( BASH_VERSINFO[0] < 5 )); then
  for b in /opt/homebrew/bin/bash /usr/local/bin/bash; do [[ -x $b ]] && exec "$b" "$0" "$@"; done
  echo "Bash 5+ is required" >&2; exit 1
fi
set -uo pipefail
cd "$(dirname "$0")/../../.."
BASE="${BASE:-http://localhost:8080}"
source scripts/lib/demo-common.sh
n=${1:-40}; made=0
for (( i = 0; i < n; i++ )); do
  code=$(printf 'C1%02d' "$i")
  http mai saigon-express POST /api/doc/Customer "{\"code\":\"$code\",\"customer_name\":\"Khách benchmark $code\",\"segment\":\"Retail\",\"phone\":\"0280000$(printf '%03d' "$i")\",\"credit_limit\":1000000000}"
  [[ $HTTP_CODE == 201 ]] && made=$((made + 1))
  [[ $HTTP_CODE == 201 || $HTTP_CODE == 409 || $HTTP_CODE == 400 ]] || echo "$code: $HTTP_CODE $HTTP_BODY" >&2
done
echo "benchmark customers: $made created, list: $(seq -f 'C1%02g' 0 $((n - 1)) | paste -sd, -)"
