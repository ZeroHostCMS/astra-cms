#!/usr/bin/env bash
# The café demo: open a shift, sell, sell without a connection, sell to a company that wants an electronic invoice, take a
# part of that back, close; then a promotion is proposed with the account of an AI agent, approved with that of a person,
# applied by the till, and stopped. The script does all of it; no model runs. scripts/lib/demo-pos.mjs says what is checked.
#
# The invoices need the k3d cluster, which has a stand-in for the invoice service; without it that part is left out. They are
# tests, and the demo does not start when the approved invoice plugin may reach anything but the stand-in.
#
#   scripts/demo-pos.sh [BASE]            (default: http://localhost:8080)
#
# Run scripts/demo-seed.sh first. PAUSE=0 runs without waiting for Enter, HEADED=1 shows the browser. It can be repeated.
#
# Requirements: curl, Node 22.7 or newer, and playwright-core with a Chromium, which are no dependency of the build:
#   npm install --prefix ~/.cache/astra-till-test playwright-core && npx --prefix ~/.cache/astra-till-test playwright-core install chromium
# PLAYWRIGHT_DIR names another folder that has node_modules/playwright-core, CHROME the program of another Chromium.
set -euo pipefail
cd "$(dirname "$0")/.."
BASE="${1:-http://localhost:8080}"
export PLAYWRIGHT_DIR="${PLAYWRIGHT_DIR:-$HOME/.cache/astra-till-test}"
[[ -d $PLAYWRIGHT_DIR/node_modules/playwright-core ]] || { sed -n '/^# Requirements/,/^# PLAYWRIGHT_DIR/s/^# //p' "$0" >&2; exit 1; }
curl -sf "${BASE%/}/api/iam/config" >/dev/null || { echo "Astra is not reachable at ${BASE}" >&2; exit 1; }
exec node scripts/lib/demo-pos.mjs "$BASE"
