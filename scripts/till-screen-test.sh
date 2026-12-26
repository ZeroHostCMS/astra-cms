#!/usr/bin/env bash
# Taps through the screens of the till in a real browser, without Docker, a server or a database: first with the fake till
# of the tests behind the page, then with the real one against a fake server that loses answers and refuses requests. It
# covers what no test of a single module can see: double taps, what is left of a cart for the next customer, reloads, second
# windows, files that do not arrive. scripts/lib/till-screen-test.mjs has the flows.
#
#   scripts/till-screen-test.sh           all of them, in a few minutes
#   scripts/till-screen-test.sh part      only those with "part" in their name
#
# SHOTS=folder also keeps a picture of the page at the end of every flow.
#
# Requirements: Node 22.7 or newer, and playwright-core with a Chromium, which are no dependency of the build:
#   npm install --prefix ~/.cache/astra-till-test playwright-core && npx --prefix ~/.cache/astra-till-test playwright-core install chromium
# PLAYWRIGHT_DIR names another folder that has node_modules/playwright-core, CHROME the program of another Chromium.
set -euo pipefail
cd "$(dirname "$0")/.."
export PLAYWRIGHT_DIR="${PLAYWRIGHT_DIR:-$HOME/.cache/astra-till-test}"
[[ -d $PLAYWRIGHT_DIR/node_modules/playwright-core ]] || { sed -n '/^# Requirements/,/^# PLAYWRIGHT_DIR/s/^# //p' "$0" >&2; exit 1; }
exec node scripts/lib/till-screen-test.mjs "$@"
