#!/usr/bin/env bash
# In-process benchmark of the plugin tiers (PluginTiersBench): no Docker, no cluster. Saves the Markdown output and the
# machine description to results/<label>/jvm.md. Needs JDK 25 (the Maven wrapper is in the repository).
#   scripts/bench/plugin-tiers/run-jvm.sh
#   BENCH_LABEL=<name>   BENCH_ARGS="-Dbench.calls=100000 -Dbench.throughputMs=10000 -Dbench.swaps=500"
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE/../../.."
if JDK25=$(/usr/libexec/java_home -v 25 2>/dev/null); then export JAVA_HOME="$JDK25"; fi
LABEL="${BENCH_LABEL:-$( (sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -m) | tr ' ' '-' | tr -cd 'A-Za-z0-9-')-jvm-$(date +%Y%m%d)}"
OUT="$HERE/results/$LABEL"
mkdir -p "$OUT"
./mvnw -q -pl astra-server -am install -DskipTests >/dev/null
./mvnw -pl astra-server surefire:test -Dtest=PluginTiersBench -Dsurefire.failIfNoSpecifiedTests=false \
  -DargLine="-Xmx2g ${BENCH_ARGS:-}" > "$OUT/maven.log" 2>&1 || { tail -40 "$OUT/maven.log"; exit 1; }
{
  echo "<!-- $(date -Iseconds) · git $(git rev-parse --short HEAD)$(git diff --quiet || echo ' (working tree has changes)') · $( (sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -m)), $(getconf _NPROCESSORS_ONLN) cpus -->"
  sed -n '/^# Plugin tiers benchmark/,/^\[INFO\]/p' "$OUT/maven.log" | grep -v '^\[INFO\]' | grep -v '^\(WARNING\|WARN:\|SLF4J\|INFO:\)' | grep -v '^[A-Z][a-z][a-z] [0-9]'
} > "$OUT/jvm.md"
cat "$OUT/jvm.md"
