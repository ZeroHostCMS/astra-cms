#!/usr/bin/env bash
# Checks that the scripts which change a k3d cluster reach the one that is meant, and no other: scripts/k3d-up.sh,
# scripts/demo-reset.sh, scripts/keycloak-sync-realm.sh and all others that use scripts/lib/k3d-context.sh. k3d, kubectl, docker, curl and the build are stand-ins that write
# down how they are called, in a copy of the scripts with a home folder of its own. No cluster and no container is touched.
#
#   scripts/k3d-context-test.sh        a few seconds; needs jq, Python 3 and Bash 5
if (( BASH_VERSINFO[0] < 5 )); then
  for b in /opt/homebrew/bin/bash /usr/local/bin/bash; do [[ -x $b ]] && exec "$b" "$0" "$@"; done
  echo "Bash 5+ is required: brew install bash" >&2; exit 1
fi
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$(mktemp -d)"; trap 'rm -rf "$ROOT"' EXIT
export HOME="$ROOT/home" CALLS="$ROOT/calls" CLUSTERS="$ROOT/clusters"
BIN="$HOME/.local/bin"   # which scripts/k3d-up.sh puts first
mkdir -p "$BIN" "$ROOT/repo/tools"
cp -R scripts deploy Makefile "$ROOT/repo/"; cp -R tools/partner-sandbox "$ROOT/repo/tools/"
cd "$ROOT/repo"
export PATH="$BIN:$PATH"
unset KUBECONFIG KC_ADMIN_PASSWORD ASTRA_PUBLIC_URL ASTRA_REALM_FILE ASTRA_K3D_CLUSTER ASTRA_K3D_PORT ASTRA_IMAGE_TAG ASTRA_KUBECONFIG

stub() { { echo '#!/usr/bin/env bash'; cat; } > "$1"; chmod +x "$1"; }
stub "$BIN/k3d" <<'S'
config="${KUBECONFIG:-$HOME/.kube/config}"
case "$1 $2" in
  "cluster list")
    if [[ $* == *json* ]]; then awk -v c="$3" '$1 == c { printf "[{\"nodes\":[{\"role\":\"server\"},{\"role\":\"loadbalancer\",\"portMappings\":{\"80/tcp\":[{\"HostPort\":\"%s\"}]}}]}]", $2 }' "$CLUSTERS"
    else awk '{ print $1 " 1/1 1/1 true" }' "$CLUSTERS"; fi ;;
  "kubeconfig get") echo "current-context: k3d-$3" ;;
  "cluster create")
    echo "k3d $*" >> "$CALLS"
    name=$(sed -n 's/^  name: //p' "$4"); port=$(sed -nE 's/^  - port: ([0-9]+):80 .*/\1/p' "$4"); echo "$name $port" >> "$CLUSTERS"
    [[ $* == *update-default=false* ]] || echo "current-context: k3d-$name" > "$config" ;;
  *) echo "k3d $*" >> "$CALLS" ;;
