#!/usr/bin/env bash
# Brings a running Keycloak realm up to deploy/keycloak/realm/astra-realm.json. Keycloak imports that file only when the realm
# does not exist yet. Nothing that exists is deleted.
#   scripts/keycloak-sync-realm.sh [--demo] [BASE]   (default http://localhost:8080, Keycloak under /auth)
#
# Without --demo, for a realm that real people use: adds the clients that people sign in with (Desk, till, mobile app), with
# their mappers, and the realm roles, when they are missing. An existing client gets the attributes that it lacks, except
# addresses, and keeps its own. No user, group or tenant is added, and nothing whose password or secret stands in this repository.
#
# --demo, for the local stacks only: everything in the file, so also the demo tenants and their groups, users with a public
# password, a client that exchanges a password for a token, clients with public secrets, and the demo SAML identity provider
# with its realm; the attributes of existing clients follow the file, and SAML brokering is pointed at the public origin BASE.
# It changes a Keycloak on this machine only: at BASE when that is http://localhost:PORT, else at the port of the k3d cluster.
# It cannot tell when a port-forward or an SSH tunnel leads from there to another machine: close those first.
if (( BASH_VERSINFO[0] < 5 )); then
  for b in /opt/homebrew/bin/bash /usr/local/bin/bash; do [[ -x $b ]] && exec "$b" "$0" "$@"; done
  echo "Bash 5+ is required: brew install bash" >&2; exit 1
