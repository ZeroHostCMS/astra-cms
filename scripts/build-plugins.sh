#!/usr/bin/env bash
# Builds the demo's Tier 1 plugins (carrier, e-invoice and retail e-invoice) and copies each jar to
# astra-apps/express-integrations/plugins/<id>-<version>.jar, where scripts/demo-tiers.sh uploads them from.
set -euo pipefail
cd "$(dirname "$0")/.."
if JDK25=$(/usr/libexec/java_home -v 25 2>/dev/null); then export JAVA_HOME="$JDK25"; fi
MODULES=(fastship-1.0.0 fastship-1.1.0 fastship-1.2.0-bad einvoice-vn einvoice-kh retail-einvoice-sepay)
# Together with what they need (-am), so that nothing has to be installed into the local Maven repository first.
./mvnw -q -pl "$(printf 'astra-apps/express-integrations/%s,' "${MODULES[@]}")" -am package -DskipTests
out=astra-apps/express-integrations/plugins
mkdir -p "$out"
for m in "${MODULES[@]}"; do
  dir=astra-apps/express-integrations/$m
  id=$(sed -n 's/^id: *//p' "$dir/src/main/resources/META-INF/astra-app.yaml")
  version=$(sed -n 's/^version: *//p' "$dir/src/main/resources/META-INF/astra-app.yaml")
  cp "$dir/target/plugin-$m.jar" "$out/$id-$version.jar"
  printf '%-24s %6d bytes\n' "$id-$version.jar" "$(wc -c < "$out/$id-$version.jar")"
done

# The same SePay plugin for the partner sandbox of the demo, which needs no account at SePay. It has no production URL at
# all: it can neither reach the real service nor make an invoice that is taken for a real one.
local_dir=$(mktemp -d)
trap 'rm -rf "$local_dir"' EXIT
mkdir -p "$local_dir/META-INF"
sed -e 's#^\( *production-url:\).*#\1 ""#' -e 's#https://einvoice-api[a-z-]*\.sepay\.vn#http://partner-sandbox:8090#g' \
  astra-apps/express-integrations/retail-einvoice-sepay/src/main/resources/META-INF/astra-app.yaml > "$local_dir/META-INF/astra-app.yaml"
cp "$out/retail-einvoice-sepay-1.0.0.jar" "$out/retail-einvoice-sepay-1.0.0-sandbox.jar"
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" --update --file "$out/retail-einvoice-sepay-1.0.0-sandbox.jar" -C "$local_dir" META-INF/astra-app.yaml
echo "retail-einvoice-sepay-1.0.0-sandbox.jar (for the partner sandbox)"