esac
S
stub "$BIN/kubectl" <<'S'
context=$(sed -n 's/^current-context: //p' "${KUBECONFIG:-$HOME/.kube/config}" 2>/dev/null)
[[ $* != "config current-context" ]] || { echo "$context"; exit; }
[[ $1 != kustomize ]] || { cat deploy/k8s/base/*.yaml; exit; }
if [[ $1 == --context ]]; then
  [[ $2 == "$context" ]] || { echo "context $2 is not in the kubeconfig" >&2; exit 1; }
  shift 2
fi
echo "kubectl@$context $*" >> "$CALLS"
case "$*" in
  *jsonpath*) [[ -n ${NO_SECRET:-} ]] || printf secret | base64 ;;
  "apply -f -") grep -oE 'image: astra/[a-z]+:[a-z]+' >> "$CALLS" || true ;;
  *"-o yaml"*) echo "$*" ;;
esac
S
stub "$BIN/docker" <<<'echo "docker $*" >> "$CALLS"'
stub "$BIN/curl" <<<'echo "curl $*" >> "$CALLS"; exit 7'
stub "$BIN/sleep" <<<'exit 0'
stub mvnw <<<'echo "build" >> "$CALLS"'
cp scripts/keycloak-sync-realm.sh scripts/real-sync.sh
stub scripts/keycloak-sync-realm.sh <<<'echo "sync $* realm=$ASTRA_REALM_FILE context=$(kubectl config current-context) password=${KC_ADMIN_PASSWORD:-not given}" >> "$CALLS"'

fresh() { # fresh CURRENT_CONTEXT [NAME PORT]... : the clusters there are, and what kubectl talks to
  : > "$CALLS"; rm -rf "$HOME/.kube" "$ROOT/own" "$CLUSTERS"; mkdir -p "$HOME/.kube" "$ROOT/own"; touch "$CLUSTERS"
  echo "current-context: $1" > "$HOME/.kube/config"; shift
  while (( $# )); do echo "$1 $2" >> "$CLUSTERS"; shift 2; done
}
# What a pipe finds is read to its end, [[ -n $(… | grep …) ]]: "grep -q" stops at the first line, and the command before it
# then dies of a broken pipe, which pipefail reports as if nothing had been found.
count=0
ok() { count=$(( count + 1 )); echo "  ok  $1"; }
fail() { echo "  WRONG  $1" >&2; cat "$ROOT/out" "$CALLS" >&2; exit 1; }
runs() { local what=$1; shift; env "$@" < /dev/null > "$ROOT/out" 2>&1 || fail "$what: it stopped"; }
stops() { # stops WHAT TEXT COMMAND... : it fails, says TEXT, and has changed nothing
  local what=$1 text=$2 before; shift 2; before=$(cat "$HOME/.kube/config" "$CLUSTERS")
  if env "$@" < /dev/null > "$ROOT/out" 2>&1; then fail "$what: it did not stop"; fi
  grep -qF -- "$text" "$ROOT/out" || fail "$what: it does not say '$text'"
  if [[ -n $(grep -vE '^kubectl@.* get (pod|secret) ' "$CALLS") ]]; then fail "$what: something was done before it stopped"; fi
  [[ $(cat "$HOME/.kube/config" "$CLUSTERS") == "$before" ]] || fail "$what: the kubeconfig or the clusters changed"
  : > "$CALLS"; ok "$what"
}
only() { # every call of kubectl went to this context, and there was one
  if [[ -n $(grep '^kubectl@' "$CALLS" | grep -v "^kubectl@$1 ") ]]; then fail "kubectl reached another cluster than $1"; fi
  grep -q "^kubectl@$1 " "$CALLS" || fail "kubectl did not reach $1"
}
has() { grep -qF -- "$1" "$CALLS" || fail "no call: $1"; }
says() { grep -qF -- "$1" "$ROOT/out" || fail "it does not say '$1'"; }
SECOND=(ASTRA_K3D_CLUSTER=cafe ASTRA_K3D_PORT=9080 ASTRA_IMAGE_TAG=cafe "ASTRA_KUBECONFIG=$ROOT/own/cafe")
SYNC=scripts/real-sync.sh

echo "scripts/k3d-up.sh"
fresh k3d-astra astra 8080
runs "the usual cluster" scripts/k3d-up.sh
only k3d-astra; has 'k3d image import astra/server:dev astra/keycloak:dev astra/cdc:dev -c astra'; has 'image: astra/server:dev'
has 'docker build -q -t astra/keycloak:dev deploy/keycloak'; has 'sync --demo http://localhost:8080 realm=deploy/keycloak/realm/astra-realm.json context=k3d-astra'
ok "without variables: the cluster astra, its images, port and realm"
has 'apply --server-side --field-manager=astra-demo -f -'; has 'rollout restart deployment/partner-sandbox'
if grep -q 'astra-partners.*production' "$CALLS"; then fail "the café got an access to a real invoice service"; fi
ok "the café's access to the imitated invoice service is added to what the Secret has, and the imitation starts anew"
fresh k3d-astra astra 8080
runs "a phone in the same network" ASTRA_PUBLIC_URL=http://192.168.1.20:8080 scripts/k3d-up.sh
only k3d-astra; has 'sync --demo http://192.168.1.20:8080'; ok "the usual cluster at the address for a phone, as ever"
fresh k3d-astra astra 8080
runs "a tunnel" ASTRA_PUBLIC_URL=https://shop.example KC_ADMIN_PASSWORD=of-the-shop scripts/k3d-up.sh
only k3d-astra; has 'sync --demo https://shop.example'; has 'password=not given'; ok "a password for Keycloak that is left over in the shell is not used"
fresh ""
runs "a new usual cluster" scripts/k3d-up.sh
[[ $(cat "$CLUSTERS") == "astra 8080" && $(cat "$HOME/.kube/config") == "current-context: k3d-astra" ]] || fail "the new cluster is not as before"
only k3d-astra; ok "without variables and without a cluster: created, and kubectl switched to it, as ever"
fresh k3d-other astra 8080
stops "the usual cluster while kubectl talks to another one" "kubectl talks to 'k3d-other'" scripts/k3d-up.sh
fresh k3d-astra astra 8080 cafe 9080
stops "another cluster without a kubeconfig of its own" "needs ASTRA_KUBECONFIG" ASTRA_K3D_CLUSTER=cafe ASTRA_K3D_PORT=9080 ASTRA_IMAGE_TAG=cafe scripts/k3d-up.sh
fresh k3d-astra astra 8080
stops "the same before that cluster is there" "needs ASTRA_KUBECONFIG" ASTRA_K3D_CLUSTER=cafe ASTRA_K3D_PORT=9080 ASTRA_IMAGE_TAG=cafe scripts/k3d-up.sh
stops "another cluster with the images of the usual one" "other than dev" "${SECOND[@]}" ASTRA_IMAGE_TAG=dev scripts/k3d-up.sh
stops "the usual kubeconfig as the file" "must not be ~/.kube/config" "${SECOND[@]}" "ASTRA_KUBECONFIG=$HOME/.kube/config" scripts/k3d-up.sh
stops "the same by another path" "must not be ~/.kube/config" "${SECOND[@]}" "ASTRA_KUBECONFIG=$ROOT/own/../home/.kube/config" scripts/k3d-up.sh
ln -s "$HOME/.kube/config" "$ROOT/own/link"
stops "a file by a relative path" "must be a full path" "${SECOND[@]}" ASTRA_KUBECONFIG=own/cafe scripts/k3d-up.sh
stops "an address left over from the usual stack" "192.168.1.20:8080 is not the address" "${SECOND[@]}" ASTRA_PUBLIC_URL=http://192.168.1.20:8080 scripts/k3d-up.sh
stops "the same without a port" "192.168.1.20 is not the address" "${SECOND[@]}" ASTRA_PUBLIC_URL=http://192.168.1.20 scripts/k3d-up.sh
stops "the address of the second stack for the usual one" "is not the address" ASTRA_PUBLIC_URL=http://192.168.1.20:9080 scripts/k3d-up.sh
stops "a link to it" "did not write it" "${SECOND[@]}" "ASTRA_KUBECONFIG=$ROOT/own/link" scripts/k3d-up.sh
echo "something else" > "$ROOT/own/notes"
stops "a file of somebody else" "did not write it" "${SECOND[@]}" "ASTRA_KUBECONFIG=$ROOT/own/notes" scripts/k3d-up.sh
[[ $(cat "$ROOT/own/notes") == "something else" ]] || fail "the file was changed"
stops "another port for the usual cluster" "on port 8080 and not 9080" ASTRA_K3D_PORT=9080 scripts/k3d-up.sh
runs "a second cluster" "${SECOND[@]}" scripts/k3d-up.sh
runs "a second cluster again" "${SECOND[@]}" scripts/k3d-up.sh
only k3d-cafe; has 'image: astra/server:cafe'; has '-c cafe'; has 'sync --demo http://localhost:9080'
if grep -q ':dev\|-c astra' "$CALLS"; then fail "it used images or the cluster of the usual stack"; fi
[[ $(cat "$HOME/.kube/config") == "current-context: k3d-astra" && $(sort "$CLUSTERS" | tr '\n' ,) == "astra 8080,cafe 9080," ]] || fail "the usual stack changed"
ok "a second cluster, twice: it alone is reached, and the usual kubeconfig stays"
: > "$CALLS"
stops "the file of one cluster for another" "did not write it for the cluster 'tea'" "${SECOND[@]}" ASTRA_K3D_CLUSTER=tea scripts/k3d-up.sh
stops "another port for the second cluster" "on port 9080 and not 9090" "${SECOND[@]}" ASTRA_K3D_PORT=9090 scripts/k3d-up.sh

echo "scripts/demo-reset.sh"
runs "reset of the second cluster" "${SECOND[@]}" scripts/demo-reset.sh
only k3d-cafe; says 'cluster k3d-cafe'; ok "with the variables: the second cluster, by name"
: > "$CALLS"
runs "reset of the usual cluster" scripts/demo-reset.sh
only k3d-astra; says 'cluster k3d-astra'; ok "without variables: the usual cluster, by name"
: > "$CALLS"
stops "the name of a second cluster, but the usual kubeconfig" "kubectl talks to 'k3d-astra'" ASTRA_K3D_CLUSTER=cafe scripts/demo-reset.sh
stops "the name of a second cluster, but Compose" "not compose" ASTRA_K3D_CLUSTER=cafe scripts/demo-reset.sh compose
on_terminal() { # on_terminal ANSWER COMMAND... : with a terminal as its input
  python3 -c 'import os, pty, subprocess, sys
ours, theirs = pty.openpty()
os.write(ours, sys.argv[1].encode() + b"\n")
sys.exit(subprocess.run(sys.argv[2:], stdin=theirs, timeout=60).returncode)' "$@"
}
if on_terminal no scripts/demo-reset.sh > "$ROOT/out" 2>&1; then fail "it went on after a no"; fi
says 'saigon-express'; says 'demo-cafe'; says 'cluster k3d-astra'; says 'Nothing was deleted'
if grep -q ' exec ' "$CALLS"; then fail "it deleted after a no"; fi
ok "on a terminal: names cluster and tenants, asks, and deletes nothing after a no"
on_terminal yes scripts/demo-reset.sh > "$ROOT/out" 2>&1 || fail "it stopped after a yes"
only k3d-astra; has 'psql'; ok "on a terminal: deletes after a yes"
: > "$CALLS"; on_terminal no env YES=1 scripts/demo-reset.sh > "$ROOT/out" 2>&1 || fail "YES=1 does not answer"
has 'psql'; ok "on a terminal with YES=1: deletes without a question"
: > "$CALLS"
echo "current-context: k3d-other" > "$HOME/.kube/config"
stops "no variables, and kubectl talks to another cluster" "kubectl talks to 'k3d-other'" scripts/demo-reset.sh

echo "scripts/keycloak-sync-realm.sh, what it adds to a realm"
# A Keycloak that has a client astra-server and no groups, and writes down what it is sent.
mv "$BIN/curl" "$BIN/curl.off"
stub "$BIN/curl" <<'S'
method=GET url= body= code=
while (( $# )); do case $1 in -X) method=$2; shift 2 ;; --data-binary) body=$2; shift 2 ;; -w) code=1; shift 2 ;; -H|-d|-o|--data-urlencode) shift 2 ;; http*) url=$1; shift ;; *) shift ;; esac; done
echo "curl $method $url $body" >> "$CALLS"
status=200; case "$method $url" in
  *"/token") echo '{"access_token":"t"}' ;;
  *partialImport) echo '{"added":1,"skipped":0}' ;;
  "GET "*clients?clientId=*) echo '[{"id":"c1","clientId":"x"}]' ;;
  "GET "*/clients/c1) jq -n --arg r "${KC_REDIRECT:-https://shop.example/}" --argjson a "${KC_ATTRIBUTES:-null}" \
    '{id: "c1", redirectUris: [$r], attributes: ($a // {"post.logout.redirect.uris": "https://shop.example/"})}' ;;
  "GET "*service-account-user) echo '{"id":"u1"}' ;;
  "GET "*group-by-path*) grep -q "POST .*/groups" "$CALLS" && echo '{"id":"g1"}' || status=404 ;;
  "GET "*/identity-provider/instances/*mappers) echo '[]' ;;
  "GET "*/identity-provider/instances/*) echo '{"config":{"singleSignOnServiceUrl":"http://x/realms/acme-corp-idp/protocol/saml","entityId":"e"}}' ;;
  "GET "*/roles*) echo '[]' ;;
  *) echo '{}' ;;