fi
set -euo pipefail
cd "$(dirname "$0")/.."
DEMO=
if [[ ${1:-} == --demo ]]; then DEMO=1; shift; fi
if [[ ${1:-} == -* || $# -gt 1 ]]; then echo "usage: scripts/keycloak-sync-realm.sh [--demo] [BASE]" >&2; exit 2; fi
BASE="${1:-http://localhost:8080}"; BASE="${BASE%/}"
REALM_FILE="${ASTRA_REALM_FILE:-deploy/keycloak/realm/astra-realm.json}"   # scripts/k3d-up.sh has a copy for another port
source scripts/lib/k3d-context.sh
# BASE is what browsers use. The changes to a second stack go to its own port on this machine, which no other stack can have.
# So do those of --demo: a public address can be that of a real installation, left over in a variable.
ORIGIN="$BASE"
if second_stack || [[ -n $DEMO && ! $BASE =~ ^http://(localhost|127\.0\.0\.1)(:[0-9]+)?$ ]]; then
  require_stack "$BASE"
  PORT="$(k3d_port)"
  [[ -n $PORT ]] || { echo "The cluster ${K3D_CONTEXT} has no port on this machine. Nothing was changed." >&2; exit 1; }
  ORIGIN="http://localhost:${PORT}"
fi
find_keycloak_password "$BASE"
KC="${ORIGIN}/auth/admin/realms/astra"
ADMIN_TOKEN=""

# kc METHOD URL [BODY] — Keycloak admin call; prints the body, sets KC_CODE. Retries while the ingress
# answers 502/503 (a restarted Keycloak pod is draining); fails on any other error except 404.
kc() {
  local method=$1 url=$2 body=${3:-} out
  local args=(-sS -w $'\n%{http_code}' -X "$method" "$url" -H "Authorization: Bearer ${ADMIN_TOKEN}" -H "Content-Type: application/json")
  [[ -n $body ]] && args+=(--data-binary "$body")
  for _ in $(seq 60); do
    out="$(curl "${args[@]}")"; KC_CODE="${out##*$'\n'}"
    [[ $KC_CODE == 502 || $KC_CODE == 503 ]] || break
    sleep 2
  done
  if [[ $KC_CODE != 2* && $KC_CODE != 404 ]]; then echo "Keycloak ${method} ${url}: HTTP ${KC_CODE}: ${out%$'\n'*}" >&2; exit 1; fi
  printf '%s' "${out%$'\n'*}"
}

# Wait for the admin API: Keycloak may have just restarted behind the ingress.
for _ in $(seq 90); do
  ADMIN_TOKEN="$(curl -sf "${ORIGIN}/auth/realms/master/protocol/openid-connect/token" -d grant_type=password -d client_id=admin-cli \
    -d username=admin --data-urlencode "password=${KC_ADMIN_PASSWORD}" | jq -r .access_token 2>/dev/null || true)"
  [[ -n $ADMIN_TOKEN && $ADMIN_TOKEN != null ]] && curl -sf -o /dev/null -H "Authorization: Bearer ${ADMIN_TOKEN}" "$KC" && break
  ADMIN_TOKEN=""; sleep 2
done
[[ -n $ADMIN_TOKEN ]] || { echo "Keycloak admin API not reachable at ${ORIGIN}/auth" >&2; exit 1; }

# What to add: without --demo only clients that hold no secret and take no password.
if [[ -n $DEMO ]]; then CLIENTS="$(jq -c .clients "$REALM_FILE")"
else CLIENTS="$(jq -c '[.clients[] | select(.publicClient == true and .directAccessGrantsEnabled == false and .secret == null)]' "$REALM_FILE")"; fi

# Clients and roles: partial import skips the ones that exist.
kc POST "${KC}/partialImport" "$(jq -c --argjson clients "$CLIENTS" '{ifResourceExists: "SKIP", $clients, roles}' "$REALM_FILE")" \
  | jq -r '"clients and roles: \(.added) added, \(.skipped) already present"'

# Client attributes the file sets (for example token lifespans) are merged into existing clients too. Without --demo those
# that somebody has set stay, and no address is added for signing out: without one Keycloak takes those for signing in.
LOCAL_ONLY=()
while IFS= read -r c; do
  id="$(kc GET "${KC}/clients?clientId=$(jq -r .clientId <<<"$c")" | jq -r '.[0].id // empty')"
  [[ -n $id ]] || continue
  now="$(kc GET "${KC}/clients/${id}")"
  kc PUT "${KC}/clients/${id}" "$(jq -c --argjson a "$(jq -c '.attributes // {}' <<<"$c")" --arg demo "$DEMO" \
    'if $demo != "" then .attributes += $a else .attributes = ($a | del(.["post.logout.redirect.uris"])) + (.attributes // {}) end' <<<"$now")" >/dev/null
  if [[ $(jq '[.redirectUris[]?, .attributes["post.logout.redirect.uris"]?] | any(. != null and contains("://localhost"))' <<<"$now") == true ]]; then
    LOCAL_ONLY+=("$(jq -r .clientId <<<"$c")")
  fi
done < <(jq -c '.[]' <<<"$CLIENTS")
echo "client attributes: $([[ -n $DEMO ]] && echo "in step with the realm file" || echo "added where they were missing")"

if [[ -z $DEMO ]]; then
  echo "clients looked at: $(jq -r 'map(.clientId) | join(", ")' <<<"$CLIENTS")"
  echo "left out, because its secret or password is public (--demo adds it, for local stacks only): $(jq -r --argjson c "$CLIENTS" '(.clients | map(.clientId)) - ($c | map(.clientId)) | join(", ")' "$REALM_FILE"),"
  echo "  $(jq '[.users[] | select(.serviceAccountClientId == null)] | length' "$REALM_FILE") users with a public password, the demo tenants with their groups, and the demo SAML identity provider"
  kc GET "${KC}/clients?clientId=astra-server" | jq -e 'length > 0' >/dev/null \
    || echo "The realm has no client astra-server, which the server needs. Create it with a secret of your own; the one in this repository is public" >&2
  if (( ${#LOCAL_ONLY[@]} )); then
    echo "These clients allow addresses at localhost, as every new one does: ${LOCAL_ONLY[*]}. For an installation, remove them in Keycloak"
    echo "  under \"Valid redirect URIs\" and \"Valid post logout redirect URIs\", and enter its own address in both where it is missing: without it nobody can sign in or out there"
  fi
  if kc GET "${KC}/clients?clientId=astra-dev-cli" | jq -e 'length > 0' >/dev/null; then
    echo "The realm has the client astra-dev-cli, so somebody added the demo to it. If real people use it, delete the demo users (their password is public), the clients astra-dev-cli, scim-acme and scim-globex and the identity provider acme-corp with the realm acme-corp-idp, and change the secret of astra-server if it is the one in this repository" >&2
  fi
  exit 0
fi

# Groups: partial import rejects a tree whose root exists, so walk the tree and create missing paths.
ensure_group() { # ensure_group PARENT_ID PATH JSON
  local parent=$1 path=$2 json=$3 found id="" child
  found="$(kc GET "${KC}/group-by-path${path}")"   # a 404 body carries an error, not an id
  id="$(jq -r '.id // empty' <<<"$found" 2>/dev/null || true)"
  if [[ -z $id ]]; then
    local body; body="$(jq -c '{name, attributes: (.attributes // {})}' <<<"$json")"
    if [[ -z $parent ]]; then kc POST "${KC}/groups" "$body" >/dev/null
    else kc POST "${KC}/groups/${parent}/children" "$body" >/dev/null; fi
    id="$(kc GET "${KC}/group-by-path${path}" | jq -r .id)"
    echo "group ${path}: created"
  fi
  while IFS= read -r child; do
    [[ -n $child ]] && ensure_group "$id" "${path}/$(jq -r .name <<<"$child")" "$child"
  done < <(jq -c '.subGroups[]?' <<<"$json")
}
while IFS= read -r g; do ensure_group "" "/$(jq -r .name <<<"$g")" "$g"; done < <(jq -c '.groups[]' "$REALM_FILE")

# Users last, so their group paths resolve.
kc POST "${KC}/partialImport" "$(jq -c '{ifResourceExists: "SKIP", users}' "$REALM_FILE")" \
  | jq -r '"users: \(.added) added, \(.skipped) already present"'

# Keycloak creates a client's service-account user itself when the client is imported, so the partial import
# above skips the file's entry for it; grant the realm roles the file lists (for example scim) explicitly.
while IFS= read -r u; do
  cid="$(kc GET "${KC}/clients?clientId=$(jq -r '.serviceAccountClientId | @uri' <<<"$u")" | jq -r '.[0].id // empty')"
  [[ -n $cid ]] || continue
  uid="$(kc GET "${KC}/clients/${cid}/service-account-user" | jq -r .id)"
  reps="$(kc GET "${KC}/roles?briefRepresentation=true&max=1000" | jq -c --argjson want "$(jq -c .realmRoles <<<"$u")" \
    '[.[] | select(.name as $n | $want | index($n))]')"
  kc POST "${KC}/users/${uid}/role-mappings/realm" "$reps" >/dev/null
done < <(jq -c '.users[] | select(.serviceAccountClientId != null and .realmRoles != null)' "$REALM_FILE")
echo "service accounts: realm roles in step with the realm file"

# Other realm files (the acme-corp-idp demo SAML IdP): created whole when the realm is missing.
for f in deploy/keycloak/realm/*.json; do
  [[ $f == deploy/keycloak/realm/astra-realm.json ]] && continue
  name="$(jq -r .realm "$f")"
  kc GET "${ORIGIN}/auth/admin/realms/${name}" >/dev/null
  if [[ $KC_CODE == 404 ]]; then kc POST "${ORIGIN}/auth/admin/realms" "$(jq -c . "$f")" >/dev/null; echo "realm ${name}: created"
  else echo "realm ${name}: present"; fi
done

# Identity providers and their mappers: added when missing (existing ones are left as they are).
while IFS= read -r idp; do
  alias="$(jq -r .alias <<<"$idp")"
  kc GET "${KC}/identity-provider/instances/${alias}" >/dev/null
  if [[ $KC_CODE == 404 ]]; then kc POST "${KC}/identity-provider/instances" "$idp" >/dev/null; echo "identity provider ${alias}: created"; fi
  have="$(kc GET "${KC}/identity-provider/instances/${alias}/mappers" | jq -c '[.[].name]')"
  while IFS= read -r m; do
    jq -e --arg n "$(jq -r .name <<<"$m")" 'index($n) != null' <<<"$have" >/dev/null && continue
    kc POST "${KC}/identity-provider/instances/${alias}/mappers" "$m" >/dev/null
    echo "identity provider mapper '$(jq -r .name <<<"$m")': created"
  done < <(jq -c --arg a "$alias" '.identityProviderMappers[]? | select(.identityProviderAlias == $a)' "$REALM_FILE")
done < <(jq -c '.identityProviders[]?' "$REALM_FILE")

# SAML brokers: the browser-facing IdP endpoints and issuer follow the public origin BASE (the realm file holds
# http://localhost:8080), and the IdP's SP client accepts the broker endpoint on that origin. The metadata
# descriptor URL, from which the broker loads the IdP's signing key, stays on Keycloak's in-container port.
while IFS= read -r alias; do
  cur="$(kc GET "${KC}/identity-provider/instances/${alias}")"
  idp_realm="$(jq -r '.config.singleSignOnServiceUrl | capture("/realms/(?<r>[^/]+)/").r' <<<"$cur")"
  issuer="${BASE}/auth/realms/${idp_realm}"
  kc PUT "${KC}/identity-provider/instances/${alias}" "$(jq -c --arg i "$issuer" \
    '.config.idpEntityId = $i | .config.singleSignOnServiceUrl = ($i + "/protocol/saml")' <<<"$cur")" >/dev/null
  sp="$(kc GET "${ORIGIN}/auth/admin/realms/${idp_realm}/clients?clientId=$(jq -r '.config.entityId | @uri' <<<"$cur")" | jq -c '.[0] // empty')"
  if [[ -n $sp ]]; then
    kc PUT "${ORIGIN}/auth/admin/realms/${idp_realm}/clients/$(jq -r .id <<<"$sp")" "$(jq -c \
      --arg u "${BASE}/auth/realms/astra/broker/${alias}/endpoint*" '.redirectUris = ((.redirectUris // []) + [$u] | unique)' <<<"$sp")" >/dev/null
  fi
  echo "SAML broker ${alias}: IdP ${issuer}, broker endpoint ${BASE}/auth/realms/astra/broker/${alias}/endpoint"
done < <(jq -r '.identityProviders[]? | select(.providerId == "saml") | .alias' "$REALM_FILE")