esac
[[ -z $code ]] || printf '\n%s' "$status"
S
writes() { grep -E '^curl (POST|PUT|DELETE|PATCH) ' "$CALLS" | grep -v '/protocol/openid-connect/token' || true; }
fresh ""
runs "the form for a real realm" KC_ADMIN_PASSWORD=x "$SYNC" http://localhost:8080
[[ $(writes | grep -c partialImport) == 1 && $(writes | grep partialImport | sed 's/^[^{]*//' | jq -c '[keys, (.clients | map(.clientId)), (.roles | keys)]') == '[["clients","ifResourceExists","roles"],["astra-mobile","astra-desk","astra-pos"],["realm"]]' ]] \
  || fail "it imports something else than three clients and the realm roles"
if [[ -n $(writes | grep -vE '^curl POST http://localhost:8080/auth/admin/realms/astra/partialImport |^curl PUT http://localhost:8080/auth/admin/realms/astra/clients/c1 ') ]]; then fail "it changes something besides clients and roles"; fi
if [[ -n $(writes | grep -E '"(users|groups|credentials|secret|username)":|local-secret|astra-dev-cli|scim-acme|hardcoded') ]]; then fail "it sends a user, a group or a public secret"; fi
says 'left out'; says 'astra-dev-cli'; says 'users with a public password'
ok "called with nothing: three clients without a secret and the roles; no user, no group, no identity provider"
[[ $(writes | grep '/clients/c1 ' | sed 's/^[^{]*//' | jq -r '.attributes["post.logout.redirect.uris"]' | sort -u) == https://shop.example/ ]] || fail "it replaced an address of the installation"
[[ -n $(writes | grep '/clients/c1 ' | grep 'pkce.code.challenge.method') ]] || fail "it does not add a missing attribute"
if grep -q 'allow addresses at localhost' "$ROOT/out"; then fail "it asks to replace addresses that are not at localhost"; fi
ok "an existing client gets what it lacks and keeps its own addresses"
fresh ""
runs "a client without an address for signing out" KC_ADMIN_PASSWORD=x KC_ATTRIBUTES='{}' "$SYNC" http://localhost:8080
[[ -n $(writes | grep '/clients/c1 ' | grep 'pkce.code.challenge.method') ]] || fail "it does not add a missing attribute"
[[ -z $(writes | grep '/clients/c1 ' | grep -E 'post.logout.redirect.uris|localhost:[0-9]+/(desk|pos)') ]] || fail "it adds an address for signing out, and Keycloak then refuses that of the installation"
ok "an existing client without an address for signing out gets none"
fresh ""
runs "clients with addresses at localhost" KC_ADMIN_PASSWORD=x KC_REDIRECT=http://localhost:8080/pos/ "$SYNC" http://localhost:8080
says 'allow addresses at localhost'; says 'astra-pos'; says 'Valid post logout redirect URIs'
ok "it says that addresses at localhost have to be replaced"
fresh ""
runs "the form for the demo" KC_ADMIN_PASSWORD=x "$SYNC" --demo http://localhost:8080
[[ -n $(writes | grep partialImport | grep '"username":"yen"') ]] || fail "--demo sends no users"
[[ -n $(writes | grep partialImport | grep 'astra-dev-cli') ]] || fail "--demo sends no client for the scripts"
[[ -n $(writes | grep '/groups') ]] || fail "--demo sends no groups"
ok "with --demo: users, groups and the client of the scripts as well"
# Left over from work on a real installation: its address and its password.
fresh k3d-astra astra 8080
runs "the demo at a public address" KC_ADMIN_PASSWORD=x "$SYNC" --demo https://shop.example
[[ -n $(writes | grep '"username":"yen"') && -z $(grep '^curl' "$CALLS" | grep -vE '^curl [A-Z]+ http://localhost:8080/') ]] || fail "--demo changes a Keycloak that is not on this machine"
[[ -n $(writes | grep 'https://shop.example/auth/realms/acme-corp-idp/protocol/saml') ]] || fail "the SAML addresses are not the public ones"
ok "with --demo at a public address: changed on this machine only, and the SAML addresses are the public ones"
fresh ""
stops "--demo at a public address without a cluster" "Nothing was changed" KC_ADMIN_PASSWORD=x "$SYNC" --demo https://shop.example
fresh k3d-astra
stops "--demo at a public address while the cluster has no port" "has no port on this machine" KC_ADMIN_PASSWORD=x "$SYNC" --demo https://shop.example
stops "an option that it does not know" "usage:" "$SYNC" --all
stops "two addresses" "usage:" "$SYNC" http://localhost:8080 http://localhost:9080
mv "$BIN/curl.off" "$BIN/curl"
grep -q 'sync-realm.sh --demo' scripts/keycloak-compose-dev.sh || fail "the Compose stack does not ask for the demo users"
ok "the Compose stack asks for the demo users"

echo "scripts/keycloak-sync-realm.sh, which Keycloak it reaches"
fresh k3d-astra astra 8080 cafe 9080
stops "the address of the second cluster with the password of the usual one" "is not the address of the cluster k3d-astra" $SYNC http://localhost:9080
stops "the name of a second cluster, but the usual kubeconfig" "kubectl talks to 'k3d-astra'" ASTRA_K3D_CLUSTER=cafe $SYNC http://localhost:9080
echo "current-context: k3d-cafe" > "$ROOT/own/cafe"
stops "a left-over address in the network" "192.168.1.20:8080 is not the address" "${SECOND[@]}" $SYNC http://192.168.1.20:8080
env "${SECOND[@]}" $SYNC http://192.168.1.20:9080 > "$ROOT/out" 2>&1 < /dev/null || true
only k3d-cafe; has 'http://localhost:9080/auth/realms/master'
if [[ -n $(grep '^curl' "$CALLS" | grep '192.168') ]]; then fail "it changes the second stack through an address that another one could have"; fi
ok "a second stack for a phone: changed through its own port on this machine only"
: > "$CALLS"
env "${SECOND[@]}" KC_ADMIN_PASSWORD=given $SYNC https://cafe.example > "$ROOT/out" 2>&1 < /dev/null || true
has 'http://localhost:9080/auth/realms/master'; has 'password=given'; if grep -q 'cafe.example' "$CALLS"; then fail "it went to the tunnel"; fi
ok "the same behind a tunnel, and with a password that is given"
: > "$CALLS"
echo "current-context: k3d-other" > "$HOME/.kube/config"
stops "no variables, and kubectl talks to another cluster" "kubectl talks to 'k3d-other'" $SYNC
echo "current-context: k3d-astra" > "$HOME/.kube/config"
# From here on it goes to Keycloak, which does not answer, so it ends with an error in any case.
$SYNC > "$ROOT/out" 2>&1 || true
has 'http://localhost:8080/auth/realms/master'; has 'password=secret'; says 'cluster k3d-astra at http://localhost:8080'
ok "without variables: the usual cluster, by name"
# A shell that does not have the folder of k3d in its PATH, with all other stand-ins where it finds them.
mkdir "$ROOT/without-k3d"; cp "$BIN"/{kubectl,docker,curl,sleep} "$ROOT/without-k3d/"
: > "$CALLS"; PATH="$ROOT/without-k3d:$(dirname "$(command -v jq)"):/usr/bin:/bin" "$BASH" $SYNC > "$ROOT/out" 2>&1 || true
has 'http://localhost:8080/auth/realms/master'; ok "k3d is found in ~/.local/bin as well"
: > "$CALLS"; NO_SECRET=1 $SYNC http://localhost:8180 > "$ROOT/out" 2>&1 || true
has 'password=astra-local-admin'; ok "no cluster that answers: the password of a local Keycloak, as ever"

echo "the other scripts"
BENCH=scripts/bench/plugin-tiers/run-cluster.sh
for script in "scripts/db-setup.sh" "scripts/demo-seed-history.sh" "scripts/demo-tiers.sh http://localhost:9080" "scripts/demo-iam.sh http://localhost:9080" "$BENCH"; do
  read -ra command <<<"$script"
  fresh k3d-astra astra 8080 cafe 9080
  stops "${command[0]}: the name of a second cluster, but the usual kubeconfig" "kubectl talks to 'k3d-astra'" ASTRA_K3D_CLUSTER=cafe BASE=http://localhost:9080 "${command[@]}"
  echo "current-context: k3d-cafe" > "$ROOT/own/cafe"
  # What needs an answer of the server ends there with an error; until then kubectl must have reached the second cluster only.
  env "${SECOND[@]}" BASE=http://localhost:9080 "${command[@]}" > "$ROOT/out" 2>&1 < /dev/null || true
  if [[ -n $(grep '^kubectl@' "$CALLS" | grep -v '^kubectl@k3d-cafe ') ]]; then fail "${command[0]} reached another cluster"; fi
  if grep -q 'kubectl talks to\|is not the address' "$ROOT/out"; then fail "${command[0]} refuses the second cluster"; fi
  ok "${command[0]}: with the variables the second cluster only"
done
for script in scripts/db-setup.sh scripts/demo-seed-history.sh; do
  fresh k3d-astra astra 8080; runs "$script" "$script"; only k3d-astra; has 'psql'; ok "$script: without variables the usual cluster"
  : > "$CALLS"; echo "current-context: k3d-other" > "$HOME/.kube/config"
  stops "$script: no variables, and kubectl talks to another cluster" "kubectl talks to 'k3d-other'" "$script"
done
fresh k3d-astra astra 8080 cafe 9080
stops "scripts/demo-tiers.sh: the address of the second stack with the usual cluster" "is not the address of the cluster k3d-astra" scripts/demo-tiers.sh http://localhost:9080
stops "$BENCH: the same" "is not the address of the cluster k3d-astra" BASE=http://localhost:9080 "$BENCH"
# scripts/demo-express.sh asks the server first, which has to answer once here.
cp "$BIN/curl" "$ROOT/curl"; stub "$BIN/curl" <<<'echo "{\"issuer\":\"none\"}"'
stops "scripts/demo-express.sh: the name of a second cluster, but the usual kubeconfig" "kubectl talks to 'k3d-astra'" ASTRA_K3D_CLUSTER=cafe scripts/demo-express.sh http://localhost:9080
stops "scripts/demo-express.sh: the address of the second stack with the usual cluster" "is not the address of the cluster k3d-astra" DB=k3d scripts/demo-express.sh http://localhost:9080
cp "$ROOT/curl" "$BIN/curl"
# Nobody adds a call of kubectl that takes whatever cluster is current: only looking whether there is one may do so.
if grep -rnE '(^|[^-/a-z.])kubectl ' scripts --include='*.sh' | grep -vE '^scripts/(k3d-context-test|real-sync)\.sh|^[^:]*:[0-9]+:[[:space:]]*#|--context "\$K3D_CONTEXT"|kubectl (config|kustomize) |get (pod postgres-0|secret astra-keycloak) |echo "' > "$ROOT/out"; then
  fail "these calls of kubectl name no cluster"
fi
ok "no other script calls kubectl without naming the cluster"

echo "make k3d-down"
: > "$CALLS"; make -s k3d-down; ASTRA_K3D_CLUSTER=cafe make -s k3d-down
[[ $(cat "$CALLS") == $'k3d cluster delete astra\nk3d cluster delete cafe' ]] || fail "it deletes another cluster"
ok "deletes the cluster that is meant"
echo "All ${count} checks passed."
